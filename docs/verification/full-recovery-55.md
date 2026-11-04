# #55 실제 Worker 장애 복구 통합 검증

## 범위와 증거의 구분

[실행 지시](https://github.com/taejeongH/render-grid/issues/55#issuecomment-6630299264)에 따라 main `ae367f415d60acaac93e795f00fa48cf6eff46eb`을 기준으로 검증했다. 2026-11-04에 정상 렌더링과 두 종류의 Worker 종료를 검증했다. 사용 한도로 중단된 뒤 2026-11-05에 같은 데이터와 이미지로 나머지 시험을 재개했다. 재개 시 원격 main의 변경은 없었다. 제품 런타임과 업무 정책은 변경하지 않는다.

실제 실행은 독립 Java Worker 2개, Blender Cycles CPU, Java 서버/Scheduler와 PostgreSQL을 사용한다. 정상 렌더를 성공 응답으로 대신하는 HTTP 대역은 사용하지 않는다. 시험 전용 게이트는 실제 Worker 요청을 보류하거나 연결을 끊는다. 서버가 실제 응답과 상태 전이를 결정한다. 늦은 시작/실행 보고/로그/실패/완료의 계약 검사는 실제 Worker의 이전 ID를 사용한 별도 HTTP 재전송이다. 이 재전송을 Worker가 자발적으로 보낸 보고로 해석하지 않는다.

양쪽 선행 순서를 고정한 경합은 `WorkerDetectionIntegrationTest`의 실제 PostgreSQL 테스트 30건으로 확인한다. 이 테스트의 Clock, 직접 구성한 엔티티와 합성 PNG는 실제 Blender 종단 실험과 구분한다. 부분 복구 재종료는 실제 Worker 출력과 실제 서버 컨테이너 종료를 사용하되, 전용 DB 트리거로 두 번째 Job의 트랜잭션을 지연시킨 **제어된 장애 주입**이다.

## 환경과 보존

- 전용 Compose 프로젝트: `rendergrid-issue55`. 서버 18055, 게이트 제어 18056, 웹 15155를 호스트 루프백에만 공개한다. PostgreSQL은 전용 네트워크에서만 접근한다.
- 전용 named volume: `postgres`, `server`, `worker1`, `worker2`에 프로젝트 접두사가 붙는다. 개발 DB, 저장 디렉터리와 Worker 공간을 공유하지 않는다. 기존 `.env`를 읽거나 덮어쓰지 않는다. 새 비밀값은 Git에서 제외된 `data/issue55/.env`에만 보관한다.
- Windows 호스트의 Docker Desktop Linux/amd64, Docker에 할당된 12 CPU와 약 30.15 GiB 메모리를 사용했다. Worker 2개는 같은 Docker 호스트에서 실행한다. 서로 다른 PC나 실제 네트워크 장비 장애 시험은 아니다.
- Temurin Java 21.0.13, PostgreSQL 18.6, Blender 5.2.3 LTS. 정확한 버전과 프로젝트 ZIP SHA-256은 [summary.json](evidence/full-recovery-55/summary.json)의 `fixture`에 기록한다.
- Heartbeat 2초, Lease 15초, OFFLINE 임계값 15초, 감지 주기 500ms, 후보 배치 2개다. 기능 시험을 짧게 하고 여러 배치 순회를 확인하기 위한 값이다. 운영 기본값의 성능 증거로 사용하지 않는다. 재시도 Backoff 10/20/40초와 jitter는 제품 정책 그대로다.
- 정상 입력은 32×24, Cycles 4 samples의 PNG/EXR/다중 레이어 EXR다. `recovery.blend`는 256×256, 2048 samples로 종료 주입 시점을 확보한다. 취소용 `slow.blend`는 512×512, 1,000,000 samples이며 완료를 기다리지 않는다. 원본 설정은 `scripts/mvp_fixture.py`와 `verify_recovery.py`의 `fixture`에 있다.
- 재개 전 Docker 엔진이 중지되어 있었다. Docker Desktop을 기동하고 시험 서비스만 다시 시작했다. 개발 컨테이너 6개는 중지 상태로 두었다. 컨테이너 ID, 기존 기동 시각과 재시작 횟수의 전후 비교는 공개 증거의 `development-*.txt`를 따른다. 개발 DB의 전체 바이트 비교는 수행하지 않았다.

외부 기록은 UTC와 호스트 단조 시계를 함께 남긴다. 사용 한도 중단 전후의 단조 시계 값을 서로 빼지 않는다. 컨테이너/호스트 시계 오차를 측정하지 않았으므로 외부 장애 시각과 서버 시각의 차이를 정확한 네트워크 지연으로 발표하지 않는다. 종료 명령 시작과 컨테이너 종료 확인은 별도 이벤트다. `EXPIRED.finished_at`은 서버의 논리적 권한 회수이며 Blender 종료 시각이 아니다.

## 기능 시험 결과

최종 결과와 Job/Task/Attempt/Worker 대응은 [요약](evidence/full-recovery-55/summary.json), 시나리오별 `*-events.json`과 [최종 DB 스냅샷](evidence/full-recovery-55/audit-database.json)에 있다. 이벤트의 `condition_observed`는 직전 거짓 관찰과 참 관찰의 요청/응답 구간을 기록한다. 초기 세 시험에는 이 보조 구간 기록이 없으므로 기록된 관찰 시각만 사용한다.

최종 감사 대상은 Task 25개, Attempt 41개, 확정 결과 23개다. 완료된 결과 23개 모두 서버 파일의 SHA-256과 실제 다운로드가 일치했고 크기 및 PNG/EXR 식별자를 확인했다. 원본별 해시는 요약의 `audit.files`에 있다. 종료 Job의 상태 집계와 현재 Attempt/결과의 대응도 확인했다. 이 개수에는 도구 보완 전의 보존된 시험 Job과 웹 회귀에서 만든 Job이 포함되므로 독립된 장애 실험 표본 수로 사용하지 않는다.

서버 시각의 L/D/R/B/A/S/C 대응과 계산 가능한 개별 간격은 [timeline.json](evidence/full-recovery-55/timeline.json)에 있다. 할당 전에 관찰한 B만 사용하며, 재시도 예약을 관찰하지 못한 실행은 null이다. 과거 마지막 Heartbeat H는 복귀 후 갱신된 Worker 행에서 재구성하지 않았다. 외부 F는 원래 이벤트 파일의 명령 시작/종료 확인 구간으로 유지한다.

| 시나리오 | 확인 내용 | 증거 종류 |
|---|---|---|
| 정상 렌더 | PNG/EXR/다중 레이어 각 2프레임. 미리보기 생성 전후 원본 보존, 서버 보관 파일/다운로드/ZIP 해시 일치. 동일 완료 재전송의 Task/결과 중복 변경 없음 | 실제 Worker·Blender + 중복 완료 HTTP 재전송 |
| 렌더링 중 Worker 종료 | 실제 Blender 프로세스 관찰 후 SIGKILL. Lease 만료와 예약 후 다른 Worker의 2번째 Attempt로 완료. 재시도 예산 1회 소비 | 실제 프로세스 장애 |
| ASSIGNED 중 Worker 종료 | 실제 Worker의 시작 요청을 게이트에서 보류한 상태로 종료. Blender 기동 전 권한을 회수하고 다른 Worker가 완료 | 실제 Worker + 요청 지연 주입 |
| 모든 Worker 중단 | 두 실제 출력 제출을 보류한 상태로 Worker를 모두 종료. 재시도 가능 시각 이후에도 Worker가 없으면 PENDING 유지. 두 Worker 복귀 후 완료 | 실제 Worker + 출력 지연 주입 |
| 통신 단절/이전 Worker 복귀 | 이전 Worker의 연결을 끊고 만료 후 보류했던 실제 출력 업로드를 전달해 409 확인. 다른 Worker가 완료. 이전 Worker는 새 Heartbeat로 IDLE/슬롯 1 복귀. 늦은 각 변경 API가 기존 소유권 오류로 거부되고 성공 결과 유지 | 실제 출력/Worker 복귀 + HTTP 계약 재전송 |
| 취소 중 Worker 무응답 | 실제 Blender 실행 중 Worker 종료 후 취소. EXPIRED 및 CANCELLED로 논리 종료. 재시도 예산 0, 새 할당 없음 | 실제 프로세스 장애 |
| 예산 소진/부분 완료/수동 재실행 | 프레임 1 성공 보존. 프레임 2의 실제 출력 제출 단계에서 Worker를 4회 종료. 자동 재시도 3회 소진 후 부분 완료. 실패 프레임만 새 실행 주기로 완료하고 프레임 1 해시/Task 보존 | 실제 Worker + 출력 지연 주입 |
| 실행 중 Scheduler 종료 | Worker의 Blender 실행 중 서버만 종료/재기동. 저장된 권한에 따라 처리 재개 및 완료 여부 확인 | 실제 프로세스 장애 |
| 복구 일부 커밋 후 재종료 | 첫 Job의 복구 커밋, 두 번째 Job의 미확정 상태를 관찰한 뒤 서버 재종료. 롤백 후 재기동 시 첫 예약/예산은 동일하고 두 번째만 복구. 기존 정상 결과 6개 해시 보존 | 실제 프로세스 + PostgreSQL 지연 트리거 |

게이트에서 보류한 출력 요청은 Worker의 5초 HTTP 제한시간보다 오래 지연된다. 따라서 서버에서 그 원래 요청 바이트를 늦게 전달받아 409를 반환한 사실과, Worker 애플리케이션이 그 응답을 직접 받았다는 주장은 구분한다. 후자는 이 실험으로 입증하지 않는다. 취소 복구의 CANCELLED도 원격 프로세스 중단 확인과 구분하며, 여기서는 별도로 컨테이너 SIGKILL 종료를 확인했다.

실행 중 서버만 종료한 `live_restart`의 Job 12는 이전 Attempt 28이 만료된 뒤 같은 Worker ID 19의 새 Attempt 29로 완료됐다. 재시도 예산은 한 번 소비했다. 이 실행은 실제 Worker의 서버 재접속과 만료 후 복구 증거이며, 유효 Lease를 유지한 재접속의 실제 종단 증거로 사용하지 않는다. 유효 Lease 보존은 PostgreSQL 제어 테스트와 [#53의 HTTP 프로토콜 실험](scheduler-restart.md)에서 확인한 범위다.

## 경합과 불변식 대응

| 요구사항/불변식 | 근거 |
|---|---|
| FR-038, NFR-005 | Worker 종료/단절 후 OFFLINE, 현재 Attempt EXPIRED, Task 재시도 예약. 서버의 커밋 후 기록은 [recovery.json](evidence/full-recovery-55/recovery.json) |
| FR-039 | `running_kill`, `assigned_kill`, `all_down`, `network`의 실제 재할당·완료 |
| FR-042, NFR-006 | `live_restart`, `restart`의 실제 서버 종료·재기동·부분 커밋 보존 |
| INV-001/002 | 최종 DB의 활성 Attempt 단일성, 현재 Attempt와 확정 결과의 대응. 이전 실제 출력의 409 및 늦은 보고 거부. PostgreSQL의 잠금 후 재검사와 양방향 경합 |
| INV-003 | 모든 COMPLETED Task에 정확히 한 결과. 보관 원본/다운로드/ZIP 해시 비교와 실제 미리보기 생성 |
| INV-004 | 취소 복구 후 새 Attempt 없음. PostgreSQL의 취소/claim/복구 선행 순서 제어 |
| INV-005 | 동일 완료 재전송 후 결과 행과 Task 불변. PostgreSQL의 완료→복구 및 복구→완료 |
| INV-006 | 예산 소진/수동 재실행/서버 재시작 전후 성공 결과 해시와 Task 보존 |
| INV-007 | 최종 DB에서 Job/Task 집계 감사. 부분 완료→실패 프레임 재실행→완료와 취소 종료 |
| NFR-013 | 외부 장애 구간과 L/D/R/B/A/S/C, 커밋 후 서버 기록 제공. 일부 과거 H/B, 부하·자원 시계열과 운영값 판단은 미측정 |

`WorkerDetectionIntegrationTest`의 `queuedRecoveryRechecksCommittedStateUnderSameJobLock`는 완료/실패/Heartbeat/취소/중단 확인/claim이 복구보다 먼저 커밋하는 순서를 제어한다. `apiWaitingBehindRecoverySeesOnlyCommittedRecovery`는 복구가 먼저인 완료/실패/취소/중단 확인/claim을 제어한다. Heartbeat의 복구 이후 거부는 `liveWorkerWithOmittedAttemptStillHasExpiredCandidateAndLateHeartbeatCannotReviveIt`, `recoveryRejectsEveryLateMutationAndReassignsOnlyAfterBackoff` 등에서 확인한다. 이를 실제 프로세스의 동시 실행에서 모든 순서를 반복 검증한 것으로 확대하지 않는다.

## 자동 테스트와 시험 도구 보완

JUnit 원시 XML의 테스트 이름과 집계는 [junit-summary.json](evidence/full-recovery-55/junit-summary.json), 원시 파일 해시는 [raw-sources.json](evidence/full-recovery-55/raw-sources.json)에 있다.

| 검증 | 결과 |
|---|---|
| 서버 기본 테스트 | 202건 통과 |
| Worker 기본 테스트 | 15건 통과 |
| 실제 PostgreSQL 통합 테스트 | 105건 통과. 복구 전용 30건 포함 |
| 실제 Blender 통합 테스트 | 서버 8건, Worker 3건 통과 |
| 웹 Vitest | 4개 파일, 32건 통과 |
| 웹 TypeScript/배포 빌드 | 통과 |
| 실제 Chromium/Compose 웹 회귀 | 3건 통과, 25.5초. API 모의 응답 없이 실행 |

웹에서 Worker 등록 이력과 상태, 프로젝트 업로드, `.blend`/Scene 선택, Job 생성, 2프레임 완료, 실행 로그, 미리보기와 ZIP을 확인했다. 누락 에셋 입력의 실패 및 수동 재실행, Blender 취소와 종료 Job 삭제도 확인했다. 화면은 [완료 Job](evidence/full-recovery-55/compose-job.png), [실패 이력](evidence/full-recovery-55/compose-failure.png), [Worker 현황](evidence/full-recovery-55/compose-workers.png)에 보관했다. 삭제한 취소 Job은 404를 반환했고 공유 프로젝트의 다른 결과는 최종 감사에서 유지됐다.

초기 전체 PostgreSQL 실행에서 저장 계층 재기동 시험 1건이 실패했다. 이 시험은 고정된 과거 시각의 Worker가 재기동 후에도 IDLE일 것을 기대하지만, 새 자동 감지가 그 데이터를 OFFLINE 대상으로 처리한다. 저장 계층 시험에만 `detection-enabled=false`를 적용해 목적을 분리했다. 장애 복구 전용 PostgreSQL 시험의 감지는 유지했다. 제품의 복구 정책 변경은 없다.

모든 Worker 중단의 첫 실행은 렌더가 종료 명령보다 먼저 완료되어 미완료 작업 복구를 검증하지 못했다. 실제 제출 보류로 주입 시점을 고정한 뒤 재실행했다. 통신 시험의 첫 HTTP 실행 보고 재전송은 DB 컬럼 이름을 요청 필드로 잘못 써 400을 받았다. API 명세의 `durationMillis`/`exitCode`로 수정하고 해당 시험만 재실행했다. 이 두 실행은 통과 증거에 포함하지 않으며 원시 기록은 `data/issue55/harness-missed-window`, `harness-invalid-request`에 남겼다. 처음 설치 과정의 npm 실행 실패도 실제 UI 검증 결과로 사용하지 않는다.

부분 복구의 첫 실행에서는 트리거로 기동 검사를 지연시킨 동안 readiness가 `OUT_OF_SERVICE`여서 시험 도구가 중간 상태 관찰에 진입하지 못했다. 해당 시험 프로세스와 전용 서버만 중단하고 트리거를 제거했다. 남아 있던 Job 13/14를 완료한 뒤, 이 구간에서만 readiness 대기를 생략하고 DB의 커밋 및 `PgSleep`을 직접 관찰하도록 고쳐 재실행했다. 원시 중간 기록은 `data/issue55/harness-readiness`에 보존한다. 이 도구 보완을 제품 복구 결함 수정으로 기록하지 않는다.

## 재현 절차

Docker Desktop, Python 3.11 이상, Node와 npm이 필요하다. 아래 준비 명령은 기존 동일 프로젝트 컨테이너/볼륨 또는 비밀 파일이 있으면 중단한다. 기존 기록을 지워 재실행하지 않는다. 재개 시에는 준비/fixture를 생략하고 필요한 `--scenarios`만 선택한다.

```powershell
python -B scripts/verify_recovery.py --prepare
docker compose -p rendergrid-issue55 --env-file data/issue55/.env -f scripts/compose.recovery.yaml build server worker-1 web
docker compose -p rendergrid-issue55 --env-file data/issue55/.env -f scripts/compose.recovery.yaml up -d --no-build postgres server gateway web
python -B scripts/verify_recovery.py --scenarios fixture
python -B scripts/verify_recovery.py
```

통합 테스트용 이미지는 `docker build --target verification -t rendergrid-issue55-verification -f docker/Dockerfile .`로 빌드한다. 전용 PostgreSQL에 별도 `rendergrid_test` DB를 만들고, 비공개 env 파일로 `TEST_DB_URL=jdbc:postgresql://postgres:5432/rendergrid_test`, 사용자/비밀번호, `SERVER_PORT=0`, `BLENDER_EXECUTABLE=/opt/blender/blender`를 전달한다. `rendergrid-issue55_default` 네트워크의 해당 이미지에서 `:server:integrationTest :server:blenderTest :worker:blenderTest`를 실행했다. 이 이미지를 만드는 단계에서 `:server:test :worker:test`도 실행된다. 재실행 시 기존 컨테이너 이름을 덮어쓰지 않는다.

웹의 실제 API 시험은 아래와 같다. API 모의 응답을 쓰는 웹 단위 시험과 별도다.

```powershell
cd web
npm ci
npm test -- --run
npm run build
npx playwright install chromium
$env:COMPOSE_WEB_URL='http://127.0.0.1:15155'
$env:COMPOSE_PROJECT_ZIP=(Resolve-Path ../data/issue55/project.zip)
$env:COMPOSE_PROJECT_ID='1' # 실제 summary.json의 projectId로 지정한다.
npx playwright test --config playwright.compose.config.ts --workers=1
```

`python -B scripts/export_recovery_evidence.py --root data/issue55 --output docs/verification/evidence/full-recovery-55`는 통과 이벤트, DB 스냅샷, 구조화 복구 기록, 타임라인, JUnit 집계와 정상 원본 6개를 묶는다. 비밀 env는 읽지 않는다. 공개 자료의 SHA-256과 크기는 [manifest.json](evidence/full-recovery-55/manifest.json)에 있다. 이 증거 디렉터리는 전용 `.gitattributes`로 Git의 OS별 줄바꿈 변환을 막아 원시 바이트와 해시를 보존한다. 원시 로그와 DB/Worker 볼륨은 로컬 시험 환경에 보존한다. 시험 후 자동 볼륨 삭제나 미참조 파일 정리를 실행하지 않는다.

## 남은 범위

- 자연적으로 발생한 렌더 결함과 실제 네트워크 장비 장애를 관찰한 시험은 아니다. 종료/단절/지연은 명시적으로 주입했다. 누락 에셋과 장시간 입력은 의도적으로 만든 시험 입력이다.
- 운영 기본값, 여러 PC, 장시간 단절, 다중 Scheduler, 실제 DB 장애, 실제 호스트 강제 종료는 이번 시험의 합격 근거가 아니다.
- 처리량 비교, CPU/메모리 시계열, 시계 오차 보정, 지연 분포, p99 및 최적 설정은 측정하지 않았다. [#54 준비 문서](recovery-measurement-plan.md)의 관측 책임과 양식을 재사용하며 #27/#32/#54/#57의 후속 측정으로 남긴다. 작은 기능 시험의 180초 대기를 성능 SLA로 해석하지 않는다.
- 이 결과는 #17의 Worker 종료 후 정체 사례에 대한 복구 회귀 증거를 추가한다. #17의 모든 미검증 보안/내구성/환경 범위를 해결했다고 주장하지 않는다.
