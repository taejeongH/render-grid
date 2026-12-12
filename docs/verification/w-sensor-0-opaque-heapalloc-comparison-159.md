# W-SENSOR-0 opaque backing: HeapAlloc와 ctypes의 마지막 정적 비교

- 검토 source/PR HEAD: `c61b62749f4db8f4198234d4df8b4f9b06194da6`; base/main: `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
- 범위: 공식 웹 원문과 고정 소스 읽기만. 신규 문서 이 파일 1개. 코드·테스트·설정·기존 문서·증거 변경 0, suite/import/AST/native/실제 filesystem fixture 실행 0. 정책 `ADOPTED=NONE`.
- 시작 시 원격/로컬 HEAD 일치, 소유 worktree clean, 현재 검토 외 활성 bridge 작업/agent 경합 없음과 아래 보존 해시를 확인했다. 과거 PASS/FAIL을 이번 source 실행으로 전이하지 않는다.

## 1. 서로 다른 세 주장

| 주장 | 공식 근거와 한계 | 판정 |
| --- | --- | --- |
| HeapAlloc은 Windows x64에서 16바이트 정렬을 제공한다 | [HeapAlloc](https://learn.microsoft.com/en-us/windows/win32/api/heapapi/nf-heapapi-heapalloc)의 `MEMORY_ALLOCATION_ALIGNMENT`: `_WIN64` 분기는 16, 그 외 분기는 8. 반환 영역은 요청 크기 이상이며 free/reallocate 전까지 이동하지 않는다. | 공식 확인 PASS |
| Microsoft attribute-list 예제는 HeapAlloc을 사용한다 | [Launch an AppContainer](https://learn.microsoft.com/en-us/windows/win32/secauthz/implementing-an-appcontainer)의 NULL size query → `HeapAlloc(GetProcessHeap(), 0, AttributesLength)` → Initialize/Update 순서. 예제의 allocator 선택 사실이다. | 공식 확인 PASS |
| opaque attribute list는 최소 16바이트 정렬을 요구한다 | [Initialize](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist)는 SIZE_T byte 길이 query와 충분한 공간 할당을 요구한다. 조회한 선언/본문에는 최소 정렬 숫자가 없다. 예제의 allocator로부터 필수 최소치를 역추론할 수 없다. | NOT_VERIFIED / P1 |

공식 헤더 고정점은 Microsoft `win32metadata` commit `71033001b4479c6566546b68d32276e70a8d68b9`다. [winnt.h L134/L137](https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/um/winnt.h#L134)의 정렬 상수와 [processthreadsapi.h L608](https://github.com/microsoft/win32metadata/blob/71033001b4479c6566546b68d32276e70a8d68b9/generation/WinSDK/RecompiledIdlHeaders/um/processthreadsapi.h#L608)의 불완전 struct 포인터 선언을 대조했다. 해당 snapshot은 로컬 SDK 설치/build 또는 실제 opaque layout 증거가 아니다. 내부 struct 정의나 별도 최소 정렬 계약은 확보하지 못했다.

## 2. 현재 source와 CPython에서 확인된 범위

`scripts/g2_job_list_native.py` L132–145의 `size_query/allocate`는 SIZE_T `N`을 받아 `c_uint64 * ceil(N/8)`와 Job HANDLE 배열을 보유하고 두 주소의 `%8 == 0`을 검사한다. 할당 용량은 `8*ceil(N/8) >= N`이다. `g2_job_list_contract.py` L5/L75는 N을 양수·최대 65,536 bytes로 제한한다. 이 길이 계산과 8바이트 주소 검사는 opaque 타입의 요구 정렬 또는 모든 ctypes 주소의 16바이트 정렬 증명이 아니다.

고정 CPython은 v3.12.1 commit `2305ca51448552542b2414186252123a8dc87db7`이다. 실행·import 없이 공식 저장소 원문을 읽었다.

| 소스 지점 | 확인한 구현 | 확정할 수 없는 것 |
| --- | --- | --- |
| [_ctypes.c L2936–2961](https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Modules/_ctypes/_ctypes.c#L2936) `PyCData_MallocBuffer` | 작은 값은 객체 내부 `b_value`, 큰 값은 `PyMem_Malloc(dict->size)`를 사용한다. NULL이면 MemoryError, 외부 buffer는 0으로 초기화한다. | 모든 buffer가 같은 allocator·주소 정렬을 가진다는 보장 |
| [ctypes.h L67–94](https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Modules/_ctypes/ctypes.h#L67), [_ctypes.c L2735–2741](https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Modules/_ctypes/_ctypes.c#L2735) | inline union과 별도 `b_ptr`를 구분하며 소유한 외부 buffer는 PyMem_Free한다. | PyMem_Malloc 경로의 특성을 inline 주소에도 그대로 적용하는 추론 |
| [pycore_obmalloc.h L131–136](https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Include/internal/pycore_obmalloc.h#L131) | 포인터 폭 >4인 기본 pymalloc 구현의 ALIGNMENT는 16이다. | uint64 배열 전체의 공개적·무조건적 16바이트 계약 |
| [공식 memory.rst L624–645](https://github.com/python/cpython/blob/2305ca51448552542b2414186252123a8dc87db7/Doc/c-api/memory.rst#L624), 같은 문서 PyMem_SetAllocator | 기본 pymalloc은 MEM/OBJ domain에서 사용되며 512 bytes 초과는 raw allocator로 간다. build/runtime 설정과 allocator 교체 경계가 있다. | 현재 실행 이미지의 allocator 설정/빌드·실제 주소 또는 Windows runtime layout |

따라서 기본 pymalloc의 16바이트 구현 상수만으로 `N`이 다른 모든 inline/external buffer와 실제 배포 runtime을 증명하지 않는다. 반대로 uint64 기반이라는 이유만으로 실제 주소가 16바이트 정렬이 아니라고도 단정하지 않는다. 이 검토는 어떤 주소도 실측하지 않았다.

## 3. 할당·소유권·실패 비교

| 경계 | 현재 ctypes 후보 | Microsoft HeapAlloc 패턴을 채택한다면 |
| --- | --- | --- |
| 정렬/길이 | 8바이트 단위 반올림, `%8` 검사. opaque 필요 정렬은 미확인 | x64 반환 주소 16바이트 계약과 query N 이상 용량. opaque 최소 정렬을 알아냈다는 뜻은 아님 |
| pointer와 수명 | `self.storage/jobs/startup/command/info` strong refs; L151/160/170에서 같은 backing 포인터 사용 | heap handle·원래 반환 pointer·N·Job 배열 참조를 별도로 계속 소유해야 함. 보정 pointer를 원래 pointer 대신 free하면 안 됨 |
| 초기화/해제 | native L186–196 Delete 후 참조 해제; process/thread/Job은 여기서 닫지 않음 | Delete 완료가 확인된 뒤 같은 heap의 원래 pointer를 HeapFree. borrowed process heap과 owned allocation을 혼동하지 않음 |
| 할당 실패 | Python MemoryError 및 할당/기록 사이 중단. 부분 배열 소유도 확인 필요 | NULL/예외와 반환 뒤 Python 기록 전 중단. HeapAlloc 실패는 SetLastError를 호출하지 않으므로 cached error를 원인으로 보고하면 안 됨 |
| 해제 실패/UNKNOWN | contract L130–161은 Initialize/Delete/Update/Create 불명에서 조기 release를 제한·pin | HeapFree BOOL/오류와 반환 전후 중단을 추가로 다뤄야 함. 재시도·이중 free·UNKNOWN을 성공 처리할 수 없음 |
| byte accounting | backing RAM·Python 객체/allocator overhead. 파일 logical/read16MiB와 별도 | heap allocation/overhead·FFI/loader 비용 추가. 기존 파일 예산이나 target Job cap으로 자동 집계되지 않음 |
| 추가 실행 표면 | 현재 native gate로 비활성인 ctypes 후보 | GetProcessHeap/HeapAlloc/HeapFree binding과 소유권·오류 경계 추가. 실제 사용/호출 수/예산은 별도 승인 대상이며 self sensor 10-call 계획에 몰래 포함하지 않음 |

[Update](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)는 attribute 값의 list 삭제까지 수명을 요구한다. 현재 contract L143–153은 불명 Update/Create 및 초기화/삭제 불명에서 backing과 borrowed Job의 조기 해제를 피한다. 이것은 완전 회수 증거가 아니며 지속 pin도 메모리/handle 압박과 누수 위험을 남긴다. [HeapFree](https://learn.microsoft.com/en-us/windows/win32/api/heapapi/nf-heapapi-heapfree)는 같은 heap의 원래 pointer와 이중 free 금지를 요구한다. HeapAlloc으로 바꿔도 UNKNOWN/creator death/hang/OOM과 마지막 Job handle 문제는 사라지지 않는다.

수동 16바이트 정렬도 단순 해결책으로 권고하지 않는다. over-allocation 길이, base와 adjusted pointer, lifetime, 원래 allocator와 free 규칙, 중단 시 소유권을 추가 검증해야 하기 때문이다.

## 4. 최종 판정 및 반복 조사 종료

- **확정된 코드 계약 위반: 없음.** 8바이트가 충분하다는 공식 근거도, 불충분하다는 공식 근거도 확보하지 못했다. 따라서 **NOT_VERIFIED/P1 유지, 코드 변경 필요 UNKNOWN**이다. P0 또는 CONTRACT_MISMATCH로 승격하지 않는다.
- 공식 HeapAlloc 경로는 명시적 allocator 정렬 근거를 제공하지만 현재 구현의 오류 확정이나 전체 native 안전성 증명은 아니다. 무조건 16바이트 변경 지시는 하지 않는다.
- 새로 제시되는 권위 있는 opaque 정렬 계약/지원 ABI 보장이 없다면 **동일 source-only 정렬 조사를 여기서 종료**한다. 실제 Windows에서 우연히 얻는 주소 하나도 계약 증거로 승격하지 않는다.
- 다음 최소 단계는 구현이 아닌 **사용자 정책 결정 1개**다. 현재 조건을 그대로 유지하여 NO-GO를 보존할지, 또는 공식 HeapAlloc 패턴을 채택하는 미실행 코드 준비의 추가 native 호출·heap 소유권·UNKNOWN 위험을 별도 승인 대상으로 검토할지 선택해야 한다. 후자도 이번 턴에는 미채택이며 native 활성화/실측 승인과 별개다.

absolute hard120(normal100+cleanup20), self Python1/child0/Job0·신규 actor 금지, attempt1/retry0, target active1/512MiB/CPU1, global logical/read16MiB, freshness30, 후보 baseline3+sample7≤10은 불변이다. M bootstrap/actor·Job 정책, root/receiver, runtime/DLL/ABI attestation, creator death/회수는 NOT_CLOSED이며 이 정렬 검토로 닫지 않는다. 후보 B `ADOPTED=NONE`; Native first1 **NO-GO**. 두 unconditional WINDOWS_SENSOR_BIND_BLOCKED, caller MOCK_ONLY/canProceed=false/stop=true, proof=false/complete=false/NOT_ADMITTED/threadCount unsupported 유지. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합.

## 5. 보존 원장 및 기록 경계

| 기존 artifact | 보존 SHA-256 |
| --- | --- |
| sdk-ctypes-four-items 보고서 | `e91c603b05fc415a48e5840ffc5192165a8fc57f640786df9485d80bff2f6c20` |
| job-list-mslearn-audit 보고서 | `7241c6100ed1fa2a307855d650e5d072c46e6aba62eeb6bfbf474517aa4c2ed6` |
| pure33 raw | `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` |
| pure33 evidence | `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed` |
| prior FAIL raw | `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` |
| prior FAIL evidence | `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` |

이번 suite/실제 Native/실제 fixture는 모두 0/NOT_RUN이다. 공식 source 조회·Git metadata/hash 확인과 이 문서 기록을 실제 파일 I/O 검증으로 세지 않는다. 과거 원장·문서의 수정/재분류는 없다. 최종 문서 SHA와 문서 commit/원격 PR HEAD는 자기 참조를 피하여 완료 보고에 기록한다.
