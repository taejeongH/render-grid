# Attribute List・borrowed Job 수명과 Create UNKNOWN 검토

## 1. 직전 bridge 실패와 실제 반영 상태 대조

검토 기준 HEAD는 **`e0b79c953551fd8fe341f305c2eaa901c9770502`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. 2026-12-11 시작 시 원격 PR #205 OPEN Draft·소유 checkout clean·같은 native 대화의 현재 turn만 진행 중임을 대조했다. 충돌이나 원장 불일치는 없었다.

bridge request `rendergrid-pr205-pjob-scope-g2-native-p1-testonly-targeted-fixes-20261210`를 읽기 전용으로 조회했다. 저장 상태는 **failed**, outcome_reason은 `execution_failed`, native_error.codexErrorInfo는 **`usageLimitExceeded`**였다. native turn ID는 `01a26009-bdcb-7780-b7de-f40504db236a`다. 사용량 제한 때문에 중단된 기록이며, 이 failed를 completed로 고치거나 테스트 실패로 재분류하지 않았다.

이후 같은 대화의 재개 turn `01a2625e-cc32-7571-b1e3-a3ad113890cc`는 completed/error=null이었다. 코드·pure 검증 source commit **`f3daf3bd9daa42b830ba5396397be1512acf8b47`**과 문서·원장 commit **`e0b79c953551fd8fe341f305c2eaa901c9770502`** 두 개가 실제 원격 PR에 존재한다. 원시 JSON은186/186 PASS_SYNTHETIC_ONLY, fail/error/skip0, suite1회/retry0, exit0을 기록한다. [이전 원장](g2-resume-provenance-c7399b42e0cd4b1b94e5866ddfd92ee2-evidence.json) SHA는 `0100a8462725b28f1f85a0f5824616b39d4dab76a06ea7dbf33da6bf1a03fa4c`로 일치했다. 기록된 테스트 source11개·이전 원장20개·보고서6개 hash도 대조했다.

**bridge 요청의 실패와 나중 재개의 산출물 반영·pure PASS는 서로 다른 사실**이다. 사용량 제한의 내부 원인이나 bridge 구현 결함을 조사했다고 주장하지 않는다. 기존186 suite는 재실행하지 않았다. 새 요청에서 Attribute 수명에 직접 영향받는76개만 별도 source/run에 실행했다.

## 2. 공식 계약과 실제 source의 수명 단계

검토한 파일은 `g2_job_list_contract.py`, `g2_job_list_native.py`, `g2_controller_contract.py`, `g2_single_helper.py`, `g2_safety_contract.py`다. native/owner/G1/helper는 텍스트·AST로만 읽고 import하지 않았다. G2 entrypoint/owner/native adapter gate는 수정하지 않았다.

공식 Initialize 계약은 NULL size query가 설계상 오류 반환이며, 필요한 크기 확보 후 실제 초기화와 마지막 Delete를 수행하도록 설명한다. [InitializeProcThreadAttributeList](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist)

Delete는 BOOL이 아닌 **VOID**이며 반환값/last-error를 성공 BOOL로 재해석할 수 없다. 이 API 문서는 wrapper가 중단된 UNKNOWN 경계에서 backing/Job handle의 회수 완료를 보증하지 않는다. [DeleteProcThreadAttributeList](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-deleteprocthreadattributelist)

Update는 초기화된 Attribute List와 attribute value 인자를 받는다. 자체 구현의 Job HANDLE 배열·STARTUPINFOEXW·command·PI 강한 참조와 단계별 중단 처분은 별도 책임이다. 공식 primitive와 특정 ctypes 배포물의 모든 UNKNOWN 회수 보증을 구별한다. [UpdateProcThreadAttribute](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)

| 단계/결과 | 현재 source의 소유권·정리 계약 | 검증 범위/남는 위험 |
|---|---|---|
| precheck/size query/allocate | x64 ABI와 class9 한도 검사 후보, 정렬 backing·Job HANDLE 배열은 backend 소유, Job은 caller에게서 빌림 | 실제 ABI·한도 집행은 이번에 미실행. budget 만료 전 신규 dispatch 금지 |
| Initialize FALSE | 실제 list 초기화가 확정되지 않았으므로 Delete0, 비활성 storage 해제 후보 | fake 결과와 native 불명 예외를 구분. 이전 동작 유지 |
| Initialize TRUE/UNKNOWN | TRUE는 initialized로 추적. UNKNOWN은 backing 보존/해제0 | native 성공 후 Python 기록 전 OOM·중단은 P1 유지 |
| Update TRUE/FALSE | 반환 관측 상태를 기록. FALSE면 Create0, 확정 초기화 list의 cleanup 후보 | TRUE만으로 Create 허용 안 됨. normal budget 및 후속 기존 guard 필요 |
| **Update UNKNOWN** | **이번 보완: Delete·storage release0, backing/Job 배열·borrowed Job 수명 보존** | OS의 Delete 위험을 실제 재현한 것이 아님. 기존 보수적 UNKNOWN 계약의 누락을 보완 |
| Create TRUE+complete PI | 기존 factory 성공 관측과 초기 custody lease를 모두 확인한 경우만 자기 process/thread handle 제어 | membership/identity·current lease·R5 checks 유지. source 증거와 native 성공은 별개 |
| Create TRUE+incomplete PI | child 정리 의무는 남지만 확정 handle 제어권 없음 | guessed handle/PID reopen/terminate0. FAIL/pin, 실제 회수 미확정 |
| Create FALSE | PI에 그럴듯한 값이 있어도 custody 승격0. 알려진 attribute cleanup 후보 | native 결과 FALSE 확정과 ctypes 예외 UNKNOWN 구별 |
| Create UNKNOWN | Delete/storage release0, initial lease0, Job close 보류·reference pin 후보 | process가 실제 생겼는지 원장이 확정하지 않음. last Job handle·종료/회수 미해결 |
| Delete RETURN/UNKNOWN | VOID 정상 반환 관측 뒤에만 storage release. UNKNOWN은 reference·Job 유지 후보 | 정상 반환 기록 자체의 중단·OOM은 잔여 P1. 무조건 회수 보장 아님 |
| 확정 child cleanup | R5 cached custody·동일 backend/handle 조건만 사용, 각 close 시도1회, exit와 Job close를 구분 | 실패/timeout/clock 오류는 최초 원인과 secondary·cleanup errors로 분리 |

native adapter는 backing/Job 배열/startup/command/info를 backend에 보유한다. `release_storage()`는 process/thread/Job handle을 닫지 않고 그 책임은 caller에게 있다. controller는 storageReleased 미확정이면 Job close를 보류한다. `RETAINED_OWNERS` pin은 강한 참조 유지일 뿐 OS 자원 회수 증거가 아니며 indefinite retention/OOM 위험도 남긴다. creator death/native hang에서는 이 Python 경로 자체가 완료되지 않을 수 있다.

## 3. 확인한 좁은 정적 문제와 실제 diff

기존 factory는 Initialize/Create UNKNOWN을 별도 상태로 보존하지만 Update는 `api.update()`의 예외/불명 결과를 추적하지 않았다. `initialized=True`, createOutcome=NOT_ATTEMPTED이면 finally에서 Delete와 release_storage로 진행할 수 있었다. 예를 들어 fake backend가 Update side effect 후 KeyboardInterrupt를 내면 factory는 완료 여부를 알 수 없는데 정리를 시도하는 구조다.

이는 **기존 보수적 수명 계약의 비대칭**으로 판단했다. 공식 Win32가 “이때 Delete는 반드시 위험하다”고 보장하거나 실제 native 손상을 재현한 것은 아니다. 안전하게 UNKNOWN을 해제 허가로 처리하지 않도록 좁게 변경했다. 실제 회수 보증을 얻는 대신 reference가 오래 남을 수 있으며, 이 tradeoff를 실행 승인으로 해석하지 않는다.

변경은 TEST-only 세 파일이다.

- `g2_job_list_contract.py`: updateOutcome=`NOT_ATTEMPTED/UNKNOWN_NATIVE_BOUNDARY/RETURNED_TRUE/RETURNED_FALSE/NOT_DISPATCHED_BUDGET`를 추가했다. Update UNKNOWN이면 `UPDATE_UNKNOWN_STORAGE_RETAINED` 및 `UPDATE_OUTCOME_UNKNOWN`을 기록하고 Delete/release를 보류한다. TRUE와 bool로 정규화된1을 혼동하지 않도록 `is True` 계약을 유지한다.
- 같은 factory의 `operation_not_started=UpdateProcThreadAttribute`가 있으면 budget 때문에 dispatch되지 않았다는 증거만 수용해 기존 initialized-list cleanup을 허용한다. 다른 예외를 NOT_DISPATCHED로 추정하지 않는다. normal100초·cleanup20초 R1 동작을 유지한다.
- `test_g2_job_list_synthetic.py`: 기존 Update 오류+Delete 오류 보존 테스트를 **Update FALSE 확정**에 대한 테스트로 명료화했다. UNKNOWN에서 Delete를 요구하던 종전 expectation을 안전 계약으로 유지하지 않는다. 원래 원장 파일은 수정하지 않았다.
- `test_g2_attribute_lifetime_synthetic.py`: 신규10개 pure 사례를 추가했다. controller/factory를 실제 공유 코드로 호출하고 backend/clock/handles만 fake다. native adapter/owner를 fake인 것처럼 실행하지 않는다.

Create 경로·PI custody·R5 cache·owner/native API·gate·Job limit·제품 프로토콜은 변경0이다. firstFailure는 Update 오류를 유지하고 cleanup 보류·pin 실패는 별도 오류로 남는다. UNKNOWN에서 성공·자원 해제 완료로 승격하거나 새 Create·Assign·PID 조회/제어를 하지 않는다. native 불명 반환 이후의 모든 가능한 interleaving을 해결했다는 주장은 없다.

## 4. 고정 source에서 narrow pure 실행1회

실행 source는 **`7dfad00f160e61f32df74f5b87c4388da1a6bb47`**, runId는 **`b104d5d8d13a45a4a0b597e2dfba77fb`**다. 코드 commit을 clean으로 고정하고 import closure를 정적 확인한 뒤 `python -B -` one-shot unittest suite를 실행했다. 예상 밖 실패 시 중단/fail-fast, retry0 정책이었다. 실제 결과는 **76/76 PASS_SYNTHETIC_ONLY / exit0**, FAIL0/ERROR0/SKIP0/NOT_RUN0, suite1회다.

| 실제 실행 집합 | case 수 | 검증 내용 |
|---|---:|---|
| 신규 AttributeLifetimeTests | 10 | 정상 TRUE/FALSE, Update 예외·side effect 후 interrupt, malformed reply, controller pin/Job close 보류, pin 실패·최초 원인, no-dispatch budget, Create UNKNOWN와 import 경계 |
| 기존 ProcedureTests | 28 | Initialize/Create/PI/Delete/release·오류 우선순위·factory 실패 경계. FALSE 테스트1개는 이번 명료화 source |
| 선택한 BudgetTests | 26 | Update 진입/반환 deadline8, Delete/release cleanup deadline16, 기존 dispatch race·Create 후만료2 |
| 선택한 CustodyTests | 5 | 초기 권한 생성 금지, final requery cache, backend 변경, malformed custody, close 실패의 R5 경계 |
| NativeStaticTests+ControllerStaticTests | 7 | native/owner gate·legacy fallback 금지·AST 경계. shared checker24/24는 이 집합의1개 내부에서 평가1회 |

AST24를 별도24 unit로 합산하지 않는다. 마지막 case ID까지 원장에 기록했다. suite 경과0.1148373초는 fake suite 관측이고 native/Worker 성능 값이 아니다. ctypes/subprocess/G1/G2/native/helper 모듈 import 없음도 확인했다. CPU/RSS·Job membership은 NO_SENSOR이고 OS probe0이다.

정확한 case 선택은 새 원장의 `cases[].case`에 고정돼 있다. 재현 명령은 아래와 같다. 이는 raw writer를 생략한 동일76개 class/method 목록 재현 예시다. **이번 문서 작성 과정에서 재실행하지 않는다.** 신뢰된 원장 byte SHA 확인과 고정 source가 전제다.

```powershell
@'
import sys, json, unittest
sys.dont_write_bytecode = True
sys.path.insert(0, 'scripts')
from pathlib import Path
record = json.loads(Path('docs/verification/g2-attribute-lifetime-b104d5d8d13a45a4a0b597e2dfba77fb-evidence.json').read_bytes())
suite = unittest.defaultTestLoader.loadTestsFromNames([row['case'] for row in record['cases']])
result = unittest.TextTestRunner(failfast=True).run(suite)
raise SystemExit(0 if result.wasSuccessful() else 1)
'@ | python -B -
```

새 [원시·sanitized JSON 원장](g2-attribute-lifetime-b104d5d8d13a45a4a0b597e2dfba77fb-evidence.json)의 SHA256은 **`3875d412d6a9a9e61e846465b9c36f4626ec531d1c6a87a5b13d14434dee5cbb`**다. private 경로/stack/credential을 공개하지 않고 source/tool11개·Python image hash/version·case ID·bridge failed 관측 요약·기존 원장21개/보고서7개 보존 hash를 기록했다. bridge 상태 원본을 수정하지 않고 조회 사실만 요약했다.

이전186 전체 suite와292/P2 wire는 **NOT_RUN**이며 이번76 PASS로 대체하지 않는다. 과거 PASS를 새 source에 자동 전이하지 않는다. 변경 전 baseline 재현은 source 분석이며 별도의 baseline suite/OS 실행을 수행한 것이 아니다. 변경 후 pure 반례는 실제76개에 포함했다. 모든 기존 raw/receipt/summary/FAIL/PASS·G1/PID2 원장은 불변이다.

## 5. 남은 P1과 다음 최소 검토

개선한 것은 **Update UNKNOWN에서 premature Delete/storage release/Job close 허가를 주지 않는 TEST-only 보수적 계약**이다. Update가 확정 FALSE이거나 dispatch 전에 budget으로 차단됐을 때의 cleanup을 구분했고, 최초 오류/secondary·cleanup 보존을 좁은 fake로 확인했다. pin 실패도 실제 회수로 오인하지 않는다.

반대로 native TRUE/FALSE/UNKNOWN을 Python 상태에 완전히 원자 기록하는 일, creator 사망·native hung call·persistent OOM의 회수, Attribute List backing/retained Job handle·확정 PI 이전 child 정리,120초 hard stop은 미해결 P1이다. reference 보존이 누수/무기한 보류로 남을 수 있으므로 실제 G2 실행은 계속 NO-GO다. 새 broker/watchdog/anchor/helper·권한/예산 우회0이다.

다음 좁은 후보는 결과 기록 전에 중단된 Initialize/Delete와 controller의 reference 보존 증거를 같은 방식으로 정적 대조하는 것이다. 이를 자동 시작하거나 native 호출로 확인하지 않는다. 실제 Windows 검증은 별도 승인 없으며, 관리 budget/P-Job 채택/M1-M2-M3/S5 동일 SID writer·독립 executor 위험 처분도 사용자 미결정이다.

실제 PS/Git collector/OS child/WinAPI/Job/helper/native/G1/G2/JVM/JUnit/Gradle/Blender/서버/Worker 실행·설치·다운로드·서비스/ACL 변경0이다. workload Job active1/512MiB/CPU1, normal100+cleanup20, host logical16MiB/explicit metadata16MiB/freshness30초를 늘리지 않았다. pure fake의 소유 자원은 메모리와 자기 JSON 원장뿐이며 실제 child/Job/fixture cleanup 대상0이다.

PR #205 Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. 제품 Worker/DB/API/프로토콜/Gradle·Path/SHA/receipt/ACK/fencing 변경0이며 보고 후 추가 실행·ready/merge/issue close/후속 자동 작업 없이 사용자 리뷰를 기다린다.
