# 수동 재실행으로 회차가 바뀐 뒤 과거 NORMAL Multipart 차단

## 결과와 구현 범위

신규 run `442943c33dd1459b95e6e7ca45a7e608`는 **406.047초 PASS**다. 실제 Worker A의 결과가 서버 VERIFIED까지 저장된 상태에서 응답을 보류하고 Worker를 종료했다. 기존 정책대로 네 번의 Lease 만료와 자동 재시도 소진을 거쳐 FAILED를 만든 후, 실제 수동 재실행 API로 execution_round1→2를 확정했다. 새 회차 Worker B의 정상 결과는 단일 Output과 Reader SHA로 유지됐고, 과거 A는 status409/HELD 보존 및 별도 finalize409로 차단됐다.

제품 변경은 없다. 기존 통합 하네스의 재할당 흐름을 재사용해 TEST 모드만 추가했다. 실제 실행은 clean `ce8d56e0e7c00c7060804d1459a6ea6e350da87e`이며 이후 문서 커밋과 구분한다. [sanitized evidence/원시 SHA](multipart-execution-round-fencing-159-evidence.json)를 별도로 보존한다. [이전 같은 회차 재할당](multipart-status-reassignment-159.md)의 원시 기록과 문서는 변경하지 않았다.

## 회차를 바꾸는 합법 경로 조사

- `Task.retry()`만 실행 회차를 증가시킨다. FAILED Task를 PENDING으로 바꾸며 current Attempt, retry_count, retry_available_at을 초기화한다. 자동 Lease 재시도는 회차를 증가시키지 않는다.
- `TaskFailureService.retry()`와 `POST /api/v1/jobs/{jobId}/retry`는 FAILED/PARTIALLY_COMPLETED Job의 FAILED Task만 처리한다. 취소 후 CANCELLED Job을 재실행하는 경로는 없다. 임의로 그 정책을 열지 않았다.
- A는 성공 execution report를 이미 저장했다. 다른 영구 실패를 뒤늦게 제출해 강제로 FAILED를 만들면 `requireSameFailure()`의 진단 보존 계약과 충돌한다. 허위 실패를 제출하지 않았다.
- 대신 `WorkerDetectionScheduler` 기본5초 검사와 `WorkerDetectionService.detectAttempt()`의 기본60초 Lease 만료를 사용했다. 최초 실행 후 최대3회 자동 재시도, 기본10/20/40초와 0~20% jitter를 실제로 기다렸다. 네 번째 만료로 최종 FAILED가 된 뒤 수동 retry202를 호출했다.
- `RecoveryCredential.fingerprint()`에는 execution_round가 포함된다. 새 Attempt가 round2이며 기존 round1과 inputFingerprint가 다른지 실행 중 assert로 검사했다. 이전 hash는 evidence에 있고 새 hash 값 자체는 직렬화하지 못했다. 비교 assertion의 통과와 값 미수집을 구분한다.
- NORMAL status는 `ResultTransferMultipartService.status()`→`ResultTransferPutService.requireTransferSource()`의 현재 실행 권한을 검사한다. finalizer도 별도 Project→Job TX에서 현재 Attempt와 회차/입력 검사를 수행한다. 이번에는 회차와 현재 소유 Attempt가 함께 바뀌었으므로 한 개의 round 조건만 독립적으로 분리한 실험은 아니다.

## 실제 시스템과 fixture 구분

실제 PostgreSQL17, SeaweedFS4.55, Spring 서버, WorkerApplication A/B와 Blender5.2.3을 사용했다. A/B는 외부 참조 없는 새 scene을 각각 렌더했다. CPU1thread/1sample/512²/FLOAT/NONE/13채널 EXR이며 기존 출력 파일을 재사용하지 않았다.

Project/Job/Task 최초 입력과 archive 연결은 기존 SQL fixture다. 그 뒤 상태/시각/회차/current Attempt를 SQL로 바꾸지 않았다. 중간 Worker2~4는 **실제 HTTP register→idle Heartbeat→claim만 수행한 무응답 fixture**다. 이 세 Worker의 OS 프로세스나 Blender 렌더는 없다. /start나 stopped 보고도 하지 않았으며 started_at/execution_stopped_at/exitCode는 null 그대로다. 할당 후 무응답인 Attempt가 실제 Lease와 스캐너로 EXPIRED가 되는 경로다. 물리 종료를 위조하거나 이를 실제 세 번의 렌더 장애로 표현하지 않는다.

Complete 성공 응답 보류는 TEST proxy이며 실제 TCP 패킷 유실이 아니다. Storage 성공/exact HEAD/VERIFIED DB commit을 관측한 뒤 자기 A Worker만 OS 강제종료했다. OS 전체 crash나 DB commit unknown 실험도 아니다.

## 관측 순서

아래 시각은 2026-12-03 UTC다. polling 시각은 정확한 스캐너 호출 시각이 아니다.

| 단계 | 실제 관측 |
|---|---|
| A Worker/Blender | Worker PID29348/start11:03:53.831Z, Blender PID34456/start11:03:57.047Z |
| A 물리 종료 보고 | execution_stopped_at11:04:02.415Z/exit0, kill 전 PID/start 생존 부재와 허용된 자식 확인 |
| A Worker kill/종료 확인 | 11:04:05.430195500Z / 11:04:05.430710100Z |
| A 만료/재시도 | EXPIRED 관측11:05:06.528818700Z, round1/retry1 |
| 조기 수동 retry | 실제409 JOB_RETRY_NOT_ALLOWED, 회차 변경 없음 |
| fixture Attempt2 | claim11:05:18.422676300Z → EXPIRED 관측11:06:21.769060200Z, retry2 |
| fixture Attempt3 | claim11:06:43.694862800Z → EXPIRED 관측11:07:47.036152600Z, retry3 |
| fixture Attempt4 | claim11:08:29.686913400Z → EXPIRED 관측11:09:32.370452100Z, Task/Job FAILED |
| 실제 수동 retry | 요청11:09:32.382585200Z →202 수신11:09:32.568327600Z |
| retry 확정 DB | Task PENDING/round2/retry0/currentnull, Job RUNNING |
| B Worker/새 claim | PID27548/start11:09:32.590Z, worker5/Attempt5/round2 claim 관측11:09:34.786833800Z |
| 과거 A 재기동 | PID34488/start11:09:34.849Z, 신규 등록 worker6이나 저널 owner는 worker1 |
| 과거 status 거부 | 11:09:43.207501Z,409 TASK_OWNERSHIP_INVALID, B 결과 확정 전 |
| B 결과 확정 | DB finished_at11:09:43.883101Z, 완료 관측11:09:43.955873800Z |

수동 retry 직전에는 Task FAILED/round1/retry3/current4, Job FAILED이고 Output0이었다. 직후에는 round2/retry0/currentnull이 실제 DB에 반영됐다. B claim 후 current5를 유지하고 round1의 Attempt1~4 이력은 EXPIRED 그대로다. A Lease를 갱신하거나 이전 current Attempt로 복구하지 않았다.

B의 DB started_at11:09:35.107Z, execution_stopped_at11:09:40.976Z/exit0를 관측했다. B Blender PID/start는 별도 센서로 수집하지 못했다. B Worker PID와 실제 서비스 실행 보고를 B 렌더 PID 직접 관측으로 확대하지 않는다.

## 과거 결과 보존과 새 결과 보호

A의 자동 요청은 STATUS1/4091뿐이다. local receipt는 COMPLETE_STARTED/held=true이며 원본, whole SHA, transfer/uploadId, part plan·ETag, 기존 target/input fingerprint/회차를 보존했다. A 서버 transfer는 계속 VERIFIED/COMPLETED이고 rowVersion4/updatedAt/version/COMPOSITE가 동일했다. Worker의 HELD와 서버 VERIFIED는 다른 상태다. A는 ACK/정리하지 않았으며 신규 Worker6은 BUSY/slot0으로 보수적으로 claim을 차단했다.

B 완료 후 A owner1/Attempt1/transfer1로 **별도 수동 finalize 진단**을 호출해409 TASK_OWNERSHIP_INVALID를 확인했다. 이는 과거 Worker 자동 finalizer 호출이 아니다. 그 뒤3초 관측에서 B Output1, version/SHA/생성·완료 시각/Task 상태/transfer rowVersion4가 같았다. A의 새 Create/Complete/HTTP fallback/CANDIDATE check/claim/자동 finalize는0이었다. 이 유한 창을 무한 보존 보장으로 표현하지 않는다.

| 파일/소유권 | A의 round1 결과 | B의 round2 확정 결과 |
|---|---|---|
| bytes | 13,685,769 | Reader13,685,776 |
| whole SHA256 | `de3e5453c9ab6add887622daaec3970bbbe617165843d14aa2f8163700dae40a` | `b221c85d3c2d1ce0b39e9b114898f87ec2f41a31e0804d9d5aad23bcd007e025` |
| transferId | `1a320801-d3b1-4cb5-b788-c4f80f0ca980` | `d482fadc-5a16-4815-8f6d-a757133f3180` |
| exact version | `67124672284afccb8d1f8c1463e42273` | `671246235d5528cff7ec478583fc793c` |
| Storage COMPOSITE | `DhmRoRmwpvJZvISCDY3ciwBFhddR/8mADb+JaLGvm2Q=-3` | `2e+z4yy1XU/6vSnQBGsDYoQXPq8D6zHeshlbho/y8GE=-3` |

A의 종료 후 남은 파일 SHA를 읽기 전용으로 다시 확인했다. B는 Reader200 body SHA와 DB Output SHA가 같았다. SHA 차이의 원인을 분석한 비교 실험은 아니며 서로 다른 회차/Attempt/transfer/version 소유권이 핵심이다. COMPOSITE는 whole SHA가 아니다. Output trust-proof 컬럼은 live projection에 포함하지 않았고 server VERIFIED COMPOSITE/exact version은 직접 관측했다.

SDK 누적 Create2/List2/Complete2/HEAD2는 실제 A/B 전송 각1회다. 중간 API fixture에는 S3 전송이 없다. Reader 전 검증 GET0, Reader 후 version HEAD1/GET1만 추가됐다. 직접 S3 part PUT/wire 카운터는 UNMEASURED다. SDK 총합과 네트워크 패킷/물리I/O를 혼동하지 않는다. B의 FINAL_ACKNOWLEDGED 순간 파일은 미포착이며 완료·IDLE/slots1·종료 후 로컬 결과 부재까지만 확인했다.

## 검증·자원·미검증 gate

- 사전 Java10개 PASS: 기존 TaskFailureService7/Scheduler1/Safety2. 재실행 허용 상태·실패 Task 회차 증가·현재 참조/예산 초기화·HTTP 오류 계약을 포함한다. Python 소유권4개 PASS. compileTestJava/installDist/검증 JAR PASS. 새 실제 integration1 PASS. 중복 컴파일을 테스트 수로 합산하지 않았다.
- 제품 변경0이고 전체 HTTP/PUT/MP suite를 재실행하지 않았다. 기존 정상 근거를 재사용한다. status200 직후 회차를 바꾸는 별도 TOCTOU 경계는 이번에는 NOT TESTED다. 이번 A는 status 단계에서 먼저 거부됐다.
- 실행 전 C17.4GB/E462.8GB/가용 RAM 약33GiB/실행 컨테이너0을 확인했다. 600초/호스트128MiB/Windows Job3GiB, PG512MiB+tmpfs192MiB/Seaweed768MiB+tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB/CPU1을 유지했다. 실제406.047초/14,101,472B였다.
- 새 자기 컨테이너2/Windows Job/credential 회수, cleanup error0. 기존 사용자 DB/컨테이너/볼륨/파일과 과거 raw는 변경하지 않았다. sourceclean/도구 SHA/원시 SHA는 evidence에 있다.
- 실제 S3 삭제/GC/version DELETE/권한 공격0, CANDIDATE MP/삭제·취소 경합/대형 성능/운영 활성화 NOT TESTED다. HTTP_DISK/PULL/S3 TEST 기본 OFF는 유지한다.

재현은 신규 UUID·짧은 소유 경로와 `TEST_WORKER_MULTIPART_ROUND_FENCING=true`, BLENDER_EXECUTABLE을 설정하고 기존 `python -B scripts/verify_worker_s3.py`를 실행한다. Worker 배포물/검증 JAR은 사전 빌드한다. 실제 기본 대기를 포함하므로 짧은 timeout으로 조작하지 않는다. 이번 승인된 실제 실행은1회이며 추가 단계나 반복은 자동 착수하지 않는다.
