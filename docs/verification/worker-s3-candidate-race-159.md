# 두 실제 Worker의 S3 후보 채택 경합 검증 준비와 안전 중단 (#159)

## 결론

**SOURCE_FIRST는 하네스 FAIL, 후보 채택·제품 stop 검증은 BLOCKED, SUCCESSOR_FIRST는 SKIP이다.** 제품 결함을 재현하거나 S3 CANDIDATE 통합 성공을 확인한 결과가 아니다. 기준 main은 `90f9facd89ff336271a3b06f3a435dec20f86ab9`이며 제품 코드 변경은 없다.

2026-11-30에 실제 실행 한 번만 했다. A의 실제 PNG 생성·물리 종료 보고 → 기본 Lease 만료 → B 재할당·Blender 실행까지 관측했다. 그러나 Cycles 샘플 진행 로그를 확인하는 하네스 gate가 충족되지 않아 A를 재연결하지 않았다. 그동안 B가 NORMAL로 완료했다. 이 결과를 B 우선 완료 시나리오의 PASS로 바꾸지 않는다. A의 `ALREADY_COMPLETED`와 기존 결과 보존 재요청까지 실행하지 않았기 때문이다.

[허용 필드 증거](worker-s3-candidate-race-159-evidence.json)는 이 한 실행의 실패를 그대로 보존한다. 최초 Docker 엔진 부재는 읽기 전용 확인 단계의 BLOCKED였으며, 사용자가 Desktop 준비를 알린 뒤 새 자원만 기동했다. 기존 컨테이너나 볼륨을 정리하지 않았다.

## 소스 계약과 재사용 범위

- `SubmissionRecovery.submit`: Worker가 실제 렌더를 종료해 PENDING 결과를 게시한 뒤 `candidate/stopped`와 `candidate/check`를 호출한다. `NORMAL`과 `UPLOAD`를 구분하며, 후자는 목적별 S3 receipt를 사용한다. 복구 secret은 저널에서만 읽고 공개하지 않는다.
- `ResultCandidateService.decision/adoptVerifiedS3/adoptOutput`: source의 시작·물리 종료 보고·secret·회차·fingerprint와 기존 결과 우선을 검사한다. 채택은 결과 저장과 대체 Attempt 중단 요청을 같은 TX에서 수행한다. 이전 Lease나 current Attempt를 복원하지 않는다.
- `ResultTransferFinalizeService`의 CANDIDATE 경로는 Project→Job 잠금 안에서 VERIFIED 영속 증거와 후보 도메인 계약을 연결한다. 원격 I/O를 이 검증 하네스가 대신 수행하거나 상태를 주입하지 않는다.
- `WorkerService.heartbeat`는 미확인 `stop_requested_at`을 `cancelAttemptIds`로 반복 전달한다. `WorkerHeartbeat` → `WorkerExecutionSlot.cancelAndConfirm` → `BlenderExecution.cancel/confirmCancellation`의 물리 종료·슬롯 반환은 별도 관측 대상이다.
- `JobDeletionService.deleteLockedJob`는 pending-stop이 있으면 삭제를 차단한다. 이번에는 실제 삭제 경합을 실행하지 않았다.

main의 `verify_worker_s3.py`, empty Scene fixture, `WorkerS3Evidence`, `WorkerRestartSafety`를 재사용했다. #132의 `128-attempt-adoption-race.md`는 Git 객체로 읽기만 했다. 당시 DISK 채택 뒤 WinError 5로 BLOCKED였던 실험을 재실행·수정하지 않았다. 이번 harness는 source A를 재시작하지 않고 자체 proxy의 통신 격리·재연결로 복구 세대를 만든다. 따라서 이번 결과는 A의 OS 재시작 검증이 아니다.

## 계획과 실제 실행 경계

새 `CandidateRaceProxy`는 A의 첫 check 직전에 통신을 격리해 이후 Heartbeat가 Lease를 갱신하지 못하게 한다. source의 stopped 요청은 먼저 실제 서버로 전달한다. proxy는 503만 반환하며 secret·stopped·adopt 성공을 합성하지 않는다. 재연결 후에는 다시 격리하지 않는다. source 격리 전 진행 중 Heartbeat가 있다면 그 실제 갱신을 포함한 최종 Lease를 기다린다.

계획은 SOURCE_FIRST와 SUCCESSOR_FIRST 두 건의 순차 실행이며 첫 예상 밖 실패 뒤에는 나머지를 SKIP하도록 했다. DB 초기 Project/Job/PENDING Task는 SQL fixture다. 이후 register/claim/start/Blender/실제 시간 경과/만료 스캐너/재할당/PUT/verify/finalize는 실제 경로다. Lease 시각·상태·current Attempt를 SQL로 바꾸지 않았다.

| 항목 | 실제 관측 |
|---|---|
| run | `e1695756ce0d4daf96c6eccdc27ac0b7` |
| 시작 | 2026-11-30 11:27:09 KST (JUnit 시각) |
| A | Worker ID 1, JVM PID 26748, 렌더 PID 772. 결과 PENDING 및 렌더 PID 종료, 서버 execution_stopped_at 확인 |
| A Lease | 11:28:18.323155 KST. 11:28:19.2047185에 EXPIRED 관측 |
| 재할당 | Task round 1 유지, B Worker ID 2 / JVM PID 9912 / Attempt 2. 실제 렌더 process 생존 assert 통과 |
| 차단 지점 | `Sample ` 문자열 관측 대기 30초 초과. B render PID는 이 지점 이전에 읽었으나 공개 evidence에 수치를 남기지 못했다 |
| 정리 전 | Task COMPLETED/current=2, Output 하나/attempt=2/S3, B NORMAL transfer VERIFIED, B 슬롯 1. A EXPIRED/원래 Lease/서버 물리 종료 시각 유지 |
| 미실행 | A 재연결·CANDIDATE issue/PUT/verify/adopt, B stop 요청·확인, 명시적 replay·Reader 검증 |

실제 API proxy는 HTTP 네트워크 격리지만 서버 장애나 OS crash를 재현하지 않는다. B JVM을 테스트가 종료한 것은 최종 자원 회수이며 제품 STOP 성공의 증거가 아니다. B의 자연 완료를 물리 중단으로 해석하지 않는다.

## 실패의 분류와 다음 좁은 작업

하네스는 B의 `RENDERING` 저널과 살아 있는 렌더 PID를 확인했지만 Cycles 진행을 더 강하게 증명하려고 stdout의 `Sample `을 추가로 요구했다. 해당 표기는 현재 main의 보장된 관측 인터페이스가 아니다. 남은 source `blender.log`에도 샘플 진행 문자열은 없었다. B의 실행 로그는 정상 결과의 로컬 정리로 남아 있지 않아, B가 어떤 진행 표기를 냈는지는 확정할 수 없다. 또한 최초 scanner는 UTF-8 strict 읽기 실패를 false로 처리하므로 표기 부재와 디코딩 실패를 이번 raw만으로 완전히 분리할 수 없다. 이 관측 한계를 제품 문제로 바꾸지 않는다.

추가 실측이나 gate 완화는 하지 않았다. 실행 후에는 B render PID·시작 시각을 gate 전에 기록하도록 하고 로그 읽기 IOException을 원인으로 보존하도록 보완했다. 명시적 경합 opt-in과 첫 실패 후 fixture 초기화 전 SKIP 검사도 추가했다. 이 보완은 컴파일·단위만 확인했으며 실제 재실행은 0회다. 다음 착수 전에는 raw 바이트 보존과 진행 표기 부재·인코딩 실패·자연 종료를 분리하고, 실제 Cycles 진행을 식별할 수 있는 좁은 관측 방식을 먼저 합의해야 한다. 단순히 더 큰 씬이나 무한 대기를 사용하거나 stdout 검사를 제거해 성공으로 처리하지 않는다.

## 자원과 안전

- 새 PostgreSQL 17 컨테이너: 1 CPU/512MiB, tmpfs 192MiB. SeaweedFS 4.55: 1 CPU/768MiB, tmpfs 256MiB+16MiB. 고유 loopback 포트·버킷·임시 자격 사용, 명명 볼륨 생성 없음.
- Windows Job Object 3GiB와 CPU affinity, 서버 JVM 512MiB·Worker 각각 256MiB. 최대 900초 계획에서 실제 총 **154.625초** 사용.
- 동일 Scene 256×256 PNG / Cycles CPU 1 thread / 1024 samples. 기존 정상 fixture 24×20/1 sample은 그대로이며 경합 opt-in에만 적용한다. empty Scene에 cube/camera/light를 명시해 외부 brush 참조를 방지한다.
- 운영 기본 Lease 60초/offline 60초/감지 5초 유지. Worker Heartbeat 1초/claim 200ms는 기존 TEST 하네스 설정이며 운영 기본 변경이 아니다.
- 실행 전 C 약22.1GB/E 약463.6GB/RAM 약40.7GiB 확인. 기존 실행 컨테이너 0, 기존 종료 컨테이너·볼륨 보존.
- 새 컨테이너 2개·임시 자격 파일·Windows Job을 회수했다. private Worker/Blender 로그와 원시 observed는 새 run 루트에 보존하며 커밋하지 않는다. 공개 자료에는 URL·secret·credential·개인 절대 경로를 넣지 않는다.
- 권한·version DELETE 공격 요청 0, GC/Multipart/대형 전송 없음. HTTP_DISK/PULL 및 S3 TEST OFF 기본값 변경 없음.

## 검증 결과

Java 단위 고유 **59 PASS**: 서버 27건(새 proxy 1·읽기 원인 보존 1, 기존 후보·finalizer·종료 안전·증거 25), Worker 32건(기존 S3/HTTP 복구·Heartbeat·slot). Python runner 안전 테스트 **2 PASS**. 실제 PG/S3/Worker/Blender 통합은 **1 FAIL / 1 SKIP**다. 단위의 후보 replay·잘못된 secret/입력·회차·취소 및 stop 상태 검증을 실제 두 Worker 경합 성공으로 취급하지 않는다.

```powershell
./gradlew.bat :server:test --tests '*ResultCandidateServiceTest' --tests '*ResultCandidateHttpTest' --tests '*ResultTransferFinalizeServiceTest' --tests '*ResultTransferFinalizeHttpTest' --tests '*CandidateRaceProxyTest' --tests '*WorkerRestartSafetyTest' --tests '*WorkerS3EvidenceTest' :worker:test --tests '*WorkerHeartbeatTest' --tests '*WorkerExecutionSlotTest' --tests '*S3SubmissionRecoveryTest' --tests '*SubmissionRecoveryTest' --no-daemon
python -m unittest discover -s scripts -p 'test_verify_worker_s3.py'
```

실제 재현은 `:worker:installDist` 후 `BLENDER_EXECUTABLE`, 새 `WORKER_S3_RUN`, `TEST_WORKER_CANDIDATE_RACE=true`를 지정해 `python scripts/verify_worker_s3.py`로 선택한다. 기존 `WORKER_S3_RESTART_TEST`와 함께 설정하지 않는다. 재실행 승인이 없는 상태에서 이 문서만 보고 추가 실행하지 않는다.

CANDIDATE S3 실제 채택, B의 제품 stop/ack/slot 반환, A의 ALREADY_COMPLETED, 다른 후보 경쟁, 취소·삭제 pending-stop 실제 경합, Reader 해시 비교는 모두 **BLOCKED 또는 NOT TESTED**다. 이 PR은 검증 준비와 실패 근거이며 운영 활성화 근거가 아니다.
