# Job 취소·삭제와 S3 CANDIDATE 선후 경합 검증 (#159)

## 결론과 범위

실제 PG17·SeaweedFS4.55·WorkerApplication·Blender를 연결한 **CANCEL_FIRST / ADOPT_FIRST 각 1건이 PASS**했다. 하나의 새 run `37c9db9a2fc34789bc6bbd7395293462`에서 순차 실행했으며 총 255.141초를 사용했다. 예상 밖 첫 실패 이후 후속을 SKIP하는 규칙은 유지했고 추가 반복은 하지 않았다. **제품 코드와 정책은 변경하지 않았다.**

취소가 먼저 커밋되면 늦은 S3 adopt는 CANCELLED이며 Output을 만들지 않았다. 채택이 먼저 커밋되면 미확인 stop이 DELETE를 막았다. 실제 물리 종료가 서버에 기록되면 stopped/ack 응답이 유실돼도 삭제는 허용됐다. 이때 정확한 버전과 소유권은 HELD snapshot에 인계됐으며 S3 객체를 삭제하지 않았다.

이는 정해진 HTTP gate로 선후관계를 제어한 실제 API/TX 검증이다. 무작위 동시 잠금 스트레스, JDBC commit unknown, 전체 취소·삭제 복구를 검증한 결과는 아니다. [raw 허용 정보](worker-s3-candidate-deletion-159-evidence.json)는 DB snapshot, PID, API status/errorCode, response drop 수와 실제 원시 파일 해시를 구분해 보존한다. 이전 #169의 FAIL/PASS 증거·다른 worktree는 변경하지 않았다.

## 조사한 실제 계약

| 소스 | 현재 책임과 이번 판정 |
|---|---|
| `TaskCancellationService.cancel` | 기존 Job Lock으로 PENDING/RUNNING Job만 CANCELLING으로 만든다. 완료 Job 취소는 JOB_CANCEL_NOT_ALLOWED다. Project Lock을 새로 추가하지 않았다 |
| `ResultTransferFinalizeService.finalizeCandidate/lock` | Project→Job Lock과 VERIFIED 영속 증거를 검사한 뒤 후보 도메인으로 넘긴다. TX 내 S3 HEAD/GET을 수행하지 않는다 |
| `ResultCandidateService.decision/adoptVerifiedS3/adoptOutput` | 취소 처분, secret·회차·fingerprint·실제 중단, 기존 결과 우선을 유지한다. 채택 시만 결과와 다른 Attempt stop 요청을 원자 저장하며 이전 Lease/current Attempt를 복원하지 않는다 |
| `JobDeletionService.deleteDatabase/deleteLockedJob` | Project→Job Lock 후 종료 상태와 pending-stop을 재검사한다. CANCELLING은 JOB_DELETE_NOT_ALLOWED, 완료됐어도 미확인 stop은 JOB_EXECUTION_STOP_PENDING이다 |
| `JobDeletionRepository.retainResultTransfers/deleteJobGraph` | 같은 삭제 TX에서 transfer와 confirmed_output snapshot을 HELD 소유권으로 인계한 뒤 그래프를 지운다. S3 위치는 DISK 삭제 목록에 넣지 않는다 |
| `ResultCandidateService.confirmStopped/missingTarget` | task-id를 포함한 stopped에서 Attempt와 Task가 모두 없으면 RESULT_RECOVERY_TARGET_REMOVED다. 일반 check/S3 adopt가 모두 같은 404를 반환하는 계약은 아니다 |
| Worker `SubmissionRecovery`, `WorkerHeartbeat`, `WorkerExecutionSlot`, `BlenderExecution` | 실제 source 종료 뒤 후보 제출, Heartbeat 취소→인터럽트→Blender 종료→stopped/ack→슬롯 반환을 수행한다. 최종 정리용 Worker kill과 구분한다 |

삭제 guard의 기준은 Worker가 HTTP 응답을 받았는지가 아니라 **서버에 물리 종료 확인이 커밋됐는지**다. ack 응답 유실을 근거로 서버의 stop_confirmed_at을 되돌리거나 무조건 삭제를 막는 새 정책을 넣지 않았다. 미확정·unreferenced 객체는 자동 GC하지 않는다.

## 하네스와 단위 검증

main `df91ae888722967d7522f84d95bb8fe083680cac`의 two-Worker fixture, 활성 렌더 gate, 단일 runner와 증거 보존을 재사용했다. 새 production 훅·스키마·API는 없다. 새 소유 Job의 `POST /api/v1/jobs/{id}/cancel`, `DELETE /api/v1/jobs/{id}`만 호출했다.

`CandidateRaceProxy`의 단발 adopt request latch는 **서버 TX 진입 전** 기다린다. latch 도달 시 A는 실제 PUT/exact version/verify를 끝낸 상태다. CANCEL_FIRST는 이때 취소 API가 커밋된 뒤 adopt를 서버로 전달한다. ADOPT_FIRST는 기존 채택 완료 뒤 B Heartbeat를 재개하기 전에 DELETE를 호출한다. 따라서 서로 다른 결과를 만들기 위해 DB 상태·시각을 주입하지 않았다.

응답 유실은 실제 서버의 stopped/ack 204를 proxy가 읽은 뒤 소유 Worker 연결에 응답을 보내지 않고 닫는 방식이다. 각 1회만 소비하며 다음 요청은 전달한다. 순수 HTTP 테스트에서 latch 전 backend 호출0, 동시 두 번째 adopt는 대기하지 않음, 해제 뒤 첫 요청 전달, drop 전 backend commit, 중복 요청 정상 전달을 검증했다. 종료 시 latch가 해제돼도 closed 플래그로 늦은 요청을 전달하지 않는다.

실행 전 활성 gate는 B의 DB RUNNING/started, 완료·중단 시각 부재, RENDERING 저널, 같은 PID/startInstant의 실제 생존, execution.json·terminal Task·Output 부재를 함께 검사했다. stdout 진행 문구에 의존하지 않는다. 관측은 비원자적이며 Cycles 내부 샘플 계산의 완전한 증명이 아니다. source의 실제 렌더 종료·서버 physical stop·원본 SHA도 확인했다.

## 실제 행렬과 관측

시각은 모두 **UTC**다. DB 시각과 proxy 응답 관측 시각은 정밀도가 다르다. 각 case의 Project/Job/PENDING Task만 SQL fixture다. 이후 register/claim/start/실제 렌더/기본 Lease 만료·재할당/후보/취소/삭제는 실제 경로다.

| 사용자 목표 | 실제 검증 및 결과 |
|---|---|
| 1. 취소 vs adopt | CANCEL_FIRST에서 A VERIFIED 직후 adopt TX 전 latch. cancel202 후 late adopt200/CANCELLED, Output0. Job CANCELLING 중 DELETE409/JOB_DELETE_NOT_ALLOWED. B 제품 취소·실제 종료·ack 뒤 Job/Task CANCELLED·슬롯1, DELETE204 |
| 2. pending stop 삭제 보호 | ADOPT_FIRST에서 채택 Output1·B stop_requested_at 존재, confirmed/execution_stopped null·PID 생존. DELETE409/JOB_EXECUTION_STOP_PENDING. 이미 COMPLETED인 Job의 cancel409/JOB_CANCEL_NOT_ALLOWED |
| 3. stopped/ack 응답 유실 | ADOPT_FIRST에서 서버 commit 후 stopped204/ack204 응답 각1회 실제 socket drop. 서버 stop 시각 및 B 슬롯1 확인. 명시적 진단 stopped/ack 반복204가 시각을 바꾸지 않음. **자동 ack 재시도 성공을 주장하지 않는다** |
| 4. 삭제 후 stale A | 두 case DELETE204 후 stopped+task-id는404/RESULT_RECOVERY_TARGET_REMOVED, S3 adopt는409/TASK_OWNERSHIP_INVALID. 재DELETE204, 도메인 Job/Task/Attempt/Output/transfer0·held1, 부활 없음 |
| 5. 확정 결과 삭제 인계 | ADOPT_FIRST의 confirmed_output 정확한 version/SHA와 transfer 근거가 HELD로 인계됨. CANCEL_FIRST는 Output 없는 VERIFIED transfer도 HELD로 인계됨. 두 객체의 정확한 bucket/key/version GET SHA가 삭제 전 원본과 일치 |

### CANCEL_FIRST

- A JVM22552/Blender8060, Attempt1. 실제 중단 기록13:08:40.164, 원래 Lease13:09:39.982175를 복원하지 않았다.
- B Worker2/JVM21932/Blender37340, 시작13:09:56.340. DB/journal/PID gate를 충족했다.
- A CANDIDATE transfer `6781afb9-9b19-49e0-8668-40fa876eebfa`가 VERIFIED인 상태에서 cancel202를 호출했다. late adopt는 CANCELLED였다. Output은0이었다.
- B cancel 응답2건·EXECUTION_INTERRUPTED 보고 요청1건, 실제 렌더 PID 종료·physicalStopped204·cancelledAck204를 관측했다. Job은13:10:03.894에 CANCELLED, B 슬롯1/IDLE였다. Superseded stop이 아니라 Job 취소이므로 B stop_requested_at/stop_confirmed_at은 null인 것이 기존 계약이다.
- 삭제 뒤 HELD version `67132b5099c76550206c937c9038db01`, confirmed_output 없음. 정확 버전 객체의 SHA는 `d8e471b74af5b56fc00176390fa2dce1054b04ce4dea13ef10235c9c599e2e12`로 일치했다. 이 객체는 Output이 없지만 소유권이 알려진 보존 객체이며 임의 orphan 처분 대상이 아니다.

### ADOPT_FIRST

- A JVM37712/Blender33332, Attempt3. Lease13:11:19.179312 뒤 EXPIRED를 유지했다. B Worker4/JVM9548/Blender29740, 시작13:11:31.963이었다.
- 채택 뒤 `current_attempt_id=4`, Output attempt3, S3 exact version 고정이 유지됐다. B stop 요청13:11:36.617과 confirmed null 상태에서 삭제를 거부했다.
- B Heartbeat를 재개한 뒤 실제 cancel 응답1건·EXECUTION_INTERRUPTED 요청1건·PID 종료를 확인했다. 서버 stop_confirmed_at=execution_stopped_at은13:11:41.962다. 뒤의 stopped204/ack204 응답은 proxy에서 각각 유실시켰다. 물리 확인은 커밋됐으므로 삭제 가능 기준을 충족했다.
- B executionReport는409였다. 권한 회수 뒤 일반 보고의 거부이며, 별도 stopped/ack 계약 성공과 구분한다. 이 보고의 런타임 errorCode는 별도 수집하지 않았다.
- 진단 목적의 반복 stopped/ack204는 하네스가 명시적으로 호출했다. 자동 Worker가 반복해 성공했다는 뜻이 아니다. 반복 전후 stop_requested_at/stop_confirmed_at/execution_stopped_at이 같았다.
- 삭제 전 Reader200 SHA와 원본은 `af53466488d53641a35446f225717a0cf240c28f31178efb56ab6b64a437687c`로 일치했다. 삭제 뒤 HELD transfer `93221c17-4ea0-4569-b45f-f61a83766f22`와 confirmed_output은 version `67132b3a81a12bbe4e18ddf9f14e0bd8` 및 같은 SHA를 보존했다. 정확 버전 진단 GET도 일치했다. S3 DELETE/GC를 실행한 결과가 아니다.

## 로컬 보존과 삭제 경계

최종 소유 프로세스 회수 뒤 새 run 루트만 읽어 최소 저널 projection을 보존했다. B Worker2의 STOP_CONFIRMED와 Worker4의 STOPPED 기록이 남았다. A의 목적별 S3 receipt는 없었다. **S3 receipt 목록이 비었다는 사실을 전체 ResultJournal이 삭제됐다는 뜻으로 쓰지 않는다.**

STOPPED 잔존은 유실된 ack 응답 뒤 로컬 관점의 불확실성과 구분한다. 서버 물리 확인과 HELD 인계가 있어도 임의로 로컬 파일을 지우거나 ACK로 고쳐 쓰지 않았다. 삭제 후 같은 Worker의 OS 재시작·자동 TARGET_REMOVED 보류까지 수행한 것은 아니다. stale A 요청은 원래 secret과 식별자를 메모리에서 사용한 명시적 HTTP 진단이다.

Job 삭제의 DISK 정리는 자기 소유 서버 Attempt 로그 등만 처리했다. S3 bucket/key를 DISK storage_path로 바꾸지 않았으며, 결과 객체의 정확 버전이 남았음을 별도 GET으로 확인했다. HELD 보존은 삭제 실행 큐나 무기한 보존 정책의 완성을 뜻하지 않는다. 실제 운영 GC는 없다.

## 자원·실행·증거

- 신규 run UUID의 PG17:1CPU/512MiB/tmpfs192MiB, SeaweedFS4.55:1CPU/768MiB/tmpfs256+16MiB. loopback 전용 포트·버킷·임시 자격만 사용했다. 명명 볼륨은 만들지 않았다.
- 기존 WindowsScope Job3GiB/CPU affinity, 서버JVM512MiB·Worker각256MiB, 전체900초 상한. 실제255.141초. OS/Docker VM 전체를 물리 메모리 quota로 묶었다는 의미는 아니다.
- 실행 전 C약23.08GB/E약463.60GB/RAM약32GiB, 기존 running 컨테이너0 확인. 기존 종료 컨테이너·볼륨은 보존했다. 새 컨테이너2개·자격 파일·Windows Job 회수에 실패한 항목은0이다.
- empty Scene 256×256PNG/1024 samples/CPU1thread, 외부 brush/library 참조 없음. fixture 생성 script SHA는 이전과 같은 `2f117cd36d0cdd534250e92a4c77b96c53516f9b1a10d5c160b56b0862d37289`다. blend는 각각87,781/87,786바이트이며 바이너리 SHA는 별도 기록했다.
- 기본 Lease60초/offline60초/검사5초, HTTP_DISK/PULL/S3 TEST OFF를 바꾸지 않았다. Worker Heartbeat1초·claim200ms는 기존 TEST 하네스 값이다. 실제 S3 PUT/HEAD raw status는 별도 proxy 계측하지 않았고 API verify/adopt status·DB proof·정확 버전 GET을 분리한다.
- 최초/이전 검증의 Git blob 내용과 새 raw observed/resource 해시를 확인했다. 원시 private 로그·저널·실행 루트는 Git 제외 새 경로에 남겨두었다. 공개 JSON은 credential·recovery secret·signed URL·개인 절대 경로를 포함하지 않는다.

## 단위·HTTP 대역 회귀와 미검증

Java 관련 단위/HTTP 대역 **41 PASS**, Python runner 안전 **2 PASS**, 실제 통합 **2 PASS/0 FAIL/0 SKIP**다. 제품 버그는 재현되지 않았고 제품 수정은0이다. 새 순수 단위의 commit은 작은 HTTP backend의 counter로 모델링한 것이며 실제 PG commit은 두 실제 case의 별도 DB snapshot과 응답으로 관측했다.

```powershell
./gradlew.bat :server:test --tests '*CandidateRaceProxyTest' --tests '*CandidateRenderEvidenceTest' --tests '*WorkerS3EvidenceTest' --tests '*ResultCandidateServiceTest' --tests '*ResultCandidateHttpTest' --tests '*ResultTransferFinalizeServiceTest' --tests '*ResultTransferFinalizeHttpTest' --tests '*TaskCancellationServiceTest' --tests '*JobDeletionPendingStopTest' --tests '*JobDeletionHttpTest' --no-daemon
python -m unittest discover -s scripts -p 'test_verify_worker_s3.py'
```

Worker 제품·Reader 코드는 변경하지 않아 이전 main 검증 근거를 재사용했고 기존 Worker32건과 전체 Reader suite를 반복 실행하지 않았다. 이번 actual case에는 실제 Worker의 S3·취소·stop 경로와 삭제 전 Reader1건이 포함된다.

실제 재현 도구는 `:worker:installDist` 후 자신의 `BLENDER_EXECUTABLE`, 새 `WORKER_S3_RUN`, `TEST_WORKER_CANDIDATE_DELETION=true`를 설정해 `python scripts/verify_worker_s3.py`를 호출한다. runner가 경합용 fixture/감지 opt-in을 함께 선택한다. 기존 restart mode와 함께 사용하지 않는다. 새로운 실행은 별도 승인이 필요하다.

무작위 동시 TX/잠금 스트레스, stopped/ack commit **이전** 네트워크 실패, 전체 JDBC commit unknown·서버 crash, 두 후보 동시 채택, 전체 Project 삭제, 삭제 후 실제 Worker 재시작, 대형 EXR·Multipart·GC·권한/version DELETE 공격은 미검증 또는 범위 밖이다. 마지막 공격 검증은 기존 플랫폼 BLOCKED를 유지하며 요청0이다.
