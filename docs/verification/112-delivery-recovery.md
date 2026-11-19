# #112 중앙 배정 전달 복구 검증

## 변경과 이유

PR #117이 병합된 main `fa20e34`에서 시작했다. DB에 배정은 커밋됐지만 HTTP 응답을 받지 못한 경우, 새 Attempt를 만들지 않고 같은 중앙 ASSIGNED를 다시 전달한다. Worker는 수신 입력과 직접 생성한 복구 비밀값을 로컬에 먼저 저장한다. 서버 확인 응답과 로컬 ACK_CONFIRMED 기록을 모두 확보한 뒤 기존 Blender 실행으로 연결한다.

서버와 Worker 기본 모드는 PULL로 유지한다. 중앙 실행은 TEST 환경에서 서버의 `rendergrid.scheduler.assignment-mode=CENTRAL_LONG_POLL`, `rendergrid.worker.test-long-poll-enabled=true`, Worker의 `WORKER_ASSIGNMENT_MODE=CENTRAL_LONG_POLL`을 함께 지정한다. #113의 전환·장애 종합 검증과 #114의 성능 비교는 이번 결과에 포함하지 않는다.

## 설계 판단

- TaskDeliveryService가 DB 재전달 조회와 received 확인을 담당한다. Task 선택이나 새 Attempt 생성은 하지 않는다. Job → Worker Lock과 기존 배정 트랜잭션을 유지한다.
- 배정 때 fingerprint를 고정하고, received에서 복구 비밀값 해시와 최초 수신 시각을 함께 바인딩한다. 동일 확인은 멱등이며 다른 비밀값은 기존 소유권 오류로 거부한다. 확인과 재전달은 Lease를 연장하지 않는다.
- V10의 delivery_mode 기본값은 PULL이다. 과거 Attempt의 자격과 start 계약에 새 선행조건을 소급하지 않는다. 중앙 Attempt의 received/start/결과 복구는 서버를 PULL로 되돌려도 유지한다.
- 기존 ResultJournal 스키마와 결과 파일 위치를 유지하면서 미기동 수신 단계를 추가한다. 중앙 준비 중에는 ACK_CONFIRMED를 유지하고 기존 RENDERING 기록을 프로세스 생성 직전 기동 의도로 사용한다. 기존 Pull PREPARING과 실행·결과 복구 해석은 유지한다.
- 재시작은 새 Worker ID를 사용한다. 미기동 기록은 ABANDONED_BEFORE_LAUNCH로 보존하고 이전 ID로 실행하지 않는다. 실제 기동 가능성이 있는 기록은 기존 프로세스 종료 확인과 결과 복구를 따른다. 보존 파일은 저장 공간 압력에 포함한다.

## 실패 경계와 확인 항목

| 경계 | 처리 및 검증 |
|---|---|
| 배정 커밋 전 연결 해제 | 기존 배정 롤백과 슬롯·Task 원자성 회귀 |
| 배정 커밋 후 전달 유실 | DB에서 같은 Attempt·입력 재조회, 슬롯 0에서도 복구, Attempt 수 불변 |
| POST 진입 전 DELETE | NOT_FOUND는 미래 POST 취소를 보장하지 않음. 직전 UUID 재해제와 timeout 유지. 뒤늦은 조회 결과가 새 요청을 제거하지 않는 Latch 재현 |
| 로컬 최초 저장 실패 | 실행 가능한 수신 기록을 만들지 못하며 확인·기동 진행 불가 |
| received 커밋 실패 | 해시와 시각을 함께 롤백한 뒤 같은 비밀값으로 재확인 |
| received 응답 유실 | 동일 비밀값 재확인 및 동일 ASSIGNED 재전달. 다른 값으로 교체 불가 |
| 서버 확인 후 로컬 ACK 저장 실패 | 준비와 Blender 기동 차단, 기존 수신 파일 보존 |
| 확인과 취소 경합 | Job Lock을 먼저 확보한 취소가 확인을 거부하며 부분 바인딩 없음 |
| 확인 중 Lease 만료 | 제어 가능한 Clock으로 flush 전후 만료 경계 검증, 전체 롤백 |
| 서로 다른 비밀값 동시 확인 | 실제 PostgreSQL에서 하나만 바인딩되고 같은 값 반복 확인은 성공 |
| 수신 확인 중 Heartbeat·취소 | 슬롯에 활성 Attempt 유지, 취소 시 프로젝트 준비 진입 차단 |
| 동일 Attempt 중복 수신 | 같은 자격·디렉터리 재사용, 실제 기동 의도 기록 이후 재실행 거부 |
| 실제 Blender 연결 | HTTP receive → 로컬 저장 → received → start → CPU 렌더 → 기존 결과 복구·완료 확인 |

## 검증 명령과 결과

Windows / Temurin 21 / Blender 5.2.3 LTS / PostgreSQL 18.6에서 실행했다.

```powershell
.\gradlew.bat :server:test :worker:test :server:integrationTest :worker:blenderTest :server:blenderTest --console=plain
```

TEST_DB_URL, TEST_DB_USERNAME, TEST_DB_PASSWORD와 BLENDER_EXECUTABLE을 검증 전용 값으로 지정했다. 개발 DB와 .env는 변경하지 않았다. 최종 실행은 BUILD SUCCESSFUL이다.

| 검증 | 통과 | 건너뜀 | 실패 |
|---|---:|---:|---:|
| 서버 기본 테스트(실제 HTTP 포함) | 246 | 3 | 0 |
| Worker 기본 테스트 | 57 | 0 | 0 |
| 실제 PostgreSQL 통합 테스트 | 130 | 0 | 0 |
| 서버 실제 Blender 테스트 | 8 | 0 | 0 |
| Worker 실제 Blender 테스트 | 4 | 0 | 0 |

최초 구현 전체 검증은 445건 통과다. 기존 심볼릭 링크 테스트 3건은 Windows 링크 생성 권한 제약으로 건너뛰었다. `git diff --check`도 통과했다. PR 리뷰 후 추가 검증은 아래에 구분해 기록한다.

## 한계와 후속 검증

실제 PostgreSQL은 서비스의 커밋·Lock·경합을 검증했다. 실제 HTTP 테스트와 Blender 테스트의 상대 서버는 제어 가능한 테스트 구현을 사용한다. 서버·Worker 프로세스 전체를 함께 종료하거나 네트워크를 단절하는 종합 장애 검증은 #113에 남긴다. 이번 결과를 운영 전환 승인이나 성능 개선의 근거로 사용하지 않는다.

저널 파일 force와 원자적 교체는 사용한다. Linux에서는 디렉터리 fsync도 호출한다. 이번 실행 환경인 Windows에서는 디렉터리 fsync를 지원하지 않으므로 전원 손실 내구성을 보장하지 않는다. Linux 파일시스템 장애 시험과 물리적인 전원 손실 시험은 수행하지 않았다.

공유 Bearer 토큰은 개별 Worker를 암호학적으로 인증하지 않는다. 기존 내부 신뢰 경계는 유지되며 새로운 인증 체계를 구현하지 않는다. 비밀값을 잃은 중앙 Attempt는 재발급으로 덮어쓰지 않고 기존 Lease 만료 정책으로 정리한다. 미기동 보관 기록의 자동 삭제 정책도 추가하지 않는다.

## Docker 자원 기록

#112 전용 컨테이너는 `rendergrid-issue-112-postgres`, 호스트 포트는 `127.0.0.1:15442`다. Compose 대신 기본 bridge에서 직접 실행하여 다른 검증 네트워크와 충돌하지 않게 했다. `io.rendergrid.issue=112`, `io.rendergrid.purpose=integration-test` 라벨로 소속을 표시했다.

이미지는 `postgres:18.6`, ID는 `sha256:3a4264520e121176619f54ff867d12774bc81e95e7b84db58d63bccdb6144b81`다. `/var/lib/postgresql`은 tmpfs이며 전용 명명 볼륨과 호스트 DB 경로는 없다. 각 통합 테스트는 임시 스키마를 삭제한다. 열린 PR의 후속 검증을 위해 컨테이너를 유지하며 다른 프로젝트와 실행 중이던 기존 #111 DB는 변경하지 않았다. 기존 #106 연구 자원도 보호했다.

## 주요 파일

- TaskDeliveryService / InternalTaskReceiptController: 같은 Attempt 재전달과 멱등 확인.
- TaskAttempt / V10: 전달 모드와 원자적인 수신 자격 바인딩.
- ResultJournal / SubmissionRecovery: 내구 저장과 미기동·실제 실행 복구 구분.
- WorkerDeliveryExecution / WorkerApplication: 확인 후 실행과 단일 슬롯 연결.
- CentralSchedulingIntegrationTest / TaskReceiveHttpTest / WorkerDeliveryExecutionTest / BlenderExecutionIntegrationTest: 실패 경계와 기존 계약 회귀.

설계 계약은 architecture.md, api-spec.md, state-model.md와 erd.md에 반영했다. 확정 설계의 개발 단계와 선행 관계는 [#112](https://github.com/taejeongH/render-grid/issues/112)를 참조한다.

## PR #118 추가 경계 검토

### 실제 WorkerApplication의 자동 복구

WorkerApplicationIntegrationTest는 실제 main을 별도 JVM으로 실행하고 실제 Blender 5.2.3을 사용한다. 테스트가 WorkerDeliveryExecution을 직접 재생성하지 않는다. 상대 API는 제어 가능한 HTTP 테스트 서버이며 최초 received의 바인딩을 기록한 뒤 응답 헤더도 보내지 않고 연결을 닫는다. 실제 PostgreSQL 커밋 검증은 앞의 통합 테스트와 구분한다.

수신 확인 중 슬롯 0/활성 Attempt Heartbeat, 확인 실패 후 슬롯 1 Heartbeat, 같은 Attempt의 두 번째 receive, 동일 디렉터리·비밀값의 재확인, start 1회, 실제 렌더 및 결과 제출과 로컬 정리를 확인한다. 같은 Worker 프로세스를 유지한 채 자동으로 완료된다. 전체 서버·Worker 동시 장애 검증은 추가하지 않았다.

### 준비 실패와 기존 파일

정상적인 준비 실패는 STOPPED 또는 STOP_CONFIRMED를 남기므로 같은 ASSIGNED 응답이 와도 기동을 거부한다. 서버 실패 보고가 유실되면 기존 Lease 회수 후 새 Attempt를 받으며 이때 별도 디렉터리를 사용한다. 이 차단을 파일 충돌로 인한 복구 실패와 구분한다.

준비 실패와 종료 저널 저장 실패가 겹치면 ACK_CONFIRMED와 blender.log 등 준비 파일이 남을 수 있다. 디렉터리를 일시 이동해 종료 저널 쓰기를 실패시키고 다음 receive 전에 복원하는 제한된 I/O 장애 주입으로 이 경계를 재현했다. 수정 전 실제 main은 두 번째 확인 이후 완료하지 못했다. 중앙 재수신의 준비 공간만 새 preparation 디렉터리로 분리하여 수정했다. 기존 자격·결과 경로와 Pull 작업 공간은 유지한다. 종료 기록이나 실제 기동 기록을 재실행 가능한 수신 단계로 되돌리지 않는다.

수정 후 동일 장애에서 main이 자동 재수신하고 같은 비밀값으로 확인한 뒤 Blender를 한 번 기동하여 완료한다. 이전 준비 파일은 확정 정리 전 보존하며 결과 저널의 기존 정리 규칙을 사용한다.

### 후속 성능·운영 검토 항목

- ResultJournal.receive는 매 수신마다 전체 기록을 읽고 역직렬화한다. 보관 기록 수에 따른 수신 지연과 CPU·파일 I/O를 #114 성능 비교에서 확인한다. 중복 수신과 실제 신규 수신을 나눠 측정한다.
- underPressure/retainedBytes의 전체 파일 순회 비용도 함께 확인한다. 준비 재시도 파일의 증가분을 포함한다.
- ABANDONED_BEFORE_LAUNCH와 기타 보류 기록은 자동 삭제하지 않으므로 장기 누적될 수 있다. #113 운영 점검에서 보관량, 신규 작업 중단까지의 여유, 명시적 처분 절차를 검토한다.
- 이번 수정은 인덱스·캐시·별도 저널 저장소·자동 삭제·새 임계값을 추가하지 않는다. 후속 측정과 정책 결정 전에는 비용 최적화나 삭제가 안전하다고 주장하지 않는다.

### 추가 검증 결과

`:worker:test :worker:blenderTest`에서 Worker 기본 57건과 실제 Blender 6건이 통과했다. 그중 2건이 새 WorkerApplication 별도 JVM 검증이다. 완료 후 슬롯 반환 Heartbeat와 저널 정리까지 확인하도록 보강하고, 응답 헤더 없이 연결을 종료하는 최종 조건에서도 해당 2건을 다시 통과했다. 서버 소스와 API·DB 계약은 변경하지 않아 이번 리뷰에서는 서버 테스트를 재실행하지 않았다. 서버 246건, PostgreSQL 130건, 서버 Blender 8건은 위 최초 구현 결과다.
