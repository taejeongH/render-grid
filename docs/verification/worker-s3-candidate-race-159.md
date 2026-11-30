# 두 실제 Worker의 S3 후보 채택과 제품 중단 경합 검증 (#159)

## 최신 후속 결과: 두 정상 경합 시나리오 PASS

사용자가 PR #169의 최소 gate 보완과 실제 재검증을 승인한 뒤, 같은 브랜치에서 2026-11-30 후속 run `d863a98779064d4d920dca14a12e63eb`을 한 번 실행했다. **SOURCE_FIRST와 SUCCESSOR_FIRST 각 1건이 실제 PASS**다. 최초 `e169…`의 하네스 FAIL/후속 SKIP와 원시 JSON은 그대로 보존한다. 두 실행을 합쳐 최초 실패가 없었던 것처럼 집계하지 않는다. 제품 코드 변경은 없다.

후속 [공개 증거](worker-s3-candidate-race-159-followup-evidence.json)는 실제 raw observed/resource receipt의 별도 해시와 원본 필드를 보존한다. 이번 run은 222.000초, 두 run 합계는 376.625초다. 추가 반복·권한 공격·버전 삭제·새 정책은 없다.

### 보완한 관측 gate

`Sample ` 로그 문구와 디코딩에 대한 의존성을 제거했다. A 재연결 직전에 다음 조건을 함께 재검사했다.

1. A의 실제 렌더 PID가 종료됐고 서버 물리 종료 기록이 존재한다. 저널은 PENDING이며 기존 파일 SHA와 원래 EXPIRED Lease가 유지된다.
2. B Attempt는 RUNNING이고 started_at이 존재한다. finished_at과 execution_stopped_at은 없다.
3. B 저널은 RENDERING이며 저장된 PID·시작 시각·Attempt ID와 실제 살아 있는 프로세스의 시작 시각이 일치한다.
4. B execution.json, terminal Task, 확정 Output이 아직 없다.

이 gate는 **서버·저널·OS가 함께 가리키는 활성 렌더 프로세스 구간**이며 Cycles 내부의 모든 샘플 계산을 증명하지 않는다. 여러 관측은 비원자적이다. 이후 B가 자연 완료되면 SOURCE_FIRST를 성공으로 취급하지 않도록 채택 후에도 PID 생존, 제품 cancel 명령, 인터럽트 보고와 실제 종료를 따로 검사했다. 렌더를 멈추거나 stop 보고를 합성하지 않았다.

단위 양성 1건은 stdout 없이도 충분한 상태를 인정한다. 음성 9건은 잘못된 status/시작 부재/완료 시각/물리 종료/저널 phase/PID identity/결과 파일/terminal Task/기존 Output을 각각 거부한다. 원래 부하 256×256·1024 samples·1 thread는 B가 채택 및 Heartbeat STOP 전에 자연 완료되지 않는 소규모 구간 확보용으로 유지했으며 증가시키지 않았다. fixture 생성 스크립트 SHA는 최초와 같은 `2f117cd36d0cdd534250e92a4c77b96c53516f9b1a10d5c160b56b0862d37289`다. 두 새 blend는 각각 87,783바이트이고 바이트 SHA는 별도 증거에 있다.

### SOURCE_FIRST: 이전 결과 채택 후 실제 제품 stop

아래 시각은 모두 **UTC**이며 DB 시각과 gateway 수신 시각을 같은 정밀도로 취급하지 않는다.

| 사건 | 실제 관측 |
|---|---|
| A | Worker 1 / JVM 33692 / Blender 33060. 07:37:09.426에 서버 물리 종료 기록 |
| A Lease | 07:38:09.010329 만료. 07:38:11.0336259에 EXPIRED 관측 |
| B | Worker 2 / JVM 33348 / Blender 5640, 시작 07:38:23.234. A 재연결 전 모든 active gate 충족 |
| A 재연결 | 07:38:23.6363192 |
| 자동 복구 | stopped 204 → check 200 → CANDIDATE transfer issue 200 → verify 200 → adopt 200 |
| 요청만 기록된 상태 | 07:38:27.927 B stop_requested_at, stop_confirmed_at/execution_stopped_at은 null. B PID는 여전히 생존 |
| 제품의 실제 중단 | Heartbeat cancel 응답 1건, EXECUTION_INTERRUPTED 실행 보고 요청 1건, B 렌더 PID 종료 |
| 실제 종료 기록 | 07:38:28.564 stop_confirmed_at=execution_stopped_at, stopped 204 및 cancelled ack 204 |
| 최종 | B 슬롯1/IDLE, Task COMPLETED/current_attempt=2, Output 하나/attempt=1/CANDIDATE VERIFIED, A EXPIRED·원래 Lease 유지 |

B 실행 보고 응답은 409였다. 권한 회수 뒤의 일반 실행 보고 API가 거부된 것으로 소스 계약과 부합하지만 **런타임 오류 코드는 별도 수집하지 않았다**. 이를 stopped 204·cancelled ack 204와 혼동하지 않는다. 인터럽트 보고는 서버가 저장했다는 뜻이 아니라 실제 Worker가 전송한 요청 내용의 안전한 분류다. 해당 응답 거부에도 별도 물리 종료/ack 계약으로 확인이 완료됐다. 하네스가 B를 kill하기 전에 위 상태와 슬롯1을 관측했다.

확정 exact version은 `67133d6874244b117ea0d26418ba679b`, Reader HTTP 200 SHA는 `392ffcfb96f9b76b7d4110235d816f54de3796f9d3d6ea129e965cc63a192183`다. A 원본과 일치했다. 같은 후보 check 재요청은 ACCEPTED였고 비교한 Output/Task/Job/transfer identity·시각이 변하지 않았다. 별도 다른 후보나 두 adopt 요청의 동시 실행까지 검증한 것은 아니다.

### SUCCESSOR_FIRST: 이미 완료된 정상 결과 우선

A Worker 3/JVM 33660/Blender 17228의 결과와 물리 종료를 보존하고 실제 Lease 만료를 기다렸다. B Worker 4/JVM 33736/Attempt 4가 NORMAL 결과를 먼저 확정한 뒤 A를 재연결했다. A는 자동 check에서 ALREADY_COMPLETED로 로컬 결과를 정리했고, 명시적 check replay도 ALREADY_COMPLETED였다. A의 CANDIDATE 전송을 새로 만들지 않았다.

Output은 하나/attempt=4/current_attempt=4, exact version `67133d5326fac0dad6eb05fef0184ef6`을 유지했다. Reader HTTP 200 SHA는 `da775d02b8629fe65b689ea76fb2e48bdf921de9eaa62149ef0b90ddb2b31e08`이며 비교한 Output ID/version/hash/createdAt, Task updatedAt, 결과 Attempt finishedAt, Job finishedAt, transfer rowVersion이 불변이었다. 모든 DB 컬럼의 무변경을 증명한 것은 아니다. B의 렌더 PID는 이 시나리오에서 별도 공개 필드로 수집하지 않았다. B의 실행·정상 보고와 실제 출력은 Worker 경로로 생성됐다.

### 후속 검증 종류·정리·남은 한계

- 실제 PG17·SeaweedFS4.55·WorkerApplication·Blender, 기본 Lease60초/offline60초/감지5초를 사용했다. Project/Job/PENDING 초기 입력만 SQL fixture이며 이후 시각·상태·current Attempt를 주입하지 않았다.
- source 통신 격리와 B Heartbeat 보류/재개는 실제 loopback HTTP proxy다. A OS 재시작, OS crash나 실제 네트워크 장비 장애를 재현하지 않는다. 자격·stop 판단은 제품 API 그대로이며 secrets/URL은 기록하지 않았다.
- API gateway의 phase·응답 status·시각은 실제 관측했다. 직접 S3 PUT과 version-specific HEAD의 raw HTTP status는 별도 proxy 계측하지 않았다. 실제 Worker의 정확한 version 저장/검증 흐름, CANDIDATE VERIFIED DB 증거와 Reader 해시로 결과를 확인했다.
- 두 case 모두 소유권 인증된 최종 처분 후 A/B receipt 목록이 비었고, 완료된 Task의 Output은 하나였다. 로컬 두 파일의 전원 장애 원자성이나 동시 writer를 증명한 결과는 아니다.
- Java 고유 68 PASS(서버36건은 이번 최종 실행, Worker32건은 제품 변경이 없어 이전 관련 통과 결과를 Gradle UP-TO-DATE로 재사용), Python2 PASS. 후속 실제 2 PASS/0 FAIL/0 SKIP. 최초 실제 1 FAIL/1 SKIP는 별도다.
- 새 PG/S3 컨테이너2개·자격 파일·Windows Job을 회수했다. 동일900초/3GiB/CPU·tmpfs 상한을 유지했다. 기존 종료 컨테이너·볼륨·다른 Draft/루트 main은 변경하지 않았다. 권한/version DELETE 공격 요청0.
- wrong secret/round/fingerprint, 취소·삭제, 다른 후보 경쟁은 기존 관련 단위 회귀와 이번 실제 결과를 구분한다. 실제 동시 취소·삭제 pending-stop, 두 후보 동시 adopt, finalizer commit unknown, 대형 EXR·Multipart·GC·운영 권한/보존 검증은 남아 있다.

## 최초 실행 기록: e169…의 실패 판정 보존

아래는 gate 보완 이전의 기록이다. 당시 FAIL/BLOCKED/SKIP 판정과 연결된 원시 증거는 변경하지 않았다.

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
