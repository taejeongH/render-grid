# W-SENSOR-0 SDK·CPython 고정 출처 네 항목 검증

검토 source/기준 PR HEAD `3006c2d219247e46d2f4715bff375cc1dd3221e9`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. 범위는 JOB_LIST 숫자, x64 구조 배치, ctypes 함수 서명, opaque backing 정렬 **네 가지뿐**이다. 설치/컴파일/import/실측 없이 공식 웹·GitHub 원문을 읽었다. 정적 준거 PASS와 실제 ABI/OS 실행 PASS를 구분한다.

## 출처 고정과 조회 범위

- Microsoft 공식 `microsoft/win32metadata`의 **커밋 `71033001b4479c6566546b68d32276e70a8d68b9`**에 고정했다. GitHub commit metadata의 committer 시각은2025-10-29T20:43:35Z다. 아래 `generation/WinSDK/RecompiledIdlHeaders`는 Microsoft가 관리하는 헤더 snapshot이며 유래 불명 mirror가 아니다. **로컬 설치 SDK 또는 원래 배포 SDK build 번호를 확인한 것은 아니다.** 버전 조건은 이 commit의 선언/전처리 조건에 한정한다.
- CPython 공식 `python/cpython` **`v3.12.1` 태그가 commit `2305ca51448552542b2414186252123a8dc87db7`을 가리킴**을 GitHub ref API로 확인했다. 구현·문서는 이 commit/태그에 고정했다. 현 로컬 Python image가 이 소스로 빌드됐다는 attestation은 별개 미검증이다.
- raw URL 일부는 웹 도구에서 실패했다. 필요한 파일은 동일한 고정 commit의 공식 GitHub Contents API로 원문을 메모리에서만 디코드해 읽고 blob/byte SHA를 확인했다. 로컬 SDK/소스 파일 다운로드·설치·실행0. 표의 행 번호는 웹 reader의 공백 정리 번호가 아니라 **Contents API로 읽은 원문 1-based 행**이다. 웹 조회 실패를 원문 확보 성공으로 포장하지 않았다.

| 고정 공식 원문 URI | 확인한 declaration/구현 위치 |
|---|---|
| [Microsoft WinBase.h][WB] | EX L3170~3173, 속성 bits L3507~3510, JobList13 L3531, macro L3564~3568, JOB_LIST L3963~3964 |
| [Microsoft processthreadsapi.h][PT] | PI L28~33, STARTUPINFOW L55 이하, CreateProcessW L383~397, opaque typedef L608, Init/Delete/Update L665~695 |
| [Microsoft minwindef.h][MW], [winnt.h][NT], [basetsd.h][BT], [pshpack8.h][P8], [errhandlingapi.h][EH] | DWORD/BOOL/WORD, HANDLE/WCHAR/LPWSTR, `_WIN64` ULONG_PTR·SIZE_T/DWORD_PTR, packing helper, DWORD WINAPI GetLastError(VOID) L82~87 |
| [CPython ctypes 문서][PD], [Lib/ctypes/__init__.py][PY] | 문서 L668~672 기본 alignment, L1464~1468 private LastError, L1725~1730 WINFUNCTYPE, L2012~2015 private getter, L2529~2534 _pack_; 구현 WINFUNCTYPE L114, Unicode buffer L276, WinDLL L411, getter L479~480 |
| [CPython callproc.c][PC], [cfield.c][PF], [stgdict.c][PS] | callproc L834~838 x64 ABI 선택, L922~945 LastError swap, L985 및 L1231 VOID, L248 getter; cfield L153~159 정렬; stgdict L399~418 _pack_ 기본값 및 L666/695~696 크기 정렬 |

조회한 원문 byte SHA-256의 대표 값은 WinBase `04c0011381f9f8574f5802fef439f30a4efee15d1a896f5f4b390f73ec6f409e`, processthreadsapi `85f2df775b71acb1fa2cd015daa2e3606cd405e75abc5dcf0f08ff5cb9f4afc0`, basetsd `5d2d2e61df000994771083a748ac04ecbfff43111601ddb4336ddb4e21438aef`, errhandlingapi `9caaf5ff02ab4e6537c0102789028ed1e3788f7e8b898b81382fe5aafdc0c234`다. CPython 문서 `efa9a1f6348f70e600874570754cb84758b2846fc5476a3e09024d1d3800e2f2`, __init__ `0782592567ad71097198a3afe985ac3e2ea0b9b5e75452402c9460c89a86318a`, callproc `5f1dfebb3a85e15d167a694e54572dbac963c43ad9ddf5cae8fd8bf810412910`, cfield `5e28d5c56aa157405fef811d146dd379024eca967bc5d5b88db8c65f47a3e6ca`, stgdict `2d8e03cb59b89d20c76c994fddd0626b2387fc4173f75c2365c9e17176828927`도 메모리상의 조회 bytes로 확인했다. 이는 SDK/runtime 설치·실행 무결성 proof가 아니다.

## 1. PROC_THREAD_ATTRIBUTE_JOB_LIST 숫자

source `scripts/g2_job_list_contract.py:3`은 `0x0002000D`, `g2_job_list_native.py:update:159~160`은 이를 속성 키로 전달한다. [WB]에서 JobList 번호는13, number mask는0xFFFF, input bit는0x20000이며 Thread/Additive는 FALSE다. 직접 대입하면 **`(13 & 0xFFFF) | 0 | 0x20000 | 0 = 0x0002000D`**다. 계산 스크립트/테스트 없이 선언과 산술로 대조했다.

판정 **PASS(이 고정 헤더와 숫자 일치)/P2, 코드 수정 필요 NO**. 불일치가 확증되지 않았으므로 CONTRACT_MISMATCH/P0·P1로 분류하지 않는다. `_WIN32_WINNT_WINTHRESHOLD` compile guard와 [Learn JOB_LIST 지원 조건][UP]의 Windows10/Server2016+는 숫자 계산과 다른 사실이다. 후보 descriptor의 Windows11 build≥22000/실행 시 exact build 검사는 더 좁은 프로젝트 제한이다. 여러 SDK 버전의 동일성을 조사하지 않았고 향후 값이 절대 변하지 않는다고 보장하지 않는다. 숫자 자체 확인에는 OS 실측이 필요 없지만 그 OS의 실제 지원·성공은 미검증이다.

## 2. x64 필드·packing과104/112/24

[MW]의 DWORD=unsigned long/BOOL=int/WORD=unsigned short와 [NT]의 HANDLE pointer/WCHAR/LPWSTR, [BT]의 `_WIN64` ULONG_PTR 및 SIZE_T/DWORD_PTR 정의를 [Microsoft x64 ABI][ABI]와 대조했다. Windows AMD64의 LLP64·native default 배치에서는 DWORD/BOOL4B, WORD2B, pointer/SIZE_T8B, WCHAR2B를 전제로 한다. candidate `native.py:40~58`은 각각 c_uint32/c_int32/c_uint16/c_void_p/c_size_t/c_wchar로 표현하고 `_pack_`을 설정하지 않는다. [PD]/[PF]/[PS]는 _pack_ 미지정 시 native C 기본 정렬을 사용하고 멤버·구조 끝을 그 정렬로 맞추는 구현 근거다. [P8]의 pack8 helper가 존재한다는 사실만으로 모든 include·빌드가 무조건 pack8이라고 가정하지는 않는다.

| SDK 멤버 → candidate 멤버 | x64 조건부 offset·size | source 대응 |
|---|---|---|
| STARTUPINFOW cb / reserved·desktop·title | cb0, pointers8/16/24 | native.py L42~43 |
| dwX~dwFlags8개 / x~flags | DWORD32~60 | L44 |
| wShowWindow/cbReserved2/lpReserved2 | WORD64/66, pointer72 | L45 |
| hStdInput/Output/Error | pointers80/88/96 → **size104, align8** | L46, contract.py EXPECTED_ABI startup104 |
| STARTUPINFOEXW StartupInfo/lpAttributeList | struct0, attribute pointer104 → **size112** | L48~49, L169의 cb=sizeof(EX), L170 attribute 주소. [EX]의 cb 지시와 일치 |
| PROCESS_INFORMATION hProcess/hThread/dwProcessId/dwThreadId | pointers0/8, DWORD16/20 → **size24** | L51~52, EXPECTED_ABI PI24 |

판정 **CONDITIONAL/P1(runtime 진입 전), 정적 필드·계산은 PASS; 코드 수정 필요 NO(명시한 Win AMD64 기본 ABI 안에서)**. 현재 필드 순서/폭의 확정 mismatch는 없다. 설치 SDK의 compile flags/pack·FFI·실제 sizeof/offset은 NOT_VERIFIED다. 현 source의 runtime 비교가 미도달인 상태에서 이 표를 실제 측정값으로 바꾸면 안 된다. 32bit/ARM64/다른 packing으로 일반화하거나 `_pack_=8`을 근거 없이 추가하는 수정도 하지 않는다.

## 3. ctypes 함수 서명·오류 보존

아래 `P`는 포인터 폭의 주소 전달을 설명하기 위한 표기일 뿐 새 타입/코드가 아니다. [PT]/[EH]의 WINAPI 선언과 candidate `native.py:60~70`을 대조했다.

| API·공식 의미 | candidate 서명 대응 | 판정/남은 범위 |
|---|---|---|
| Initialize: BOOL, list P/DWORD count/DWORD flags/SIZE_T* | c_int32, c_void_p/c_uint32/c_uint32/POINTER(c_size_t) | x64 정적 대응 PASS. source L132~154의 NULL query→할당→실제 초기화·오류122 처리는 [Init][INIT]/[공식 size-query 예제][AC]/[122 정의][ERR]에 근거한다. 임의 실패를122 정상 응답으로 승격하지 않음 |
| Update: BOOL, list P/DWORD/DWORD_PTR/value P/SIZE_T/previous P/SIZE_T* | c_int32, P/DWORD/c_size_t/P/c_size_t/P/POINTER(c_size_t) | DWORD_PTR와 SIZE_T는 [BT]에서 둘 다 ULONG_PTR다. x648B로 일치. flags0/NULL optional 출력과 jobs byte-size도 정적 대응 |
| Delete: VOID, list P | restype=None, c_void_p | [PC]에서 None→ffi_type_void/None 반환을 확인. BOOL/last-error 성공 판정 불가. 반환 전후 Python 중단은 UNKNOWN |
| CreateProcessW: BOOL, LPCWSTR/LPWSTR/security P/security P/BOOL/DWORD/env P/LPCWSTR/STARTUPINFOW*/PI* | L64~65의 c_wchar_p/POINTER(c_wchar)/P/P/BOOL/DWORD/P/c_wchar_p/POINTER(EX)/POINTER(PI) | prefix 구조 주소 전달은 x64 ABI 조건에서 대응한다. C 헤더의 SI*와 EX*는 타입 이름까지 같은 것은 아니며 [Create][CREATE]의 EX 허용/flags와 함께 해석해야 함. FFI 실제 호출은 미검증 |
| GetLastError: DWORD WINAPI, 인자VOID | candidate는 직접 API를 새로 바인딩하지 않고 C.get_last_error()를 사용 | [EH] L82~87은 원 API 선언. [PD]/[PC]의 private cache getter와 같은 함수라고 혼동하지 않음. use_last_error=True 함수가 cache를 채우고 직후 private getter를 읽는 경로가 맞음 |
| IsProcessInJob: BOOL, HANDLE/HANDLE/BOOL* | L66, L179~184의 HANDLE/HANDLE/POINTER(BOOL) | 보조 membership 서명 정적 대응. 실제 Job/권한/TRUE의 의미·creation-time OS 입증은 이번 네 항목 밖의 미해결 사항 |

Windows만 정의되는 [PY] WINFUNCTYPE는 stdcall/last-error flags를 만든다. [PC]는 **MS_WIN64에서는32bit FFI_STDCALL 분기를 쓰지 않고 default ABI**를 사용한다. 이를32bit x86 stack 규칙으로 오해하지 않는다. native.invoke L79~83의 set_last_error(0)→호출→get_last_error는 [PC]에서 native 전후에 system LastError/private copy를 swap하는 경로와 맞는다. TRUE에 남은 LastError를 오류로 삼지 않고 FALSE에서만 저장하는 L154/162/176의 방향도 맞는다.

[PY] create_unicode_buffer는 WCHAR2일 때 non-BMP surrogate pair와 종단NUL 공간을 포함하는 가변 배열을 만든다. candidate L171의 self.command는 호출과 그 이후 storage release까지 참조를 유지한다. jobs/storage/startup/PI도 self에 남는다. 단순 임시 Python 문자열 pointer를 수정 가능한 command buffer로 넘기는 경로가 아니다. argument conversion·audit hook·SEH·MemoryError가 원 API 호출 전인지 후인지 구분할 수 없으면 wrapper 반환/ownership을 성공으로 추정하지 않는다. cache 설명이 맞아도 그 장애 경계가 닫힌 것은 아니다.

판정 **CONDITIONAL/P1, 서명·cache 메커니즘 정적 일치는 PASS; 코드 수정 필요 NO(확정 mismatch 없음)**. BOOL/VOID/SIZE_T/Mutable LPWSTR 또는 private LastError 사용을 바꾸라는 근거는 찾지 못했다. 남은 실제 Windows·고정 Python binary/libffi·native 결과 변환·오류 주입 검증은 이번에 NOT_RUN이다. 모든 생성·종료 보조 API를 새로 감사하는 범위로 확장하지 않았다.

## 4. opaque backing alignment·용량·보존

[PT] L608은 `_PROC_THREAD_ATTRIBUTE_LIST`의 **불완전 struct 포인터 선언**이다. 이 헤더에서 내부 멤버/sizeof/alignof는 공개되지 않는다. [INIT]은 NULL query가 반환하는 byte 크기를 할당하라고 설명하고, [UP]는 attribute 값의 삭제까지 수명을 요구한다. [AC]는 HeapAlloc 예제지만 그 예제가 opaque 타입의 필요 alignment를8 또는16으로 규정한 것은 아니다.

| 현재 source | 정적으로 확인한 사실 | 확인하지 못한 것 |
|---|---|---|
| native.allocate L142: uint64×ceil(N/8) | 저장 용량은 `8×ceil(N/8) ≥ N`. contract.py L75는 양수·64KiB 한도를 먼저 확인 | opaque 타입의 요구 alignment와 이 allocator의 실제 주소/유효성.8B가 충분하다는 공식 계약 없음 |
| L143~144: Job HANDLE[1], 두 주소%8 검사 | x64에서 handle array8B라는 계산 및 실행 시 정렬 거부 코드가 있음 | 실제 실행하지 않았으므로 주소를 측정한 것 아님. pointer array 자연 정렬과 opaque list 정렬은 다른 항목 |
| self.storage/jobs/startup/command/info, L186~196 Delete/release | list와 lpValue 배열을 삭제 완료까지 강하게 유지하려는 source 구조 | native 완료 후 Python 기록 전 interruption/OOM, ctypes·borrowed Job의 실제 최종 수명 보장 |
| contract.py L83~89/94~100/105~114/130~161 | Initialize/Update/Create/Delete UNKNOWN을 분리하고 확정된 경우만 release. J는 backend가 소유/close하지 않음 | pin/retain 실패, 조기 free/close 또는 무기한 보존·Job close 보류가 실제 안전하게 회수된다는 증거 |

판정 **NOT_VERIFIED/P1, 코드 수정 필요 UNKNOWN**.8B 정렬 부족이라는 CONTRACT_MISMATCH를 확인한 것은 아니다. 반대로 현재 배열이 충분하다고 PASS할 근거도 없다. 근거 없이16B로 늘리는 것 역시 공식 계약 검증을 대체하지 못한다. 필요한 최소 증거는 이 API backing의 지원 allocator/alignment에 대한 권위 있는 명시 조건이다. 그것이 확보되면 후보 allocator가 그 조건을 충족하는지 좁게 대조해야 한다. 실제 alignment/sizeof 실측은 그 다음의 별도 승인 사항이며, UNKNOWN·무기한 retention과 hard120 회수 문제를 실측 한 번으로 일반 증명할 수 없다.

## 네 항목 요약·보존·남은 별개 경계

| 항목 | 최종 정적 판정 | 중요도 | 현재 수정 필요 |
|---|---|---|---|
|1 JOB_LIST 숫자|PASS(고정 commit에서0x0002000D 일치)|P2|NO|
|2 x64 필드/packing|CONDITIONAL, 계산104/112/24 부합, 실제ABI NOT_VERIFIED|P1 진입조건|NO(해당 기본ABI 조건), 범위 밖 UNKNOWN|
|3 ctypes 서명/cache|CONDITIONAL, 공개 헤더·CPython3.12.1과 정적 대응|P1 실행조건|NO(확정 mismatch 없음)|
|4 opaque backing|NOT_VERIFIED;8B 충분/부족 모두 확정 불가|P1|UNKNOWN|

확정 CONTRACT_MISMATCH/P0는 없다. 이번 근거에 따른 코드 수정 제안은0이다. 다음 최소 별도 승인 후보는 **opaque backing의 공식 allocation/alignment 계약 설명만 추가로 확보하는 read-only 검토**다. 확보할 권위 있는 자료가 없으면 NOT_VERIFIED에서 멈추며 같은 모델/테스트를 반복하거나 정렬을 추정 변경하지 않는다.

이 네 항목이 전부 맞더라도 creator death/hard120/M bootstrap/신규 actor·target Job0 정책/root/receiver/global logical·read16MiB는 **NOT_CLOSED**다. 후보B는 ADOPTED=NONE, Native first1 NO-GO다. 절대 wall-clock120(normal100+cleanup20), self Python1/child0/Job0, attempt1/retry0, target active1/512MiB/CPU1, freshness30/handshake5(if applicable), baseline3/sample7≤10 및 기존 한도는 변경하지 않는다. 이 문서는 일반 아키텍처/정책 설계를 추가하지 않는다.

시작 remote HEAD/base·clean own worktree 일치, 같은 thread 이전 요청 completed/현재 요청 running, root agent만 활성 확인. **신규 문서1개 외 코드/테스트/config/기존 문서·원장 변경0, suite/AST/Python·ctypes import/컴파일/native/API/DLL/Job/OS 실험/실제 receipt fixture/root 생성·cleanup0**, tests=NOT_RUN. 공식 원문은 메모리에서만 읽었고 SDK/CPython 소스를 로컬 파일로 저장하지 않았다. 기존 usageLimitExceeded 실패/별도 recovery·과거 G1/PID2/PASS/FAIL은 재분류하지 않았다.

보존 SHA: 직전 audit `7241c6100ed1fa2a307855d650e5d072c46e6aba62eeb6bfbf474517aa4c2ed6`, lifecycle `cf927ad894ebb1289d05422e4a619b9e2d3e65c737d2e2666ba954bcd4dfbffe`; pure33 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f`/evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`; prior FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d`/evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d`는 불변이다. 현재 도구7/기존 원장39/보고서20/보호도구11/최근 기록10 해시도 일치했다. 과거 suite를 이번 source PASS로 승계하지 않는다.

두 Native 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED 및 consume_handoff MOCK_ONLY/canProceed=false/stop=true, complete=false/NOT_ADMITTED/all proof=false/threadCount unsupported 불변. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft 미병합, A full SHA/B 비권고 유지. 정책 채택/ready/merge/close/실측/자동 후속 진행0. 사용자 리뷰 대기.

[WB]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/um/WinBase.h
[PT]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/um/processthreadsapi.h
[MW]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/shared/minwindef.h
[NT]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/um/winnt.h
[BT]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/shared/basetsd.h
[P8]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/shared/pshpack8.h
[EH]: https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/um/errhandlingapi.h
[PD]: https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Doc/library/ctypes.rst
[PY]: https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Lib/ctypes/__init__.py
[PC]: https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Modules/_ctypes/callproc.c
[PF]: https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Modules/_ctypes/cfield.c
[PS]: https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Modules/_ctypes/stgdict.c
[ABI]: https://learn.microsoft.com/en-us/cpp/build/x64-software-conventions?view=msvc-170
[UP]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute
[EX]: https://learn.microsoft.com/en-us/windows/win32/api/winbase/ns-winbase-startupinfoexw
[INIT]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist
[AC]: https://learn.microsoft.com/en-us/windows/win32/secauthz/implementing-an-appcontainer
[ERR]: https://learn.microsoft.com/en-us/windows/win32/debug/system-error-codes--0-499-
[CREATE]: https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw
