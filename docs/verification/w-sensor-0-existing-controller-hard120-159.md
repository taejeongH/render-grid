# W-SENSOR-0 기존 Controller 재사용과 절대 hard120초 판정

검토 source/기준 PR HEAD `64976b6b13830670dcc14140fe9db1eda36922bc`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.

**NO-GO. 절대120초 종료·자원 회수 요구를 유지하면 현재 source에서 신규 actor/Job 없이 충족하는 경로는 확인되지 않는다.** 기존 프로세스 관리 코드 자체는 있으나 W-SENSOR target을 생성 전부터 소유하는 외부 Windows Controller, deadline 강제 집행과 독립 receipt 수신 연결은 없다. 이는 현재 호스트에 어떤 프로세스도 없다는 관측이 아니다. 실행 중 프로세스/권한은 조사하지 않았으며, 문서의 trusted 가정이나 Controller 클래스 이름을 배포·소유 증거로 승격하지 않았다.

## 1. 실제 관리 코드 후보와 재사용 불가 근거

다음 파일·라인은 위 source commit의 본문과 호출 검색에서 확인했다. [소스 트리](https://github.com/taejeongH/render-grid/tree/64976b6b13830670dcc14140fe9db1eda36922bc)에 고정하며 OS 동작을 새로 검증한 것이 아니다.

| 후보/기동·소유 코드 | 실제 하는 일 | W-SENSOR hard120에 빠진 연결 |
|---|---|---|
| `server/.../worker/controller/WorkerController.java:11~31` | HTTP 등록/heartbeat/조회 Controller다. | Windows 프로세스 handle owner/watchdog가 아니다. 접속·서버 실행·권한 근거도 이번에 확보하지 않았다. |
| [`worker/.../WorkerApplication.java:21,48~62,109`](https://github.com/taejeongH/render-grid/blob/64976b6b13830670dcc14140fe9db1eda36922bc/worker/src/main/java/io/rendergrid/worker/WorkerApplication.java#L21), `WorkerExecutionSlot.java:8,26,53` | 실행 가능한 제품 Worker main과 단일 렌더 큐가 있다. BlenderExecution 또는 delivery 작업을 배정한다. heartbeat는 별도 JVM thread다. | W-SENSOR Python 시작·source/run 결합·native target handle/receipt 인수 등록은 없다. 이 JVM이 현재 실행 중인 trusted 관리자라고 입증하지 않았다. 실행하면 worker/server/network 금지와도 충돌한다. 슬롯1은 Windows active-process1 집행이 아니다. |
| [`BlenderExecution.java:122~140,166~195`](https://github.com/taejeongH/render-grid/blob/64976b6b13830670dcc14140fe9db1eda36922bc/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L122) | Blender 명령을 ProcessBuilder.start로 실행하고 Java Process를 보유한다. finally에서 descendants/destroyForcibly/waitFor/onExit를 사용한다. launch 의도/반환 후 정보를 ResultJournal에 기록한다. | 대상은 Blender Attempt이며 W-SENSOR가 아니다. PID/handle 반환 전 creator 중단 공백을 없앤다는 증거가 없다. `waitFor()`와 `onExit().get()` 일부 경로는 무기한이므로 120초 완료 증명이 아니다. 조회 가능한 descendants snapshot은 모든 탈출 자손의 원자적 소유 graph 증거도 아니다. 제품 경로를 센서용으로 바꾸는 것은 이번 승인 밖이다. |
| `WorkerMemoryConfiguration.java:19~24,34~61`, `BlenderMemoryScope.java:19~50` | 선택적 CGROUP_V2 모드, Linux/file-store 검사, 별도 worker-control 한도 검증, memory.max/cgroup.kill/populated 확인을 구현한다. command는 `/bin/sh`와 memory-launch.sh를 사용한다. | Windows 지원 경로가 아니며 기본 NONE도 존재한다. Windows Job0 self 센서에 512MiB/CPU1/active1을 집행하는 관리 주체가 아니다. cgroup의 제한된 poll도 hard OS hang·manager OOM·receipt 보장을 제공한다는 근거는 없다. |
| `SubmissionRecovery.java:280~297` | 제품 ResultJournal의 PID/startInstant를 대조하고 ProcessHandle 재조회, kill 요청 뒤 각 handle에10초 wait를 한다. | 센서의 생성 시점부터 열린 Win32 handle custody와 다르다. run 전체120초·완전 graph·관리자 사망 복구는 입증하지 않는다. 이 제품의 PID 재조회 정책을 W-SENSOR/G2의 guessed PID 금지 대신 가져오지 않는다. |
| `server/.../BlenderMetadataAnalyzer.java:61~67,118~123`, `OutputPreviewService.java:43~48,73,89~93`, `ProjectAnalysisUseService.java:147~153,175~195` | 제품 분석/미리보기의 ProcessBuilder·시간 제한 wait 및 종료·원본 사용 수명 관리가 있다. launch 후 PID/start 기록, 종료 후 원본 해제를 시도한다. | 일반적인 cancel/timeout 요청 기능은 있다. 그러나 종료 확인에 무기한 wait가 남고, Windows pre-start containment/관리자 death/센서 receipt 경로는 없다. 애플리케이션 timeout을 hard120으로 바꿔 읽을 수 없다. |
| [`scripts/g2_single_helper.py:232~239,314~327,411~452,503~509`](https://github.com/taejeongH/render-grid/blob/64976b6b13830670dcc14140fe9db1eda36922bc/scripts/g2_single_helper.py#L232) | G2ControllerOwner 후보는 Job/creation lease/정확 handle wait/terminate/close의 코드를 가진다. | constructor와 각 native 메서드는 deny_native, execute는 execution_gate로 BLOCKED다. wait_exit는 cooperative poll이다. **현재 운영 가능한 외부 Controller가 아니며 기존 미검증 G2로 자기 신뢰를 증명할 수 없다.** 이 후보는 새 Job/helper를 필요로 해서 이번 금지와도 충돌한다. |
| `controller_accounting_contract.py:38`, `controller_self_windows.py:82/85,229/232`, `w_sensor0_caller.py:115/185/166` | pure 회계 모델, 차단된 self binder, MOCK_ONLY handoff 소비 함수다. | 자기 상태 변환·기록이지 외부 target 생성/권한/강제 종료 handle 관리자가 아니다. 두 native unconditional gate, Mock guard와 canProceed=false/stop=true는 그대로다. |

실재 코드 재사용 가능성과 **이미 실행 중이며 독립적으로 신뢰·자원·수명을 갖춘 owner의 실재**는 별개다. 저장소 소스/과거 fixture/G1 receipt/현재 Codex bridge 연결만으로 후자를 입증할 수 없다. 별도 관리자나 reviewer/service를 있다고 가정하지 않는다.

## 2. self1/child0/Job0와 외부 Controller의 해석

| 해석 | 관계 및 결과 |
|---|---|
| 시스템/run 전체 프로세스가 총1개 | 독립 외부 Controller와 측정 Python을 별도 프로세스로 동시에 둘 수 없다. 같은 Python의 thread/타이머는 creator crash·process OOM과 고장을 공유한다. **충족 불가/NO-GO.** |
| 측정 대상 Python1개이며 그 Python의 child0/Job0 | 이미 별도 외부 관리자가 있다면 논리적으로 양립할 수 있다. 다만 동시 존재 actor는 target 이외에도 있으며 비용0이 아니다. 실제 총 graph/count/RAM/CPU는 미관측이다. 이를 허용하는 관리 actor 회계·권한·소유 규정은 아직 확정되지 않았으며 신규 프로세스 기동 허가로 해석하지 않는다. |
| G1 controllerOutsideThisJob=true 재사용 | 과거 empty Job receipt의 L134는 해당 G1 controller가 그 Job 밖이며 child 생성0이었다는 사실이다. target을 보유한 상주 외부 manager·상위 Job 없음·전역 process count1을 뜻하지 않는다. G1 limits L142~150은 **그 Job** active1/536870912B/CPU1/cooperative120이다. W-SENSOR Job0 Python에 상속·적용됐다는 증거가 없다. |
| target을 기존 또는 새 Job에 넣어 강제 관리 | 새 Job은 명시 금지다. 기존 outer Job 존재/소유권/제약/마지막 handle도 확인되지 않았다. Job List helper 후보를 재활성화하거나 Job0의 의미를 몰래 바꿀 수 없다. Job이 있다는 것만으로 clock deadline·관리자 death·모든 native hang/OOM의 hard 완료가 증명되지 않는다. |

Python 자기 프로세스가 새 인터프리터라면 그 기동 비용도 actor 비용이다. 이미 존재하는 parent/desktop/도구를 독립 watchdog으로 계산하지 않았고, 이 프로세스들이 target의 정확한 권한·handle을 소유한다는 증거도 없다. PJ-256/768MiB 등 새 상한은 채택하지 않는다.

## 3. hard120·회수 실패별 현재 경계

목표는 시작부터 normal100초+cleanup20초 **절대120초**이며 완화하지 않는다. 현재 source가 제공하는 100/120 검사는 cooperative일 뿐 요구 충족이 아니다. 새 Windows API 계약 실증을 하지 않았으므로 OS 보장은 source에서 실제 설정한 boundary와 보존된 과거 G1 근거를 넘겨 확장하지 않는다.

| 실패/필수 조건 | 현재 가능한 근거 | 결여된 OS 소유·집행/receipt 및 판정 |
|---|---|---|
| 생성 전 target 소유 | self 센서에는 borrowed GetCurrentProcess pseudo handle과 PID/creation before-after 비교 후보만 있다. Java Blender 부모는 start 반환 후 Process를 갖는다. | 승인된 외부 manager가 target 시작 전부터 정확한 생성 identity와 제어 handle을 받는 경로, 생성 UNKNOWN 처리, 안전 권한·handle 수명·폐쇄 책임이 없다. self pseudo handle을 외부 제어 handle로 승격 불가다. |
| target DLL/API/fsync 미반환 | consume_handoff budget(L141/209/217/241/250), try/finally가 반환 후 시간을 검사한다. | target과 독립된 hard deadline 집행/강제 termination/wait·종료 확인이 없다. 같은 프로세스 timer/thread로 반환하지 않는 native와 crash/OOM 전부를 제어한다는 근거도 없다. **NO-GO.** |
| kill 요청/종료/자손 회수 | 제품 Process destroy/wait 코드와 G2의 차단된 lease 기반 Terminate/Wait 후보는 있다. | W-SENSOR target에 연결되지 않았다. kill 요청 성공·대기 timeout·실제 signaled exit·handle close·모든 자원 해제는 다른 사실이다. access denied/PID reuse/종료 미확인/탈출 자손을 포함해120초 내 완료하는 보장은 없다. child0도 현재 OS-enforced 생성 금지로 증명되지 않았다. |
| target persistent OOM/creator death | Journal과 raw는 target 메모리에 있을 수 있다. local snapshot 파일이 남을 수 있다. | 독립 manager/receiver가 timeout·crash·partial/UNKNOWN을 받아 보존하는 경로가 없다. Python 메모리 실패 시 final 기록/cleanup을 항상 수행한다고 말할 수 없다. |
| 외부 controller death/hang/OOM | 외부 controller의 배포·권한·자원 격리 자체가 미확인이다. | target의 마지막 owner 소멸 시 kernel이 무엇을 정리하는지, durable 외부 결과 owner로 누가 인계하는지 증거가 없다. 무한한 상위 watchdog 추가는 답이 아니며 이번에 추가하지 않는다. 절대 회수/항상 영수증 요구를 충족했다고 할 수 없다. |
| 메모리512MiB/CPU1/active1 | 과거 G1 빈 Job set/requery만 보존돼 있다. 센서는 값 측정 후보이며 resource cap 기능이 아니다. | target Job0에 강제 메모리/CPU/process boundary를 설정하는 source 연결이 없다. host 여유·self counter·management schema는 OS 강제가 아니다. |

외부 관리자가 이미 있었다고 해도 **살아 있는 manager의 kill/관찰 기능**과 **manager도 죽거나 native가 반환하지 않는 모든 경우의 절대120초 회수 및 영수증 필달**은 같지 않다. 현재는 전자에 필요한 target 연결조차 없고 후자의 보장은 source·기존 evidence로 입증되지 않았다. 단순히 외부 API/Job을 더하면 절대 보장된다는 대안도 제시하지 않는다.

## 4. root/receipt/byte/attestation의 현재 owner

| 항목 | 실제 source와 owner | 빠진 외부 책임 |
|---|---|---|
| J0/hand-off | `controller_os_observation.py:266~320`의 검증 후 staging, `controller_self_windows.py:44~81`의 최초 phase/code/type, `w_sensor0_caller.py:115~255`의 one-shot Mock 조정이 있다. | target 이전·사망 이후의 기록 owner는 없다. outer caller 준비 전 Journal 부재, snapshot 뒤 secondary의 미영속을 외부로 인수하는 source가 없다. 원형 오류와 공개 요약은 구분해야 한다. |
| root | `ReceiptFilesystem.__init__:26~40`은 TEMP UUID mkdir, lstat/ancestor identity, `_file:55~60`은 path/fstat 대조다. | 운영 parent lease/ACL/동일 SID의 비협조 writer 배제/계속된 directory-handle custody는 아니다. 실제 임시 root 테스트와 운영 root 소유권을 동일시하지 않는다. |
| 저장·인수·cleanup | `save_receipt:59~91` snapshot→JSON→write/flush/fsync/close/publish/accept. adapter `accept:127~143`은 같은 프로세스의 정확 byte/run/source readback이다. | 독립 receiver의 ack가 아니다. controller 강제 종료 뒤 남은 파일/미저장 오류를 인수하는 연결이 없다. `cleanup:153~164`는 accepted final까지 삭제하므로 외부 인수 전 호출 금지라는 운영 책임이 필요하다. 디렉터리/전원장애 durability도 미입증이다. |
| global16MiB | caller `reservedBytes`와 `2*size` 검사, adapter 누적 write/read 상한은 있다. | partial/final/raw/report/evidence 동시 보유·미확정 예약·explicit read 전체를 한 owner가 계상하는 run ledger가 없다. root quota/디스크 여유/램·JSON복사·DLL 비용은 다른 한도다. 외부 Controller 소유 ledger를 새로 구현해야 한다면 현존한다고 쓰지 않는다. |
| source/runtime/ABI/principal | context sourceCommit/pythonImageSha256/공통clock·freshness 비교, static ABI, 차단된80B/runtime layout·System32 DLL/export5 후보가 있다. | 실행 전·중 HEAD/clean·실행 image/DLL·principal/parent/outer Job을 독립 검증하는 manager 경로는 없다. SHA 기록과 admission/attestation은 별개다. G2의 독립 source collector도 BLOCKED이며 순환 신뢰에 사용할 수 없다. |

target 강제 종료로 Journal이 사라지면, 파일 존재만 보고 성공으로 추정하지 않는다. operator가 FAIL(확정 오류)/PARTIAL(부분 증거)/UNKNOWN(종료·파일 인수 미확정)/NOT_ADMITTED를 구분해 받아야 하지만 **현재 이 역할의 실제 수신 코드·배포 owner는 확인되지 않는다.** 새로운 enum이나 receiver를 구현하지 않았다.

## 5. 대안의 좁은 판정과 다음 단계

| 대안 | 신규 actor/Job 없이 가능한가 | hard 요구를 유지한 판정 |
|---|---|---|
| 현재 self caller + 같은 프로세스 thread/timer/finally | source 수준으로 구성할 수는 있으나 이번에 구현하지 않음 | native hang/process OOM/crash 독립 회수 근거가 없어 탈락. cooperative로 바꿔 승인받는 방안을 권고하지 않는다. |
| 이미 실행 중인 제품 Worker/서버를 재사용 | 실제 배포/권한은 미확인. W-SENSOR 연결은 별도 제품 변경이며 현재 승인 밖 | Blender 취소 코드를 그대로 가져와도 pre-start Windows ownership/deadline/manager death/독립 receipt가 채워지지 않는다. 현 source로 부적합. |
| 이미 보유한 외부 OS 관리 환경/Controller의 검증된 boundary를 제시 | 사용자 소유 배포물이 실제 존재하고 기존 handle/권한/회수·수신 계약을 입증할 경우에만 조사 후보 | 현재 공급된 증거 없음. actor count/Job0/권한 조건과 충돌하거나 hard120을 입증 못하면 NO-GO다. 별도 관측/실행 승인 없이 호스트를 탐색하거나 이 환경이 있다고 가정하지 않는다. |
| 신규 supervisor/Job/service/플랫폼을 개발·도입 | 이번 범위에서 불가 | 별도 사용자 정책·개발·자원 승인이 필요하다. 새 기술을 택해도 절대 hang/OOM/관리자 사망 완료 보장을 자동 획득하지 않는다. G2 native를 신뢰 기점으로 재활용하지 않는다. |

**핵심 결정 한 개:** hard120 요구는 그대로 두고, 현재 신규 actor/Job 금지를 유지해 Native NO-GO에서 멈출지, 아니면 실제로 보유한 별도 OS 관리 boundary의 증거 검토까지 범위를 별도로 승인할지다. 후자는 신규 생성/실행·Job0 변경 승인이 아니며, 요구 불충족이면 역시 중단한다. 요구를 몰래 완화하는 선택지는 없다.

**다음 가장 작은 단계 한 개:** 사용자가 보유한다고 확인한 기존 외부 관리 배포물의 정확한 owner/기동·버전·target handle 전달·death 회수·deadline·receipt/예산 경계 artifact만 받아 source-only 적합성 검토한다. 그런 배포물이 없다면 caller/Mock을 더 고치지 않고 현재 NO-GO를 유지한다. 새로운 owner/launcher를 먼저 구현하거나 같은 정적 모델을 반복 추가하는 것은 선행 gap을 해결하지 못한다.

## 6. 검토·보존 기록

- 문서 한 개 외 source/제품/test/runner/config/기존 보고서 변경0. suite/AST/Python import/native/API/DLL/OS 프로세스 실험/실제 receipt fixture/temp root 조사·cleanup0, tests=NOT_RUN. source/metadata/hash 읽기와 일반 Git 문서 commit만 수행했다.
- remote HEAD/base 및 clean 소유 worktree 일치, 같은 thread의 이전 요청 completed/현재 요청 running, root agent만 활성인 상태를 확인했다. 배포·OS 프로세스 존재는 조사하지 않았다. 이전 usageLimitExceeded/복구 이력을 성공·실패와 혼합하지 않는다.
- 이전 보고서 `w-sensor-0-first-native-custody-readiness-159.md` SHA `943b4976ac50aebb301bb03ec33be4806bdc6ceeae6d0220bace4688156f004a` 불변.
- 과거 pure33 source `5fb0bf4d1c30632a34355aa6058a48a4007bc3b9`의 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f`, evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed` 일치. 이전 FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d`, evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d`도 불변. 재실행/재분류하지 않았다.
- 현재 도구7/기존 원장39/보고서20/보호도구11/최근 기록10의 byte hash 일치. G1/PID2/과거 raw/receipt/summary/FAIL/PASS 원본 변경0.
- **절대120초 요구 완화0.** normal100+cleanup20, handshake5(if applicable), freshness30, global logical/read16MiB, workload active1/512MiB/CPU1 유지. baseline3+sample7≤10/self Python1/child0/Job0/attempt1/retry0는 미승인 미래 후보이며 DLL loader 내부 호출 전체가10개라는 주장은 아니다. PJ-256/768MiB 미채택.
- 두 native 첫 unconditional raise와 MOCK_ONLY/canProceed=false/stop=true 불변. 모든 native/source/runtime proof=false, threadCount unsupported, complete=false/NOT_ADMITTED. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합, A full SHA/B 비권고. ready/merge/close/실측/후속 자동 착수0. 사용자 리뷰 대기.
