# #113 중앙 배정의 실제 장애 복구 검증

## 목적과 판정 범위

#118을 병합한 main `cf6f086`의 실제 서버와 Worker를 실행한다. PostgreSQL과 Blender도 실제 프로그램을 사용한다. 정상 렌더의 속도나 스케줄링 성능을 비교하지 않는다. 장애 이후의 DB 권한, 로컬 저널, 복구 절차와 결과 보존을 확인한다. 기본 모드는 PULL로 유지한다.

이 문서는 기존 테스트, 장애 도구 자체의 작은 HTTP 테스트, 실제 RenderGrid 프로세스 검증을 구분한다. 상세 수치와 사례별 최종 판정은 함께 제공하는 evidence JSON을 기준으로 한다.

**결과:** 실제 장애·전환·연결 검증 23개 사례에서 요구한 상태와 복구를 확인했다. 이 범위에서 서버·Worker 정합성 결함은 재현되지 않아 운영 소스와 기본 설정을 변경하지 않았다. 발견한 검증 도구의 경계 제어·집계 오류는 도구 테스트로 재현하고 수정했다. 이 결과를 장기 무장애나 운영 기본값 전환 승인으로 해석하지 않는다.

## 환경과 재현 방법

- Windows 호스트에서 Temurin 21의 별도 서버 JVM과 Worker JVM을 실행한다. Blender 5.2.3 LTS의 실제 Cycles CPU 렌더를 사용한다.
- Docker의 `rendergrid-issue-113-postgres`에서 PostgreSQL 18.6을 사용한다. 포트는 `127.0.0.1:15443`, DB와 계정은 검증 전용 `rendergrid`다. `io.rendergrid.issue=113`, `io.rendergrid.purpose=fault-verification` 라벨로 소속을 표시했다.
- 이미지는 `postgres:18.6`, ID는 `sha256:3a4264520e121176619f54ff867d12774bc81e95e7b84db58d63bccdb6144b81`다. 데이터는 `/var/lib/postgresql` tmpfs이며 명명 볼륨이나 개발 DB 경로를 사용하지 않는다. 새 Docker 이미지는 빌드하지 않았다.
- 프로젝트·결과·분석 파일과 각 Worker 저널은 `data/issue113-runtime-*`에 격리한다. 후속 검증은 `--storage-root`로 원래 서버 파일 위치를 유지한다. .env는 읽거나 수정하지 않는다.
- 서버 Lease 60초, Worker 무응답 60초, 감지 5초, 중앙 보완 검사 1초, 배정 상한 64건, Heartbeat 10초, Long Polling 30/35초를 유지한다. 자연 Lease 만료를 기다리며 DB의 만료 시각을 강제로 줄이지 않는다.
- 저장 공간 압력 사례만 전용 Worker의 `WORKER_RESULT_PRESSURE_BYTES=1`을 명시한다. 실제 대용량 파일로 디스크를 고갈시키지 않고, 보관 기록이 존재할 때 슬롯이 차단되는 계약을 검증한다. 다른 실행과 기본 설정에는 영향을 주지 않는다.

```powershell
docker run -d --name rendergrid-issue-113-postgres --network bridge --label io.rendergrid.issue=113 --label io.rendergrid.purpose=fault-verification --tmpfs /var/lib/postgresql -p 127.0.0.1:15443:5432 -e POSTGRES_DB=rendergrid -e POSTGRES_USER=rendergrid -e POSTGRES_PASSWORD=rendergrid_issue113_test postgres:18.6
.\gradlew.bat :server:bootJar :worker:installDist
python scripts/verify_central_recovery.py --root data/새로운-검증-디렉터리 --blender <Blender-실행파일> --cases server_boundaries worker_boundaries operations pressure network transition connections worker_connections mixed_cancel stale_round empty_heartbeat
```

이미 같은 이름의 컨테이너가 있다면 위 생성 명령을 반복하거나 기존 데이터를 임의로 삭제하지 않는다. 검증 전용 계정과 고정 비밀번호는 이 루프백·임시 DB에만 사용한다. 전체 실행 전에는 Docker의 pg_isready로 기동을 확인한다.

스크립트는 #113 라벨이 있는 컨테이너만 사용하고 기존 Job이 있으면 기본적으로 중단한다. 후속 부분 실행에는 `--allow-existing --storage-root <원래-서버-파일-디렉터리> --cases ...`를 명시한다. 스크립트가 DB를 자동 초기화하거나 보관 파일을 삭제하지 않는다.

서버 재기동에는 같은 DB와 같은 파일 위치를 사용한다. Worker 재기동에는 같은 작업 디렉터리를 사용하지만 새 Worker ID가 등록된다. 실제 Java 프로세스 종료는 `Process.kill`에 해당하는 Windows 강제 종료다. 전체 PC나 Docker VM을 재부팅한 시험은 아니다.

## 장애를 제어한 위치

| 경계 | 제어 및 관측 |
|---|---|
| 배정 커밋 전 | 별도 PostgreSQL 세션으로 Job Row Lock을 유지한다. 서버 배정 트랜잭션이 Lock 대기 중이고 Attempt가 아직 없음을 확인한 뒤 서버를 종료한다. |
| 배정 커밋 후 | 실제 서버가 반환한 receive 200을 프록시에서 보류한다. DB의 ASSIGNED·슬롯 0·미바인딩을 확인한 뒤 서버를 종료한다. |
| received 커밋 전 | Worker의 로컬 수신 저장 이후 요청을 통과시키되 Job Lock으로 서버 확인 트랜잭션을 대기시킨다. 해시와 received_at이 없는 상태에서 서버를 종료한다. |
| received 커밋 후 | 실제 서버의 received 응답을 보류한다. DB의 바인딩을 확인하고 서버를 종료하거나 응답 연결을 닫는다. |
| Worker 로컬 저장 전후 | receive 응답 전달 전, received 요청 전달 전, start 요청 전달 전에 각각 Worker를 종료한다. 로컬 기록과 DB 상태를 함께 확인한다. |
| Blender 실행 중 | RENDERING 저널의 PID와 실제 프로세스를 관측한 뒤 Worker JVM만 종료한다. 재등록 Worker의 기존 PID 종료 확인과 이후 Lease 회수를 확인한다. |
| 통신 단절 | 해당 Worker의 Heartbeat와 일반 Attempt API, 복구 비밀값 기반 candidate API를 함께 차단한다. candidate API에는 Worker ID 헤더가 없으므로 직전에 실제 배정된 Attempt의 소속으로 식별한다. |

프록시는 요청 본문과 인증 헤더를 결과 파일에 저장하지 않는다. 원래 결과 제출용 비밀값과 배정 입력은 필요한 동안 메모리에서만 사용한다. 저널 원문은 로컬 검증 디렉터리에만 남기고 Git에 추가하지 않는다.

## 확인하는 상태와 복구 계약

1. 서버가 커밋 전에 종료되면 진행 중 트랜잭션은 롤백된다. 재기동 후 FIFO 배정이 가능해야 한다.
2. 커밋된 유효 ASSIGNED는 서버 재시작이나 HTTP 응답 유실만으로 교체하지 않는다. 같은 Worker와 Attempt가 재전달되고 같은 비밀값으로 확인돼야 한다.
3. Worker가 종료되면 새 ID가 과거 실행 권한을 승계하지 않는다. 미기동 기록은 ABANDONED_BEFORE_LAUNCH로 보존하며, 실제 기동 기록은 프로세스 종료 확인을 먼저 거친다. 과거 Attempt는 자연 Lease 만료와 기존 재시도 Backoff 이후 새 Attempt로 이어져야 한다.
4. 이전 실행의 일반 start는 권한 회수 후 거부한다. 같은 실행 회차의 늦은 성공 결과는 기존 후보 심사를 통해 채택할 수 있지만 이전 Lease를 복원하지 않는다. 교체된 Attempt의 실제 중단 확인 전에는 슬롯이 보호돼야 한다.
5. 취소와 수동 재실행은 Job Lock 아래 기존 상태 모델을 유지해야 한다. 새 회차가 시작된 뒤 과거 결과 심사 요청은 ROUND_CHANGED여야 하며 새 결과를 덮어쓰지 않아야 한다.
6. 기존 PULL Attempt는 중앙 모드 전환 후에도 기존 자격으로 실행할 수 있어야 한다. PULL 롤백 뒤 기존 중앙 Attempt는 수신 확인을 계속 요구하고 기존 자격으로 결과를 제출해야 한다. 새 배정 경로는 서버 모드에 따라 하나만 허용한다.
7. 보관 기록이 압력 기준을 넘으면 신규 배정이 차단되며 기록을 삭제하지 않아야 한다. 시험용 기준을 제거한 후에는 보관 기록을 유지한 채 새 작업을 처리할 수 있어야 한다.

각 사례 종료 시 현재 유효 Attempt의 Worker 중복 점유, 완료 Task의 결과 누락, 잘못된 current_attempt_id, 수신 해시·시각의 부분 바인딩, 확인 전 start를 SQL로 검사한다. 실제 저널 PID도 200ms 간격으로 관측해 같은 Attempt에서 여러 Blender PID가 나타나는지 확인한다. 이 관측은 짧은 PID 기록 누락 구간까지 증명하는 커널 프로세스 추적은 아니다.

## 실제 검증 결과

[선별된 상태·실행 근거](113-central-recovery-evidence.json)에 사례 이름, Job/Attempt/Worker ID, 장애 시각의 DB 상태, 복구 후 상태, 실행 도구 및 배포물 해시를 기록했다. 비밀값과 저널 원문은 포함하지 않는다.

| 사례 이름 | 장애 후 상태 → 확인한 복구 |
|---|---|
| assignment-before | Job Lock 대기에서 서버 종료. Attempt 없음 → 롤백 후 한 Attempt로 완료 |
| assignment-after | 미수신 ASSIGNED·미바인딩 → 서버 재시작 후 같은 Attempt로 완료 |
| received-before | 수신 기록은 로컬에 있고 서버 바인딩은 없음 → 확인 트랜잭션 롤백 후 같은 자격으로 재확인 |
| received-after | 서버 바인딩만 커밋되고 확인 응답은 보류 → 재시작 후 멱등 확인과 실행 |
| new-id-does-not-inherit | 과거 실행이 남은 동안 재등록 Worker가 별도 새 Job 처리. 이전 Worker ID의 권한을 승계하지 않음 |
| worker-before-local | 응답 전달 전 Worker 종료 → 새 ID 등록, 과거 Lease 자연 만료 후 새 Attempt |
| worker-after-local | RECEIVED_LOCAL에서 Worker 종료 → ABANDONED_BEFORE_LAUNCH 보존, 자연 만료 후 새 Attempt |
| worker-after-ack | ACK_CONFIRMED에서 Worker 종료 → 미기동 기록 보존, 새 ID가 과거 start를 이어받지 않음 |
| worker-rendering | 실제 RENDERING PID 관측 후 Worker 종료 → 과거 프로세스 종료 확인, 자연 만료 후 새 Attempt |
| cancel-before-assignment | 취소를 먼저 확정 → Worker를 기동해도 Attempt 없음, Job CANCELLED |
| cancel-after-assignment | 배정 후 received 전달 전 취소 → start 없이 취소 확인, Job CANCELLED |
| manual-retry-race | 영구 입력 실패 후 두 retry 요청 경쟁 → 하나만 수락, 새 회차 2로 완료, 이전 start 409 |
| retention-pressure | 미기동 보관 1건·500B에서 시험 기준 1B 적용 → 신규 배정 차단, 기준 복원 후 기록을 보존하며 완료 |
| received-response-loss | 실제 received 커밋 뒤 연결 종료 → 같은 Attempt 재수신, start 한 번, 결과 완료 |
| network-lease-late-result | 전체 Worker 통신 단절 → 자연 만료·재할당 → 원래 결과 채택 → 교체 Attempt 중단 확인 전 슬롯 0 유지 |
| pull-to-central | 수신된 PULL 실행의 결과 제출을 보류하고 중앙 모드로 재시작 → 기존 자격과 start 계약 유지, 새 claim은 409 |
| central-to-pull | 중앙 ASSIGNED 전달 전 PULL로 롤백 → 수신 확인 없는 start는 409, 기존 Attempt 재조회·바인딩·렌더·결과 제출 성공 |
| rollback-new-pull | 롤백 후 새 Job → PULL Attempt로 완료 |
| connection-lifecycle | 실제 POST/DELETE 100회와 30초 timeout 3건 → 대기 요청 객체 0, 소켓 수 유지 |
| worker-reconnections | 실제 Worker의 수신 연결 실패 6회 → 같은 JVM에서 재연결, selector 스레드 2개 유지 |
| completed-frame-preserved | 2프레임 Job의 첫 결과 확정 후 취소 → 첫 결과의 DB 행·경로·크기를 보존하고 Job CANCELLED |
| stale-round-result | 실제 이전 회차의 보관 자격으로 check/adopt → ROUND_CHANGED, 새 회차 결과 행 유지. 이 사례는 결과 메타데이터 심사 요청이며 파일 업로드는 하지 않음 |
| unreceived-empty-heartbeat | 미수신 상태에서 실제 슬롯 1·활성 목록 0 Heartbeat → 서버 슬롯 0 유지, Lease 연장 없음, 같은 Attempt로 완료 |

### 상태를 읽는 예

- Job 19에서는 미기동 수신을 보관한 뒤 기존 Attempt 23이 EXPIRED가 됐다. 이후 다른 Worker의 Attempt 29가 COMPLETED가 됐다. 로컬 보존은 과거 실행 권한의 승계가 아니다.
- Job 32에서는 원래 Attempt 42가 만료된 뒤 Attempt 43이 실행됐다. 통신 복구 후 결과는 42의 파일로 확정됐다. 43은 EXPIRED 및 중단 요청 상태가 됐고, 실제 중단 확인 전까지 해당 Worker 슬롯은 0이었다. 원래 Lease나 상태를 되살린 것이 아니다.
- 리뷰 재검증까지 종료한 후 DB에 확정된 PNG 27개를 실제 파일과 대조했다. 존재·크기·PNG 시그니처가 일치했고, SHA-256이 저장된 3개는 체크섬도 일치했다.

### 연결과 메모리 관측

강제 GC의 class histogram에서 **정확한 클래스 이름**으로 실제 요청 객체를 센다. DeferredResult의 보조 람다를 요청 객체로 합산하지 않는다.

| 관측 | 전 | 후 |
|---|---:|---:|
| TaskReceiveService.Waiting 객체 | 0 | 0 |
| DeferredResult 요청 객체 | 0 | 0 |
| DeferredResult 보조 람다·내부 객체 | 0 | 1 |
| GC 후 힙 객체 크기 합계 | 38,409,728B | 38,839,000B |
| 서버 Established TCP | 10 | 10 |
| 서버 Bound TCP | 10 | 10 |
| 서버 Listen | 1 | 1 |
| 서버 CloseWait | 0 | 0 |
| 실제 Worker HttpClient selector 스레드 | 2 | 2 |

힙 객체 크기 합계의 차이는 429,272B다. 전체 RSS나 native memory 측정은 아니며 이 차이만으로 장기 누수 여부를 판단하지 않는다. 관측 범위에서는 종료된 대기 요청이 남거나 소켓·selector가 계속 증가하는 현상을 확인하지 못했다.

### 불변식과 근거의 연결

| 불변식 | 이번 실제 검증의 근거 |
|---|---|
| INV-001 | 현재 참조·유효 Lease 기준 Worker 중복 점유 SQL 검사, 미수신 빈 Heartbeat의 슬롯 0 유지 |
| INV-002 | 만료된 start 409, 회차 변경 결과 ROUND_CHANGED, 같은 회차의 이전 결과는 별도 후보 심사로 채택 |
| INV-003 | 완료 Task의 결과 행 SQL 검사 및 마지막 확정 파일 22개 대조 |
| INV-004 | 취소 선행에서는 배정 없음, 배정 선행에서는 취소 후 start 없음 |
| INV-005 | 동일 Attempt 재전달과 멱등 확인 후 start 한 번, Task당 결과 하나 |
| INV-006 | 일부 완료 후 취소해도 이미 확정한 결과 행과 파일 유지 |
| INV-007 | 정상 완료·영구 실패·재실행·취소의 Job 상태와 Task 상태 대조. 집계의 전체 조합은 기존 회귀 테스트와 함께 검증 |

## 기존 테스트와 도구 테스트

최초 구현에서는 다음 앱 회귀 명령을 캐시 재사용 없이 실행해 BUILD SUCCESSFUL을 확인했다. 도구 테스트는 리뷰 수정 후 8건을 다시 실행했다.

```powershell
.\gradlew.bat :server:test :worker:test :server:integrationTest :worker:blenderTest :server:blenderTest --rerun-tasks --console=plain
python -m unittest discover -s scripts -p test_verify_central_recovery.py -v
```

| 구분 | 통과 | 건너뜀 | 실패 |
|---|---:|---:|---:|
| 서버 단위·실제 HTTP | 246 | 3 | 0 |
| Worker 단위 | 57 | 0 | 0 |
| 실제 PostgreSQL 통합 | 130 | 0 | 0 |
| 서버 실제 Blender | 8 | 0 | 0 |
| Worker 실제 Blender | 6 | 0 | 0 |
| 장애 프록시·히스토그램 해석 | 8 | 0 | 0 |

최초 앱 회귀는 447건 통과이며 최신 도구 테스트는 별도로 8건이다. 기존 Windows 심볼릭 링크 권한 제약으로 서버 테스트 3건을 건너뛰었다. 이 수치에 위 실제 장애 매트릭스 23건을 합산하지 않는다. 기존 #112 WorkerApplication 테스트의 상대 API는 제어 가능한 서버인 반면, 위 23개 사례의 상대 서버는 실제 RenderGrid다.

## 검증 도구의 초기 점검과 판정 분리

초기 점검에서는 프록시 이름 충돌과 사례 종료 후 남은 수신 요청이 다음 사례를 방해하는 문제가 있었다. 종료된 Worker의 수신 요청이 아직 살아 있으면 그 Worker에 먼저 배정될 수 있고, 이때는 기존 Lease 회수로 복구된다. 서로 독립적인 커밋 경계 시험에서는 사례 종료 후 정확한 수신 UUID를 명시적으로 정리했다. 실제 Worker 강제 종료를 주입하는 단계에는 이 정리를 적용하지 않는다.

통신 단절의 초기 도구는 X-Worker-Id가 없는 candidate API를 빠뜨렸다. 또한 한 번 보류한 종료 요청이 timeout된 뒤 후속 종료 보고가 먼저 통과할 수 있었다. 이 경우 서버는 이미 실제 종료를 확인했으므로 슬롯 해제가 정상이다. 도구를 보완하고 HTTP 전후 경계, 한 번만 소비되는 보류, 헤더 없는 candidate 차단과 비밀값 비노출을 별도 테스트로 검증했다. 해당 초기 실패를 RenderGrid 결함이나 통과한 네트워크 검증으로 계산하지 않는다.

결과는 독립 사례의 부분 실행을 합친 것이다. `runtime-d`의 유효 앞부분, `runtime-f`의 통신 검증, `runtime-g`의 전환 검증, 끝까지 완료한 `runtime-h`를 사용한다. 리뷰 후 `runtime-j`의 5개 재검증 결과로 커밋 경계 4개와 기존 `runtime-i`의 빈 Heartbeat 판정을 교체했다. d/f/g의 미통과 마지막 단계와 오류 정보도 evidence JSON의 sources에 남긴다. 보류의 성공 상태를 200으로 한정하고, 기존 Pull 확인 시험은 5초 응답 제한을 넘겨 최초 claim 응답을 잃게 하는 대신 이미 수신한 실행을 사용했다. 연결 객체의 초기 집계에서는 보조 람다를 실제 요청 객체와 구분하도록 수정했다.

내보내기 도구는 scenario_passed 이벤트와 결과 파일이 모두 있는 사례만 선택하고, 모든 실행의 서버·Worker 배포물 해시가 같은지 검사한다. 실패한 단계를 통과로 바꾸거나 정책·초기값을 바꿔 통과시키지 않았다. 각 단계의 도구 원본은 해당 로컬 실행 디렉터리의 verification-tool.py에 보존돼 있다.

## PR #119 리뷰 후 경계 보완

### Heartbeat 처리 완료 이후 판정

기존 Gateway 이벤트는 요청 전달 전에 생성되므로 이벤트의 존재만으로 처리 완료를 판단할 수 없었다. 이제 실제 서버의 응답 본문을 끝까지 읽은 뒤 responseReceivedAt과 HTTP 상태를 기록한다. empty_heartbeat는 배정 후 요청한 빈 Heartbeat이고 응답 상태가 200인 경우만 사용한다. 그 이후 DB의 슬롯과 Lease를 조회한다.

응답을 보류한 작은 HTTP 테스트에서 요청 이벤트만으로는 판정하지 않는 것을 확인했다. 실제 Job 43의 관측은 다음과 같다. 시각은 UTC다.

| 항목 | 관측 |
|---|---|
| 배정 후 빈 Heartbeat 요청 | 2026-11-19 14:33:06.543261 |
| 실제 서버 200 응답 수신 완료 | 2026-11-19 14:33:06.556769 |
| Worker 보고 | availableSlots=1, activeAttemptIds=[] |
| 성공 응답 후 DB 판정 | 서버 슬롯 0, 기존 Lease 동일, Attempt 1개 |
| 응답 보류 해제 후 | 같은 Attempt로 렌더 완료 |

### Barrier 동시성

수정 전에는 두 요청이 같은 미소비 Barrier를 선택한 뒤 모두 보류되는 것을 before와 after에서 각각 재현했다. before는 선택과 소비를 같은 Lock에서 확정한다. after는 후보 참조만 선택하고, 응답이 적격일 때 동일한 Lock 아래에서 한 요청만 소비한다. 경쟁에서 진 요청은 보류 없이 통과한다. Lock은 HTTP 전송과 보류 대기 동안 유지하지 않는다.

동시에 들어온 배정 없음 204 두 건은 after Barrier를 소비하지 않으며, 뒤이어 들어온 200 두 건 중 하나만 보류되는 것을 검증했다. 일반 received의 정상 확인 응답 204를 보류하는 기존 계약은 유지한다. 배정 없음 응답과 확인 성공 응답은 경로에 따라 구분한다.

### 선별 재검증과 범위

도구 테스트 8건과 실제 assignment-before, assignment-after, received-before, received-after, unreceived-empty-heartbeat 5건이 통과했다. 전체 23개 장애 매트릭스와 447개 앱 회귀를 반복하지 않았다. 운영 서버·Worker·설정·API는 변경하지 않았고 #114 성능 비교도 수행하지 않았다. evidence에는 재검증한 5개 사례의 상태와 배포물 해시, Heartbeat 성공 응답 시각을 갱신했다.

## 환경 제약과 미검증 범위

- 커밋 전 시험은 실제 DB Lock 대기에서 종료한 것이다. SQL flush 직후 COMMIT 명령 직전의 몇 개 명령어 사이를 별도 운영 훅으로 중단시키지는 않았다. 해당 원자성은 기존 PostgreSQL 트랜잭션 롤백 테스트와 구분한다.
- 로컬 저장 전 시험은 HTTP 응답 전달 전이다. Worker가 응답을 파싱한 직후부터 첫 파일 쓰기 사이, force와 원자적 rename 사이를 정확히 중단시킨 시험은 아니다. #112의 로컬 쓰기 실패 테스트와 Windows 전원 손실 내구성 제약은 유지한다.
- TCP 연결 종료·응답 폐기·프록시 차단을 사용했다. 물리 NIC 장애, 방화벽 장비, TLS 및 실제 운영 프록시의 모든 조합을 검증한 것은 아니다.
- 단일 Windows 호스트와 단일 서버 환경이다. Linux PID namespace, 컨테이너 전체 강제 종료, PostgreSQL 자체 장애, 전원 손실은 검증하지 않았다.
- 연결 반복과 강제 GC 이후의 객체·소켓 수는 유한한 실행에서의 관측이다. 장기간 무누수를 증명하지 않는다. 저널 대량 누적의 수신 지연과 CPU 비용은 #114의 후속 검토 항목으로 남긴다.
- 전환 시험의 Worker는 현재 바이너리의 기존 PULL 모드다. 과거 모든 릴리스 바이너리와의 혼용을 검증했다고 주장하지 않는다.
- #114의 Pull/중앙 배정 성능 비교는 수행하지 않으며 운영 기본값 전환도 하지 않는다.
