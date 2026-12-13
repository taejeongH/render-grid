# PR #205 G2 실행 전 안전성 리뷰

> [R1/R5 TEST-only 후속 보완](g2-budget-custody-followup-159.md)이 checkpoint와 초기 확정 lease를 추가했다. 아래는 리뷰 당시의 finding이며 기존68 원장은 그대로다. native/creator 사망·UNKNOWN의 P1과 G2 BLOCKED는 유지한다.

## 리뷰 결론

**실제 G2는 BLOCKED/NO-GO를 유지한다.** 이 리뷰는 코드·공식 API 계약 분석과 OS 비의존 합성 검증이다. G2/Native/helper 모듈 import, WinAPI/Job/helper 프로세스, G1/JVM/JUnit/Gradle 실행은0회다. 순수 Python 검증은1회다. 문서와 GitHub 메타데이터 읽기는 실험 네트워크가 아니다.

시작 시 remote main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, PR #205 remote/local HEAD `6a111fda4cdf3c8eae03d99b2caf38cffc97415a`가 일치했고 소유 checkout이 clean이었다. git worktree 메타데이터를 읽었고 비소유 process/Job/Docker probe는 하지 않았다. 동시 active agent는 없었다. 새 PR/chat을 만들지 않았다.

아래 severity는 **차단을 해제하고 실제 G2를 실행하려 할 때의 조건부 위험도**다. 현재 제품 Worker 결함이나 실제 Windows 사고로 보고하는 것이 아니다. P0 발견은 없었지만 안전성 전체가 입증됐다는 뜻도 아니다. P1 세 가지는 미해결 blocker이며 진단 관련 P1 한 가지만 좁게 수정했다.

## Findings — 우선순위·근거·재현·확실성

| ID / severity | 파일·함수·조건 | 재현/근거와 확실성 | 처분 |
|---|---|---|---|
| R1 **P1** 정상 작업 budget 미집행 및 cleanup 시간 경계 | `g2_job_list_native.py:NativeJobList.invoke/query_class9/__init__`, `g2_single_helper.py:G2Api.call` | native factory dispatch에는 `check_time`/deadline이 없다. FRESH_EMPTY 후 size/init/update가100초를 넘겨도 Create 시작을 막을 checkpoint가 없다. `closing=True`는 G2Api의 시간 검사도 건너뛴다. 아래 fake101초 반례와 소스 AST로 확인. 실제 지연/OS 시간은 미측정 | **미해결/BLOCKED**. 정상100초·cleanup120초를 어느 경계에서 확인하고, 늦은 close를 최선 노력으로 허용할지 먼저 계약화해야 한다. 이번에 timeout/예산/정책을 바꾸지 않음 |
| R2 **P1** UNKNOWN의 열린 Job·attribute pin은 회수 보증이 아님 | `g2_controller_contract.py:run_controller` finally, `g2_single_helper.py:G2ControllerOwner.pin_references` | attr 미해제 시 Job close 보류와 registry 유지가 코드로 확인된다. controller가 살아 있으면 열린 Job과 storage, 경우에 따라 suspended child가 미확정 상태로 남을 수 있다. 종료 시점/실제 orphan 여부는 Windows 검증 필요 | **미해결/BLOCKED**. nonzero와 cleanup pending은 성공이 아니다. pin은 최대1 owner 참조를 유지할 뿐 bounded disposal/진행 보장을 제공하지 않음 |
| R3 **P1** native 반환과 Python 기록 사이 creator 사망·OOM·hang | `g2_job_list_native.py:invoke/initialize/update/create/delete`, factory `create_suspended` | native 성공 뒤 `get_last_error`/tuple/flag/dict 기록 전 중단 가능한 Python 경계가 있다. TRUE 관측 flag+complete info가 없는 결과는 UNKNOWN으로 보존하지만, kernel 부분 생성/rollback/creator 사망의 최종 상태는 코드·문서만으로 확정할 수 없음. 지속 OOM에서는 오류 기록 자체도 할당 실패 가능 | **미해결/BLOCKED**. 정보가 없다는 이유로 child0/반환 FALSE로 단정하거나 PID/info만으로 제어하지 않는다. 정리 보증 해결로 표현하지 않음 |
| R4 **P1** snapshot 진단 복사 실패가 이미 관측한 원인을 가림 | `g2_controller_contract.py:run_controller.snapshot` | 기존 순서는 `deepcopy(observed)` 후 원인 기록이었다. owner가 오류 tuple을 반환한 직후 복사에 MemoryError를 주입하면 원인보다 복사 오류가 먼저 기록될 수 있다. 코드상 확정, 실제 메모리 압박 실험은 하지 않음 | **최소 수정/합성 한정 확인**. 알려진 오류를 먼저 기록하고 복사 실패는 secondary로 남김. `snapshotCaptureIncomplete=true`로 불완전함 명시. 일반적인 OOM/creator 사망 해결은 아님 |
| R5 **P2** finally custody 재조회 실패 시 기존 confirmed 정보도 사용하지 않음 | `g2_controller_contract.py:run_controller` finally의 `confirmed=False`, `g2_single_helper.py:G2ControllerOwner.custody` | 본문에서 완전 lease를 확인했더라도 finally의 로컬 custody 조회가 실패하면 개별 child handle 정리를 건너뛴다. attr 해제 확정이면 Job close는 가능하나 Wait/exit는 미확정이다. 코드상 확인. 현재63 회귀의 CUSTODY 오류 주입은 첫/후속 조회 모두 실패하므로 마지막 조회만 실패하는 세분 경계는 이번 NOT_TESTED | 보수적 실패이며 허위 PASS는 아님. cached immutable handle lease를 쓸 수 있는지 별도 최소 검토/회귀가 필요. 이번에 제어 권한을 확장하지 않음 |

고정 검토 소스 링크: [R1 native dispatch](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_job_list_native.py#L66), [R1 closing 시간 검사](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_single_helper.py#L52), [R2 Job close 보류](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_controller_contract.py#L207), [R2 registry](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_single_helper.py#L389), [R3 Create 반환 기록](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_job_list_native.py#L146), [R5 custody 재조회](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_controller_contract.py#L162).

### R1의 순수 반례는 안전성 테스트가 아니다

새 원장의 `openP1BudgetFinding`은 `REVIEW_COUNTEREXAMPLE_NOT_SAFETY_PASS`다. fake backend의 시간값을99.99→Update 뒤101로 바꾼 뒤 같은 `create_suspended()`를 호출했다. `fakeElapsedAtCreate=101.0`, `factoryAcceptedExpiredFakeClock=true`였고 native `invoke` AST의 직접 deadline guard는 false였다. **실제101초 대기나 Windows 호출을 한 것이 아니다.** 이 결과를 normative 동작으로 유지하라는 회귀 assertion을 추가하지 않았으며, 이후 budget 보완 시 이 witness는 함께 재검토해야 한다.

AST20/20이 통과한 채로도 R1이 남는다는 점이 중요하다. AST 검사는 금지 route/guard/연결 구조를 확인할 뿐 시간·자원·모든 예외 의미를 증명하지 않는다. 이번 리뷰는 budget 처분 정책을 새로 확정하거나 실제 gate를 여는 작업이 아니다.

## 반환 결과와 attribute 수명 재검토

[Initialize 계약](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist)은 NULL size-query와 실제 초기화를 구별한다. 도구는 size-query FALSE/122 및 bounded size만 승인한다. [Update 계약](https://learn.microsoft.com/cs-cz/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)은 lpValue가 attribute list 삭제까지 유효해야 한다고 명시한다. [Delete](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-deleteprocthreadattributelist)는 VOID이므로 BOOL/오래된 last-error로 성공 판정을 만들면 안 된다.

| 경계 | 관측이 확정된 경우 | 결과 불명/중단의 실제 코드 처분과 잔여 위험 |
|---|---|---|
| size-query | 예상 FALSE/122와 유한 size를 검사. TRUE/다른 error/0·overflow 거부 | 이 단계만으로 initialized라고 취급하지 않음. native hang이면 다음 Python 검사/정리 실행 보장 없음 |
| Initialize TRUE/FALSE | TRUE이면 Delete 의무, FALSE이면 초기화된 list라고 추측하지 않고 storage 해제 가능 | TRUE 뒤 Python flag 기록 전 중단은 UNKNOWN. list 유효성 추측 Delete 없이 buffer/Job 참조 유지. 영구 회수는 미해결 |
| Update TRUE/FALSE | 이미 initialized인 list. FALSE/예외이면 Create0. Delete를1회 시도 | UNKNOWN에서도 Create로 넘어가지 않음. Python이 control을 되찾아 synchronous call이 끝난 것으로 취급할 수 있는 범위에서 initialized list 정리 시도. native hang/abrupt death는 finally 수행 보장 없음 |
| Create TRUE+complete | `last_create=SUCCESS_RETURN_OBSERVED`와 완전한 같은 info, membership/identity를 결합. handle lease만 승인 | flag 기록 전 UNKNOWN은 nonzero PID/info만으로 custody 승인하지 않음. snapshot/receipt 기록 전 creator 사망까지 증명하는 flag는 아님 |
| TRUE+incomplete/FALSE | incomplete는 성공/완료로 취급하지 않음. FALSE면 partial output을 소유 handle로 승격하지 않음 | 개별 불명 handle을 close/terminate하지 않음. Job close가 가능해도 exit 확인으로 표시하지 않음 |
| Create UNKNOWN | 정상 다음 단계·Resume0, attribute storage와 Job HANDLE 배열 유지 | Job close도 보류. fake는 backend 참조가 남음을 확인했지만 실제 association/rollback/완전 정리는 NOT_TESTED |
| Delete 완료/미완료 | VOID 반환 관측 후 storage/Job 배열/startup/command 참조 해제 가능. process info/child handles는 별도 유지 | 반환/flag 기록 중단은 DELETE_OUTCOME_UNKNOWN. 재Delete/조기 release를 하지 않으므로 leak/pin 가능성이 남음 |
| release_storage 중단 | Delete 반환이 확정됐어도 각 Python 참조 변경/결과 기록은 별도 경계 | 부분 참조 해제 후에도 미확정이면 보수적으로 Job close 보류. 불필요한 retention 가능성을 성공으로 세지 않음 |

현재 adapter는 BOOL 반환 직후 thread-local last_error를 읽고 FALSE 응답에 numeric error를 남긴다. 하지만 그 읽기/tuple 생성 전 Python 중단을 원자적으로 기록하는 장치가 아니다. Update/Initialize flag도 마찬가지다. `ctypes` 서명과 expected x64 layout 검토는 실제 ABI/Windows build의 호출 결과를 대신하지 않는다. native module은 이번에도 import하지 않았다.

## creator 사망과 마지막 Job handle 조건

[CreateJobObjectW](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-createjobobjectw)는 NULL security attributes일 때 handle이 상속되지 않으며 NULL name은 anonymous Job이라고 설명한다. 현재 코드가 그렇게 생성하고, CreateProcess는 `bInheritHandles=false`이며 DuplicateHandle/OpenJobObject/추가 helper를 호출하는 경로가 없다. 이는 **명시적 상속·복제 경로가 없다는 코드 근거**이지 외부 debugger/다른 권한 주체의 handle 부재까지 조회·입증한 것은 아니다.

[KILL_ON_JOB_CLOSE 계약](https://learn.microsoft.com/en-us/windows/desktop/api/winnt/ns-winnt-jobobject_basic_limit_information)은 **마지막 Job handle**이 닫힐 때 **이미 Job에 연결된** 프로세스들을 종료하는 조건이다. [프로세스 종료 문서](https://learn.microsoft.com/en-us/windows/win32/procthread/terminating-a-process)는 종료되는 프로세스의 handle들이 닫히지만 부모 종료 자체가 자식 종료를 뜻하지 않는다고 설명한다. [CloseHandle](https://learn.microsoft.com/en-us/windows/win32/api/handleapi/nf-handleapi-closehandle) 역시 process/thread handle close가 그 process/thread를 종료하는 동작은 아니라고 구별한다.

| creator 사망 시점 | 코드/문서로 말할 수 있는 범위 | 확정할 수 없는 범위 |
|---|---|---|
| Job 생성 전 또는 Init/Update 이전/중간, Create 미호출 | 이 flow가 helper Create를 아직 호출하지 않았음 | 반환 미기록 Job/attribute의 모든 kernel cleanup latency/원장 완성 |
| CreateProcessW 진입 중 | JOB_LIST 단일 handle과 suspended 초기 thread를 요청하는 코드 | 부분 생성·Job association·rollback이 creator 사망과 어떤 원자성을 갖는지. child0/Job 밖 child 존재를 둘 다 단정하지 않음 |
| Create TRUE와 Job membership 확인 후 | 문서상 Job 소속·마지막 handle·kill-on-close 조건이 모두 맞으면 associated helper 종료 대상 | 모든 handle이 정말 마지막인지, 실제 종료 완료 시각·Wait/exit·receipt 기록. 프로세스2 실행 여부도 추측 금지 |
| Resume/READY/release/exit 대기 | 정상 child/Job 분리, parent가 소유한 handle들이 종료 시 닫히는 일반 계약 | Python finally/registry pin/5초 poll의 실행과120초 내 종료를 abrupt death에서 보장하지 못함 |
| child exit 관측 후 또는 CloseHandle 중간 | 관측된 exit와 close attempt를 별개 사실로 보존해야 함 | close 반환 기록 전 중단/재사용된 handle 값에 대한 재close 안전성. 코드가 재close하지 않는 것은 보수적 처분 |

[Microsoft의 JOB_LIST 설명](https://devblogs.microsoft.com/oldnewthing/20230209-00/?p=107812/)은 전통적인 suspended Create→Assign의 고아 window와 생성 시 할당 대안을 설명한다. 이 설명을 모든 부분 실패·creator 중단·native hang의 rollback 계약으로 확대하지 않는다. 사용자 승인 없는 watchdog/anchor/새 child/권한 우회로 검증하지 않았다.

## R4 최소 수정과 실제 검증

수정 소스는 **`b53de68e70f4581032547dddcf590a92da049ca5`**다. [snapshot 함수](https://github.com/taejeongH/render-grid/blob/b53de68e70f4581032547dddcf590a92da049ca5/scripts/g2_controller_contract.py#L55)에서 known error/형식 검증 오류를 먼저 기록한 뒤 진단을 복사한다. 복사 오류는 secondary에 두고 `snapshotCaptureIncomplete=true`로 표시한다. 복사 실패 시 완전한 firstAnomaly row를 만들었다고 주장하지 않는다. writer도 실패할 수 있고 지속 OOM에서는 오류 recorder 자체의 할당까지 실패할 수 있으므로 R3 전체 해결이 아니다.

새 `scripts/test_g2_safety_review_synthetic.py`는 G2/native/helper 대신 pure controller와 fake만 import한다. copy 함수를 자기 Python scope에서 잠시 교체하고 finally로 복원한다. MemoryError/KeyboardInterrupt는 예외 객체를 주입한 것이며 실제 메모리 압박/OS signal/외부 스레드 실험이 아니다.

- 새 runId: `174386c933254fb6a04909edcd35b7f1`
- **suite1회, 68/68 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0. 동일 source 재실행0. fail-fast runner 사용.
- 기존 controller63개를 현재 소스에서 회귀 실행하고 R4 사례5개를 추가했다. 과거63 원장은 수정하거나 대체하지 않았다.
- AST20/20은 위 suite의 구조 검사에 포함되며 native20개 검증이 아니다. R1 clock witness는 별도 순수 자료 수집이고 안전성 testcase PASS로 합산하지 않는다.
- [새 원장](g2-safety-review-174386c933254fb6a04909edcd35b7f1-evidence.json) SHA256 **`e87bcf92e8859c7be8b5f769c48278db28d303e26eef52627e3a93974c5232e1`**.
- Python -B/3.12.1, tool/source hashes와 자기 interpreter executable SHA256 `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`를 기록했다. executable 파일 hash이며 loaded DLL/runtime 전체 보증이 아니다. private 경로·stack은 공개 JSON에 없다.

이번 코드 변경은 pure controller의 진단 순서11줄 추가/2줄 제거와 review 검증 script뿐이다. factory/native/helper/제품 코드를 고치거나 새 deadline/정리 정책을 도입하지 않았다. 나머지는 문서/README/새 원장이다. 원장의 PASS는 R4 한정 회귀와 모델 오류 보존에 대한 것이며 리뷰 결론은 **NO-GO**다.

## 예산·한계·다음 최소 gate

Job active1/commit512MiB/CPU1, Java heap128MiB 미사용, host logical16MiB, payload0, 120초 cooperative/cleanup reserve20초/handshake5초 계약은 변경하지 않았다. 실제 Job·memory·CPU 제한을 집행/측정한 것이 아니다. source/JSON만 생성했고 fake IO 외 OS 정리 대상0, payload fixture0, pycache0이다. controller는 Job 밖이므로 Job 제한이 controller heap/stdlib/diagnostic allocation을 제한한다는 주장도 없다. `G2Artifacts.write`는 staged/final을 합산하지만 native/FS hang과 R1의 checkpoint 누락을 해결하지 않는다.

다음 최소 보완 후보는 R1의 **정상 budget callback을 factory/adapter까지 전달하는 TEST-only 계약**이다. normal100초/cleanup120초의 check 위치, 기한 후 close 최선 노력과 미회수 중단의 충돌을 먼저 결정해야 한다. R2/R3의 UNKNOWN 참조/열린 Job/creator 사망을 실제 정리 성공으로 표현하지 않는 기준도 함께 리뷰해야 한다. R5는 마지막 custody 조회만 실패하는 더 작은 오류 주입으로 cached lease 사용 여부를 검토할 수 있다. 이번에 자동 착수하지 않는다.

이 조건들이 남아 있으므로 별도 실제 실행 승인만으로 현재 코드를 실행 가능하다고 선언할 수 없다. gate 해제/WinAPI probe/G1/G2/JVM/Gradle/ready/merge/D2는 수행하지 않는다. A full SHA/B 비권고/C1 HOLD, #157/#159 OPEN 및 PR #205 Draft·미병합 리뷰 대기를 유지한다. G1 PASS·PID2 FAIL·합성48/lifecycle37/Job List37/controller63 및 모든 이전 원장은 불변이다.
