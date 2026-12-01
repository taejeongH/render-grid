# 같은 Task의 두 과거 S3 후보 동시 채택 검증 (#159)

## 후속 결론: 제한된 실제 경합 PASS

사용자 승인 후 짧은 새 UUID 소유 루트와 렌더 직전 경로 검사를 추가하고 **한 번만** 다시 실행했다. 실제 PostgreSQL17·SeaweedFS4.55·WorkerApplication 3개·Blender5.2에서 A/B 두 과거 후보의 동시 adopt와 C의 제품 stop을 확인했다. 실제 통합 **1 PASS / 0 FAIL / 0 SKIP**, 245.891초다. 아래 최초 실패와 원시 증거는 그대로 보존한다. [후속 evidence](worker-s3-competing-candidates-159-followup-evidence.json)에 raw SHA와 코드 해시가 있다.

제품 코드·DB 스키마·Lease/재시도/복구 정책은 변경하지 않았다. 기본 HTTP_DISK/PULL, S3 TEST opt-in OFF를 유지했다. 초기 Project/Job/PENDING Task만 SQL fixture이며 이후 상태·시각·Lease/current_attempt를 조작하지 않았다.

### 최소 하네스 수정

- `WORKER_S3_RUN_ROOT`는 정확한 새 `worker-s3-{UUID}` leaf, 기존 부모, 절대 경로, 미존재·symlink/경로 순회 검사를 요구한다. 기존 파일 이동이나 OS LongPaths 설정 변경은 없다.
- A/B/C의 실제 `/start` 요청을 서버 전달 전에 단발 gate로 멈추고 추출된 blend의 존재·정규 파일·읽기·실제 open·SHA·소유 루트·경로 길이를 검사한다. 260자 이상은 TEST 하네스에서 보수적으로 차단한다. cleanup/timeout에서는 실행 허가를 주지 않는다.
- 렌더 입력 경로는 A210/B210/C214자였고 모두 직접 읽기에 성공했다. 세 blend는87,822바이트, SHA `7d0ca64cdfbcd4e505838cdf97e9089fe4c1c464c8392b9418c19fba18eb0011`로 같았다. fixture 생성 script SHA와 256×256/CPU1thread/time_limit12 설정은 최초 실행과 같다. 새 저장 시 생성된 blend 바이트는 최초 파일과 다르다.
- source의 실제 종료·PENDING 결과·SHA·EXPIRED Lease를 공동 release 직전에 다시 검사한다. C의 DB RUNNING/started, 저널 RENDERING, 같은 PID/startInstant 생존, 완료 결과·terminal 부재도 재검사한다. 이는 매 순간 CPU 계산 중임을 증명하지는 않는다.

짧은 경로에서 성공했지만 최초263자 실패를 동일 바이트의 통제된 장단 경로 비교로 재현하지는 않았다. **경로 길이는 여전히 유력한 원인 가설**이며 Windows 전체의 한계를 확정하지 않는다.

### 실제 타임라인과 DB 경합

모든 시각은 **UTC, 2026-12-01**이다.

| 항목 | 실제 관측 |
|---|---|
| run | `a5830726e66f4510af62d7d6337a9b46` |
| A | Worker1/JVM31580/Attempt1/Blender29868, 실제 종료·physical stop05:43:27.999, 기본 Lease 만료05:44:27.914131 후 EXPIRED |
| B | Worker2/JVM25924/Attempt2/Blender31560, 실제 종료·physical stop05:44:58.352, 기본 Lease 만료05:45:58.091711 후 EXPIRED |
| C | Worker3/JVM4556/Attempt3/Blender12568, 실제 시작05:46:22.093, release 전 같은 PID 생존 |
| HTTP gate | A05:46:24.9984319, B05:46:25.0844795 도착, 공동 release05:46:25.0999326 |
| 실제 PG | A backend82가 실제 Project FOR UPDATE를 보유, B83이 Lock/transactionid에서 `blocking_pids={82}`로 대기 |
| 채택 | A ACCEPTED / B ALREADY_COMPLETED. Output1개·sourceAttempt1·currentAttempt3·Task/Job COMPLETED |
| C 제품 stop | stop_requested05:46:25.127에는 PID 생존/stop_confirmed null. 이후 heartbeat 취소 전달, PID 종료, stop_confirmed/execution_stopped05:46:28.567, slot1/IDLE |

TEST Repository wrapper가 첫 실제 Project Lock 획득 직후 유한 보류해 두 요청을 충돌시켰다. 실제 JPA/JDBC TX와 PG blocking을 관측했으므로 단순 순차 replay가 아니다. 다만 **하네스가 유도한 경합**이며 자연 발생 빈도·성능·무작위 모든 실행 순서를 검증한 것은 아니다. SQL/Project→Job 잠금 순서/정책은 그대로다.

### 결과 바이트·멱등성·중단의 구분

- 승자 exact version `6712f4f149f01c8b334c0841ed16e1c0`, SHA `0904a13692d1e353d95c6522867083d6e1f424ab4a0dabf28263865e86660dfd`. 패자 exact version `6712f4f1231a6ec1e8dc8469c26a7ee7`, SHA `d0b0b0bffdeb7066221309bd01242858796b42aa668159ebf5db9fb6de40ddfc`.
- 두 exact-version GET은 각 원본 SHA와 일치했고 Reader HTTP200은 승자 SHA였다. latest 추측은 없다. A/B Lease는 EXPIRED 그대로이고 currentAttempt3을 복원하지 않았다.
- 승자·패자 동일 transfer/version의 명시적 진단 replay는 각각 HTTP200 ACCEPTED/ALREADY_COMPLETED. Output identity/version/createdAt, Task.updatedAt, Attempt.finishedAt, Job.finishedAt, transfer rowVersion/updatedAt 불변을 검사했다. 진단 replay와 Worker 자동 재시도를 구분한다.
- 두 transfer는 모두 **VERIFIED/rowVersion1**로 남았고 HELD 행0이었다. 패자 객체 보존을 확인했지만 자동 HELD 전이나 GC 구현을 주장하지 않는다. 임시 컨테이너 회수 전의 보존 관측이다.
- C gateway는 실행 report409, physicalStopped204, cancelledAck204였다. 409의 runtime errorCode는 기록하지 않아 추측하지 않는다. report 거부와 제품 heartbeat→실 PID 종료→stopped/ack/slot 반환을 별도 증거로 구분한다. cleanup kill을 제품 stop 성공으로 세지 않았다. 이미 물리 종료된 B의 즉시 stop 확인도 C의 실제 프로세스 중단과 다르다.

### 검증·안전·남은 범위

후속 관련 Java 단위/HTTP 대역 **39 PASS**, Python 안전 **4 PASS**, 컴파일 성공. 실제 PG/S3/3Worker/Blender **1 PASS**다. 최초 실제1 FAIL은 별도로 유지하며 두 실행을 합쳐 성공으로 바꾸지 않는다. 기존 Worker 제품 코드 회귀 근거는 재사용하고 불필요한 전체 실험을 반복하지 않았다.

후속 실행은 기존900초/Windows Job3GiB·CPU affinity/서버512MiB·Worker각256MiB·PG512MiB·S3768MiB 상한에서245.891초였다. 자기 컨테이너2개 회수, 임시 credentials 제거, Windows Job 종료, cleanup 오류0을 receipt로 확인했다. 원시 민감 로그·저널은 자기 run에 보존하고 공개 evidence에는 secret·서명 URL·개인 절대 경로를 넣지 않았다. 기존 자원/과거 raw는 변경하지 않았다.

권한·version DELETE 공격은 기존 BLOCKED/요청0, 객체 DELETE/GC0이다. Multipart/큰 EXR/무작위 스트레스/두 후보와 취소삭제의 추가 동시 경합/실제 JDBC commit unknown·전원 장애/운영 권한·보존 정책은 미검증이다. 이번 성공은 B 운영 활성화나 스토리지 보존 gate 완료를 의미하지 않는다.

## 최초 실패 기록 (변경하지 않은 근거)


## 최초 실행 결론 (이력 보존)

**실제 단일 검증은 FAIL이며 동시 adopt/TX 경합 목표는 BLOCKED다.** 실제 A/B의 완료 결과와 물리 중단·기본 Lease 만료, 서로 다른 두 S3 CANDIDATE의 VERIFIED·SERVER_VERIFIED 영수증, 두 adopt 요청의 공유 pre-TX gate 도착 검사까지 진행했다. 이후 C 활성 상태 재검사가 실패해 **공동 release·실제 adopt TX·winner/loser 확정·C 제품 stop을 실행하지 않았다.**

C의 실제 Blender는 정상 완료가 아니라 `RENDER_ERROR`, exit20으로 입력 파일을 읽지 못했다. 파일은 실행 후 존재했고 A257/B259/C263자의 경로 차이를 확인했다. 경로 길이 제약 가설을 강하게 시사하지만 짧은 경로로 재실행하지 않았으므로 원인을 완전히 분리했다고 주장하지 않는다. 더 오래 렌더하거나 Sample 로그를 기다리는 해결책이 아니다.

기준 main은 `9d27f215d45e460999d983e9d4d47128798757bd`다. 제품 코드/스키마/정책 변경0, 실제 실행1회·235.328초, 추가 반복0이다. 이전 #169/#170의 성공·실패·raw는 변경하지 않았다. [허용 필드 evidence](worker-s3-competing-candidates-159-evidence.json)는 실제 raw 해시와 사후 파일 진단을 구분한다.

## 합법적인 두 과거 후보의 생성

`Task.fail`은 retryCount<3일 때 다음 자동 시도를 허용한다. `WorkerDetectionService.detectAttempt`가 기본 Lease를 실제로 만료시키며 `TaskRetryPolicy.availableAt`의 첫10~12초/둘째20~24초 대기를 적용한다. 수동 retry를 호출하거나 회차·시각·current Attempt를 DB에서 바꾸지 않았다.

1. A Worker가 실제 Blender 결과 PNG를 만들고 PENDING 저널에 보관했다. 실제 렌더 PID 종료와 서버 physical stop이 확인된 뒤 proxy가 첫 check에서 통신을 격리했다.
2. 기본60초 Lease가 만료돼 A가 EXPIRED, Task retry_count1/PENDING이 됐다.
3. B Worker가 실제 재할당·렌더·physical stop을 거친 뒤 같은 방식으로 격리됐다. 실제60초 만료 뒤 retry_count2/PENDING이었다.
4. C가 세 번째 Attempt를 받았다. 동일 Task/round1/fingerprint, 서로 다른 A/B recovery secret을 검사했다. secret 원문은 로그나 evidence에 남기지 않았다.

초기 Project/Job/PENDING Task만 SQL fixture다. 그 뒤 Worker 등록·할당·시작·Blender·실시간 Lease 경과·재시도·전송·검증은 실제 경로다. source WorkerApplication을 종료·재시작한 실험은 아니며 소유 proxy의 통신 격리/복귀로 복구 세대를 만들었다.

## 동시성 하네스의 의미와 한계

- `CompetingAdoptionGate`는 A/B의 실제 adopt HTTP 요청을 모두 backend **이전**에 모은다. 같은 source의 중복 요청은 두 번째 source로 세지 않는다. 한 release 신호로 기다리는 요청을 해제하며, source 하나가 오지 않거나 cleanup하면 전달 허가 없이 종료한다.
- `CandidateRaceProxy`는 그 요청에 TEST actor 식별자만 덧붙인다. 복구 인증·secret·도메인 판단을 대체하지 않는다. 기존 다른 검증의 기본 proxy 경로는 유지한다.
- TEST profile/명시 mode에서만 Repository wrapper를 만든다. `CompetingAdoptionProbe`는 실제 `ProjectRepository.findByIdForUpdate`를 그대로 실행한 **직후** 첫 TX만 최대5초 보류하도록 설계했다. SQL·Lock 순서·자격·결과 선택 정책은 바꾸지 않는다.
- 두 actor의 TX backend PID와 `pg_stat_activity/pg_blocking_pids`를 연결해야 실제 DB Lock 대기를 확인했다고 판정한다. 동시 HTTP 요청과 실제 TX Lock 경합은 별도다.
- 이번 실제 실행은 C gate에서 먼저 중단돼 Repository probe를 arm하지 않았다. wrapper 생성과 순수 단위는 확인했지만 **실제 Project Lock 보류/PG blocking 관측은 미실행**이다.

순수 단위는 두 서로 다른 source의 도착, 중복 source 구분, backend0 상태에서 공동 release, 누락 source cleanup, probe 두 진입/실호출 유지/cleanup/5초 timeout을 검증한다. probe 단위의 backend PID와 Lock은 대역이며 실제 PG 경합의 증거가 아니다.

## 실제 관측

모든 시각은 **UTC, 2026-11-30**이다. DB와 proxy/프로세스 시각의 정밀도를 혼합해 평가하지 않는다.

| 항목 | 관측 |
|---|---|
| run | `6e2ac0cb0e204df38d9717972a3ebc49` |
| A | Worker1/JVM22908/Attempt1/Blender34164. 실제 종료·서버 physical stop14:55:58.606, Lease14:56:57.854999 후 EXPIRED 관측 |
| B | Worker2/JVM31300/Attempt2/Blender35156. 실제 종료·서버 physical stop14:57:26.058, Lease14:58:26.041741 후 EXPIRED 관측 |
| 입력과 재시도 | A/B round1·동일 fingerprint. 서로 다른 secret 검사 통과, 실제 retry_count2 |
| C | Worker3/JVM2052/Attempt3/Blender34976, 시작14:58:52.312. 최초 active gate는 충족 |
| A S3 흐름 | check200 → issue200 → verify200, SERVER_VERIFIED/version `6713255f7027062cde6a9a0d9a884d63` |
| B S3 흐름 | check200 → issue200 → verify200, SERVER_VERIFIED/version `6713255f3355fb56e3d72cb534f8132d` |
| 공유 gate | 두 고유 adopt 요청 도착 assertion을 통과한 뒤 C gate를 재검사. 정확한 도착 시각 snapshot은 release 이후 기록하도록 작성돼 이번 raw에는 없음 |
| 차단 지점 | C sameLiveProcess=false/executionResult=true. release 전 검사에서 FAIL |
| 마지막 DB | Job/Task RUNNING·current_attempt=3·retry_count2, A/B EXPIRED, C RUNNING, Output0, CANDIDATE transfer2개 VERIFIED/rowVersion1 |

두 source의 SHA가 달라도 같은 입력에서 얻은 유효 결과일 수 있다. time-limit 기반 렌더는 완료한 샘플 수가 같다는 보장이 없으며 서로 다른 결과 중 첫 확정을 고르는 기능을 검증하려는 입력이다. 이번에는 winner를 고르지 않았다.

A/B 결과·version 영수증은 로컬에 각각 PENDING/SERVER_VERIFIED/held=false로 남았다. DB도 VERIFIED였다. 이를 임의로 HELD로 바꾸거나 제출 성공으로 정리하지 않았다. 정확한 객체의 사후 GET·Reader hash·loser byte preservation은 이번 실행에서 하지 못했다. S3 DELETE/GC 호출은0이며, disposable 컨테이너 회수는 제품 객체 삭제와 별개인 검증 자원 정리다.

## C 실패 원인 분리

자기 run 루트의 C `execution.json`/`report.json`을 최소 필드로만 읽었다.

- local failureReason=`RENDER_ERROR`, exitCode=20, durationMillis=3769.
- 오류는 `Error: Cannot read file "<PRIVATE_PATH>": No such file or directory`다. 원문 개인 절대 경로는 공개하지 않았다.
- C의 `main.blend`는 사후에도 존재하고 자기 run 루트 안에 있었다. 크기는87,830바이트다.
- 동일 파일의 세 복사본 SHA는 모두 `502c82c2e336e8f2898865a3f035db0654cbeb4f17dadd5c5544c74ae95987fa`다. 성공한 A 경로257자, B259자, 실패 C263자였다.
- DB의 C failure_reason/execution_stopped_at은 마지막 snapshot에서 아직 null이었다. local 파일 진단을 나중에 DB가 확정한 실패라고 바꿔 쓰지 않는다.

현재 근거는 **입력 로딩 실패를 확정**하며 Windows/Blender 경로 길이 경계가 유력하다. 짧은 경로에서 같은 바이트를 읽는 추가 Blender 실행은 승인된 단일 run을 넘기므로 하지 않았다. 일시적 파일 접근/특정 OS 경로 처리를 완전히 배제한 재현으로 포장하지 않는다. 제품 정책을 완화하거나 Worker render script에 긴 경로 우회·stop 위조를 추가하지 않았다.

현재 코드의 새 실험 루트가 너무 깊어지는 문제가 확인됐으므로 다음 최소안은 **새 소유 UUID의 짧은 전용 run root**와 실행 전 실제 생성 경로 길이 진단이다. 기존 파일을 옮기거나 OS 설정/drive mapping을 바꾸는 안이 아니다. 별도 승인 후 같은 fixture·같은 정책으로 재실행해야 한다. 대안으로 C가 없는 두 후보 TX 경쟁을 먼저 분리할 수 있지만 이는 active successor stop 목표를 축소하므로 별도 결정이 필요하다. 렌더 부하/시간을 더 늘리는 안은 이번 입력 로딩 실패의 해결책이 아니다.

## 환경·예산·보존

- 새 PG17:1CPU/512MiB/tmpfs192MiB, SeaweedFS4.55:1CPU/768MiB/tmpfs256+16MiB. loopback 고유 포트·버킷·임시 자격만 사용했다. 기존 Docker/volume/DB에 손대지 않았다.
- main WindowsScope Job3GiB·CPU affinity, 서버JVM512MiB/각 Worker256MiB, 전체900초 상한. 실제235.328초, 신규 컨테이너2개·자격 파일·Windows Job 회수 성공이다.
- 실행 전 C약22.85GB/E약463.57GB/RAM약36GiB, 기존 running0을 확인했다. 전체 OS/Docker VM 물리 메모리를 모두 이 quota로 묶었다는 의미는 아니다.
- 세 Worker 모두 같은 empty Scene·256×256 PNG·CPU1thread. 이 mode만 adaptive OFF/1,000,000 samples/Blender `time_limit=12`초의 유한 입력을 사용했다. 잠자기·프로세스 suspend는 없다. A/B는 실제 약15초의 전체 Worker 렌더 실행을 보고했고 C는 로딩 실패했다. 12초는 Cycles 렌더 예산이며 프로세스 기동/로딩까지 포함한 전체 시간이 아니다.
- 생성 script SHA는 `09c5d2df7ab05517fdcf2f7b953b9b4331cac98202060be303c132c4257c23d4`다. 이전1024samples fixture와의 차이를 별도 기록했으며, 기존 mode는 그대로다.
- source Lease60초·기본 재시도/스케줄링·HTTP_DISK/PULL/S3 TEST OFF를 유지했다. Heartbeat1초/claim200ms는 기존 TEST 설정이다. source의 최종 만료 Lease를 기준으로 비교하도록 하여 격리 전 정상 Heartbeat 연장을 권한 부활로 오인하지 않는다.
- 원시 private 로그/저널은 새 run에 보존했다. 공개 JSON은 credential·secret·signed URL·개인 경로 원문을 포함하지 않는다. 기존 #169/#170 evidence Git blob은 변경하지 않았다. 제한 Worker 권한·version DELETE 공격은 기존 BLOCKED를 유지해 요청0이다.

## 검증과 미실행

Java 관련 단위/HTTP 대역 **37 PASS**, Python runner 안전 **2 PASS**, 컴파일·diff 정적 검사 통과. 실제 PG/S3/3Worker/Blender **0 PASS / 1 FAIL / 0 SKIP**다. 부분 관측을 별도 시나리오 PASS 수로 부풀리지 않는다.

```powershell
./gradlew.bat :server:test --tests '*CompetingAdoptionGateTest' --tests '*CompetingAdoptionProbeTest' --tests '*CandidateRaceProxyTest' --tests '*CandidateRenderEvidenceTest' --tests '*ResultCandidateServiceTest' --tests '*ResultCandidateHttpTest' --tests '*ResultTransferFinalizeServiceTest' --tests '*ResultTransferFinalizeHttpTest' --no-daemon
python -m unittest discover -s scripts -p 'test_verify_worker_s3.py'
```

Worker 제품은 변경하지 않아 기존 main Worker 회귀 근거를 재사용했고 같은 suite를 다시 반복하지 않았다. 실제 재현은 `:worker:installDist` 후 자신의 BLENDER_EXECUTABLE·새 WORKER_S3_RUN·TEST_WORKER_COMPETING_CANDIDATES=true로 기존 `python scripts/verify_worker_s3.py`를 선택한다. source 두 Lease와 재시도 대기를 실제 경과시키므로 별도 승인 없이 다시 실행하지 않는다.

실제 공동 release, 실제 Project Lock 대기, winner/loser ACCEPTED/ALREADY_COMPLETED, replay 멱등성, C 제품 stop·slot 반환, Reader exact version hash, loser 객체 GET 보존, 실제 동시 취소/삭제·commit unknown은 **BLOCKED/NOT TESTED**다. 순수 단위·기존 단일 후보 실측을 이 목표의 성공으로 재해석하지 않는다. 새 기능 채택이나 운영 활성화 근거가 아니다.
