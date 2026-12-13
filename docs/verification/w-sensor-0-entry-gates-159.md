# W-SENSOR-0 최초 제한 관측의 선행조건·범위·STOP 기준 (#205)

검토 source `d1f69ee6f61ef98b90e550edb4372e87c6e1b5e9`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. **현재 실행 NO-GO다.** 이 문서는 코드 준비·실측·정책을 승인하지 않는다. A는 기존 Controller를 workload Job 밖의 신뢰 기점 후보로 검토한다는 뜻만 유지한다.

## 1. 현재 source와 WinAPI 계약 대조

[bind_windows](https://github.com/taejeongH/render-grid/blob/d1f69ee6f61ef98b90e550edb4372e87c6e1b5e9/scripts/controller_self_windows.py#L5)는 ctypes import·DLL 조회 전에 항상 `WINDOWS_SENSOR_BIND_BLOCKED`를 발생시킨다. 뒤의 binding 코드는 미실행 후보다. SelfWindowsAdapter는 명시 fake_only를, [observation/writer](https://github.com/taejeongH/render-grid/blob/d1f69ee6f61ef98b90e550edb4372e87c6e1b5e9/scripts/controller_os_observation.py#L78)는 FAKE_BINDING을 요구한다. raise만 지워 실행하거나 OS 값을 fake로 표기하는 것은 올바른 준비가 아니다.

| 경계 | source/공식 계약상 확인할 것 | 실제 제한 검증 전 필요한 증거 |
|---|---|---|
| self identity | GetCurrentProcess pseudo handle, GetCurrentProcessId, GetProcessTimes creation FILETIME | pseudo handle은 소유 real handle이 아니며 OpenProcess/duplicate/CloseHandle을 추가하지 않는다. baseline PID+creation과 관측 전후를 일치시킨다. PID만 같은 경우는 불충분하다. 실행 중 exit FILETIME은 미정의이므로 사용하지 않는다. |
| 메모리 | K32GetProcessMemoryInfo, x64 PROCESS_MEMORY_COUNTERS_EX80B·PrivateUsage offset72 후보 | DWORD/BOOL4, HANDLE/SIZE_T8, FILETIME8, cb/정렬·각 필드 offset·export/signature를 사전 검토하고 실제 target에서 증거를 남겨야 한다. PrivateUsage는 private commit, WorkingSetSize는 working set이다. PeakPagefileUsage/PeakWorkingSetSize는 별도 OS 보고 진단값으로만 둔다. |
| CPU·숫자 | FILETIME high/low DWORD의 unsigned64 결합, kernel/user100ns만 ns로100배 | CPU ticks≤(2**63−1)//100 검사 후 변환하고 overflow·bool/음수·wrap을 거부한다. creation identity는100ns 그대로다. 성공 BOOL의 stale lastError는 실패로 오인하지 않고 FALSE에서는 원래 error를 즉시 포착한다. |
| runtime/DLL | Windows11 x64/Python3.12.1 정확한 image와 System32 제한 DLL 후보 | WinDLL winmode0x800은 검색 요청이지 이미 load된 image의 경로/hash/진위 attestation이 아니다. 실제 kernel32 및 forward/import 의존 모듈의 확인 방법·관측 주체·추가 API 허용 여부를 먼저 리뷰한다. 불명이면 bind 금지다. |
| clock·오류 | 동일 run 시작/monotonic domain, sample-before/after·phase, 최초 오류/secondary | 현 ns fake clock과 G2 float monotonic budget은 연결 안 됐다. 독립 W-SENSOR의 공통 epoch/정수 변환/정밀도와 호출자의 남은 budget 인계를 고정해야 한다. 새 시계로100초·30초를 리셋하지 않는다. native hang/MemoryError에서 hard deadline/영수증을 보장할 수 없다. |

공식 근거: [GetCurrentProcess](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getcurrentprocess), [GetProcessTimes](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocesstimes), [GetProcessMemoryInfo](https://learn.microsoft.com/en-us/windows/win32/api/psapi/nf-psapi-getprocessmemoryinfo), [PROCESS_MEMORY_COUNTERS_EX](https://learn.microsoft.com/en-us/windows/win32/api/psapi/ns-psapi-process_memory_counters_ex), [GetProcessHandleCount](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocesshandlecount). 이 문서를 읽었다고 로컬 binding 안전성이 입증되는 것은 아니다.

## 2. W-SENSOR-0 후보의 정확한 한정 범위

목적은 **자기 process 하나의 read-only metric에서 ABI·identity·raw API 결과/단위/partial 기록을 확인하는 것뿐**이다. G2 child admission·관리 hard cap·Controller 신뢰·source attestation·Job topology를 입증하지 않는다.

- 새 Python interpreter1개를 시작하는 것 자체가 OS process 실행이자 관리 비용이다. helper/자손/Job/Git/PowerShell/network/배경 thread·sampler는0이다. 기존 app/호출자의 비용도 사라지지 않는다. 기존 비소유 process의 PID·Job을 조사하거나 제어하지 않는다.
- 후보는1attempt/재시도0이다. self baseline identity3call(GetCurrentProcess/GetCurrentProcessId/GetProcessTimes) 뒤 기존7phase 관측창1개를 수행한다. **직접 sensor API 최대10call**이며 실패 뒤 새 정상 call을 시작하지 않는다. DLL load1회 후보·export bind5종이다. loader 내부 호출·writer/clock까지10call이라는 뜻은 아니며 각각 별도 기록한다.
- baseline은 OS에서 자기 identity를 받아 고정하는 것이지 외부에서 신뢰를 인증한 값이 아니다. 관측 전후와 baseline이 다르면 STOP한다. runId/source·시작 receipt를 결합하되 자기 선언 runId를 권한 증거로 삼지 않는다.
- threadCount/fileLedger/metadata-read measurement는 unavailable, complete=false/NOT_ADMITTED다. partial/unsupported를0/1로 보충하지 않는다. 성공해도 자기 metric의 한정 진단일 뿐 G2/collector gate는 열리지 않는다.
- 자기 Python의 CPU/commit/working set/handle/import·DLL·로그/file/temp/시작·종료·receipt 비용을 계상한다. 자기 sample이 시작 전·최종 저장 후의 모든 peak를 포괄하지 않는다. 실제 관측 전 관리 상한·센서·중단 기준과 잔여 위험의 처분을 별도 승인 artifact로 고정해야 한다.

이것은 **미승인 시험안**이다. 관리256MiB/PJ-256·peak2/768MiB·RAM1.5GiB/disk64MiB·M1/M2/M3·Git6×5초는 채택하지 않는다. workload Job active1/commit512MiB/CPU1은 불변이지만 W-SENSOR는 Job을 만들지 않으므로 그 제한이 새 Python에 집행된다고 할 수 없다.

## 3. 실제 진입 checklist와 책임

| 필수 artifact | 필요한 내용과 책임 | 부족할 때 |
|---|---|---|
| code approval receipt | exact source/tool hash, API allowlist, native/fake provenance 분리, import 시 binding 없음, ABI/BOOL/lastError/단위·partial writer 리뷰. 무조건 raise 변경은 별도 승인만 허용 | 준비 코드와 실측 모두 BLOCKED |
| runtime/launch receipt | OS/build·Python3.12.1 image SHA·x64, loaded-module/DLL 확인 방법, 기존 실행 주체와 principal·권한, parent/outer Job의 알려진 조건/불명, 자기 PID/start | 누가 보장하는지 미정이거나 값이 불명이면 시작 금지. 검증된 launcher/service/reviewer가 있다고 가정하지 않음 |
| owner/budget receipt | 이름을 특정한 실행 승인자·operator/receipt 인수자, canonical own parent/run root/owner marker·identity, global file16MiB/explicit read16MiB 잔고·쓰기 전 예약, raw/tmp/final 동시 비용 | 새16MiB를 발급하지 않음. S5 신뢰 parent 보장이 없다면 미해결로 남기며 같은SID writer를 조용히 제외하지 않음 |
| 시간/clock receipt | interpreter 시작 포함 common100초normal+20초cleanup, handshake가 있으면5초, source freshness30초, 읽기/hash/저장/handoff 사전 예약 | timeout/시효를 새 process 시작 때 임의 재설정하지 않음. clock/source 불명이면 시작 금지 |
| 결과/partial receipt | API별 raw return/lastError·before/after identity/window·binding/ABI·예외형·firstFailure/secondary, exit, write/flush/receipt SHA, 자기 process 종료 관측의 인수 책임 | writer 실패/불완전 증거는 성공 불가. private path/stack을 공개하지 않고 raw와 summary 결합 |

parent/outer Job 또는 loaded module 확인에 새 OS API/observer가 필요하면 이것도10sensor call과 별개인 **미승인 작업**이다. 사전 증거가 없다는 이유로 내부 probe를 추가하지 않는다. 책임자와 증거 수집 수단이 미정이면 W-SENSOR 시작 NO-GO다. 자기 metric 관측만으로 새 Python을 생성 전부터 제한할 수 없다. 관리 birth cap이 필수라면 별도 trusted root/bootstrap 문제로 돌아간다.

센서 단독 준비와 G2용 PS/Git collector·S5·clean 실행 일치는 별도 gate다. W-SENSOR 결과로 독립 Git executor 안전성을 증명하거나 같은 G2 native를 순환 신뢰하지 않는다. W-SENSOR용 한정 source/owner 증거를 별도로 인정할지도 사용자 승인 사항이다. 현재 G2 precondition 생략 승인이 아니다.

## 4. STOP·보전·판정

다음 중 하나면 즉시 정상 처리를 멈추고 retry0을 지킨다: source/runtime/build/ABI/loaded DLL/identity mismatch, API FALSE/UNKNOWN·malformed/partial, 예산/clock/freshness 부족, borrowed pseudo와 owned handle 혼동, writer/flush/receipt 실패, 예상 밖 process/child/network·import 부작용. partial raw와 첫 원인을 보전하고 후속 오류는 secondary에 둔다. 실패 뒤 source 목록을 새로 만들어 소급 PASS하지 않는다.

자기 pseudo handle을 CloseHandle/Terminate/OpenProcess로 처리하지 않는다. UNKNOWN PID/handle 재open·추측 cleanup, 비소유 process 조사/종료, reset/retry로 성공을 만드는 처치는 금지다. 확인된 자기 file handle은 소유자가 닫고 실패하면 cleanup 불명을 기록한다. 무기한 retention도 안전하다고 선언하지 않는다.

native call 미반환·creator death·persistent OOM에서100+20초 cooperative는 hard120초 종료·완전 회수·receipt 필달을 보장하지 않는다. 기존 operator의 인수 범위와 사용자의 한정 위험 처분이 없으면 NO-GO다. 새 watchdog/anchor/service를 임의 추가하지 않는다. 중단 receipt가 없으면 성공을 추정하지 않는다.

## 5. 단계별 승인과 다음 단일 코드 준비 문장

(a) **미실행 TEST-only binder 준비 코드 최소 변경의 별도 승인** → (b) exact source의 pure mock/정적 ABI 검토 뒤 리뷰 → (c) 모든 조건이 갖춰진 후 self-only W-SENSOR-0 실제1회의 별도 승인 → (d) G2 Job/native OS 검증의 별도 승인. 앞 단계가 뒤 단계를 자동 허가하지 않는다. 지금은(a)도 미승인이고 기존 무조건 BLOCKED를 유지한다.

최소 변경 후보는3점이다: **기존 binder 후보의 전용·명시적·기본 BLOCKED 준비 경계 분리**, **fake/native provenance와 self baseline/shared clock·partial 관측 구분**, **유한한 self-only 시험 receipt·writer/custody 준비**. 기존 G2 owner/collector/제품에는 연결하지 않는다. 실제 Windows binding 도달 분기는 이후 명시 실측 승인이 없으면 도달 불가로 유지해야 한다.

사용자가 다음에 별도로 승인할 수 있는 구체적인 한 문장:

> 기존 G2를 일절 시작하지 않고 sensor 기본 BLOCKED를 유지한 채, W-SENSOR-0 전용 self baseline·native provenance·공유 clock·partial receipt를 다루는 미실행 TEST-only binder 준비 코드만 최소 변경하고, 고정 source에서 pure mock/정적 ABI 검증을1회 수행한다. WinAPI/DLL 실행은 별도 승인으로 남긴다.

blocker는3개다: **현 코드에 실제 native admission/provenance 경로가 없음**, **runtime/owner/관리 비용·source/DLL 관측 승인 artifact 부족**, **native hang/OOM/creator death의 보장 밖 위험 및 partial receipt 인수 미결정**. 새로운 UNKNOWN 모델은 필요 없다. #159/C1/D2 source 수명 검증에서 벗어나 범용 executor/S5 구축을 선행 필수로 늘려야 한다면 #205를 Draft/BLOCKED로 멈추고 별도 과제로 분리한다. 기존 A full SHA·inactive C1을 유지하며 반복 fake 모델로 해결됐다고 하지 않는다.

## 6. 정적 원장과 이번 실행 수

기존62/62는 run `2d3ea3201fc14f1f9f3d23aaf8cc81bc`, source `2afb3ddd14c40a648e59f588c1f71a9b2c455bc6`에 한정된다. raw SHA `52d7d2665753787476ed937e1ae411455fee8bfe278b0cacb6b6e8ec4d98c3f5`, evidence SHA `6e5e178cdaf81f593a7eae49badd96d22b1a7167fbb8ba14862a5933f17a8fad`,3tool byte hash와 보고서를 대조했다. G1/PID2/292/186/76/43·FAIL/raw/receipt도 보존했다. bridge usageLimitExceeded failed와 후속 completed는 별개로 남긴다.

새 정적 원장 `w-sensor-0-d1f69ee6f61e-static.json`은 review 식별자이며 run이 아니다. 신규 코드/runner/test/config/제품 변경0, suite/AST/합성0, 실제 WinAPI/DLL/native/Job/helper/G1/G2/collector/OS process 실험/JVM/JUnit/Gradle/Blender/server/worker/network·설치/다운로드/service/ACL 변경0. 일반 Git 상태 확인·문서 commit만 수행했다. sensor/G2 owner/entrypoint/native adapter 및 collector/I3 BLOCKED, PR205 Draft·미병합, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지. ready/merge/close/후속 자동 착수 없음.