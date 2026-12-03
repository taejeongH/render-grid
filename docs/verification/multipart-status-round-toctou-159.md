# STATUS 성공 뒤 실행 회차 변경과 FINALIZE 재검사

## 결론: PG/HTTP/TEST 시계 조건의 PASS

run `4ea14efa13a347e5b556f9ccfa074fe2`는 **실제36.562초 PASS**다. 실제 loopback HTTP로 round1의 STATUS200 body를 끝까지 수신했다. 그 뒤 기존 도메인 서비스와 실제 PostgreSQL 트랜잭션으로 재시도 소진→수동 retry202→round2/current Attempt5를 만들었다. 이미 받은 과거 VERIFIED 응답을 근거로 다시 FINALIZE해도409 TASK_OWNERSHIP_INVALID였고 Output0이었다. 새 회차의 모델 fixture 결과를 정상 확정한 뒤에도 과거 재요청은 새 Output을 바꾸지 못했다.

**시간 경과와 Storage 검증 근거는 TEST 대역이다.** WorkerApplication/Blender/SeaweedFS/Reader를 기동하지 않았다. 실제 운영 시계의 전체 E2E PASS가 아니며, [직전 실제 Worker/S3 회차 변경 검증](multipart-execution-round-fencing-159.md)의 status 단계 거부와 별도로 서버의 status 성공 이후 경계를 보완한다. 제품 코드/설정/기존 gate 변경은0이다.

실행 clean 소스는 `c881b200d9c29f0c3d59dd21886cdc9283170c1a`다. 이후 문서 전용 커밋과 구분한다. [별도 sanitized evidence와 원시 SHA](multipart-status-round-toctou-159-evidence.json)를 보존한다. 기존 실패/실제 회차 검증 raw를 수정하지 않았다.

## 선택한 재현 방식과 이유

기존 STATUS_RELEASE_FORWARD gate의 최대20초를 유지했다. 네 번의 기본60초 Lease와10/20/40초+jitter 대기를 그 gate 안에 억지로 넣거나 timeout을 늘리지 않았다. 실제 Worker406초 실험도 반복하지 않았다.

대신 새 TEST 전용 `ControlledDomainClock`을 기존 서비스의 `Clock` 의존성에만 주입했다. 운영 `ServerApplication.clock()`과 Lease60초/감지5초/재시도 정책은 변경하지 않았다. 제어 시계는 뒤로 이동하지 않으며 zone view도 같은 시간을 본다. OS/DB 시계를 바꾸거나 DB 행의 시각·회차·상태를 UPDATE하지 않았다.

`TaskAssignmentService`/`TaskSelectionService`/`WorkerService`/`WorkerDetectionService`/`TaskFailureService`/`ResultTransferMultipartService`/`ResultTransferFinalizeService`/`OutputService`의 해당 실행 권한 및 Lease 판정은 주입 Clock을 사용한다. 준비된 retry 시각도 DB에 저장한 값을 읽어 시계를 그 지점으로 이동했다. SQL `CURRENT_TIMESTAMP`는 인증/만료 강제 조작에 사용하지 않고 마지막 실제 DB 시각 관측에만 사용했다.

단, 기존 `JobService.aggregateJobStatus()`는 `Instant.now()`로 집계 시각을 기록한다. 따라서 Job의 실제 벽시계 완료 시각과 Task/Attempt/Output의 TEST 시각은 다르다. 이 시험은 상태·소유권·불변식 시험이며 정확한 물리 시간 연대기나 성능 동등성 시험이 아니다. 최종 domain time12:09:02.142Z와 DB wall time12:03:52.982122Z의 차이를 evidence에 그대로 남겼다. 가상318.555초 진행과 실제36.562초를 시간 단축 성과로 비교하지 않는다.

## 실제인 부분과 대역인 부분

| 대상 | 이번 범위 |
|---|---|
| PostgreSQL17/Flyway/JPA/행 제약/잠금 | 새 자기 소유 DB에서 실제 실행 |
| HTTP | 실제 loopback socket, Spring 서버는 테스트 JVM 안에서 실행; MockMvc 아님 |
| 최초 Project/Job/Task | 전용 schema의 SQL 초기 fixture |
| register/idle/claim/start/retry/finalize/status | 실제 HTTP controller와 원래 서비스 |
| 감지 | scheduler 자동 주기는 OFF; 원래 `WorkerDetectionService.scan()` 직접4회, 대상별 원래 REQUIRES_NEW TX |
| 시간 경과 | TEST Clock이 각 Lease 만료+1ms와 저장된 retry 시각으로 전진 |
| VERIFIED Multipart | 정상 모델 전이·plan/manifest/receipt 검증을 통과시켜 JPA로 저장한 fixture |
| S3 gateway | Mockito 대역, `targetFingerprint()` 외 상호작용 없음 |
| 파일 크기/part SHA/whole SHA/version | 5MiB+1MiB의 **논리 metadata**뿐, 실제 EXR 바이트0 |
| Worker 저널/HELD/ACK/claim 차단 | Worker 미기동이므로 NOT TESTED |
| 실제 S3 checksum/EXR 형식/Reader | 이번에는 NOT TESTED; 과거 실측으로 대체해 이번 성공으로 주장하지 않음 |

fixture transfer의 최초 rowVersion은0이다. 실제 Create/Complete 여러 저장을 거친 과거 실험의 rowVersion4와 다르다. 버전 문자열도 `fixture-source-version`/`fixture-new-round-version`이며 실제 S3가 발급한 versionId가 아니다. 모델의 `MultipartEvidence.requireVerifiedNormalTransfer()`를 통과해도 Storage가 실제 바이트를 검증했다는 뜻은 아니다.

## 분리된 트랜잭션과 관측

1. 초기 실제 register/claim/start 뒤 round1/Attempt1의 모델 VERIFIED fixture를 별도 `TransactionTemplate`로 저장한다.
2. STATUS POST를 실제 HTTP로 호출한다. `ResultTransferMultipartService.status()`의 Project→Job 잠금/현재 권한 검사/영속 근거 조회 TX가 끝나고 HTTP200 body를 완전히 materialize한다. DB snapshot은 before/after 동일하다.
3. HTTP 연결을 오래 보류하지 않는다. TEST Clock을 만료 지점으로 옮기고 원래 `scan()`을 호출한다. 각 만료는 독립 서비스 TX다. 중간3회는 실제 register/idle/claim만 하고 start/물리 stopped를 위조하지 않는다.
4. 네 번째 만료로 FAILED가 된 뒤 별도 실제 retry POST202가 Project→Job TX에서 round2/PENDING/currentnull을 확정한다. 새 Worker5가 별도 claim/start 요청으로 Attempt5/RUNNING을 얻는다.
5. 처음 받은 과거 STATUS200은 여전히 과거 version/VERIFIED를 담고 있다. 그러나 과거 FINALIZE POST는 **새 TX**에서 현재 소유권을 다시 읽어409 TASK_OWNERSHIP_INVALID를 반환한다. Output0이며 거부 전후 전체 DB snapshot도 같다.
6. 새 회차의 모델 VERIFIED fixture를 저장하고 새 FINALIZE200으로 Output1/Task·Attempt5·Job COMPLETED를 확정한다. 과거 FINALIZE 및 STATUS 재호출은409이고 새 결과 snapshot은 변하지 않는다.

이는 결정적으로 순서를 통제한 TOCTOU(조회 시점과 사용 시점 사이 상태 변경) 시험이다. 동시에 SQL 잠금을 기다리는 경합/스레드 스케줄링을 측정한 것은 아니다. DB transaction ID 센서는 없으며 위 분리는 실제 요청 종료, Spring 서비스의 TX 정의, 원래 `TransactionTemplate`/REQUIRES_NEW 경계에 근거한다.

| 근거 | 실제 관측 |
|---|---|
| status 수신 벽시계 | 2026-12-03T12:03:52.211292800Z, HTTP200 |
| 당시 domain Clock | 12:03:43.587Z, Task RUNNING/round1/current1, Output0 |
| status transfer 불변 | rowVersion0/updatedAt12:03:43.587Z/version `fixture-source-version`/COMPOSITE 동일 |
| 만료1~4 domain Clock | 12:04:43.588Z →12:05:54.910Z →12:07:16.618Z →12:09:02.142Z |
| 최종 실패와 retry | Task FAILED/retry3/round1 → retry202 → PENDING/retry0/round2/currentnull |
| 새 claim | Attempt5/worker5/round2/RUNNING, fingerprint는 round1과 다름(assert 통과) |
| 과거 finalize |409 TASK_OWNERSHIP_INVALID/Output0/DB snapshot 불변 |
| 새 fixture finalize |200/Output1/Task·Attempt5·Job COMPLETED/current5 |
| 과거 재요청 | finalize409/status409, 새 결과/완료 시각/transfer rowVersion 불변 |

회차와 현재 Attempt가 함께 바뀌므로 round 조건 하나만 독립적으로 분리한 시험은 아니다. 과거 결과를 현재 권한으로 사용할 수 없다는 실제 외부 계약을 확인했다. 일반 CANDIDATE 복구 권한이나 Lease를 되살리는 기능은 추가하지 않았다.

## 증거와 조회 비용의 범위

과거 transfer는 whole SHA `b`64자리/Storage COMPOSITE `WFUma7qxCsSLusm3FO3zI5sufVcqap9tHaClPL+nvg4=-2`/STORAGE_CHECKSUM을 보존했다. 새 fixture Output은 whole SHA `f`64자리, 같은 계산 fixture COMPOSITE, exact fixture version을 가진 TRUSTED_WORKER_MULTIPART로 저장됐다. 모두 **합성 metadata**이며 실제 파일 해시로 사용하면 안 된다. whole SHA와 COMPOSITE는 의미와 저장 필드가 다르다.

status가 transfer를 갱신하지 않은 것, 최초 거부가 DB 상태를 바꾸지 않은 것, 새 결과 뒤 과거 재요청이 snapshot을 바꾸지 않은 것은 온라인 assertion 및 보존 raw의 사후 비교로 확인했다. 원래 source transfer도 최종 snapshot까지 동일하다.

Mock gateway에서 관측한 메서드는 `targetFingerprint()`4회뿐이며 Multipart gateway 상호작용0이다. 이를 통해 이 fixture가 원격 I/O 없이 status/finalize 경계를 통과했음을 확인했다. 실제 SDK/네트워크/Storage 바이트 센서는 없으므로 wire/physical I/O는 UNMEASURED다. `remoteSdkCalls:0`은 대역 상호작용 범위이며 실제 스토리지 트래픽 측정값이 아니다.

## 검증·자원·남은 범위

- Java13 PASS: 새 ControlledDomainClock2, 기존 MultipartOutputProof4/TaskFailureService7. Python 소유권4 PASS. 컴파일 및 새 실제 PG integration1 PASS. 중복 실행을 더해 전체 suite 숫자로 확대하지 않았다.
- 제품 변경0. 기존 HTTP/PUT/MP 전체 회귀는 다시 실행하지 않았고 기존 정상 근거를 재사용한다. 서버 정책/20초 gate/Worker 코드를 변경하지 않았다.
- 실행 전 C17.3GB/E462.8GB/가용 RAM 약39GiB/실행 컨테이너0. 새 PG512MiB/CPU1/tmpfs192MiB만 사용했고, 테스트 JVM/Gradle512MiB와 Windows Job3GiB,600초/호스트128MiB 한도를 적용했다. 실제36.562초/23,104B, 자기 PG1개/Job 회수, cleanup error0이다. 임시 DB 비밀번호는 프로세스 환경에만 넣고 자격 파일을 만들지 않았다.
- 사용자 DB/기존 컨테이너/볼륨/파일/과거 raw는 변경하지 않았다. S3 객체 삭제/GC/권한·버전 DELETE 공격0, 운영 활성화0.
- 실제 Worker가 status200을 받은 뒤 긴 실제 회차 변경을 기다리는 OS E2E, 저널 HELD/원본 보존/Reader, 실제 네트워크 drop/DB commit unknown/다중 요청 SQL 대기는 NOT TESTED다. 물리 복구는 별도 과거 실험의 범위를 참고할 뿐 이번 PASS에 합치지 않는다.

재현: Docker Linux 엔진이 이미 실행된 상태에서 `python -B scripts/verify_multipart_round_toctou.py`. 새 UUID/loopback PG만 생성하며 실패하면 자동 반복하지 않는다. `runId/sourceCommit/sourceWorkingTreeDirty/sourceHashes`와 before-cleanup DB snapshot을 남기고 자기 자원만 회수한다. 추가 기능/후속 단계는 별도 승인 전 시작하지 않는다.
