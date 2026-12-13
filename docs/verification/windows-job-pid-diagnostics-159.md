# PR #205 Windows Job PID 관측의 정적 분석과 다음 진단 계약

## 현재 결론

**이전 PID 목록 길이2의 원인은 확정하지 못했다.** class3의 원시 헤더/PID/반환 길이와 Accounting이 이전 원장에 없다. 새 진단 코드는 작성했지만 이번에는 import/WinAPI probe/Job 생성/javac/JUnit/Gradle/JVM/실험을 모두 실행하지 않았다. 17개 JUnit 실제 검증은 계속 NOT_TESTED다. 기존 실패를 PASS로 재분류하지 않는다.

시작 시 원격 #205 HEAD `953f5df0a038c6d6964694057e10f3bf4826fbe8`와 main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`이 요청과 일치했고 소유 worktree는 clean이었다. 다른 worktree와 기존 Java PID32648은 읽기 전용으로 확인했다. 다른 브랜치 전환·프로세스 변경·자원 정리는 하지 않았다.

## 변하지 않는 과거 사실

run `75af3dbad86c4788b9039c21064abf25`, source `cf7896c636f737478698aad0d28b2f2ba2c532e7`의 판정은 **FAIL/exit1** 그대로다. [원본 evidence 복사본](source-session-junit-75af3dbad86c4788b9039c21064abf25-evidence.json)의 SHA256 `c60aef894e7486c6dcafb3f5e31a11b597ddb305085fb69b85b3ce26ab7be9e3`, private controller log SHA256 `06c631068496ee8b64306c518010a4408cc5990ec4c3471719c9428b65258c59`를 읽기 전용으로 재확인했다. 파일을 고치지 않았다.

관측은 다음 범위뿐이다. active1/512MiB/affinity1 설정과 재조회가 성공했고 javac PID32084/creationFileTime134411015884949081의 최초 membership이 확인됐다. 이후 `usage()['pids']` 길이 최대2 때문에 runner가 중단했다. 원장의 `peakObservedActiveProcesses`는 이 **목록 길이**이지 Accounting.ActiveProcesses 측정값이 아니다. javac 완료 exit는 없고 Jupiter 실행은0이다. 두 번째 PID/이미지/생성 시각/실행 여부는 모르며, 지금 남은 다른 PID를 그 당시 두 번째 PID로 추측하지 않는다.

## 구조체와 호출 순서 검토

근거 코드는 [공용 TEST Job helper](../../scripts/windows_e2e_scope.py), [PR #205 runner](../../scripts/test_source_session_jupiter.py)다. 아래 크기는 Windows x64 ABI에서 **기대되는 레이아웃을 정적으로 대조한 것**이다. 이번에 새 코드를 import하여 측정한 결과가 아니다.

| QueryInformationJobObject class | 구조체·필드 | Windows x64 기대 위치/크기 | 기존 구현의 한계 |
|---|---|---|---|
| 3 | DWORD assigned, DWORD listed, ULONG_PTR pids[] | DWORD4B, pointer8B, PID 배열 offset8, 첫 요소 포함 구조체16B | offset8/c_size_t는 정적으로 일치. 반환 길이와 raw header를 저장하지 않음 |
| 1 | LARGE_INTEGER4개 + DWORD4개인 BasicAccounting | 크기48B, TotalProcesses36/ActiveProcesses40/TotalTerminatedProcesses44 | 기존 helper는 이 class를 조회하지 않음 |
| 9 | BasicLimit + IO counters + SIZE_T4개 | BasicLimit64B, ExtendedLimit144B | 설정/재조회는 같은 ctypes 선언을 사용하므로 round-trip만으로 ABI 정확성의 독립 증명이 되지 않음 |
| BasicLimit 내부 | flags/active/affinity | offset16/40/48 | 기존 선언 순서·기본 alignment와 정적으로 일치. 명백한 offset 오류는 찾지 못함 |

class3의 assigned는 이 조회에 저장해야 할 PID 수이고 listed는 버퍼에 실제 반환된 수다. 누적 생성 수인 Accounting.TotalProcesses와 같지 않다. nested job이면 하위 job의 프로세스도 목록에 포함된다. [Microsoft PID 목록 구조체](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_process_id_list).

기존 `members()`는 65,536B 버퍼에 `lpReturnLength=NULL`을 전달한다. 헤더 두 DWORD를 읽고 assigned>listed만 거부한 다음 offset8의 배열을 읽는다. 바깥 버퍼보다 큰 배열이면 ctypes가 실패할 수 있지만, API 반환 데이터 길이 안에 있는지·assigned==listed인지·중복/0 PID인지는 독립 확인하지 않는다. **이 누락은 진단상의 약점이며 지난 길이2를 잘못 파싱했다는 증거는 아니다.** class3 지정 자체는 공식 API와 맞다. [QueryInformationJobObject 계약](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-queryinformationjobobject).

기존 실행 순서는 다음과 같다.

1. runner가 Job 한도 set/requery를 완료한다. helper의 초기 기본값은 첫 spawn 전에 승인값으로 덮어쓴다. 그 사이 프로세스를 생성하지 않는다.
2. `scope.spawn`이 CREATE_SUSPENDED|CREATE_NO_WINDOW로 자기 프로세스를 만들고 AssignProcessToJobObject, affinity, identity를 확인한 뒤 resume한다.
3. **이전 구현에서는 resume 후** runner가 membership/identity를 다시 확인했다. resume와 이 확인 사이에는 프로세스 상태가 바뀔 수 있다.
4. `while process.poll() is None` 다음에 `usage()`가 class9→class3→각 PID 메모리 조회를 수행했다. poll과 목록 조회는 하나의 원자적인 관측이 아니다.
5. `usage()`는 OpenProcess 실패87을 exit race일 수 있다고 건너뛰지만, 반환하는 pids 목록은 줄이지 않는다. 따라서 RSS를 합산한 대상 수와 목록 길이가 같다고 보장할 수 없다. 이전에 실제로 이 분기가 실행됐는지는 모른다.

## 가설과 구분할 증거

특히 Accounting.ActiveProcesses도 “동시에 실행 중인 JVM 수”의 완전한 센서는 아니다. Microsoft는 한도 위반으로 연결이 실패한 프로세스 때문에 값이 일시 증가할 수 있고, 종료와 참조 해제 후 감소한다고 설명한다. TotalProcesses에는 그런 연결 시도도 포함되며 TotalTerminatedProcesses는 한도 위반 종료 수다. **active1과 숫자2의 관측만으로 OS 제한 무효를 결론낼 수 없다.** [Accounting 계약](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_accounting_information).

| 가설 | 현재 근거/한계 | 다음 관측이 구분할 수 있는 것 |
|---|---|---|
| 헤더/길이/정렬 파싱 문제 | 기대 ABI는 맞지만 실제 raw bytes·return length 없음 | 헤더 hex, assigned/listed/필요 길이/반환 길이/pointer 크기, 원시 PID와 legacy 목록 대조 |
| 종료 중 PID/연결 실패 후 일시 집계 | 공식 계약상 가능한 메커니즘. 지난 run에서 발생했다는 증거 없음 | Accounting 전후 total/active/terminated, 각 handle의 exit 신호/exit time/code, 목록 변화 |
| 실제 추가 프로세스 연결/자식 생성 시도 | root javac 최초 PID만 알려져 있다. 두 번째를 java/conhost 등으로 특정할 수 없음 | 자기 Job membership과 생성 시각·고정 이미지 역할. 새 PID가 있어도 parent-child lineage나 실제 실행 시간을 단정할 수 없음 |
| nested job 집계 | API는 하위 job을 포함. 지난 계층/하위 job 원장은 없음 | 소속·집계 차이를 기록하되 부모 계층/자식 생성의 완전한 증명은 여전히 없음 |
| PID 재사용/조회 사이 종료 | 목록과 OpenProcess는 다른 시점 | 같은 열린 handle의 생성 시각과 기대 PID+creation 비교. OpenProcess 실패만으로 재사용을 확정하지 않음 |
| limit/ABI 설정 문제 | active1 재조회는 성공. 잘못된 설정이라고 확정할 근거 없음 | flags와 limit/ABI 길이의 반복 관측. 같은 선언의 재조회만으로 모든 배포 ABI를 입증하지 않음 |

프로세스 연결 시 active 상한을 넘으면 AssignProcessToJobObject는 실패하고 해당 프로세스가 종료될 수 있다. 자식 연결과 nested 집계도 이 계약과 구분해야 한다. [AssignProcessToJobObject](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-assignprocesstojobobject). 과거 로그가 이 분기를 확인한 것은 아니다.

## 추가한 TEST-only 진단

새 [windows_job_diagnostics.py](../../scripts/windows_job_diagnostics.py)는 호출 시에만 자기 Job을 조회한다. import만으로 Job/프로세스/WinAPI 실험을 시작하는 진입점은 없다. 공용 `members()/usage()`의 파싱·메모리 합산은 바꾸지 않았다. 대신 runner에 보조 관측을 붙여 기존 목록과 비교할 수 있게 했다.

* class3를 단 한 번 조회해 raw header/PID 목록과 ReturnLength를 보존한다. 전체 버퍼·필요 길이·포인터 폭·중복·0 PID를 검사한다. 불완전한 값을 안전한 PID로 간주하지 않으며 재조회로 유리한 결과를 고르지 않는다.
* class1 Accounting과 class9 limits를 목록 전후에 각각 조회한다. query별 monotonic 시작/종료 시각을 붙인다. 이들은 **비원자적**이며 숫자 차이를 곧바로 모순이나 실행 수로 바꾸지 않는다.
* 전체 raw PID 목록과 trigger가 된 legacy usage 목록을 저장한다. 최대64개 대상에 대해 한 번씩 읽기 전용 관측하며 초과/5초 초과는 미관측 목록과 이유를 남긴다. raw PID 자체를 잘라 “정상1개”로 만들지 않는다.
* OpenProcess는 QUERY_LIMITED_INFORMATION|SYNCHRONIZE만 요청한다. VM_READ/TERMINATE/SET/권한 승격은 없다. **IsProcessInJob으로 자기 Job 소속이 아니면 추가 identity 조회 없이 handle을 닫는다.** 생성 시각/이미지 역할/exit 신호·code·후속 membership은 같은 handle로 읽는다. 기대 actor의 creation/image 비교로 PID 재사용·불일치를 표시한다. [IsProcessInJob 계약](https://learn.microsoft.com/en-us/windows/win32/api/jobapi/nf-jobapi-isprocessinjob).
* 공개 이미지 값은 명시 JDK의 JAVA/JAVAC와 일치하는지, 또는 OTHER_IN_OWNED_JOB인지만 기록한다. 실제 경로와 명령 인자는 저장하지 않는다. 다른 Job/전체 시스템을 열거하거나 프로세스를 종료·조작하는 기능은 이 진단 모듈에 없다.
* WaitForSingleObject(handle,0)의 exit 신호와 GetExitCodeProcess를 함께 남긴다. code259만 보고 실행 중이라고 단정하지 않는다. OpenProcess/조회/CloseHandle 실패는 유형과 Win32 error만 보존하며 exit race 또는 권한 부족을 추측으로 성공 처리하지 않는다. [zero-time wait 계약](https://learn.microsoft.com/en-us/windows/win32/api/synchapi/nf-synchapi-waitforsingleobject).

`WindowsScope.spawn`에 선택적 `before_resume` hook만 추가했다. 기본값은 None이라 기존 caller 흐름은 그대로다. #205 runner만 **suspended→assigned→identity→읽기 전용 snapshot→resume** 순서로 사용하도록 작성했다. 이 hook이 실패하면 기존 helper의 자기 suspended process 정리 경로로 들어가며 다른 프로세스를 대상으로 바꾸지 않는다. **이번에 이 경로를 실행해 확인하지는 않았다.**

runner는 PRE_SPAWN/SUSPENDED_ASSIGNED_BEFORE_RESUME/POST_RESUME/POST_EXIT/최초 이상/BEFORE_CLEANUP을 분리한다. legacy `check()`의 목록 길이>1 중단 조건을 유지한다. 별도 Accounting/구조체 관측이 불완전해도 다음 JVM·permit 단계로 조용히 진행하지 않는다. 기존 key는 호환을 위해 남기고 새 `peakObservedJobPidListLength`로 센서 의미를 명확히 한다. poll 결과와 actor/PID/시각도 별도로 저장한다.

새 실행 root에만 `job-observations.json`을 원자 교체하고, 첫 이상 snapshot은 `firstJobAnomaly`로 한 번만 보존한다. 최대12개 stage snapshot 이후에는 누락 횟수를 표시한다. 최초 원인인 primaryFailure와 후속 record_failure/정리 오류는 분리한다. 최초 오류를 기록하는 동안 진단·JSON 저장이 실패해도 원래 오류를 덮지 않고 secondaryDiagnosticErrors/diagnosticWriteErrors에 남긴다. 단 정상 진행 중의 진단 저장 실패는 nonzero 중단이다. final evidence 저장/정리 실패도 기존 finalize_result의 FAIL 계약을 유지한다.

OS 조회는 비차단 방식으로 요청하지만 각 native query 자체의 종료 시간 상한을 이번 정적 검토로 보장하지 못한다. 5초/64개 cooperative budget과 기존 전체120초 검사를 유지한 설계이며, 추가 관측의 실제 시간/메모리·Job membership은 **NOT_TESTED**다. 상한을 늘리거나 Job을 분리해 우회하지 않는다.

## 이번 정적 확인과 남은 gate

수행한 것은 read-only source/공식 문서 검토, Python `-B`를 통한 새 모듈·변경 runner/helper **AST parse 3개**, `git diff --check`, 원본 SHA 비교다. AST에서는 진단 모듈에 spawn/kill/Terminate/SetInformation/AssignProcess 호출이 없음을 확인했다. 모듈 import/새 decoder test/WinAPI 실행·실험은0회다. AST 성공은 ctypes ABI/실행 안전성/Jupiter PASS가 아니다. 새 runtime evidence도 만들지 않았다.

이번 변경 경계는 TEST script/문서뿐이다. Java source/test/launcher, 제품 SourceCapability/SourceSession/SourceView, Worker caller, SHA 검증/Path/ACK/fencing/Gradle deps/DB/API/config와 기존 모든 evidence는 불변이다. protected opener UNSUPPORTED와 protectionAttested=false를 유지한다. A full SHA/B 비권고/C1 HOLD/D2 보류, #157/#159 OPEN이다.

다음 최소 gate는 별도 승인 하에 **OS를 호출하지 않는 합성 class3 버퍼 decoder·오류 보존 단위 검증**을 먼저 수행하는 것이다. 이는 실제 Job 동작의 증명이 아니다. 그 결과와 새 진단의 footprint/실행 계획을 리뷰한 뒤에야 동일 active1/512MiB/CPU1 예산의 한정된 재실행을 별도로 승인할 수 있다. 이번에는 javac/JUnit/Gradle/JVM/Job probe를 시작하지 않으며 자동 재시도도 없다. PR #205는 검증 미완료 Draft로 리뷰를 기다린다.

후속 별도 승인으로 [순수 합성 검증48개](windows-job-model-synthetic-159.md)를1회 수행했다. 이는 OS를 호출하지 않은 decoder·오류 상태 검증이며 이 문서의 기존 정적 분석/과거 FAIL을 재분류하지 않는다. 실제 Job/JVM/JUnit17개는 계속 미검증이다.
