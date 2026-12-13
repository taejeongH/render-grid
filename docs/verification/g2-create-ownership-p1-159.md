# G2 생성 소유권 P1 검토와 실행 차단

> 후속으로 [생성 시 Job 할당 TEST 구현과 새 합성 검증](g2-job-list-creation-contract-159.md)을 추가했다. 아래 문서는 그 이전 검토 시점의 기록이다. native 실행 BLOCKED와 기존 합성37 원장은 그대로이며 새 adapter의 실제 동작이 입증된 것은 아니다.

## 결론과 이번 범위

**P1의 native 정리 보증은 미해결이다. 실제 G2 실행은 BLOCKED/NO-GO다.** 기존 `CreateProcessW(CREATE_SUSPENDED) → Assign → Resume`를 안전하다고 승인하지 않는다. 코드에서는 `execute()`의 첫 gate에서 BLOCKED/exit4를 반환하고, `G2Api.call('CreateProcessW', …)`도 native dispatch 전에 거부한다. CLI 승인 플래그로 해제되지 않는다. G2 모듈·helper를 실제 import하거나 실행해서 확인한 결과가 아니라 AST와 순수 gate 함수로 확인한 경계다.

이번 작업은 PR #205의 TEST-only 소스·문서 보완과 순수 합성 검증이다. 제품 Worker/SourceSession/View/Capability, SHA·Path·ACK·fencing, Gradle 의존성, DB/API/config 변경은 없다. C1 HOLD, A full SHA 유지, B 비권고, D2 미착수, #157/#159 OPEN을 유지한다.

시작 시 원격 main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, PR HEAD `c53d85ac765c39c64a089fcdd80e4388e4bf2817`, 소유 checkout HEAD가 일치했고 clean이었다. git worktree 메타데이터만 읽었으며 타 worktree·프로세스 상태를 WinAPI로 조사하지 않았다. 비소유 자원을 조회/종료하지 않았고 이 checkout의 변경 충돌도 발견하지 않았다.

## 왜 creation_succeeded만으로 해결되지 않는가

현재 dormant 경로는 다음 경계를 가진다.

1. Python이 `creationAttempted=true`를 기록한다.
2. ctypes가 `CreateProcessW`로 진입한다. native에서 프로세스와 primary thread를 만들 수 있다.
3. native 반환을 ctypes/Python이 관측하고 wrapper가 `creation_succeeded/creation_failed`를 기록한다.
4. caller가 `created/thread_open/process_open`, PID를 기록한다.
5. `AssignProcessToJobObject`가 성공해야 자기 Job 소속이 된다.

3 이후 성공 기록이 완료된 일부 예외 경계는 `finally`가 같은 반환 handle을 회수할 수 있다. 하지만 **2~3 사이 native 결과가 불명인 경우**, 또는 Python 제어가 돌아오지 않거나 controller가 종료되는 경우를 이 플래그는 포괄하지 않는다. `PROCESS_INFORMATION`의 nonzero 값이나 PID만으로 완전한 성공 반환·handle 소유권을 증명할 수도 없다. 이를 추측해 PID를 재open하거나 강제 종료하지 않는다.

성공했지만 Assign 전인 suspended child는 Job 밖이다. 이때 Job을 닫아도 그 자식에 kill-on-close가 적용된다는 보장이 없다. [Microsoft의 생성→할당 window 설명](https://devblogs.microsoft.com/oldnewthing/20230209-00/?p=107812/) 역시 이 중간 단계에서 creator가 중단될 때 suspended process가 남을 수 있음을 설명한다. [Assign API 계약](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-assignprocesstojobobject)에 따르면 Job 제한은 연결 후 적용되며 연결 전 메모리 작업은 재검사되지 않는다.

native 반환 FALSE가 확실히 관측된 경우와 반환 자체가 불명인 경우를 구분한다. 후자를 RETURNED_FAILURE나 자식0으로 바꾸지 않는다. Assign 성공이 확인됐더라도 Job close의 성공·마지막 handle 여부·실제 자식 exit 관측은 별개다. close만으로 PID/종료시간을 지어내지 않는다.

## 대안 비교와 결정

| 대안 | 문서상 근거/장점 | 추가 위험과 이 PR의 결정 |
|---|---|---|
| 기존 suspended Create→Assign | 초기 thread 실행을 늦춘다 | Assign 전 고아 window와 사전 메모리 범위가 남는다. 실행 BLOCKED |
| `PROC_THREAD_ATTRIBUTE_JOB_LIST` + `STARTUPINFOEXW` | 생성 시 Job handle 배열을 제공. Windows10/Server2016 이상. 초기 thread 실행 전 지정 Job에 할당하는 Microsoft 설명이 있다 | 권장 연구 후보. 이번에는 ctypes binding/ABI/attribute buffer/생성 경로를 추가하지 않음. 실제 native 결과 불명·creator 중단·부분 실패의 모든 보증을 정적 문서만으로 선언할 수 없어 NO-GO 유지 |
| controller를 Job에 넣고 상속 | 자식이 Job을 상속하는 방식 | controller도 active1/512MiB 집계에 들어가 기존 계약과 충돌. 사용하지 않음 |
| Job 안 anchor/parent-process attribute | 지정 parent의 Job 상속 가능 | anchor 생성의 동일 문제 및 추가 프로세스가 필요하다. active1 예산 우회이므로 제외 |
| PID 재open/별도 watchdog/한도 증가 | 사후 탐색 가능성 | 소유권 혼동·추가 자원·새 권한 위험. 금지 |

공식 [UpdateProcThreadAttribute 계약](https://learn.microsoft.com/cs-cz/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)은 JOB_LIST에 순서 있는 Job handle 배열을 지정하고 Windows10/Server2016 이상을 명시한다. 해당 필드가 영어 페이지에서 누락되어 보이는 시점에는 Microsoft의 동일 API 다른 locale 문서와 위 공식 개발자 설명을 함께 참조했다. attribute 값은 list 삭제까지 유효해야 한다. [CreateProcessW 계약](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw)은 확장 속성 사용 시 STARTUPINFOEX와 EXTENDED_STARTUPINFO_PRESENT를 요구한다.

후속 구현을 검토한다면 단 하나의 자기 Job handle만 list에 넣고 정확한 제한을 먼저 설정해야 한다. Initialize/Update/DeleteProcThreadAttributeList의 반환·필요 buffer·x64 SIZE_T/정렬·STARTUPINFOEX.cb·수명, 가변 command buffer, noninheritance와 Job handle의 마지막 소유자를 별도 리뷰해야 한다. inherited/nested Job 제약과 실패 시 atomicity/rollback을 추측하면 안 된다. 현재 legacy StartupInfo ABI104B 검사 통과가 새 확장 ABI 검증을 대신하지 않는다. JOB_LIST 미지원/실패 시 옛 Assign 경로로 fallback하지 않는다.

이 대안은 P1을 줄일 가능성이 있는 **설계 후보**다. Windows11이라는 이름만으로 runtime 호환성을 승인하지 않고, 이번 코드에는 활성 native 구현이 없다. native hang·creator 강제 종료·OS 실패까지 무조건 정리된다는 보장은 문서 인용만으로 확정하지 않는다.

## 상태와 소유권/정리 matrix

아래는 dormant controller를 읽은 결과와 의도 계약이다. 현재 gate 때문에 실제 도달하지 않는다. 순수 모델은 이 판단의 일부만 검사하며 controller의 `finally`를 실행하지 않는다.

| 경계/결과 | 소유권·정상 진행 | 정리/증거와 남는 한계 |
|---|---|---|
| Create 호출 전 실패 | 자기 Job만 확정. child0은 생성 시도 전일 때만 말할 수 있음 | Job handle close1회. root/receipt 실패는 nonzero |
| Create FALSE 확정 | 성공 child handle 소유로 승격하지 않음 | 부분 PID/handle을 사용하지 않음. 최초 CREATE 오류 보존 |
| Create 결과 UNKNOWN/중간 중단 | unassigned child 가능. output만으로 제어 금지 | Job close1회는 가능하지만 child exit 보증 아님. cleanup unknown·FAIL, 재Create0 |
| Create TRUE + 정상 반환 handle 확보, Assign 실패 | 같은 반환 process/thread handle만 확정. 자기 Job 소속은 미확정 | 같은 process handle wait→살아있으면 terminate1회→bounded wait. Job close만으로 대체 불가 |
| Assign 성공, before snapshot/observer 실패 | Job과 반환 handle을 소유. PID 목록2/identity 불명은 정상 진행 중단 | unknown member를 OpenProcess로 조사하지 않음. 자신의 반환 handle만 정리 |
| Resume 실패/반환 suspend count≠1 | thread가 실제 실행됐는지 추정하지 않음 | 재Resume0. 자기 process handle의 실제 wait 결과로 정리 결정 |
| after snapshot/READY 오류·5초 timeout/예상치 못한 exit | READY 미확정. release/다음 phase 중단 | live 여부를 같은 handle로 관측. early exit가0이어도 protocol 미완료이면 실패 |
| release 저장 실패/marker 불일치/exit timeout | release가 전달됐을 수도 있음. 원격 성공 추정 불가 | 결과/exit 관측과 파일 write 실패를 분리. release 반복0 |
| 정상 exit/protocol 일치 | process wait signaled와 exit code, binding을 각각 확인해야 함 | 종료 뒤에만 exitTime valid. thread/process close 이후 집계는 비원자적·INCONCLUSIVE 가능 |
| wait/membership/image/identity 관측 실패 | 새 정상 관측·resume·release 중단 | membership 실패가 반환 handle의 과거 소유권을 타 PID 소유권으로 바꾸지는 않음. 기존 반환 handle 외 제어0 |
| TerminateProcess 실패/종료 미확인 | 종료 성공 주장 금지 | 최초 오류 + cleanup 오류 분리. 같은 handle 재terminate0. Job close1회라도 exit 입증 아님 |
| thread/process/Job CloseHandle 실패 | 마지막 사용 완료나 자원 회수 성공을 추정하지 않음 | 각 close1회만 시도. 재시도/이중 close 금지, cleanup 미확인·nonzero |
| receipt/summary 저장 실패·중단 | 과거 status candidate는 authoritative 성공 아님 | 최초 오류 보존, 후속 저장/정리 실패 별도. 기록·정리가 함께 확인되지 않으면 exit0 불가 |

실제 기존 코드의 Create 성공 flag는 복구 가능한 일부 Python 중단만 보완한다. 이 표의 모든 상황에서 **무조건 정리된다**는 주장이 아니다. native handle은 마지막 사용 뒤에만 닫고, CloseHandle 반환이 불명인 경우 이미 닫혔는지 추정해 재close하지 않는다. [CloseHandle 계약](https://learn.microsoft.com/en-us/windows/win32/api/handleapi/nf-handleapi-closehandle)은 성공/실패 반환을 구분하며 invalid/double handle 사용 위험을 기술한다.

## 순수 모델과 실제 수행한 검증

`scripts/g2_lifecycle_contract.py`는 OS import가 없는 함수다. `execution_gate()`는 실제 TEST controller가 사용하는 차단 결정이다. `ownership()`/`cleanup_model()`은 **정리 의도 모델**이며 native controller의 cleanup 구현을 대체하거나 실행하지 않는다. fake API는 symbolic operation 문자열만 받고 fake writer는 메모리 snapshot만 받는다. 모델 PASS가 WinAPI/timeout/CloseHandle 동작의 PASS가 아니다.

| 구분 | 실제 결과 |
|---|---|
| AST 문법 읽기 | 변경 관련4파일 parse. controller/helper import0, byte compile0 |
| 고정 실행 source | `122a07157af2c0457497be8b3ad0eedfe34cf43a` clean commit |
| 새 합성 run | `9969fcd488c94d169ed3ca19ca4376b0` / Python3.12.1, `-B` |
| suite1회 | **37/37 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0. 재실행0 |
| 내용 | 생성 불명/부분 정보의 소유권 승격 금지, 반환 FALSE, Assign 실패·Resume/snapshot/READY/release/exit/observer 고정 원인, wait/terminate/close 오류, false 반환, 기록 실패, KeyboardInterrupt/SystemExit를 포함한 최초·2차·cleanup 분리 |
| 구조 검사 포함 | execute의 native 이전 BLOCKED, Create dispatch 거부, pure contract의 import/OS/file 호출 부재. suite37에 포함된3case이며 추가 독립 native test가 아님 |
| 실제 G2/G1/helper/WinAPI/Job/JVM/JUnit/Gradle | **0회**, G2/native NOT_TESTED, JUnit17 NOT_TESTED |

[새 독립 합성 원장](g2-lifecycle-synthetic-9969fcd488c94d169ed3ca19ca4376b0-evidence.json)의 SHA256은 **`e814f780aebe20224a4de91164f10d8a5e4aa1abd943e6ac029ca7f05653f211`**이다. source/tool byte hash, case별 결과와 런타임 버전을 담았다. ctypes/Job runtime을 import하지 않았고 helper 이미지 hash 측정/생성을 하지 않았다. 테스트 실패 시 traceback은 메모리 diagnostic에만 있고 공개 JSON은 case/type만 남기도록 했다. 기존 17항목 AST 원장도 실제 native 안전성 증거로 승격하지 않는다.

재현은 **순수 suite만** 다음과 같다. G2 실행 명령이 아니다. 원장을 덮어쓰지 않는 새 출력 이름을 사용해야 하며, 이 보고서가 자동 재실행 승인은 아니다.

```powershell
python -B scripts/test_g2_lifecycle_synthetic.py --source-commit <clean-source-sha> --run-id <new-run-id> --output <new-evidence-path>
```

## 비용·보존·별도 승인 이전 필수 gate

이번에는 fake handles만 있어서 실제 Job/process/helper 정리 대상이 없었다. fixture/payload0, 실제 child0, WinAPI0, 서비스0, bytecode0이다. 합성 JSON과 TEST 소스만 생성했고 16MiB 한도를 늘리지 않았다. 실제 Job peak/CPU/activeprocess 센서 값은 **NOT_TESTED**이며 Python controller가 Job 밖이라는 기존 한계도 유지한다.

향후에도 active1/commit512MiB/CPU1, Java128MiB 미사용, host logical16MiB, payload0, 120초 cooperative(정리 reserve20초 포함), handshake5초를 유지해야 한다. native 호출/FS가 반환하지 않으면 deadline check나 finally가 실행되지 않을 수 있으므로 hard timeout 보증이 아니다. 추가 watchdog/Job 밖 child/한도 증액/자동 재시도로 우회하지 않는다.

**실제 실행 승인만 추가한다고 현재 gate가 해제되지 않는다.** 먼저 생성 시 Job 할당 설계·x64 ABI·한도·handle custody·상속/호환성·부분 실패/close 결과 불명 정책을 별도 코드 리뷰로 확정해야 한다. 필요한 TEST-only 구현과 순수 오류 검증을 승인받은 뒤, 여전히 남는 native hang·creator 중단 위험을 구체적으로 공개하고 최소 G2 단1회 실행의 별도 승인을 받아야 한다. G1 위험 수용을 G2로 승계하지 않는다.

이전 G1 run `3e42d8…` PASS_JOB_BASELINE_ONLY, `75af3d…` FAIL/PID2 미확정, 합성48 PASS_SYNTHETIC_ONLY 및 모든 원장은 그대로다. 이번37은 새 순수 모델 결과이며 Windows PID2 원인 규명이나 JUnit17 실행 근거가 아니다. 최종 문서/원장 commit은 위 실행 source 뒤의 docs-only 변경이다. Draft #205에서 리뷰를 기다리며 G2/D2/merge/ready/issue close를 시작하지 않는다.
