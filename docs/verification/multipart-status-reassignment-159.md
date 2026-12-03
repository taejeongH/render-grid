# NORMAL Multipart: 자동 Lease 만료와 새 Attempt 재할당 뒤 과거 결과 거부

## 결론과 범위

신규 run `a0a0c636ac364e7a94da657d4efb70d5`는 **151.031초 PASS**다. 실제 WorkerApplication A의 Blender 결과를 Storage와 서버 VERIFIED까지 저장한 뒤 Complete 응답 전달 전에 A만 종료했다. 기본 60초 Lease가 만료되고 자동 장애 감지 스케줄러가 A를 EXPIRED로 전환했다. 실제 재시도 대기 후 별도 Worker B가 같은 Task의 새 Attempt를 할당받았다. 과거 저널로 재기동한 A는 status409와 HELD로 멈췄고 B의 정상 결과는 단일 Output과 Reader SHA로 유지됐다.

제품 변경은 없다. 기존 [status 전 만료 및 status 뒤 취소 검증](multipart-status-finalize-stale-159.md)과 [B-only 취소 후 finalizer 거부](multipart-status-finalize-stale-followup-159.md)의 원시 기록은 수정하지 않는다. 이번에는 RUNNING 상태의 단순 expired Lease가 아니라 **EXPIRED 전이와 실제 새 Attempt 재할당**을 검증했다. CANDIDATE Multipart를 구현하거나 시험한 것은 아니다.

실행은 clean `03c4f654d5b1255efedac327c92d829bb5daedba`이며 이후 보고서 커밋과 구분한다. [sanitized 원시 근거와 SHA](multipart-status-reassignment-159-evidence.json)를 함께 보존한다.

## 조사한 기존 계약

- `WorkerDetectionScheduler.scan()`은 기본 5초 간격으로 `WorkerDetectionService.scan()`을 호출한다. 기존 통합 fixture는 candidate race 외에는 detection OFF였고 이번 새 모드에서만 ON했다. `scan()`이나 `detectAttempt()`를 테스트가 직접 호출하지 않았다.
- `WorkerDetectionService.detectAttempt()`는 Job DB 잠금과 실제 서버 시각으로 현재 활성 Attempt의 만료를 재검사한다. 만료 전이, Task 재시도 예약, Job 집계를 독립 트랜잭션에서 확정한다. Worker 감지와 Attempt 만료는 구분되며 Redis 잠금은 사용하지 않는다.
- `Task.fail()`과 `TaskRetryPolicy.availableAt()`은 최초 실패에 retry_count1, PENDING, 10초와 0~20% jitter를 기록한다. current_attempt_id와 execution_round는 이 시점에 유지하며 다음 claim이 current Attempt를 바꾼다. 이 실행에서 Lease/검사 간격/backoff를 줄이지 않았다.
- `ResultTransferMultipartService.status()`는 Project→Job 잠금과 `ResultTransferPutService.requireTransferSource()`의 현재 실행 권한 검사를 사용한다. NORMAL은 과거 recovery secret만으로 현재 권한을 얻지 못한다. `ResultTransferFinalizeService.finalizeNormal()`도 현재 Attempt 일치 여부를 별도 TX에서 다시 검사한다. status/finalize의 저장소 I/O는 없으며 기존 SDK 센서도 외부 저장소 호출의 TX 밖 실행을 확인한다.

관련 책임 문서는 `docs/state-model.md`의 Lease 만료/실패 및 재시도, `docs/architecture.md`의 서버/Worker 책임이다. 이번에는 그 정책이나 API를 바꾸지 않았다.

## 실행 구성과 실제 시각

실제 Blender 5.2.3 LTS, WorkerApplication OS 프로세스, Spring 서버, PostgreSQL17, SeaweedFS4.55를 사용했다. Project/Job/Task 최초 입력 및 archive 연결만 기존 SQL fixture다. 상태, Lease, current Attempt, 시각을 SQL로 변경하지 않았다. archive는 외부 참조 없는 새 empty scene 기반 512²/FLOAT/NONE/13채널 EXR을 CPU1thread/1sample로 렌더한다. A와 B는 같은 입력을 각각 새로 렌더하며 기존 EXR을 재사용하지 않는다.

| 관측 | 2026-12-03 UTC |
|---|---|
| A Worker | PID7884/start10:45:39.174Z |
| A Blender | PID29264/start10:45:42.712Z |
| A 실제 종료 보고 | execution_stopped_at10:45:48.048Z, exit0; kill 전에 PID/start 부재와 허용된 자식만 남았는지 검사 |
| A Worker kill/종료 확인 | 10:45:50.551532900Z / 10:45:50.552059500Z |
| 원 Lease 만료 시각 | 10:46:49.694Z (최종 snapshot까지 유지) |
| 자동 EXPIRED/PENDING 관측 | 10:46:52.753741200Z |
| DB retry_available_at/도달 관측 | 10:47:03.802Z / 10:47:03.815129400Z |
| B Worker | PID34440/start10:47:03.819Z |
| B 새 Attempt 할당 관측 | 10:47:05.934660Z; worker2/attempt2/round1, 그때 ASSIGNED |
| A 저널 재기동 | PID34392/start10:47:05.957Z, 신규 등록 worker3이나 저널 소유자는 worker1 |
| B 실제 실행 시작/종료 보고 | started_at10:47:06.292Z / execution_stopped_at10:47:13.251Z, exit0 |
| A status409/HELD 관측 | 10:47:13.265757500Z, 그때 B 아직 완료 전 |
| B 완료 관측 | 10:47:15.079484800Z |

DB snapshot의 Timestamp 일부는 JSON에서 밀리초로 표현된다. 관측 시각은 polling 시각이며 스캐너의 정확한 호출 시작 시각으로 확대하지 않는다. 스케줄러 ON과 실제 서비스의 DB 전이를 관측했으며 수동 tick은 없다. B Blender PID/start는 별도 센서로 수집하지 못했다. B Worker PID와 실제 도메인의 started/stopped/exit0는 수집했으나 B 렌더 PID까지 직접 관측했다고 주장하지 않는다.

## 상태와 결과 보존

| 단계 | A/Task/현재 소유권 | 결과 |
|---|---|---|
| A kill 전 | Attempt1 RUNNING, Task RUNNING/current1/retry0/round1 | A transfer VERIFIED/COMPLETED, Output0 |
| 자동 스캔 후 | Attempt1 EXPIRED, Worker1 OFFLINE; Task PENDING/current1/retry1/round1 | A transfer/version/검증 근거 보존, Output0 |
| B claim 후 | Attempt2/worker2, Task RUNNING/current2/retry1/round1 | A current 복원/Lease 갱신 없음 |
| A 재기동 status | STATUS409 `TASK_OWNERSHIP_INVALID` 1회 | COMPLETE_STARTED/held=true, 원본/part ETag/plan/uploadId/전체 SHA 보존 |
| B 완료 | Attempt2/Task/Job COMPLETED, current2 유지 | B 소유 S3 Output1 |
| 별도 과거 finalize 진단 | A owner1+attempt1+transfer1로 수동 HTTP 요청409 `TASK_OWNERSHIP_INVALID` | B Output 식별자/version/SHA/상태/완료 시각/rowVersion 불변 |

과거 Worker의 자동 FINALIZE는0이다. 별도 수동 finalize 진단을 자동 복구 경로 성공으로 섞지 않는다. status의 거부 때문에 A는 원본 ACK/정리를 하지 않았고 신규 등록 Worker3도 BUSY/slots0으로 보수적으로 차단됐다. B는 정상 완료 후 IDLE/slots1이었다. 완료 후 3초 유한 관측에서 B Output/완료 시각/transfer rowVersion4가 같았고 A의 새로운 Create/Complete/HTTP fallback/CANDIDATE check/claim은0이었다. 장시간 무한 불변이나 B가 진행 중인 모든 가능한 타이밍을 증명한 것은 아니다.

| 근거 | A 과거 결과 | B 최종 결과 |
|---|---|---|
| bytes | 13,685,771 | Reader13,685,775 |
| whole SHA256 | `b40fde2ccf5b4598e99d1d477622f6c56ebd7481af612d5f464c0ad6fd923cdf` | `2f1c2e29dd7f98e0fcc65fe66d18b9c37341d2a67778a5aa3e329af886ee3e16` |
| transferId | `79b51f8a-4a23-4eda-968e-95a89175c56c` | `9fdc3c73-230c-44b8-95e3-f45bfa0295b3` |
| exact version | `67124771134c27ddebd1c0c1d5d1eec0` | `6712475d719fba61b2bb3802b82cb12f` |
| Storage COMPOSITE | `fuKS6rev+XxRBwKoxZwV1ALeoKMpfCPHb9hBcfO41Pk=-3` | `qB4XKtLwHOeFipn19s8TCEQsRrhx4h63Ax7asc0mB80=-3` |

A의 전체 SHA는 종료 후 남은 로컬 파일을 읽어 다시 대조했다. B는 최종 Reader200 body SHA와 DB Output SHA를 대조했다. 두 파일의 SHA가 다른 이유를 분석한 비교 실험은 아니며 metadata 차이 등 원인을 추정하지 않는다. 서로 다른 Attempt/transfer/version 식별과 각 파일 자기 SHA 일치가 핵심이다. COMPOSITE를 whole SHA로 취급하지 않는다. Output trust-proof 컬럼은 이번 live projection에 포함하지 않았고 서버 VERIFIED의 COMPOSITE/exact version은 직접 관측했다.

SDK 총 Create2/List2/Complete2/HEAD2는 A와 B 각 정상 전송에 해당한다. Reader 직전 GET0, Reader 후 version-specific HEAD1/GET1이 추가됐다. A 재기동 proxy는 STATUS1/4091만 기록했다. 별도 수동 finalize는 이 proxy 카운터 밖의 독립 진단이다. B 완료 후 A의 추가 SDK 변화0을 3초 동안 확인했다. 직접 S3 part PUT/네트워크 wire 카운터는 UNMEASURED이며 전체 트래픽 감소나 재전송0 측정으로 확대하지 않는다.

## 검증과 자원

- 사전 Java9개 PASS: 기존 Proxy6, 프로세스 Safety2, 자동 DetectionScheduler1. Python 소유권4개 PASS. compileTestJava/installDist/검증 JAR PASS. 실제 새 integration1개 PASS. 중복 컴파일을 테스트 수로 합산하지 않았다.
- 기존 HTTP/단일 PUT/MP 제품은 변경하지 않았으며 이번에 전체 제품 회귀 suite를 다시 실행하지 않았다. 이전 정상 검증 근거를 재사용한다.
- C여유17.3GB/E462.9GB/가용 RAM 약34GiB/실행 컨테이너0/Blender 버전을 사전 확인했다. 기존 정지 컨테이너/명명 볼륨은 읽기 목록만 확인하고 건드리지 않았다.
- 600초/호스트128MiB, Windows Job전체3GiB, PG512MiB+tmpfs192MiB, Seaweed768MiB+tmpfs256MiB, server512MiB/Worker256MiB/Gradle512MiB/CPU1 예산을 재사용했다. 실제151.031초/호스트14,077,042B였다. 종료 후 출력 파일은 A의 보존 원본만 남았다. B의 FINAL_ACKNOWLEDGED 순간 파일은 별도로 캡처하지 않았으므로 정상 완료·IDLE/slot1·로컬 결과 부재의 후조건까지만 기록한다. 최종 생성량은 두 출력 합계와 다르다.
- 새 자기 UUID 컨테이너2개/Windows Job/credential 회수, cleanup error0. 기존 자료/DB/볼륨을 정리하지 않았다. S3 객체 GC/버전 삭제/권한 공격 요청0이며 disposable 컨테이너 회수는 객체 GC 기능과 다르다.

## 남은 한계와 재현

이것은 자동 만료 재할당 **NORMAL** 경계1회다. CANDIDATE MP, 다른 회차/secret 변조/삭제/취소, 임의 TCP 패킷 유실, OS 전체 crash, DB commit unknown, 운영 활성화/대형 성능 검증은 NOT TESTED다. Complete 성공 응답을 TEST proxy가 보류한 뒤 자기 Worker OS 프로세스만 종료했다. Storage 성공 자체가 불명확한 장애나 실 네트워크 패킷 drop으로 표현하지 않는다. 원본/검증 근거는 보존하지만 A가 자동 채택되거나 HELD를 해제하는 기능은 추가하지 않았다.

새 run UUID/짧은 소유 경로, BLENDER_EXECUTABLE, `TEST_WORKER_MULTIPART_REASSIGNMENT=true`로 `python -B scripts/verify_worker_s3.py`를 실행한다. 필요한 Worker 배포물과 검증 JAR은 먼저 빌드한다. 실행 전 source clean SHA/도구 SHA는 runner 원장에 기록된다. 기존 evidence를 수정하거나 재사용하지 않는다. HTTP_DISK/PULL/S3 TEST 기본 OFF를 유지하며 후속 작업은 별도 승인 전 자동 착수하지 않는다.
