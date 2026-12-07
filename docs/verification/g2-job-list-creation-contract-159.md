# G2 생성 시 Job 할당: 차단된 TEST 구현과 순수 검증

> 후속으로 [G2 controller 수명 통합과 별도 합성 원장](g2-controller-lifecycle-integration-159.md)을 추가했다. 아래는 factory 구현 당시의 기록이다. 기존 원장은 그대로이며 실제 G2/native BLOCKED는 유지한다.

## 현재 결론

`PROC_THREAD_ATTRIBUTE_JOB_LIST`와 `STARTUPINFOEXW`를 사용하는 **TEST-only 생성 factory**를 구현했다. 기존 사후 `Create suspended → Assign` 방식은 활성화하지 않았다. **G2 실제 실행은 계속 BLOCKED/NO-GO**다. 구현·AST·fake 결과가 native atomicity나 무조건적인 정리를 입증하지 않는다.

이 작업은 기존 PR #205만 보완한다. 시작 시 remote main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, remote/local HEAD `8b27daeb15d20d9b9cfad07d1465c7f2e2f96386`가 일치했고 소유 checkout은 clean이었다. git worktree 메타데이터를 읽었고 다른 checkout 변경은 없었다. 비소유 프로세스·Job·Docker probe는 하지 않았다. 실험 네트워크도 없었으며 공식 근거 문서와 GitHub 메타데이터만 읽었다.

## 구현 경계와 호출 흐름

| 파일 | 구현한 책임 | 이번에 실행한 것 |
|---|---|---|
| `scripts/g2_job_list_contract.py` | 고정 helper descriptor, size-query/initialize/update/create/membership/delete 순서를 backend와 공유. OS import 없음 | fake backend로 순수 함수 호출 |
| `scripts/g2_job_list_native.py` | x64 ctypes 구조체/서명, aligned storage, Job HANDLE 배열, class9 재조회, 생성 시 Job 할당 adapter | **import0/실행0**, 소스 AST만 읽음 |
| `scripts/test_g2_job_list_synthetic.py` | fake buffer/Job/process/thread의 수명과 예외, native/legacy gate AST 검증 | suite1회 |
| `scripts/g2_single_helper.py` | 기존 execute/Create 차단 유지, 사후 Assign dispatch도 명시 거부 | import0/실행0 |

순수 `descriptor()`는 명시 Python 이미지, 고정 `g2_marker_helper.py`, `-I -S -B`, runId/source/Python SHA/helper SHA와 root만으로 command를 만든다. 임의 command나 shell을 받지 않는다. 문자열 검사는 소유권·실제 경로·실행 이미지의 runtime hash 검증을 대체하지 않는다. 이 preflight는 향후 승인된 G2 owner가 해야 한다.

새 native 경로는 현재 G2 `execute()`에 연결하지 않았다. `try_create()`는 gate가 BLOCKED이면 backend 생성 전 반환한다. 생성자와 native dispatch도 gate를 먼저 확인한다. ctypes import/WinDLL/ABI 평가는 생성자 gate 뒤에 있으며 이번에는 어느 모듈도 실제 import하지 않았다. CLI flags로 해제되지 않는다. 기존 Create/Assign signature와 dormant 코드는 역사적 구현으로 남아 있지만 dispatch는 둘 다 거부한다. fallback·PID 재open·anchor·watchdog는 없다.

gate가 언젠가 별도 리뷰로 바뀌더라도 이 factory는 **suspended creation lease만** 반환한다. `api` backend와 결과를 caller에게 넘기며 같은 process/thread handle을 backend에 계속 보관한다. 실패에도 tuple을 버리고 끝내면 안 된다. Resume/READY/release/종료·receipt·Job cleanup과의 실제 연결은 아직 없다. 이 때문에 현재 실행 준비 완료가 아니다.

## 공식 계약과 정적 ABI 검토

- [UpdateProcThreadAttribute](https://learn.microsoft.com/cs-cz/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)의 JOB_LIST는 순서 있는 Job handle 배열이며 Windows10/Server2016 이상을 명시한다. 현재 TEST descriptor는 더 좁은 Windows11 build≥22000만 허용하고 실제 adapter는 지정 build 일치와 Python `win-amd64`를 요구한다. 실제 플랫폼 capability probe는 하지 않았다.
- [Microsoft의 생성 시 Job 할당 설명](https://devblogs.microsoft.com/oldnewthing/20230209-00/?p=107812/)은 suspended 생성 뒤 Assign 사이의 고아 window를 설명하고 JOB_LIST를 대안으로 제시한다. 그 설명을 모든 creator 중단·부분 실패·native hang의 정리 보증으로 확대하지 않는다.
- [STARTUPINFOEXW 계약](https://learn.microsoft.com/en-us/windows/win32/api/winbase/ns-winbase-startupinfoexw)은 STARTUPINFOW 뒤 attribute pointer를 두며 `cb=sizeof(STARTUPINFOEX)`를 요구한다. [CreateProcessW 계약](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw)에 따라 EXTENDED_STARTUPINFO_PRESENT를 포함한다.
- [Microsoft SDK header](https://github.com/microsoft/win32metadata/blob/main/generation/WinSDK/RecompiledIdlHeaders/um/WinBase.h)의 enum13과 INPUT bit `0x20000`로 JOB_LIST=`0x2000D`를 확인했다. 생성 flags=`0x08080004`는 NO_WINDOW+EXTENDED_STARTUPINFO_PRESENT+SUSPENDED이며 breakaway는 포함하지 않는다.

| 항목 | Windows x64 정적 기대값/구현 |
|---|---|
| scalar | DWORD/BOOL32bit, HANDLE/SIZE_T/DWORD_PTR64bit, WCHAR16bit |
| STARTUPINFOW / STARTUPINFOEXW | 104B / 112B, attribute pointer offset104, cb112 |
| PROCESS_INFORMATION | 24B. 반환 process/thread handle과 PID/TID는 별도 확인 |
| Update Job 값 | HANDLE 배열 원소1개, cbSize8B. handle inheritance와 JOB_LIST 인자 전달은 다른 개념 |
| 호출 규약 | `WINFUNCTYPE(..., use_last_error=True)`로 WINAPI 계약 표현. Windows x64에서 실제 평가하지 않음 |
| Create 인자 | explicit lpApplicationName, mutable UTF-16 command buffer, inheritHandles=false, flags고정, STARTUPINFOEX pointer |
| 한도 | caller가 새 자기 Job에 먼저 exact active1/512MiB/CPU1/kill-on-close 설정. adapter는 class9 반환 길이·한도·peak를 Create보다 앞서 재조회 |

위 값은 expected descriptor와 AST 검토값이다. **실제 ctypes sizeof/offset/호출 ABI는 NOT_TESTED**다. runtime에서 기대값과 다르면 생성하지 않도록 구현했다. Job은 factory가 생성하거나 소유권을 추측하지 않는다. caller는 새 UUID root/credential 없는 고정 helper 이미지와 소유 Job, empty 기준선을 확인해야 한다. 기존 G1 PASS가 새 Job의 실제 빈 상태를 자동 보장하지 않는다.

## Attribute 수명과 오류 처리

[InitializeProcThreadAttributeList](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist)로 먼저 NULL/attributeCount1/flags0 size-query를 한다. TEST 계약은 예상 FALSE와 ERROR_INSUFFICIENT_BUFFER122, size1~65536B만 허용한다. 예상 size-query 실패는 일반 API 실패와 구별한다. 실제 초기화는 별도 단계다.

opaque backing은 `c_uint64` 배열로 8바이트 정렬하고 1원소 Job HANDLE 배열을 함께 보관한다. Update 값의 수명은 [API 문서](https://learn.microsoft.com/cs-cz/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)대로 attribute list 삭제까지 유지한다. canonical descriptor를 별도로 재생성해 command/flags/크기 등을 임의 변경한 요청은 native precheck에서 거부하도록 했다.

| phase 결과 | Delete/메모리 의무 | child/Job 책임 |
|---|---|---|
| precheck/size-query/allocate 실패 | 초기화된 list로 취급하지 않음. 이미 확보한 storage만 release 가능 | Create0. caller Job만 남음 |
| Initialize FALSE 확정 | initialized=false, Delete 호출0, storage 해제 | Create0 |
| Initialize TRUE, 반환 size 불일치 | initialized=true이므로 Delete1회 후 release | Update/Create0 |
| Initialize native 결과 UNKNOWN | 잘못된 pointer에 Delete를 추측 호출하지 않음. buffer를 backend에 유지, FAIL | 초기화 정리 불명. caller가 backend 수명을 버리지 않아야 함 |
| Update FALSE/예외 | TRUE로 초기화된 list의 Delete1회 | Create0. winerror/최초 phase 보존 |
| Create FALSE 확정 | Delete1회 후 release | 부분 output으로 handle custody를 승인하지 않음. PID 재open0 |
| Create TRUE+완전 반환 handles | membership 확인 뒤 Delete1회. process/thread handle은 해제하지 않음 | 같은 반환 handle의 caller cleanup 의무. membership 거부여도 known handle custody는 남음 |
| TRUE지만 handles 불완전 | Delete1회. 성공 verdict 아님 | childCleanupRequired=true, exact handle 제어 권한은 미확정. caller Job 정리와 증거가 필요 |
| Create UNKNOWN/중단 | list가 더 필요 없다고 단정하지 않음. Delete를 defer하고 storage/Job 배열 유지 | membership/exit 미확정. cleanup pending+FAIL. 재Create/Assign/추측 제어0 |
| Delete 반환 관측 | storage/Job 배열/startup/command 참조 해제 가능 | parent Job과 child handles는 별도 소유 |
| Delete 예외/중단 | 삭제 결과 UNKNOWN. buffer release 금지, cleanup error 별도 | child 의무가 없어지지 않음 |
| release-storage 실패 | 최초 오류를 덮지 않는 cleanup error | suspended lease를 정상 완료로 표현하지 않음 |

[DeleteProcThreadAttributeList](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-deleteprocthreadattributelist)는 **VOID**다. FALSE나 오래된 last-error를 반환 성공/실패로 해석하지 않는다. BOOL 호출의 last-error는 native 반환 직후 별도 값으로 확보하고 실패 응답의 numeric error를 결과에 보존한다. Delete는 반환을 관측했다는 사실만 기록한다. 예외가 없었다고 모든 native cleanup을 입증한 것은 아니다.

`firstFailure`, `secondaryErrors`, `cleanupErrors`는 분리한다. 공개 결과에 handle address·실제 command·private 경로·stack을 쓰지 않는다. 일부 raw ctypes 예외는 고정 type/code로 요약되므로 native 상세 원인까지 확정한 센서가 아니다.

## Caller 소유권과 아직 없는 통합

factory는 빌려 쓴 Job을 닫지 않는다. caller가 Job을 한도 설정/조회부터 마지막 CloseHandle까지 소유한다. 성공하면 suspended child handle lease가 추가된다. 실패하면 `confirmedHandleCustody`와 `childCleanupRequired`를 독립적으로 읽어야 한다. UNKNOWN은 자식0도, Job 밖 자식 존재 확정도 아니다.

합성에서는 정상 Delete 뒤 caller가 기존 순수 cleanup 모델로 같은 fake handle을 wait/terminate/wait/close하고 마지막에 fake Job을 닫는 순서를 확인했다. **실제 native child 정리 callback·G2 Resume·READY-release·exit handshake와 연결해 실행한 것이 아니다.** 이 통합이 없는 채로 새 factory만 호출하는 것을 허용하지 않는다. 반환 backend를 보관하지 않으면 UNKNOWN attribute/handle의 수명 근거가 없어지는 위험도 남는다.

creation-time Job 할당을 문서상 의도대로 사용하더라도 Create가 반환되지 않거나 creator가 중단되는 모든 지점의 kernel atomicity/rollback·last Job handle close·child exit를 이 코드가 증명하지 않는다. Job close의 kill-on-close는 실제 association과 마지막 handle 조건에 의존한다. child wait/exit 증거와 같은 뜻이 아니다. 기존 사후 Assign gap을 재도입하지 않았지만 P1 전체 native 안전성은 여전히 미해결이다.

## 이번 실제 수행한 정적·합성 검증

실행 source commit은 **`a0a5a8ed972be64c3733cdf690db4db27830b532`**다. 이후 문서/README/새 JSON만 추가했다.

| 항목 | 결과 |
|---|---|
| Python -B AST parse | 변경 관련4파일 문법 읽기. native/controller/helper import0 |
| 새 runId | `72bc0163f74b457a803b03891c9df599` |
| 순수 suite 실행 | **1회, 37/37 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0. 재실행0 |
| 사례 범위 | 정상 size-query/init/update/create/delete, size/error/overflow 거부, 초기화 FALSE/성공 뒤 size 불일치/결과 불명, Update 실패, Create FALSE/UNKNOWN/불완전 handles, membership 거부, Delete·release 오류, 최초 원인 보존, fake caller handle 정리 순서 |
| AST6case | native entry/constructor/dispatch gate, module import 부작용 부재, legacy Assign/PID reopen/shell 경로 부재, 기존 Create/Assign 차단, STARTUPINFOEX 형태·VOID Delete 확인. 위37개 안에 포함 |
| 실제 ABI/WinAPI/Job/G2/helper/G1/JVM/JUnit/Gradle | **실행0 / NOT_TESTED**. JUnit17 미실행 |

[새 원장](g2-job-list-synthetic-72bc0163f74b457a803b03891c9df599-evidence.json) SHA256 **`396c840fd0e7f92122ca213dba5a0efae011a81fda15070a89f4b02f3ebbbeca`**. Python3.12.1, source/tool byte hash, case별 결과, expected ABI와 actualNativeAbi=NOT_TESTED를 기록했다. 37은 JUnit discovery가 아닌 Python unittest method 수이며 일부 descriptor method 안에 추가 subcase가 있다. 이전 lifecycle37과 합산해 native coverage로 주장하지 않는다.

원장은 변경하지 않고 [후속 런타임 파일 metadata](g2-job-list-synthetic-72bc0163f74b457a803b03891c9df599-runtime.json)를 별도 추가했다. Python -B로 자기 interpreter executable103,192B만 읽은 SHA256은 `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`이고 metadata JSON SHA256은 `f24d219439465a35cca86c87481e83e1f85082bbef52ecd00462aee20836ac56`이다. 이 metadata 읽기는 test 재실행이나 OS/Job probe가 아니며 suite는1회 그대로다. exe 파일의 후속 해시이며 이전 프로세스의 loaded DLL 전체/완전한 런타임 공급망/실행 중 불변성을 입증하지 않는다. 공개 경로는 남기지 않았다.

이번 파일 byte/hash는 실제 소스/JSON의 기록이다. ABI·size-query·Job 제한·process 수치와 handle은 모두 fake 또는 기대값이다. 실제 메모리·CPU·active process/Job peak 수치를 만들어 채우지 않았다. 실험 Job·fixture·socket·helper를 생성하지 않아 OS 정리 대상도 없다. 새 소스/문서/JSON만 worktree에 추가했고 pycache0을 확인했다. 기존 host logical16MiB/payload0, active1/512MiB/CPU1, Java heap128MiB 미사용, 120초 cooperative/20초 정리 reserve/5초 handshake 계약을 증액하지 않았다. native hang에서 hard deadline 보장은 없다.

순수 재현 명령(실제 G2 실행 명령 아님):

```powershell
python -B scripts/test_g2_job_list_synthetic.py --source-commit <clean-source-sha> --run-id <new-id> --output <new-file>
```

## 다음 별도 승인 전에 필요한 것

1. 차단된 factory의 x64 typedef/서명/attribute buffer 수명/Windows 버전·nested Job·단일 handle-list 조건을 코드 리뷰한다. native ABI나 반환 실패를 정적으로 입증했다고 간주하지 않는다.
2. factory 반환 lease와 실제 G2 owner의 Resume/5초 handshake/first anomaly/종료/CloseHandle/receipt 경계를 연결하는 최소 TEST-only 설계가 필요하다. 실패·UNKNOWN에 대해 backend 참조와 cleanup pending을 보존하고 기존 Assign fallback을 두지 않는다.
3. 동기 WinAPI가 반환하지 않으면 120초 cooperative timeout/finally가 hard cleanup을 보장하지 못한다. 이 위험과 새로운 native 경로에 대한 별도 실행 승인 없이는 실제 검증을 시작하지 않는다. G1의 위험 수용은 승계되지 않는다.

현 단계는 **구현됨/미실행/BLOCKED**다. 기존 G1 `3e42d8…` PASS_JOB_BASELINE_ONLY, PID2 `75af3d…` FAIL/원인 미확정, decoder 합성48, lifecycle 합성37, 기존 AST17 원장 및 모든 raw는 불변이다. A full SHA/B 비권고/C1 HOLD/D2 미착수/#157·#159 OPEN을 유지한다. Draft #205 리뷰 대기이며 ready/merge/issue close/실제 G2/다음 gate를 자동 진행하지 않는다.
