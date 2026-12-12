# W-SENSOR-0 기존 bootstrap owner P의 소스 근거 판정

기준 source/PR HEAD `9373d7137f8df37a0d09acac8d98cd42fc040d19`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. **판정: 요구를 충족하는 기존 proven P는 없음(기존 소스·문서에서 입증되지 않음). ADOPTED=NONE, Native first1 NO-GO.** 호스트에 실제 P가 전혀 없다는 환경 탐색 결과가 아니다. 이번에는 source-only로 그 존재를 입증할 수 없다는 뜻이다.

## 1. 증거 수준과 조사 경계

아래 파일·라인은 [고정 source](https://github.com/taejeongH/render-grid/tree/9373d7137f8df37a0d09acac8d98cd42fc040d19) 기준이다. ACTUAL은 제품/배포 소스에 구현된 경로라는 뜻이며, 현재 host에서 기동·권한·OS containment가 검증됐다는 뜻이 아니다. TEST_ONLY는 비활성 후보/계약·fixture, DOC_ONLY는 문서상 실행 지침·과거 근거, NOT_VERIFIED는 실제 OS/배포 증거가 없는 가정이다. Spring 의존성 플랫폼 사용과 독립 Worker의 main 진입점을 혼동하지 않는다.

| 소스·함수·라인 / 수준 | (1) 실제 재사용 가능한 경로 | (2) 생성 전 containment·신뢰 변경 필요 | (3) 현재 없는 owner/boundary 증거 | (4) source-only로 확인 불가한 host 가정 / 사망·D120 |
| --- | --- | --- | --- | --- |
| `worker/build.gradle.kts:1–13`; `WorkerApplication.java:21–50,57–81,108–116` / ACTUAL | Java21 application main, 환경 설정·workspace·서버 등록·heartbeat·실행 slot, 기동 시 복구 후 claim. Spring 서버 안에 있는 M이 아님 | M 실행용 native pre-start launcher와 별도 admission을 추가해야 함. 기존 API token/등록은 Windows 프로세스 권한·image attestation이 아님 | M/T graph·handle lease·M 사망 receiver로 연결된 경로 없음 | 실제 JVM/계정/parent·outer Job·service 기동 여부 NOT_VERIFIED. Worker 사망 시 이 main의 실행/복구도 멈춤 |
| `BlenderExecution.java:113–140` `run` / ACTUAL | 서버 start 승인→실행파일 확인→command→launch 의도 기록→`ProcessBuilder.start()`→PID 기록→`waitFor()` | 현재 Windows suspended/Job-list 생성 단계 없음. start 뒤 자원을 옮기는 경로를 pre-birth containment로 쓸 수 없음 | 생성 결과와 PID 기록 사이 중단을 채울 exact native custody·M admission 없음 | 실제 생성 성공/OS 권한·배포 실행은 이번 미확인. waitFor는 이 지점에 timeout이 없는 대기이며 D120 완료 증거 아님 |
| `BlenderExecutable.java:17–29`; `WorkerConfiguration.java:50–73` / ACTUAL | 명시 실행 경로 또는 PATH/PATHEXT의 존재·실행 가능성, 환경의 이름/경로/token/주기 검증 | exact source HEAD/manifest·Python/DLL/export/ABI·SID/ACL·parent/Job 검증 및 권한 인수가 추가로 필요 | 설정 검증을 독립 attestation으로 인수하는 P 없음 | 존재하는 파일 검사≠실제 image/DLL 불변·출처. 경로/이미지 TOCTOU 미해결 |
| `BlenderExecution.java:166–196,347–358` `finally/cancel` / ACTUAL | interrupt·download close, 조회한 descendants와 parent에 destroyForcibly, wait/onExit 뒤 반환 | 보호된 생성 handle·creation identity와 Job graph 기반 Windows 경계로 바꿔야 함. snapshot descendants는 출생 containment 아님 | 일반 hang/강제 termination·자손 회수·receipt까지 공통 D120 집행 owner 없음 | parent/Worker가 죽으면 finally 실행 보장 없음. 종료 대기 loop가 유한 D120 상한을 만들지 않음 |
| `WorkerExecutionSlot.java:27,109–135,142–173`; `WorkerApplication.java:34–47` / ACTUAL | 단일 실행 executor·취소 후 stopped 확인·보고, executor 종료대기10+10초, shutdown hook 최대40초 대기 | 이 제한들은 Java 협조적 lifecycle이며 native kill/Job 회수로 승격 불가 | Worker 자체 death를 독립 관측하는 프로세스/receipt owner 없음 | hook가 실행되지 않는 crash/OOM/강제 사망과 pending native를 다루는 외부 경계 NOT_VERIFIED. 숫자를 hard120 예산으로 합성하지 않음 |
| `ResultJournal.java:91–95`; `SubmissionRecovery.java:229–270,279–297` / ACTUAL | launch 전후 기록, PID+startInstant 확인, 재기동 후 종료·결과 제출, 불명/IO 실패 시 safeToClaim=false | 실행 시점부터 유지하는 Win32 handle lease와는 다른 사후 PID 조회. W-SENSOR UNKNOWN에서 이 코드를 guessed reopen/kill 허가로 재사용 금지 | 재기동을 누가 언제 보장하는지·기록 전 생성 공백·M 사망 즉시 인수와 D120 receipt 없음 | 재시작과 파일 존재 전제. PID 불명은 예외, 다른 startInstant면 다른 프로세스를 죽이지 않고 반환. handle별 onExit 최대10초는 run 전역/회수 성공 상한 아님 |
| `BlenderMemoryScope.java:19–39,43–56`; `WorkerMemoryConfiguration.java:33–40`; `BlenderExecution.java:126–130,301–303` / ACTUAL | 선택적 Linux cgroup v2의 memory.max/swap/oom 설정, shell이 cgroup 이동 후 Blender exec, cgroup.kill/populated 관측 | Windows용으로 지원되지 않음. target 프로그램 exec 전 이동을 shell 자신의 birth-time cap으로 과장할 수 없음 | Windows Job 생성·설정·creation-time association 및 관리 M 상한 경로 없음 | Linux·위임된 전용 cgroup·권한이 전제. cgroup의5초 조회 loop도 Windows/D120/receipt 증거가 아님 |
| `scripts/start_memory_isolated_worker.sh:2–17` / ACTUAL Linux 지원 script; `docker/Dockerfile:36–39` / ACTUAL 배포 정의 | worker-control cgroup에 자기 PID 이동·memory.max 설정 후 JVM 명령으로 exec. Docker image는 script를 복사하나 기본 ENTRYPOINT는 Java 직접 기동 | 운영자 위임 cgroup/명시 호출이 필요. Windows 경로 아님. shell 준비 비용과 exec 뒤 비용을 구분 | exec 후 별도 parent monitor/receipt receiver로 남지 않음. script만으로 M death 인수 불가 | 실제 opt-in 사용/host 위임 여부 미확인. 복사됐다는 이유로 현재 사용 중이라 주장하지 않음 |
| `compose.yaml:1–28,96–110`; `README.md:274–292` / ACTUAL 배포 정의 + DOC_ONLY 실행 지침 | linux/amd64·init:true·stop_grace_period60s·Java 생존 health, Windows installDist/worker.bat 수동 실행 지침 | Linux init/health/중지 유예는 Windows M pre-birth cap·강제 종료 owner가 아님. 배포 신뢰·권한·고정 이미지 인수 필요 | Windows service/상위 Job/receipt receiver가 이미 제공된다는 선언 없음 | 실제 배포/컨테이너·host parent 상태 미탐색. 생존 health나 수동 bat 지침≠M/T 종료·receipt D120 보장 |
| `g2_single_helper.py:232–247,314–328,464–483,503–509`; `g2_job_list_native.py:7–25` / TEST_ONLY | Job 생성·제한 requery, Job-list backend·custody/pin/close의 **차단된** 후보. 재사용 대상은 계약·오류 보존 개념 | G2 실행·owner 생성/dispatch gate, UNKNOWN/creator death/hang/OOM/handle backing P1과 독립 검증이 선행 | M을 생성 전 제한할 P나 M 사망 receiver로 운영 연결된 구현 없음 | source `origin=NATIVE`는 실행 증거가 아님. retained pin은120초 회수 아님. 기존 G2를 새 P의 신뢰 기점으로 순환 사용 금지 |
| `controller_self_windows.py:44–85,229–232`; `w_sensor0_caller.py:7–19,22–112,115–247` / TEST_ONLY | 동일 Journal·단일 preowner handoff·메모리 staging·save 결과 조정. 두 native gate와 MOCK_ONLY 유지 | caller는 OS process owner나 launcher가 아님. 현재 저장 결과도 storedClaimOnly·proof=false | 실행 가능한 실제 sensor native caller/P·M-to-target 수명 경로 없음 | 자기 timer/clock은 외부 owner 아님. prepare 이전 Journal 부재·snapshot 이후 secondary 미영속은 잔여 |
| `w_sensor0_filesystem.py:127–147,153–164`; `controller_os_observation.py:227,266,322` / TEST_ONLY 저장·관측 계약 | root/파일 identity·byte readback/context 대조, 최초/후속 오류·부분 관측 보존 | 운영 root issuer/ACL·same-SID writer 경계·receiver 인수·global reservation이 필요 | accept=True는 같은 프로세스의 callback. 독립 P/R의 crash/timeout 인수·power-loss proof 없음 | cleanup은 소유 final도 삭제하므로 실제 accepted receipt custody 경로로 자동 연결 금지. M 사망/host OOM 시 기록 필달 미검증 |

`worker/src/main`과 `worker/build.gradle.kts`에서 ProcessBuilder 생성과 Windows/Job/FFI 관련 경로를 대조했다. 조사한 제품 생성 경로에는 CreateProcessW suspended+Job-list, Job handle owner 또는 JNA/JNI/FFI를 통한 해당 제한 연결을 찾지 못했다. 검색 결과만으로 모든 외부 설치물이 없다고 일반화하지 않는다.

## 2. 과거 OS 근거를 P로 승격할 수 없는 이유

`docs/verification/g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json:4,17–19,134`는 PASS_JOB_BASELINE_ONLY, active1/Job memory536870912 bytes 및 controllerOutsideThisJob=true를 기록한다. 이는 과거 빈 Job의 제한·관측과 소유 close 사실이다. M/T 생성·M birth-time 상한·독립 death receiver·D120 인수 증거가 아니다. G1/PID2 및 모든 과거 suite의 결과는 보존하고 이번 source의 runtime PASS로 전이하지 않는다.

`ResultJournal.java:34–45,217–231`에는 staged file force→ATOMIC_MOVE/REPLACE_EXISTING의 제품 복구 기록이 있고 Windows directory force는 생략한다. 제품 저널의 갱신 책임과 W-SENSOR의 create-only/no-overwrite receipt는 다른 계약이다. 이 코드를 그대로 복사하면 immutable receipt 인수 정책과 충돌할 수 있다. `WorkerWorkspace.java:17–28,39–43`의 파일 잠금은 같은 작업 공간의 협조적 중복 Worker를 막는 경계이며 canonical root lease·ACL·hostile same-SID 배제 증거가 아니다. 파일/RAM/CPU/실행 주체 비용도 서로 대체되지 않는다.

## 3. 기존 Worker를 P로 승격할 때 필요한 최소 변경 — 이번 구현 금지

| 경계 | 반드시 바뀌거나 확보돼야 하는 것 | 현재 판정 |
| --- | --- | --- |
| code/launch | Windows 전용 pre-start containment·Job 설정/requery·suspended creation/Job-list·exact PI handle/creation lease와 UNKNOWN 처리. M을 launch 전에 제한해야 함 | ProcessBuilder의 실행파일만 Python으로 바꾸는 정도가 아님. 기존 post-start/사후 PID 복구로 대체 불가 |
| deploy/rights | Worker/JVM 자체의 image/runtime·권한 SID·parent/outer Job·M 생성 권한/handle·비밀/환경/소스 manifest를 인수할 실제 bootstrap owner | build mainClass·bat·token만으로 증명되지 않음. Worker 자신의 사망/기동 신뢰도 여전히 미해결 |
| lifecycle/R | Worker를 P로 두면 P+M+T 최소3 actor. P 사망/host OOM에서 target lease·late secondary·receipt 인수/보존, run 전역 clock·16MiB ledger owner 필요 | product shutdown/restart 복구는 독립 hard120 owner 아님. P/JVM CPU·commit/RSS·threads·handles·파일/수명 무료 아님 |

이 변경은 제품 Worker 책임과 검증 표면을 넓힌다. 제품 코드/배포 변경 승인을 받은 것으로 취급하지 않는다. 기존 Worker를 이미 proven P라고 이름만 바꿔 비용·bootstrap 공백을 숨길 수 없다.

## 4. 최소 방향 비교와 단일 권고

| 방향 | 현재 source 재사용 / 복잡도 | 정책 충돌·회수 가능성 판단 |
| --- | --- | --- |
| 1 기존 Worker launcher 확장 | Java lifecycle/저널 경험은 있으나 Windows birth containment·native owner·receipt가 새로 필요하고 제품 책임까지 확대 | Worker 자체 bootstrap/death도 해결 못함. JVM+M+T 비용·actor와 기존 product 동작 검증 추가. 이 좁은 센서 준비의 우선 권고 아님 |
| **2 별도 trusted parent/controller P 경계** | 제품을 수정하지 않는 좁은 M 생성 전 OS 제한·handle custody·M death 결과 인수 경계만 분리하는 **최소 구현 방향으로 권고** | 기존 P가 생긴다는 뜻 아님. P+M+T이면 최소3 actor와 추가 OS 관리 경계·권한·root/receipt/global 예산 승인이 필요. P 자신의 기동 신뢰·사망 인수와 D120 상한은 별도 남음 |
| 3 외부 제공 기존 OS parent boundary | 실제 검증된 배포물이 있다면 새 code를 줄일 수 있음 | 현재 artifact가 없으므로 설계 가정/NOT_VERIFIED. 이를 우선 구현 경로라고 간주하지 않음 |

권고2는 **구현 가능한 책임 분리 방향**이지 현재 안전성 입증 또는 정책상 구현 허용이 아니다. 기존 G2 native를 복사해 신뢰 P로 선언하거나 범용 supervisor/service를 개발하자는 승인이 아니다. P가 제공해야 할 최소 단위는 “M을 제한된 상태로 생성하기 전부터 보유하는 handle/Job·권한 lease와 M 사망 시 T/receipt 미완료 의무를 인수하는 경계”다. P도 먼저 누군가에 의해 시작돼야 하므로 검증된 신뢰 기점이 없으면 단순히 P를 하나 더 만들어 bootstrap을 해결했다고 할 수 없다. P 사망까지 무조건 같은 host가 회수·receipt를 완료한다는 보장은 생성되지 않는다.

**사용자 정책 gate 한 개:** “기존 proven P가 입증되지 않은 상태에서, 제품 Worker는 변경하지 않고 별도 P+M+T의 actor·OS 경계·권한·비용과 P 기동/사망·receiver 책임을 먼저 확정하는 범위를 추가로 승인할 것인가?” 정확한 P owner·기동 신뢰/상위 OS 경계·상한·권한·death 인수 artifact가 없으면 구현·시험은 STOP이다. 방향 동의만으로 신규 actor/Job/서비스 생성·배포나 실제 측정을 허용하지 않는다. 이번 답을 정책 채택으로 간주하지 않는다. 기존 외부 배포물이 뒤에 제공되면 그 실재 근거는 따로 검토할 수 있지만 지금 있다고 가정하지 않는다.

## 5. 제한과 보존 기록

- 시작 HEAD/base 일치, 소유 worktree clean, root agent만 활성. 동일 native 대화는 직전 요청 completed/이번 요청만 진행 중. 지정 문서·raw/evidence 여섯 SHA 일치. 과거 usageLimitExceeded failed와 별도 recovery, FAIL/PASS를 재분류하지 않음.
- 새 문서1개 외 코드·테스트·config·기존 문서/원장 변경0. suite/Python import/AST/JVM/build/Native/WinAPI/Job/G1/G2/collector/Worker/실제 receipt fixture/host probe0. 일반 source/Git/hash 읽기와 문서 commit만 수행한다. 최종 문서 SHA/PR HEAD는 완료 보고에 별도 기록한다.
- 직전 D1/D2 문서 `45a2310f7161cbd4a3f8f462fdf17642cd4a8bd401ba83ec2880e0c31daa68e6`, 정책 결정 문서 `8eb1c09998d7d729b82ed08437474dadc09c61b8f420092a90810e042768e555` 불변.
- pure33 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` / evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`, previous FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` / evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 원형 보존.
- D1 스코프 변경 방향·host outage 제외도 **미채택**, hard120(normal100+cleanup20/T0 reset0)과 일반 hang/OOM/native 미반환의 종료·회수·receipt 의무는 미입증. D2 M+T/Job1 NOT ADOPTED, 현 self Python1/child0/Job0·신규 actor 금지 유지. active1/Job commit512MiB/CPU affinity1, attempt1/retry0, 센서 direct3+7≤10, global logical/read16MiB, freshness30/handshake5(if applicable) 불변. PJ-256/768MiB 미채택.
- opaque backing NOT_VERIFIED/P1·반복 조사 종료, 두 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED, caller MOCK_ONLY/canProceed=false/stop=true, all proof=false/complete=false/NOT_ADMITTED/threadCount unsupported 유지. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합. ADOPTED=NONE/Native NO-GO, 실행·정책 채택·ready/merge/close/자동 후속 착수0. 사용자 리뷰 대기.
