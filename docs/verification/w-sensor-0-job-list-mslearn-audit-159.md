# W-SENSOR-0 M–J/T lease·Job-list 공식 Windows 계약 대조

검토 source/기준 PR HEAD `aefca8612e3e33d7b7a3231c324a799d7244125e`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. Microsoft Learn 영어 원문을 read-only 조회했다. **정적 계약 일부는 부합하지만 Native 첫1회 NO-GO, ADOPTED=NONE**이다. 신규 보고서1개만 추가하며 코드·테스트·기존 기록은 수정하지 않는다.

## 1. 판정의 의미와 공식 자료

PASS는 해당 **정적 코드/문서 대응**만 확인했다는 뜻이다. CONDITIONAL은 환경·권한·수명 조건이 충족돼야 한다는 뜻이고 CONTRACT_RISK는 그 전제를 현재 source가 입증하지 못하거나 잘못 확장할 위험이다. NOT_VERIFIED는 원문에 없는 보장 또는 고정 SDK/실제 OS 증거가 없다는 뜻이다. P1은 Native 진입 전 blocker, P2는 정적 준거/추가 확인 항목이다. 도달 경로가 차단돼 있어 이번 검토에서 실행 중 P0 결함을 확인한 것은 아니다. PASS를 native/runtime/전체 안전 PASS로 합산하지 않는다.

| 공식 문서 | 확인한 지원/조건 |
|---|---|
| [UpdateProcThreadAttribute][U] | 함수는 Vista/Server2008+, **JOB_LIST 속성은 Windows10/Server2016+**. Job handle 목록·순서, lpValue 수명, cbSize, reserved0/NULL, BOOL/오류 계약 |
| [InitializeProcThreadAttributeList][I], [DeleteProcThreadAttributeList][D] | Vista/Server2008+. NULL size-query는 의도된 오류, 이후 버퍼 초기화·사용·삭제. Delete는 VOID |
| [STARTUPINFOEXW][EX], [STARTUPINFOW][SI], [PROCESS_INFORMATION][PI] | EX는 Vista/Server2008+, SI/PI는 XP/Server2003+. 공개 C 멤버 선언, EX cb 지시, 반환 handle 수명 |
| [CreateProcessW][C], [Process Creation Flags][F] | 함수 기본은 XP/Server2003+지만 EX/속성의 더 높은 지원 조건을 적용해야 함. 수정 가능한 command line, 상속/환경·초기화/flags 계약 |
| [Nested Jobs][N], [Job Objects][J] | 중첩 Job은 Windows8/Server2012부터. hierarchy/UI restrictions, 기본 child association·breakaway, last-handle 동작 |
| [CreateJobObjectW][CJ], [Job Object Security and Access Rights][JR], [AssignProcessToJobObject][AJ] | 새 Job handle의 ALL_ACCESS·기본 DACL/비상속, assign/set/query 권한의 구별. Assign은 JOB_LIST 최소 권한을 정의하는 문서가 아님 |
| [JOBOBJECT_BASIC_LIMIT_INFORMATION][BL], [JOBOBJECT_EXTENDED_LIMIT_INFORMATION][EL] | 구조 기본 XP/Server2003+. active/affinity/Job commit/last-handle 조건. 각 지원 조건과 nested 제약을 별도 적용 |
| [JOBOBJECT_CPU_RATE_CONTROL_INFORMATION][CPU] | Windows8/Server2012+. affinity와 다른 CPU rate class/구조 |
| [TerminateProcess][TP], [WaitForSingleObject][W], [CloseHandle][CH], [GetCurrentProcess][SELF] | 종료 요청·대기·handle 폐쇄·self pseudo handle은 별개 계약. 특히 Windows8+ wait timeout은 low-power 시간을 포함하지 않음 |
| [x64 ABI conventions][ABI], [Launch an AppContainer][AC], [System Error Codes][ERR] | x64 타입/정렬 계산 근거. 공식 예제의 NULL Initialize 시 insufficient-buffer 처리와 오류122 명칭을 보조 확인. AppContainer 도입/권한 정책을 제안한 것이 아님 |

본문이 제공된 canonical URL만 근거로 썼다. STARTUPINFOEXW의 잘못된 processthreadsapi 경로는 조회 실패했지만 **winbase 경로의 공식 본문**으로 확인했다. 검색에 나타난 Microsoft Q&A/AI 답변은 API 보장의 권위 있는 근거로 사용하지 않았다. SDK/헤더 다운로드·설치·컴파일이나 ctypes import/실행은 하지 않았다.

## 2. 항목별 source–공식 계약 대조

아래 파일/라인은 모두 [검토 SHA의 source](https://github.com/taejeongH/render-grid/tree/aefca8612e3e33d7b7a3231c324a799d7244125e)에 고정한다. G2 코드의 기존 Fake/모델 결과는 실제 native 증거가 아니다.

| 항목·판정/등급 | 공식 계약과 현재 코드 대응 | 미검증 가정·위반 위험·선행 조치 |
|---|---|---|
| 1a JOB_LIST 목록·인자 — **CONDITIONAL/P1** | [U]는 순서 있는 Job handle 목록을 받는다. `g2_job_list_native.py:update:156~162`는 list/flags0/attribute/jobs 주소/sizeof(jobs)/NULL/NULL을 전달. `allocate:138~144`는 HANDLE 배열1개를 만든다. x64라면 배열 byte-size8이라는 정적 계산은 맞는다. | Update 성공은 Job membership/권한/생성 성공 증거가 아니다. 배열 값·borrowed J가 삭제까지 유효해야 한다. opaque list의 정확한 필요 정렬을 Learn 본문은 명시하지 않으므로8바이트 검사가 충분하다는 보장은 NOT_VERIFIED다. |
| 1b 권한·숫자 상수 — **NOT_VERIFIED/P1** | `g2_job_list_contract.py:3`의0x0002000D는 JOB_LIST 후보 상수다. [U]에는 심볼과 동작만 있고 숫자 값·Job-list 전용 최소 access mask는 없다. [AJ]/[JR]의 ASSIGN_PROCESS는 별도 Assign 호출 조건이다. [CJ]가 반환하는 새 J는 ALL_ACCESS이며 후보 `g2_single_helper.py:314~322`는 CreateJobObjectW(NULL,NULL)을 사용한다. | ALL_ACCESS라는 확인 가능한 사실과 undocumented 최소 권한을 구분한다. 숫자는 고정 SDK 헤더 대조 필요. 반환 handle의 권한이 넓다고 session/hierarchy/state를 만족하는 것은 아니다. Assign 최소권한을 JOB_LIST에 그대로 옮기거나 새 privilege를 임의 요구하지 않는다. |
| 1c 생성 시 연결·중첩 — **CONDITIONAL/CONTRACT_RISK/P1** | [U]/[C]의 extended creation 속성 경로를 source가 사용한다. `precheck:88~115`는 Windows11 exact build와 Job limits를 확인하는 후보. JOB_LIST Win10+와 nested Win8+를 따로 적용해야 한다. [N]/[J]/[AJ]는 유효 hierarchy, UI limits, session/parent·breakaway 조건을 요구한다. | 공개 API 본문은 creator가 Create 도중 사망한 경우의 rollback/atomic recovery를 보장하지 않는다. 다중 Job transactional 동작도 확정하지 않는다. 현재 배열1개라도 outer Job은 별개다. M의 outer membership/hierarchy·정책이 미확인이라 생성 허가 불가. |
| 2 구조·cb — **PASS(정적)/P2, runtime NOT_VERIFIED/P1** | [SI]/[EX]/[PI]의 필드 순서와 `native:42~57`의 구조 선언이 정적으로 대응한다. `create:168~174`의 startup.cb=sizeof(EX), attribute 주소 설정은 [EX]/[C] 지시와 맞는다. | source의104/112/24는 Learn에 적힌 sizeof 숫자가 아니라 x64 ABI로 계산한 값이다. 실제 설치 SDK/ctypes/bitness/packing 확인은 안 했다. `POINTER(StartupInfoEx)`는 C의 LPSTARTUPINFOW와 선언 타입은 다르지만 prefix 주소를 넘기는 후보이며 실제 FFI 검증 없이 완료 주장 불가. |
| 3a size-query·초기화 — **PASS(정적)/P2, 실행 CONDITIONAL/P1** | `native:size_query:132~136`, `initialize:147~154`, `contract:69~91`은 NULL query→충분한 allocation→count1/flags0 초기화를 따른다. [I]는 첫 호출의 의도된 오류를 명시하고, [AC] 공식 예제는 ERROR_INSUFFICIENT_BUFFER를 검사하며 [ERR]는122를 정의한다. |122만을 모든 실패의 정상 응답으로 취급하지 않는다. 실제 실패/길이 변경/메모리 오류는 중단해야 한다. source의64KiB 자체 상한은 프로젝트 정책이며 OS가 요구한 고정 buffer 크기가 아니다. ctypes uint64 backing의 opaque-list 적합성은 별도 확인 필요. |
| 3b BOOL/last-error·VOID — **PASS(정적)/P2, UNKNOWN P1** | `native:60~70,73~86`의 DWORD/BOOL/SIZE_T/포인터·WINFUNCTYPE, use_last_error와 반환 직후 오류 취득은 후보 구조다. 성공 TRUE는 stale lastError로 실패시키지 않고, FALSE의 오류만 보존한다. `delete:186~190`은 반환 타입None/VOID를 BOOL로 해석하지 않는다. [U]/[I]/[D]와 정적으로 대응한다. | ctypes가 포착하는 오류/함수 반환과 Python 상태 기록 사이 중단·OOM은 별도 UNKNOWN이다. Declare/call convention이 맞는지 실제 DLL·runtime에서 검증하지 않았다. VOID Delete 반환 뒤 기록 전 중단을 반복 Delete로 안전하게 해결한다고 볼 수 없다. |
| 3c backing·pin·release — **CONDITIONAL/CONTRACT_RISK/P1** | [U]는 lpValue를 list 삭제까지 유지하도록 한다. source jobs/storage 강한 참조와 `contract:130~161`의 init/update/create/delete UNKNOWN 시 보존/해제 제한은 이 수명을 의식한다. `release_storage:192~196`은 process/thread/J handle을 닫지 않는다. | lpValue 수명은 문서화됐으나 UNKNOWN 때 강제 pin/무기한 보존이 완전 회수라는 보장은 없다. `single_helper:464~483`와 `controller_contract:267~281`의 pin/Job-close 보류는 D120 완료를 막을 수 있다. 조기 해제와 retention 모두 실제 장애 검증/owner 처분이 필요하다. |
| 4a Create 인자·flags — **PASS(정적)/P2, 환경 CONTRACT_RISK/P1** | `contract:4,21~39`의0x08080004는 [F]의 CREATE_NO_WINDOW0x08000000 + EXTENDED_STARTUPINFO_PRESENT0x00080000 + CREATE_SUSPENDED4다. `native:168~174`는 explicit image, mutable Unicode buffer, bInheritHandles=False, NULL process/thread security attributes를 사용한다. | [C]의 writable command line 조건과 맞는다. path/hash/ACL 확인은 별도다. environment=NULL은 M 환경 상속이므로 고정 env/DLL/config attestation이 아니다. W-SENSOR가 아닌 고정 g2_marker_helper descriptor라 Native 센서 caller로 곧바로 재사용할 수 없다. |
| 4b 반환과 초기화·custody — **CONDITIONAL/CONTRACT_RISK/P1** | [C]는 BOOL 성공/실패와 PI 반환을 정의하지만 프로세스 초기화 완료 전 반환할 수 있다. [F]의 suspended는 primary thread가 Resume 전 실행되지 않는 조건이다. `native:175~177`, `contract:103~120`, `single_helper:custody:330~349`는 TRUE/complete와 별도 membership 확인을 요구한다. | TRUE+complete는 DLL 초기화·센서 성공이 아니다. TRUE+incomplete와 UNKNOWN은 source의 보수적 실패 분류이며 공식적인 추가 성공 형태가 아니다. FALSE PI나 숫자 PID로 제어 권한을 만들지 않는다. Create→Assign fallback/PID guessed reopen 없음은 유지하지만 creator 사망 시 자동 회수 보장을 뜻하지 않는다. |
| 5 자원·kill-on-close — **PASS(정적)/P2, 운용 CONDITIONAL/P1** | `single_helper:314~322`, `native:105~109`는0x2218(active8/affinity0x10/job-memory0x200/kill-on-close0x2000)과512MiB를 set/requery하는 후보다. [BL]/[EL]에 따르면 JobMemoryLimit은 job-wide commit이며 ProcessMemoryLimit/RSS와 다르다. [CPU]는 affinity와 다른 rate 제어다. | 상위 Job의 더 강한 제한·유효 affinity, 실제 commit·active 수·권한은 OS 확인 필요. manager는 target J 밖이므로512MiB로 관리비용까지 제한됐다고 할 수 없다. flags에 breakaway 허용이 없다고 모든 외부 생성 메커니즘까지 child0로 증명되지는 않는다. |
| 6 lease/종료/wait/close — **CONDITIONAL/CONTRACT_RISK/P1** | [PI]/[CH]는 real process/thread handle을 마지막 사용 뒤 닫도록 한다. `single_helper:411~452`는 같은 lease를 wait/terminate/close, `controller_contract:203~225`는 성공 때 얻은 동일 cached lease만 재사용한다. T의 self pseudo handle은 [SELF]에 따라 별도 close 의무가 없으며 real handle과 구분한다. | 수치상 동일 handle/PID만으로 ownership을 재생성하면 안 된다. wait 중 handle close는 [W]상 undefined다. M→borrowed J backend→PI handles M owner→T borrowed self 경계를 실제로 보증한 근거는 없다. close/pin UNKNOWN에서 추측 재close·임의 PID control 금지. |
| 7 실행 admission — **NOT_VERIFIED/CONTRACT_RISK/P1** | `native:32,55~58,96`은 win-amd64/정확 build/layout 비교 후보다. 두 sensor gate L85/L232와 caller MOCK_ONLY는 그대로다. | exact Windows/SDK/Python/DLL/image·principal/parent/outer Job, bootstrap owner, root/receiver/global16MiB/source 실행 전·중 attestation은 미확보다. API 지원이 이 전체 계약이나 hard120을 승인하지 않는다. |

## 3. x64 숫자의 실제 의미 — 계산 근거만 확인

[SI]/[EX]/[PI] 공개 멤버와 [ABI]의 pointer8/DWORD4/WORD2·자연 정렬을 적용하면 다음과 같다. **SDK compile/ctypes sizeof/Windows ABI probe 없이 종이에 대조한 결과**다.

| 구조/필드 | x64 정적 배치 | source 대응 |
|---|---|---|
| STARTUPINFOW | cb0, 예약 pointer8/desktop16/title24, DWORD8개32~60, WORD64/66, 예약 pointer72, 표준 handle80/88/96 → size104 | native StartupInfo L42~46, contract EXPECTED_ABI startup104 |
| STARTUPINFOEXW | StartupInfo0~103 뒤 attribute pointer104 → size112 | native L48~49, cb L169, attribute L170. [EX]는 cb를 sizeof(EX)로 지정하라고 명시 |
| PROCESS_INFORMATION | handle0/8, PID16/TID20 → size24 | native L51~52, contract PI24 |
| Job HANDLE[1] | pointer-width8이면 배열8B | native jobs L143, cbSize L160. 숫자 값이 아닌 실제 sizeof(jobs)를 전달하는 방향은 부합 |
| opaque attribute backing | source는 uint64 배열로 ceil(size/8)를 할당하고 주소%8을 검사 | 공개 [I]/[U]는 필요한 byte 수·수명은 정의하지만 이 opaque list의 정확 정렬을8로 고정해 보장하지 않는다. 적합성 NOT_VERIFIED |

WINFUNCTYPE라는 주석의 stdcall 표현을 x64의 별도32-bit stdcall stack 규칙으로 읽지 않는다. [ABI]는 Windows x64 공통 호출/배치 규칙을 설명한다. 현재 signature의 uintptr 크기 인자·HANDLE/BOOL/VOID 대응은 정적 준거이며 설치된 Python ctypes 구현·libffi/runtime 호출의 실증이 아니다. JOB_LIST 숫자0x0002000D와 실제 SDK 헤더 버전/pack은 여전히 미확인이다.

## 4. OS가 명시한 한계와 hard120

- [BL]/[J]의 KILL_ON_JOB_CLOSE는 **마지막 Job handle** 폐쇄 조건이다. [CJ]의 NULL security attributes는 반환 handle 비상속을 뜻하지만 다른 holder의 의도적 duplicate/미확인 누출까지 없다는 증거가 아니다. outer/nested Job의 상속·breakaway/affinity·session을 별도 확인해야 한다. `controllerOutsideThisJob=true` 과거 G1 사실은 outer Job 부재나 M의 상주·독립성을 증명하지 않는다.
- [BL]의 user-mode time limit은 누적 user-mode CPU 시간이며 wall-clock120이 아니다. affinity1bit도 CPU rate/관리자 실행 보장이 아니다. [TP]는 다른 프로세스에 대한 종료가 비동기이며 pending I/O 완료/취소 전 종료 완료가 안 될 수 있음을 명시한다. kill 요청 반환을 기한 내 exit로 승격할 수 없다.
- [W]의0 poll/WAIT_TIMEOUT은 종료 성공이 아니다. Windows8+의 timeout은 low-power 시간을 제외한다. `single_helper:418~427`의 monotonic poll/5초 제한과 cleanup120은 협조적 검사이며 absolute wall-clock proof가 아니다. sleep/clock domain과 scheduler 지연을 검토 없이 무시할 수 없다.
- [PI]/[TP]/[CH]의 process object·열린 handle 수명과 target의 실행 종료는 구분해야 한다. 부모 종료 시 handle 정리의 문서화된 사실을 “creator가 Create 중 사망해도 target이 항상 D120 내 회수된다”로 확장할 수 없다. 공식 API 본문은 그 중단 경계의 UNKNOWN/rollback/receipt 보장을 정의하지 않는다.
- host/kernel outage, M death/OOM, 미반환 native/fsync·receiver 소실을 포함한 무조건 D120 완료·receipt 필달 근거는 없다. API 문서 접근 성공이나 지원 버전 확인으로 이 불가능성/gap을 해소한 것으로 보지 않는다. pin/참조 보존은 조기 해제 위험 완화 후보일 뿐 제한 시간 내 회수 증거가 아니다.

## 5. 확인된 준거와 실제 위반 가능성의 구분

이번에 확인한 범위에서 **도달 가능한 Native API 호출의 확정 위반/P0는 발견·실증하지 않았다**. 실제 경로가 차단됐으며 후보를 실행하지 않았다. cb=112, field order, writable command buffer, BOOL/VOID, JobMemoryLimit·flags는 공식 문서와의 정적 대응을 확인했다. 이를 바꾸기 위한 코드 수정 근거로 확장하지 않는다.

남는 P1은 서로 다르다. (a) creator 중단/UNKNOWN/backing·마지막 handle·hard 회수는 공개 보장 부족과 native 검증 gap, (b) opaque alignment/숫자 macro/정확 SDK·FFI는 source/ABI 증거 부족, (c) default env/DLL·principal/outer Job/root/receiver/global ledger는 운영 신뢰·인수 gap이다. **미확인을 확정 API 위반으로, 또는 코드 준거를 실행 준비 완료로 바꾸지 않는다.**

정책도 별개다. M+T 최소2와 target Job1은 현행 self Python1/child0/Job0·신규 actor 금지에 충돌한다. ADOPTED=NONE. hard120 normal100+cleanup20 절대 요구, attempt1/retry0/no guessed PID/no overwrite, target active1/512MiB/CPU1, global logical/read16MiB, freshness30/handshake5(if relevant), 센서 baseline3/sample7≤10 불변. PJ-256/768MiB 채택0. source attestation·supervisor bootstrap·수신자·파일 보존의 owner가 없으면 Native 최초1회 NO-GO다.

**다음 가장 작은 별도 승인 작업 한 개:** 출처·버전·byte hash가 고정된 Windows SDK 헤더와 Python ctypes 구현 자료를 **source-only로 대조**하여 JOB_LIST macro, x64 field/pack/signature와 attribute backing allocation의 남은 정적 근거만 닫는다. 설치/다운로드/컴파일/테스트/Native probe는 포함하지 않는다. 자료가 없거나 공개 계약이 최소 권한·creator 중단·alignment를 확정하지 않으면 NOT_VERIFIED로 남기고 Microsoft의 권위 있는 계약 설명이 필요하다고 기록한다. 그 후에도 정책/운영/hard120 gap이 닫히지 않으면 실행은 계속 NO-GO이며 자동 다음 단계는 없다.

## 6. 이번 작업·보존 기록

- 문서1개 외 소스/테스트/설정/기존 문서·원장 변경0. suite/AST/Python import/컴파일/WinAPI/DLL/native/Job/G1/G2/collector/OS 실험/실제 receipt fixture/root 생성·조사·cleanup0, tests=NOT_RUN. Microsoft 공식 웹 문서와 source·metadata·hash만 읽었다.
- 시작 remote HEAD/base/clean 소유 checkout 일치, 같은 thread 이전 요청 completed/이번 요청 running, root agent만 활성 확인. 기존 usageLimitExceeded 실패·복구 및 G1/PID2/PASS/FAIL을 재분류하지 않았다.
- 수명 계약 SHA `cf927ad894ebb1289d05422e4a619b9e2d3e65c737d2e2666ba954bcd4dfbffe`, options SHA `ff9bdd9a854dee78bbd8dbb12d26a4891135c594b772eff1a16a314a1f6f40e3` 일치.
- pure33 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` / evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`, prior FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` / evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 원형 보존. 현재 도구7/기존 원장39/보고서20/보호도구11/최근 기록10 hash 일치. 과거 suite를 이번 source PASS로 승계하지 않는다.
- bind_windows L85/_from_native L232 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED, consume_handoff MOCK_ONLY/canProceed=false/stop=true 불변. all native/source/runtime proof=false, threadCount unsupported, complete=false/NOT_ADMITTED. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft 미병합, A full SHA/B 비권고. ready/merge/close/실측/후속 자동 진행0. 사용자 리뷰 대기.

[U]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute
[I]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist
[D]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-deleteprocthreadattributelist
[EX]: https://learn.microsoft.com/en-us/windows/win32/api/winbase/ns-winbase-startupinfoexw
[SI]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/ns-processthreadsapi-startupinfow
[PI]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/ns-processthreadsapi-process_information
[C]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw
[F]: https://learn.microsoft.com/en-us/windows/win32/procthread/process-creation-flags
[N]: https://learn.microsoft.com/en-us/windows/win32/procthread/nested-jobs
[J]: https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects
[CJ]: https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-createjobobjectw
[JR]: https://learn.microsoft.com/en-us/windows/win32/procthread/job-object-security-and-access-rights
[AJ]: https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-assignprocesstojobobject
[BL]: https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_limit_information
[EL]: https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_extended_limit_information
[CPU]: https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_cpu_rate_control_information
[TP]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-terminateprocess
[W]: https://learn.microsoft.com/en-us/windows/win32/api/synchapi/nf-synchapi-waitforsingleobject
[CH]: https://learn.microsoft.com/en-us/windows/win32/api/handleapi/nf-handleapi-closehandle
[SELF]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getcurrentprocess
[ABI]: https://learn.microsoft.com/en-us/cpp/build/x64-software-conventions?view=msvc-170
[AC]: https://learn.microsoft.com/en-us/windows/win32/secauthz/implementing-an-appcontainer
[ERR]: https://learn.microsoft.com/en-us/windows/win32/debug/system-error-codes--0-499-
