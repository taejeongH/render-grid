# G2 잔여 native P1: 보장 범위와 실행 전 차단 조건

## 결론과 이번 검토 범위

**G2 BLOCKED / 실행 NO-GO를 유지한다.** 이는 사용자를 대신한 위험 수용 결정이 아니라, 현 코드가 요구된 회수·시간·증거 조건을 충족했다고 입증할 수 없다는 기술적 판단이다. R1/R5의 합성 검증은 native 안전 검증이 아니다. UNKNOWN 반환, creator 사망, native hang, 지속 OOM을 항상 회수한다고 주장할 수 없다.

2026-12-10 읽기 전용 검토의 고정 소스는 PR #205 HEAD **`dba310201e0794143bf737ca893ead02fd756583`**다. 원격 main/base **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**, OPEN Draft, 소유 checkout clean을 시작 전에 확인했다. 동일 native 대화의 현재 turn이 이번 요청임을 확인했고 새 대화·PR·병렬 작업을 만들지 않았다. 다른 worktree는 목록만 읽었고 수정하지 않았다.

이번 변경은 이 보고서와 README 링크뿐이다. 실행 코드의 새 결함을 재현·수정하는 단계로 범위를 넓히지 않았다. **신규 합성 suite 0회, 신규 AST 실행 0회, 실제 Windows probe/Job/helper/G1/G2/JVM/JUnit/Gradle 실행 0회**다. 아래 소스 대조는 정적 읽기이며 실행 테스트 PASS가 아니다. Git 메타데이터 확인과 공식 문서 조회는 G2 실험이 아니다.

## 우선순위별 독립 판단

기존 R 번호를 유지한다. 잔여 위험은 실제 사고가 발생했다는 보고와 구별한다. **P0 신규 확인 없음**은 안전성 전체 입증을 뜻하지 않는다.

| 항목 | 수준 | 파일·함수·조건 | 근거와 확실성 | 판단 |
|---|---|---|---|---|
| R1 예산 | 기존 P1의 제한적 보완 | `CooperativeBudget.normal/guarded_native`, factory 각 phase, `NativeJobList.invoke/query_class9`, `G2Api.call` | 100초 이상 관측 시 새 정상 dispatch 거부, cleanup은 기한 때문에 막지 않음. 전후 fake 검증은 기존178 원장에 있음. 검사와 C 호출 사이 스케줄링·native 정지까지 막는 보장은 없음 | 보완 유지. hard deadline·native 회수 보증은 미입증 |
| R5 custody | 기존 P2의 제한적 보완 | `run_controller` 초기 custody와 finally, `G2ControllerOwner.lease_identity/lease_current` | 초기 확정 동일 backend/scalar lease만 이용. 최종 조회 자체가 불능일 때만 제한적 fallback. 명시적 mismatch와 최초 UNKNOWN/FALSE/incomplete는 거부. 이것은 kernel handle 유효성/ABA 보증이 아님 | 보완 유지. UNKNOWN 회수 권한으로 확장 불가 |
| R2 참조 보존과 열린 Job | **P1 미해결** | `run_controller` pending·pin·CLOSE_JOB_DEFERRED, `pin_references` | storage 미해제 시 Job close 보류. registry는 최대 한 owner를 강하게 보존하지만 종료 시한/회수 서비스가 없음. controller가 살아 있으면 Job과 가능한 suspended child가 미확정 상태로 남을 수 있음 | BLOCKED. pin 성공을 cleanup 성공으로 쓰지 않음 |
| R3 native 반환과 기록 사이 중단 | **P1 미해결** | `NativeJobList.invoke/initialize/update/create/delete`, `create_suspended`, `G2Api.call` | C 반환→last_error→Python tuple/flag/dict 기록은 하나의 원자적 durable 작업이 아님. 지속 OOM은 오류 기록·finally·pin 자체도 실패시킬 수 있음. creator 종료/OS hang의 최종 kernel 상태는 미검증 | BLOCKED. FALSE/child0/회수 완료로 추정 금지 |
| 정상 종료와 강제 종료 증거 | **P1 미해결의 별도 조건** | `wait_exit/terminate/close_child_handle/close_job`, controller cleanup | known handle 정리·Wait·exitCode·Job close를 분리한 점은 코드로 확인. Terminate 요청 또는 Job close만으로 관측된 exit를 대체하지 않음. native 호출 자체가 멈추면 후속 관측 불가 | 정상 모델의 성공 조건은 타당하나 실제 Windows 검증 필요 |
| 원장 완결성 | **P1: 장애 시 증거 누락 가능** | `record_failure`, `snapshot`, `write_receipt`, `G2Artifacts.write`, `execute` | 최초 오류 우선, staged/readback, receipt+최종 summary 결합 규칙은 있음. 지속 OOM/creator 사망/저장 실패면 receipt·summary 자체가 없을 수 있음. 저장된 중간 PASS receipt가 최종 성공을 뜻하지 않음 | 증거 없음=성공 아님. nonzero/불완전 원장은 FAIL 또는 INCONCLUSIVE로 별도 보존해야 함 |
| 재현 메타데이터 | **P2 실행 전 보완 과제** | `G2ControllerOwner.prepare`의 `names`/`sourceCommit` | 현재 파일 hash 목록에 새 `g2_safety_contract.py`가 없음. sourceCommit은 전달받은 값이며 이 함수가 Git HEAD/clean을 독립 확인하지 않음. 외부 source 고정과 일부 실제 tool hash를 혼동할 수 있음 | native gate 해제 전 source 고정+전체 직접 의존 hash의 대조 계약 필요. 이번에는 코드/과거 원장 변경 없음 |

핵심 소스 링크는 모두 위 고정 HEAD 기준이다: [factory](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_job_list_contract.py#L56), [native 호출/last-error](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_job_list_native.py#L70), [controller](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_controller_contract.py#L42), [owner custody](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_single_helper.py#L289), [pin/Job close](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_single_helper.py#L423), [budget](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_safety_contract.py#L11).

## Windows 공식 계약: 사실과 조건부 추론

다음은 2026-12-10 조회한 Microsoft Learn의 계약을 요약한 것이다. 문서에 없는 creator 중단 시 내부 rollback 순서/최대 종료 시간을 추가로 가정하지 않는다.

| 공식 계약 | 현재 소스와의 대응 | 문서가 보장하지 않는 부분 |
|---|---|---|
| JOB_LIST는 child에 할당할 Job handle 목록이며 Windows10/Server2016 이상 지원. `lpValue`의 값은 attribute list 삭제까지 유지 | `self.jobs` 1개 배열과 `self.storage`를 backend가 보유. caller Job 수명도 별도 유지 | UNKNOWN 결과의 Python custody 확정이나 hang의 완료 시간 |
| Initialize의 NULL size query는 의도적으로 오류를 반환하고 크기를 제공. 초기화 뒤 attribute 추가, EXTENDED_STARTUPINFO_PRESENT 사용, 완료 후 Delete | size probe122, initialize/update/create/delete 순서와 크기 제한을 구현 | Python 예외의 모든 경계에서 native 초기화가 끝났는지 자동 판별 |
| STARTUPINFOEX의 `StartupInfo.cb`는 `sizeof(STARTUPINFOEX)` | x64 예상112, adapter의 실제 ctypes size/offset 비교, mutable command buffer | 이번 환경에서 ABI·지원 여부가 실제 확인됐다는 주장 |
| CreateProcess는 TRUE/FALSE 반환. TRUE여도 프로세스 초기화 완료 전에 반환할 수 있음 | TRUE 뒤 complete handles, membership, PID/creation/image, Resume, READY를 별도 확인 | TRUE 하나로 helper 정상 실행·종료·원장 완결을 확정 |
| DeleteProcThreadAttributeList는 VOID이며 반환값 없음 | BOOL/last_error 성공으로 재해석하지 않음 | Delete가 반환했으나 Python 기록이 중단된 상태에서 완료 여부 추론 |
| PROCESS_INFORMATION의 hProcess/hThread는 사용 후 CloseHandle 필요. PID는 재사용 가능 | 원래 반환 handle lease만 사용, PID reopen 금지 | partial output/같은 숫자 handle만으로 권한 추정 |

근거: [UpdateProcThreadAttribute](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute), [Initialize](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist), [STARTUPINFOEXW](https://learn.microsoft.com/en-us/windows/win32/api/winbase/ns-winbase-startupinfoexw), [CreateProcessW](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw), [Delete](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-deleteprocthreadattributelist), [PROCESS_INFORMATION](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/ns-processthreadsapi-process_information).

Job List는 생성 시 할당 경로라는 점에서 기존 Create→Assign 사이의 의도적인 Job 밖 child 구간을 피하는 후보이다. 하지만 문서의 목록 할당 계약을 Python의 기록 원자성이나 UNKNOWN 내부 rollback 보증으로 확대할 수 없다. 기존 사후 Assign 경로는 계속 금지한다.

## Attribute/handle 수명: 반환별 판정

| 경계/결과 | 코드로 확인되는 상태 | 안전하게 허용되는 처리 | 남는 불확실성/차단 |
|---|---|---|---|
| size query FALSE+122 확정 | 필요한 크기만 확보, 아직 initialize/create 없음 | 크기·예산 검증 후 다음 단계 후보 | 예상 외 FALSE/길이는 실패. 재시도 없음 |
| Initialize FALSE 확정 | factory가 FALSE 기록, child Create 없음 | adapter가 초기화되지 않았다고 확정한 storage만 release | 반환 전/후 UNKNOWN이면 FALSE 취급 불가 |
| Initialize TRUE 확정 | factory/local backend 초기화 상태가 둘 다 기록된 정상 경우 | 사용 완료 후 Delete와 storage release | C TRUE 뒤 `self.initialized=True` 또는 factory 기록 전 중단은 두 상태 불일치 가능. retained 상태가 회수 성공 아님 |
| Update FALSE 또는 TRUE 확정 | initialized list를 이미 소유, Create 전 | 정상 반환 확정 조건에서 Delete 후 release | Update 중단/hang에서 in-flight 사용과 Python 예외를 완전 구별했다는 증거 없음. 별도 native 계약 검증 필요 |
| Create FALSE 확정 | factory가 RETURNED_FALSE 기록, child 성공 미확정 | UNKNOWN과 구별해 attribute 정리. partial process info로 제어하지 않음 | 실패 중 kernel 내부 정리의 모든 중간 시점을 이번 리뷰가 관측한 것은 아님 |
| Create TRUE+complete 확정 | cleanup-only 초기 custody 봉인 후 같은 backend/handle lease 유지 | 동일 handle로 identity/Wait/exit/정리, R5 제한적 cache | 최초 custody 기록 전 중단 또는 kernel handle invalidity는 R5 밖 |
| Create TRUE+incomplete | childCleanupRequired이나 confirmed custody 없음 | FAIL·미회수 기록. PID/부분 handle 추측 제어 금지 | attribute가 해제돼 Job close를 시도해도 child exit 관측 성공은 아님 |
| Create UNKNOWN | factory가 child 가능성을 남기고 Delete/storage release를 보류 | 참조 보존과 nonzero, 신규 Create/Assign/PID reopen 금지 | pinned Job으로 child가 계속 남을 가능성. bounded disposal 없음 |
| Delete 반환 확정 | DELETE_RETURN_OBSERVED 후 storage release | caller의 Job 및 child handle 정리와 별개 처리 | VOID 반환은 child 종료 증거가 아님 |
| Delete UNKNOWN | storage release/Job close 보류 가능 | pin 최선 노력, FAIL·cleanup pending | 실제로 Delete 완료됐어도 그 사실을 모를 수 있음. 반복 Delete나 추측 해제 불가 |
| process/thread CloseHandle UNKNOWN | close 시도 역할을 먼저 표시, 반복 시도 금지 | 실패/미회수 상태 보존 | 실제 닫혔는지·handle 숫자 재사용 여부 불명. 재close 권한을 추정하지 않음 |

이 표는 실행 오류 주입의 새 결과가 아니다. factory의 [initialize/create 기록](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_job_list_contract.py#L79), [Delete와 release 조건](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_job_list_contract.py#L121), native adapter의 [initialize/update/create/delete](https://github.com/taejeongH/render-grid/blob/dba310201e0794143bf737ca893ead02fd756583/scripts/g2_job_list_native.py#L142)를 대조한 시나리오 분류다.

## Creator 수명과 마지막 Job handle

`CreateJobObjectW(NULL,NULL)`의 Job은 anonymous이고 반환 handle은 상속 불가다. CreateProcess의 `bInheritHandles=False`, process/thread security attributes NULL, Job_LIST 배열은 HANDLE_LIST가 아니라는 점도 확인했다. 소스에서 DuplicateHandle/OpenJobObject/외부 anchor 경로를 추가하지 않았다. 그러나 이것이 kernel 내부 참조나 외부 중복 handle 부재를 실제 OS에서 관측했다는 뜻은 아니다. [CreateJobObjectW](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-createjobobjectw)

공식 계약상 KILL_ON_JOB_CLOSE는 **마지막 Job handle**이 닫히면 연결된 프로세스를 종료시킨다. creator가 죽었다는 사실만으로 모든 child가 자동 종료하는 것은 아니며, creator 종료가 실제 완료돼 그 process의 handle들이 닫히고 마지막 handle 조건을 충족해야 이 Job 규칙을 적용할 수 있다. Python global pin은 새로운 kernel handle 복제가 아니며, 살아 있는 creator의 열린 handle을 유지하는 효과를 낸다. [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects), [Job limit flags](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_limit_information), [Terminating a Process](https://learn.microsoft.com/en-us/windows/win32/procthread/terminating-a-process)

| creator 경계 | 보장/코드 사실 | 조건부 추론 | 이번에 미입증인 것 |
|---|---|---|---|
| Job 생성 전 종료 | G2 child 아직 없음 | 이번 경로가 다른 프로세스를 만든 적 없다면 child 정리 대상0 | 실제 종료/증거 저장 자체는 미실행 |
| Job 생성 후 Create 전 | 이미 Job handle을 가질 수 있으나 G2 child Create 전 | creator 종료가 완료되고 handle이 모두 닫히면 빈 Job 정리 가능 | CreateJobObject 반환 직후 Python 저장 전 UNKNOWN handle 추적 |
| Initialize/Update 중 creator hang/OOM | Job은 열린 상태일 수 있고 child는 아직 생성 전 | creator가 나중에 실제 종료하면 process-owned handle 정리 적용 가능 | creator가 언제 종료하는지, attribute 호출 반환/메모리 정리 시점 |
| Create 중 UNKNOWN | 생성 여부·Python custody·반환 증거 불명 | Job_LIST가 유효하게 적용되고 마지막 handle이 닫힌 경우 Job 종료 규칙을 기대할 수 있음 | 부분 생성과 Job 연결·rollback의 내부 순서/완료 시간. '무조건 회수' 불가 |
| TRUE 후 Resume 전 | 알려진 경우 child는 suspended, 반환 handle과 Job 소유 | membership 확인된 child와 마지막 Job handle 조건이면 Job 종료 규칙 적용 | 기록 전 creator 사망의 receipt, 실제 kernel 정리 완료 시점 |
| Resume/READY/release/Wait 중 | running/종료 중 child, 부모는 밖 | 확정 child와 마지막 handle 조건은 동일 | parent가 hung 상태로 살아 있으면 마지막 handle이 안 닫힐 수 있음 |
| child exit 관측 후 CloseHandle 중 | child exit와 handle 정리는 별개의 사건 | child 종료가 확인됐으면 더 이상 실행 중 child 정리가 목적은 아님 | process/thread/Job handle close UNKNOWN, 남은 객체·원장 정리 |
| Job CloseHandle 반환 전/후 중단 | 성공 반환을 기록한 경우와 미기록을 구별 | 마지막 handle 조건이 맞으면 연결 프로세스 종료 규칙 | 별도 Wait 없는 child 종료 시간/exitCode 및 final summary |

공식적으로 process/thread handle close 자체는 그 process/thread를 종료하지 않는다. TerminateProcess도 다른 프로세스 대상이면 비동기이며 Wait가 필요하고, pending I/O 완료/취소 전에는 종료가 지연될 수 있다. **Job close, terminate 요청, exit 관측, handle 정리, 증거 저장은 서로 대체되지 않는다.** [CloseHandle](https://learn.microsoft.com/en-us/windows/win32/api/handleapi/nf-handleapi-closehandle), [TerminateProcess](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-terminateprocess)

## 정상 경로와 실패 원장의 독립 검토

정상 후보 경로는 한 caller Job 설정/재조회→빈 snapshot→Job List suspended Create→factory attribute 정리→확정 custody→동일 handle identity/membership→Resume→POST_RESUME→READY/release→Wait/exitCode→child handle close→AFTER_HANDLES→Job close→receipt→최종 summary다. 실제 child admission/ABI/helper handshake를 통과했다는 뜻은 아니다.

시간 초과는 기존100초 정상 작업/20초 cleanup reserve, 합계120초 **cooperative** 관측이다. 100초 이상을 관측한 뒤 Create를 다시 시작하지 않는 fake 반례 보완은 유지한다. 그러나 마지막 시간 표본과 native 진입 사이의 scheduling, 반환하지 않는 C 호출, creator death, 지속 OOM을 이 callback으로 제어하지 못한다. cleanup-only 호출을120초 이후 허용하는 것은 누수를 줄이려는 최선 노력이지 시한 내 종료 증거가 아니다. 초과/clock 오류는 nonzero로 기록하는 설계다.

finally의 cached lease는 초기 확정된 backend와 process/thread/PID 값만 대상으로 한다. 최종 조회가 예외를 냈더라도 `lease_current`가 같은 backend/값/기존 close 미시도를 확인해야 한다. 명시적으로 다른 값이 반환되면 cache로 덮지 않는다. 이 범위의 R5 보완은 타당하지만 Python이 멈추거나 record 자체가 실패하는 경계에는 적용할 수 없다.

`RETAINED_OWNERS`는 attribute backing/Job 숫자 배열이 아직 사용 중일 가능성 때문에 조기 해제를 피하는 장치다. **참조 보존 성공, Job close 보류, child exit 미확정은 각각 별도 사실**이다. pin registry가 살아 있는 동안 해결되지 않은 자원이 남을 수 있고 pin append 자체도 OOM에 실패할 수 있다. pin은 재실행 권한·회수 완료 receipt·안전한 영구 보관 상태가 아니다.

원장은 `receiptAuthoritativeOnlyWithMatchingSuccessfulSummary=true`를 요구한다. receipt 저장 후 final deadline 실패가 발생하면 이미 기록된 receipt의 중간 status와 최종 FAIL이 다를 수 있다. 이는 최종 summary와 실제 controller exit가 없는 receipt 단독으로 성공을 승인하면 안 된다는 의미다. 지속 OOM/creator 사망이면 firstFailure조차 남지 않을 수 있다. missing/partial/staged 파일은 PASS로 승격하지 않으며, 새 실행으로 덮어쓰거나 잘라 맞추지 않는다. 최종 원장 저장 실패를 회수 성공 또는 exit0으로 보완할 수 없다.

## 다음 승인 이전의 필수 조건과 중단 기준

**이번 검토는 어떤 실제 실행도 승인하지 않는다.** 다음은 순서가 있는 검토 gate이며 자동 진행 계획이 아니다.

1. **정책 gate:** creator가 살아 있는 UNKNOWN에서 attribute 수명을 유지하려고 Job close를 미루는 현 처분을 검토해야 한다. bounded 회수를 필수로 유지하면 현 구조는 NO-GO다. 잔여 위험을 수용할지 사용자가 결정하기 전 gate를 열 수 없다. 위험 수용만으로 native 보증이 생기지도 않는다.
2. **계약 gate:** Initialize/Update/Create/Delete 각각의 확정 반환·호출 미진입·UNKNOWN·정리 미확정 상태를 native와 pure model 양쪽에서 같은 의미로 매핑해야 한다. 특히 Update UNKNOWN 뒤 Delete 가능 조건과 creator 중단의 문서상 공백은 별도 검토 대상이다. 실제 OS에서 안정적으로 재현 불가능한 crash/hang도 미검증으로 남겨야 한다.
3. **증거 gate:** 실행 소스 SHA/clean과 모든 직접 의존 tool hash(현재 누락된 safety module 포함), runtime/build/ABI/G1 receipt, 최초 원인·secondary·cleanup·최종 exit·receipt/summary 결합을 사전 고정해야 한다. source 인자나 AST PASS 하나를 실제 이미지 검증으로 쓰지 않는다. 테스트 도구 보완이 필요하면 우선 합성 재현→최소 수정→별도 검증·리뷰이며 이번에 자동 착수하지 않는다.
4. **실행 제안 gate:** 앞 조건이 충족된 뒤에만 단일 G2 helper 후보의 구체적인 권한·예산·정리 불확실성·native hang hard deadline 불가를 사용자에게 제시하고 별도 명시 승인을 받아야 한다. 현재 G2 entrypoint/owner/native adapter의 BLOCKED를 해제하지 않는다. 기존 G1 PASS를 새 child admission 승인으로 재사용하지 않는다.

향후 계획에서도 active1/commit512MiB/단일 CPU affinity, Java heap128MiB 미사용, host logical16MiB(raw/tmp/final 포함), payload0, 전체120초 cooperative/cleanup reserve20초/handshake5초와 controller Job 밖이라는 한계를 유지한다. watchdog/anchor/Job 밖 child/추가 프로세스/한도 상향으로 회수 문제를 우회하지 않는다. PID 재open, UNKNOWN handle 추측 제어, 사후 Create→Assign 복원도 금지다.

첫 UNKNOWN/native 오류/ABI·limit·membership·identity 불일치/PID2 또는 불완전 목록/READY·release·exit timeout/원장·cleanup 오류에서 다음 정상 phase와 신규 Create를 중단해야 한다. 이미 확정 소유한 handle의 허용된 cleanup만 최초 원인과 분리해 기록한다. 원인을 모르면 'JVM2개', 'child0', '회수 완료'로 단정하지 않는다. hang/OOM 때문에 정리를 시도하지 못했으면 그 사실도 미확정이며 PASS가 아니다. 예상 밖 프로세스 조사·종료·권한 우회는 계획에 넣지 않는다.

## 검증 기록과 보존 범위

- 이번 리뷰의 신규 tests/AST suites **0회**. 새 runId나 가짜 native receipt를 만들지 않았다. 검토일/고정 source를 이 문서에 기록하며 별도 실험 결과와 혼동하지 않는다.
- 기존 최종 합성: 실행 소스 `96d0492ce7aed949336ec9d2a77bfbee91f4e664`, run `24ecfe45f91b420e940b0a9f611e6ba0`, **178/178 PASS_SYNTHETIC_ONLY**, FAIL0/ERROR0/skip0, AST24/24. 기존 원장의 SHA256을 다시 읽어 `20faad607d26fc43ca26aada02c20f2ab66d91966c35082994b22dcddf348f18`과 일치함을 확인했다. [기존 원장](g2-budget-custody-24ecfe45f91b420e940b0a9f611e6ba0-evidence.json)은 수정하지 않았다.
- 이전176과 최종178은 서로 다른 소스 suite 각1회였으며 이번0회를 추가한 새 PASS가 아니다. G1 `3e42d8…` PASS_JOB_BASELINE_ONLY, PID2 `75af3d…` FAIL, 합성48/37/37/63/68 및 전체 기존 raw/receipt 문서는 이번 diff에 없다.
- 이번 변경은 문서2개만이다. 코드/제품/설정/의존성/DB/API 및 Worker/SourceSession/View/Capability/보호 opener/Path/SHA/ACK/fencing 변경0. 코드 import·native dispatch·helper 실행0, 새 OS 정리 대상0. Git diff 공백 검사와 변경 파일 경계 확인만 별도로 수행한다.
- **PR #205 Draft·미병합 / G2 BLOCKED / C1 HOLD / D2 미착수 / A full SHA 유지 / B 비권고 / #157·#159 OPEN**을 유지한다. 리뷰 후 실제 실행이나 다른 단계로 자동 진행하지 않는다.
