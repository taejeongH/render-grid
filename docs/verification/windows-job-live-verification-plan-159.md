# PR #205 실제 Windows Job 검증의 안전 실행 계획

## 결정: 계획만 제출, 다음 후보는 자식 없는 Job 기준선 1회

이번 변경은 **docs-only**다. 새 WinAPI/Job/probe/javac/java/JUnit/Gradle/서비스/실험과 새 합성 테스트는 모두0회다. 실행 허가를 새로 얻은 것으로 해석하지 않는다. 현재 `test_source_session_jupiter.py`는 javac→Jupiter로 자동 진행하므로 **이 명령을 다음 최소 gate에 그대로 사용하면 안 된다.**

권장하는 다음 단일 실행 후보는 **G1: 새 소유 Job 하나를 만들고 정확한 상한을 설정·재조회한 뒤, 자식 없이 class1/3/9의 빈 기준선을 확인하고 닫는 것**이다. G1도 아직 구현·실행하지 않았다. 아래 실행 전 보완과 별도 사용자 승인이 필요하다. G1 PASS는 과거 PID2의 원인 규명이나 프로세스 제한 집행 PASS가 아니다.

시작 때 원격 main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`와 #205 HEAD `dd95382368d7b7bc51af00b4d216ec88672b65d6`가 요청과 일치했고 소유 worktree는 clean이었다. worktree/chat 병렬 작업 metadata만 읽었다. 이번 금지 범위에 맞춰 프로세스/Docker/Job 목록 probe는 새로 호출하지 않았다. 비소유 자원·다른 Draft에 작업하지 않았다.

## 유지하는 근거와 구분

* 실제 run `75af3dbad86c4788b9039c21064abf25`: FAIL/exit1, source `cf7896c636f737478698aad0d28b2f2ba2c532e7`, raw SHA `c60aef894e7486c6dcafb3f5e31a11b597ddb305085fb69b85b3ce26ab7be9e3`. javac 시작 후 목록 길이2를 보고 중단했으며 실제 두 번째 PID는 없다. 이 원장을 수정하지 않았다.
* 합성 run `2ea66a1f0ff24d7e882dd8ddf51a8bbf`: [Python48 PASS_SYNTHETIC_ONLY](windows-job-model-synthetic-159.md), source `7d1a98992a0cddfadaa7721376ca9a932be165c5`, raw SHA `26777a5f85501c24429a7bd420bb68a510276504694cdf050f9753673a8d59c2`. decoder/오류 상태 계약만 검증했다. 이번에 재실행하지 않았다.
* 실제 Windows/Job admission·native 조회 비용·javac 완료·Jupiter17개 discovery/execution은 계속 미검증이다. PID2 원인도 미확정이다. A full SHA 유지/B 비권고/C1 HOLD/D2 미착수, #157/#159 OPEN이다.

## 현재 코드와 API 계약 검토

검토 기준 코드는 모두 `dd95382368d7b7bc51af00b4d216ec88672b65d6`다. 핵심 위치는 [members/usage L154](https://github.com/taejeongH/render-grid/blob/dd95382368d7b7bc51af00b4d216ec88672b65d6/scripts/windows_e2e_scope.py#L154), [spawn/before_resume L134](https://github.com/taejeongH/render-grid/blob/dd95382368d7b7bc51af00b4d216ec88672b65d6/scripts/windows_e2e_scope.py#L134), [close L194](https://github.com/taejeongH/render-grid/blob/dd95382368d7b7bc51af00b4d216ec88672b65d6/scripts/windows_e2e_scope.py#L194), [snapshot L111](https://github.com/taejeongH/render-grid/blob/dd95382368d7b7bc51af00b4d216ec88672b65d6/scripts/windows_job_diagnostics.py#L111), [process observer L62](https://github.com/taejeongH/render-grid/blob/dd95382368d7b7bc51af00b4d216ec88672b65d6/scripts/windows_job_diagnostics.py#L62), [runner launch L146](https://github.com/taejeongH/render-grid/blob/dd95382368d7b7bc51af00b4d216ec88672b65d6/scripts/test_source_session_jupiter.py#L146)다.

| API/경로 | 계약과 현재 구현 | 실행 계획의 판단 |
|---|---|---|
| Query class3 | DWORD4B 두 개+ULONG_PTR8B, PID offset8/첫 요소 포함16B를 기대. 새 decoder는 ReturnLength·배열 경계·count·중복/0/범위를 분리 | 합성 통과가 실제 Python/WinAPI ABI 확인은 아님. ctypes size/offset·실제 ReturnLength가 기대와 다르면 INCONCLUSIVE/STOP |
| Query class1 | Accounting48B. TotalProcesses는 누적, ActiveProcesses는 현재 연결 수. 연결 실패로 일시 증가할 수도 있음 | 목록 길이/동시 실행 JVM 수와 동일시하지 않음. class3와 별도 시각·반환 길이로 기록 |
| Query class9 | ExtendedLimit144B/BasicLimit64B를 기대. flags/active1/512MiB/affinity를 조회 | 같은 ctypes의 set/requery round-trip만으로 ABI를 독립 입증했다고 하지 않음. 예상 offsets와 반환 길이도 확인 |
| members()/usage() | legacy members는 ReturnLength를 저장하지 않는다. usage는 목록 PID에 OpenProcess/메모리 조회를 먼저 수행하며 membership을 확인하지 않음 | **G1은 이 함수를 호출하지 않는다.** 자식 gate에서도 stale PID의 메모리 정보를 비소유 대상에서 읽을 수 있는 경계를 먼저 막아야 함 |
| IsProcessInJob | 같은 열린 handle과 정확한 자기 Job으로 검사. 실패와 정상 false는 구분 | false/실패 뒤에는 상세 image/메모리 조회를 진행하지 않음. PID만 보고 자기 소유로 취급하지 않음 |
| OpenProcess | QUERY_LIMITED_INFORMATION와 SYNCHRONIZE 요청. 권한 부족·종료·PID 재사용 가능 | 오류5/87만으로 원인을 확정하지 않음. 권한 승격/재시도/강한 접근권한으로 우회하지 않음 |
| GetProcessTimes | 같은 handle의 creation으로 기대 actor를 대조. **살아 있는 프로세스의 exit time은 undefined** | 현재 exitFileTime을 무조건 쓰는 방식을 child gate 전에 보완. exit 미확정이면 null/UNDEFINED, 종료 신호 후 필요할 때만 유효 시각 조회 |
| WaitForSingleObject(handle,0) | 즉시 반환 요청이며 SYNCHRONIZE가 필요. TIMEOUT은 그 시점의 비신호 상태 | raw wait code를 보존. WAIT_FAILED일 때만 GetLastError를 의미 있게 연결. 예상 밖 code를 stale error로 꾸미지 않음 |
| GetExitCodeProcess | 259는 아직 실행 중 반환값일 수도, 잘못 사용된 실제 종료값일 수도 있음 | 259 단독 생존 판정 금지. wait·생성/종료 정보와 시각을 분리하며 하나의 원자적 생존 snapshot이라고 하지 않음 |
| QueryFullProcessImageNameW | 같은 handle에서 Win32 image 경로 조회, 길이는 문자 수. 현재 공개값은 고정 JAVA/JAVAC/OTHER 역할 | 전체 경로/인자는 공개하지 않음. 임의 경로의 Path.resolve가 외부 FS를 조회할 가능성을 child gate 전에 없애야 함 |
| CloseHandle | process handle close는 process 종료와 다름. Job의 kill-on-close는 별도 계약. 실패/이중 close를 성공으로 표시하면 안 됨 | observer/Popen/Job handle의 소유권·마지막 사용·정리 성공을 각각 기록. 프로세스 객체 참조 유지에 따른 관측 영향도 고려 |
| before_resume | suspended→Assign→affinity→identity 뒤 callback, 성공 후 resume. callback 실패는 기존 helper의 자기 프로세스 정리 경로 | child gate에서만 사용. 정지 상태 소속 확인은 이후 실행 성공의 증명이 아님. callback/native query가 멈추면 finally 진입도 보장되지 않음 |

공식 근거: [Query class1/3/9와 반환 길이](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-queryinformationjobobject), [PID 목록](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_process_id_list), [Accounting의 일시 증가](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_accounting_information), [IsProcessInJob](https://learn.microsoft.com/en-us/windows/win32/api/jobapi/nf-jobapi-isprocessinjob), [OpenProcess](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-openprocess).

개별 수명 근거: [GetProcessTimes의 exit time 정의](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocesstimes), [WaitForSingleObject](https://learn.microsoft.com/en-us/windows/win32/api/synchapi/nf-synchapi-waitforsingleobject), [GetExitCodeProcess의259 주의](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getexitcodeprocess), [image 이름·길이](https://learn.microsoft.com/en-us/windows/win32/api/winbase/nf-winbase-queryfullprocessimagenamew), [CloseHandle과 객체 수명](https://learn.microsoft.com/en-us/windows/win32/api/handleapi/nf-handleapi-closehandle).

관측자가 연 process handle과 `scope.processes`에 남은 Popen handle은 종료된 객체 참조를 유지할 수 있다. Accounting은 종료와 참조 해제 시점을 구분한다. 따라서 observer의 열기/닫기 순서도 evidence에 필요하다. **이것이 이전 첫 javac run의 두 번째 PID 원인이었다는 근거는 없다.** PID를 열기 전에는 재사용 가능성이 남고, 열린 같은 handle에서는 기대 creation mismatch를 따로 확인해야 한다.

## 실행 전에 필요한 TEST-only 보완 — 이번에는 구현하지 않음

| 우선순위/적용 gate | 정적으로 확인한 빈틈 | 필요한 최소 보완과 완료 조건 |
|---|---|---|
| P1 / G1 | 현재 entrypoint는 javac/Jupiter를 모두 호출 | 기본 NOT_RUN인 gate 전용 진입점. G1에서는 CreateProcess/spawn/Java/legacy usage/프로세스 상세 관측 호출0을 diff/정적으로 확인. 기존 runner 명령은 사용 금지 |
| P1 / G1 | 현재 elapsed는 정리 전 기록, scope.close는 별도 기본20초 deadline | 하나의 전체 deadline과 정리 reserve를 전달. 정리·원장 쓰기까지 별도 시작/종료 시각을 남김. native 호출의 hard timeout을 주장하지 않음 |
| P1 / G1 | 64 PID 검사와12 snapshot만으로 전체 기록량 상한이 나오지 않음 | 직렬화/임시 원자 파일/최종 evidence를 합친 host16MiB 사전 예산. G1은 snapshot2개/PID detail0으로 축소. 첫 raw 이상을 보존하고 같은 전체 진단을 cleanup에서 반복하지 않음 |
| P1 / G1 | class9 재조회만으로 예상 ABI/실제 제한을 독립 확인할 수 없음 | 최초 API 전 ctypes 폭/offset를 기록·대조하고, set 뒤 flags/한도/ReturnLength를 재검사. G1의 새 Job은 Total/Active/terminated0·목록0이 아니면 중단 |
| P1 / G2 이후 | 정상 여부 pure predicate는 processes 내부 조회 오류/CloseHandle 실패를 검사하지 않음. before_resume는 actor를 별도 검사하지만 POST_RESUME는 같은 강도가 아님 | 중요 단계마다 기대 actor의 same creation/image/membership, 조회 오류 및 observer handle 정리 결과를 확인. unknown이면 permit/새 프로세스/다음 gate 금지. 합성48개가 이 전체 OS 경계를 입증한 것은 아님 |
| P1 / G2 이후 | 살아 있는 actor의 exitFileTime도 현재 raw 숫자로 공개 | exitTimeValid를 명시하고 미정의 값은 null로 표시. wait raw code/exit code/조회 시각과 분리 |
| P1 / G2 이후 | 프로세스·observer handle 정리가 일부 불명확. Popen private handle과 자체 observer의 책임이 다름 | 같은 handle을 poll/wait가 쓸 수 있는 동안 강제 close하지 않음. 마지막 사용 뒤 정확히1회 해제하는 pinned Python 정리 정책 검토. 해제 미확인 시 cleanup INCONCLUSIVE/nonzero |
| P2 / G2 이후 | 임의 image 경로 `.resolve()`는 FS 조회를 수반할 수 있음 | 사전 승인한 로컬 이미지와 in-memory lexical 비교. 불명/UNC/reparse 경로를 추가 open/탐색해 역할을 추측하지 않음 |
| P2 / 모든 gate | currentPhase와 compileRuns/junitRuns가 실제 resume/engine 진입보다 먼저 갱신될 수 있음 | attempted/createdSuspended/assigned/resumed/engineObserved를 구분. runId/source/tool hash와 실제 도달 phase를 남기고 계획값을 실행 횟수로 발표하지 않음 |

이는 제품 결함 판정이나 추가 기능 설계가 아니라 **TEST 실행기 자체의 admission 조건**이다. 이번에 위 코드를 바꾸거나 테스트하지 않았다. 보완 diff·실행 계획을 리뷰하기 전 실제 gate는 BLOCKED/NOT_APPROVED 상태다. 간단한 예외 무시·timeout 확대·목록에서 PID를 빼는 방식으로 해결하지 않는다.

## 자원·시간·관측 비용

| 한도 | 유지/해석 |
|---|---|
| Job | active process≤1, commit peak≤512MiB, 사용 가능한 논리 CPU 하나의 affinity. flags에 active/affinity/memory/kill-on-close가 실제 들어갔는지 조회 |
| Java | 사용하게 되는 별도 gate에서 각 heap≤128MiB. G1/G2에는 Java0이므로 Java cap의 집행을 확인했다고 하지 않음 |
| 데이터 | 신규 host≤16MiB, payload logical read≤16MiB. G1/G2는 payload file0. metadata/로그/임시 파일도 host 합산 |
| 시간 | 전체120초 cooperative deadline, handshake 각각≤5초. 새 작업을100초 이전에 중단해 정리 reserve≤20초를 확보하되 총 deadline을 늘리지 않음 |
| 소유 범위 | 새 UUID/자기 run root/자기 Job/자기 생성 PID+creation. 비소유 Java·daemon·Docker·포트·DB·파일 변경0 |
| controller | Python은 Job 밖이다. Job commit/active1/affinity가 controller의 RSS·CPU·전체 host footprint를 제한하지 않음. 모듈/진단 상태 deep copy 비용도 별도임을 공개 |

현재 full snapshot은 class9·1·3·1·9의5 query다. 정상 관측한 PID 하나마다 명시된 WinAPI가 최대8회(Open/member/times/image/wait/exit/member/close)이므로64개라면 snapshot당 명시 호출 최대517회,12개라면6,204회가 된다. 이는 성공 경로의 코드상 산식이며 실제 비용·엄격한 전체 API 횟수 상한의 실측이 아니다. `.resolve()`/memory usage/파일 쓰기·runtime 내부 호출은 이 산식 밖이다.

또한 class3의65,536B buffer는 x64 PID를 최대8,191개 담을 수 있다. **64는 상세 조사 대상의 cap이지 raw PID·unobserved PID 목록의 cap이 아니다.** raw/legacy/미조사 배열, 최초 snapshot 복사와12개 history, staged/최종 JSON이 겹치면 “12개니까 작다”는 이유만으로 host16MiB를 보장할 수 없다. 매번 큰 history를 다시 직렬화하면 논리 metadata write도 누적된다. G1은 상세 조사0/snapshot2로 제한하고, 첫 이상에서 추가 sampling을 중단하는 좁은 설계가 필요하다. 저장 공간이 부족하면 최소 실패 receipt에 RAW_NOT_PERSISTED_BUDGET을 명시하고 nonzero로 끝낸다. 조용히 raw를 잘라 완전한 evidence라고 주장하지 않는다.

**120초는 native WinAPI를 강제로 끊는 hard 보증이 아니다.** 5초 loop 검사도 API 호출 사이에서만 작동하고, 긴 query/image/CloseHandle에 걸리면 finally까지 도달하지 못할 수 있다. kill-on-job-close도 controller가 실제로 handle을 닫아야 작동한다. 이 위험을 수용하지 않는 조건이라면 실제 probe는 BLOCKED다. 승인 없이 별도 watchdog/더 큰 Job/Job 밖 child를 추가해 우회하지 않는다.

## gate별 승인과 실행 순서 — 전부 미실행

### G1 — 다음에 권장하는 단일 승인 후보: 빈 Job 기준선

목적은 WinAPI 반환 길이/ABI·class1/3/9·정리 경로가 실제 환경에서 맞는지 먼저 확인하는 것이다. 원래 PID2나 JVM 실행을 재현하려는 단계가 아니다.

1. 실행 코드가 gate 전용인지 정적 검토하고 clean source/tool hash, 새 runId, root 소유 표식을 고정한다. Windows/Python ABI/로컬 FS/디스크·RAM을 읽기 전용으로 확인한다. 이 실제 preflight도 다음 승인 범위에 포함해야 한다.
2. 새 소유 Job 하나를 만든다. 첫 제한 설정부터512MiB/active1/단일 affinity/kill-on-close를 사용한다. 기존 helper의 임시3GiB 초기값을 새 gate의 승인 상한이라고 사용하지 않는다. 자식은 만들지 않는다.
3. limit set/requery 후 snapshot A(class9/1/3/1/9)를1회 얻는다. metadata가 정상이고 목록·Accounting이 모두0인지 검사한다. `usage()`와 OpenProcess는 호출하지 않는다.
4. 정상일 때만 snapshot B를1회 얻고 close한다. 같은 결과가 나올 때까지 polling하지 않는다. 이상이 있으면 B를 생략하고 첫 evidence 저장→cleanup으로만 진행한다.
5. Job close 성공, 원장 쓰기, 남긴 파일/정리 상태를 기록한다. 자식 생성0과 실행한 API phase를 보고한다. G2로 자동 진행하지 않는다.

**PASS_JOB_BASELINE_ONLY:** 정확한 ABI/한도/빈 Job 관측과 정리·기록이 모두 확인됨. **FAIL:** 한도·구조·소유 계약의 명백한 불일치 또는 cleanup/evidence 저장 실패. **INCONCLUSIVE/nonzero:** 권한/조회 실패·반환 의미 불명·시간 중단으로 판정할 자료 부족. 예기치 않은 PID나 count가 나오면 즉시 STOP하며 무관한 프로세스를 열어 찾지 않는다. 어느 경우에도 자동 재실행0이다.

### G2 — G1 리뷰 후 별도 승인: 자기 helper 단1개 수명

G1 통과만으로 승인되지 않는다. 재개 전·후를 관측하려면 고정된 **비Java 자기 helper**와≤5초 양방향 READY/release가 필요하다. 후보는 명시된 로컬 Python binary를 isolated/no-site/no-bytecode로 실행하고 자기 marker 두 개만 사용하는 작은 helper다. 아직 helper 코드·이미지 hash·구현은 확정/작성하지 않았다. 임의 shell command, 서비스, 네트워크 listener, 컴파일러를 골라 자동 실행하지 않는다.

순서는 **Job 이전 preflight → 정확한 상한 set/requery → 자기 helper suspended 생성 → assign/affinity/creation/image → before_resume snapshot → resume → POST_RESUME → 정상 release/exit 확인 → observer/process handle의 마지막 사용·해제 → 자기 Job 정리**다. 기대 phase별로 source SHA/runId·전체 raw PID·Accounting·한도·same-handle identity와 wait를 보존한다.

첫 PID 목록 길이2/불명 PID/조회 실패에서는 새 작업·release에 따른 정상 진행을 중단하고 firstAnomaly를 저장한다. 추가로 유리한1개가 나올 때까지 조회하지 않는다. 정리 목적의 자기 handle 조회는 별도 phase로 기록한다. 살아 있는 비소유 PID를 찾아 종료하지 않으며 자기 Job/생성한 helper만 회수한다. capture 자체가 실패하면 그 실패·미수집을 명시한다.

**PASS_OWNED_HELPER_LIFECYCLE_ONLY:** 기대 actor의 수명·소속·정리만 확인한 것. **FAIL:** 명백한 identity/예산/소유 계약 위반 또는 정리 실패. **INCONCLUSIVE/nonzero:** 종료 race/권한 부족/관측 실패로 설명 불가. PID2 발생 자체는 보수적 gate 중단 사유지만 “JVM2개 실행”이라는 결론은 아니다. 실제 프로세스 연결·시도/종료와 원인 해석은 별도 evidence 항목이다.

### G3 이후 — 원래 문제 재현과 JUnit은 다시 분리

G2 결과 리뷰 뒤 필요할 때만 **javac 한 번의 시작·종료와 Job 관측**을 별도 승인한다. JUnit으로 연결하지 않는다. 실패는 보존하고 종료한다. 그 뒤 compilation이 확인되고 자원이 안전할 때에만 Jupiter17개 discovery/execution을 또 다른 승인으로 검토한다. helper 성공/과거 standalone15 PASS/합성48 PASS는 그 대체 근거가 아니다. Gradle build+fork 동시 실행은 active1 충돌이 계속 남는다.

## 구분 가능한 것과 불가능한 것

| 관측 | 허용하는 해석 | 금지하는 해석/처분 |
|---|---|---|
| OpenProcess 오류5/87 또는 IsProcessInJob 실패 | 접근 거부/종료 race 등을 구분할 자료 부족, INCONCLUSIVE | 종료됐다고 확정·관리자 승격·재시도하여 강제 PASS |
| 새 PID가 자기 Job에 있고 다른 creation/image 역할 | 추가 연결 대상을 관측했다는 제한된 사실 | parent-child 관계나 실제 JVM 실행 시간을 센서 없이 단정 |
| class1/3 전후 값 변화 | 비원자적 시각 차이/일시 집계 가능성 | 하나의 원자적 process census, 한도 우회 확정 |
| exit 신호와 유효한 exit 정보 | 같은 열린 handle의 종료 근거 | exitCode259만으로 생존, undefined exitTime을 실제0시각으로 취급 |
| creation mismatch/소속 false | 기대 identity가 아니므로 상세조회·진행 거부 | PID 숫자만 같다는 이유로 원래 actor로 취급 |
| raw capture/cleanup 오류 | 최초 원인과 별도로 nonzero·미수집/미회수 상태 기록 | 오류를 덮고 PASS, 원장을 다시 써 실패를 제거 |

각 gate의 공개 JSON은 승인 범위·planned/attempted/observed phase·source/tool/runtime hash·runId·raw SHA·limits/query timings·raw PID/count/Accounting·고정 actor 역할·예외 유형/Win32 code·정리 결과를 포함해야 한다. private 경로/인자/stack은 공개하지 않는다. 원시 자료는 새 소유 root에 보존하고 요약과 phase별 결론을 분리한다. partial/unknown evidence를 완전한 PASS로 발표하지 않는다.

향후 실행기의 종료 매핑도 먼저 고정해야 한다. 이 문서의 PASS_JOB_BASELINE_ONLY/PASS_OWNED_HELPER_LIFECYCLE_ONLY는 **scope verdict**이며 기존 helper가 아직 모르는 status를 그대로 넘기지 않는다. 권고는 scope verdict가 제한 PASS일 때만 top-level PASS_NARROW_ONLY/exit0, FAIL은 FAIL/exit1, INCONCLUSIVE는 BLOCKED/exit4에 별도 verdict를 기록하는 것이다. 정리·최종 원장 저장 실패는 scope가 정상이어도 최종 FAIL/exit1로 덮되 최초 실행 verdict/원인을 보존한다. 이 매핑 역시 이번에 구현·실행한 것이 아니다.

## 이번 산출과 리뷰 요청

이번은 이 문서와 README 링크만 변경했다. 코드·API wrapper·tests/runners·의존성·제품/Worker/SourceSession/SourceView/SourceCapability/Path·SHA·ACK·fencing/DB/API/config·기존 원장 변경0이다. 허용된 확인은 코드·공식 문서 읽기와 docs-only diff 검사뿐이며 새 테스트/OS 실행을 하지 않았다. 새 runId나 runtime evidence도 만들지 않았다.

리뷰 결정은 **G1을 다음 승인 후보로 선택할지**, 그리고 위 P1 보완을 적용한 TEST-only gate 코드의 별도 검토를 허용할지다. 현재 실행 승인은 없다. 120초 hard 종료를 필수로 요구한다면 cooperative 한계 때문에 HOLD/BLOCKED를 유지해야 한다. 기존 Draft #205를 유지하며 ready/merge/issue close/D2/후속 자동 작업 없이 기다린다.
