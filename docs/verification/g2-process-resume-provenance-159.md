# 프로세스·장애 계약의 사실 분리와 Resume 반환 증거 보완

## 1. 범위와 판정

기준 HEAD **`4cf03c9899da0227f95dceb73514adce2f91bd13`**, main/base **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**에서 시작했다. PR #205 OPEN Draft, 소유 worktree clean, 같은 native 대화의 현재 turn만 진행 중임을 대조했다. TEST-only 변경을 clean commit **`f3daf3bd9daa42b830ba5396397be1512acf8b47`**으로 고정한 뒤 pure suite1회만 실행했다. 검토일은 2026-12-10이다. 이후 commit은 이 보고서와 새 증거만 추가한다.

2026-12-11 재개 시 원격 PR/base와 위 로컬 소스 커밋, 자기 소유 미커밋 보고서·원장만 남아 있음을 다시 확인했다. 새 원장의 SHA와 기록된 테스트 소스11개·기존 원장20개·보고서6개의 byte hash가 일치했다. 재개 후 테스트 재실행0이며 원본 실행 원장은 수정하지 않았다.

**선정한 보완은 P1 장애 경계에서 반환 관측이 사후 budget 검사에 가려지는 정적 문제다.** 잘못된 process를 제어하는 native 결함을 재현한 것은 아니다. 새 controller 관측 필드와8개 pure 테스트로 증거 정확성을 개선했다. UNKNOWN/native hang/creator death/OOM/Attribute List·Job handle 미회수 P1 전체가 해결된 것은 아니며 G2는 계속 BLOCKED다. 제품 Worker·Path·SHA·receipt·ACK·fencing 정책 변경0이다.

## 2. 프로세스 한도: 사실·제안·미결정

| 분류 | source/원장 근거 | 이번 계약 정리 |
|---|---|---|
| 과거 실제 관측 | [G1 receipt](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json)의 scope G1_EMPTY_JOB_ONLY, activeProcessLimit1·memory512MiB·단일 affinity, controllerOutsideThisJob=true·child0 | 빈 Job의 정확한 설정/requery·empty snapshot 관측. 실제 child 부하에서 한도 집행까지 검증한 것은 아님 |
| API의 집행 범위 | [Win32 BasicLimit](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_limit_information), [G1 verify_limits](https://github.com/taejeongH/render-grid/blob/4cf03c9899da0227f95dceb73514adce2f91bd13/scripts/g1_empty_job.py#L216) | active≤1/commit≤512MiB/affinity1은 **Job 소속 workload** 범위. controller 밖의 비용0 또는 host 전체 한도 아님 |
| 현재 G2 source | g2_controller_contract의 controllerOutsideThisJob 및 limits, 실제 owner/native gate | 같은 workload/controller 분리의 모델·후보 구현. G2 child admission은 native 미검증/BLOCKED |
| 후속 보수적 해석 | 기존 I0/I3·제품 조사에서 wrapper+Git peak≥2를 이유로 탈락 | 전체 run graph≤1을 요구하는 P-Task 해석이며 최초 API 집행 사실로 소급하지 않음. 과거 문서·판정은 변경하지 않음 |
| 운영 권고 후보 | **P-Job**: workload 한도 불변, 관리 영역 process/RAM/CPU/lifetime 별도 집행·계상 | 기존 controllerOutside 사실과 양립하지만 새 management budget/owner/sensor 승인이 필요. 이번에 채택하지 않음 |
| 충돌하는 후보 | **P-Task**: manager+Git을 포함한 전체 run graph peak1 | 보통 supervisor+child 구조와 양립하지 않음. manager를 숫자에서 감추거나 Job 밖에 빼서 승인한 것으로 처리 금지 |

P-Job을 권고해도 관리 plane의 새 process/service·RAM·CPU를 허가한 것이 아니다. manager의 limit·sensor·custody owner가 미정이면 Git collector/I3 admission은 BLOCKED다. 실제 host 전체 process≤1과도 혼동하지 않는다. 기존 PID2 관측의 두 번째 PID를 특정하거나 기존 FAIL을 재분류하지 않는다.

file logical16MiB는 preflight/G2/raw/log/tmp/staged/final 동시 footprint의 예약 예산이다. explicit metadata16MiB는 자신이 읽는 file bytes/EOF probe와 다르지 않은 범위에서 계수해야 한다. 이를 Git index/worktree/config/filter/DLL 전체 I/O로 측정했다고 주장하지 않는다. M1/M2/M3 범위, controller RAM·독립 executor·S5 같은 SID 비협조 writer 대응은 미결정/P1이다. stdout cap은 RAM/Job commit cap을 대체하지 않는다.

normal100초+cleanup reserve20초는 run 기준 cooperative이고 source freshness30초는 snapshot 유효기간이다. collector→G2 인계 때 시간을 다시 지급하지 않는 설계가 필요하다. 현재 어떤 단계도 native hang을120초에 강제 회수한다고 보장하지 않는다. 위험을 사용자 대신 수용하지 않고 예산·기본 정책을 변경하지 않는다.

## 3. source 기반 위험 순위와 선택 이유

| 순위 | 검토 경계 | 현재 안전/한계와 이번 처분 |
|---|---|---|
| P1 미해결 | factory/native의 Initialize·Update·Create·Delete UNKNOWN, creator death·persistent OOM | Job List 인자/backing·마지막 Job handle과 PI custody를 확정 못하면 추측 PID reopen/terminate 금지. pin은 회수 보증 아님. 코드로 전체 해결하지 않음 |
| P1 미해결 | 초기 custody 기록 전 중단, UNKNOWN에서 finally 재조회가 성공처럼 보이는 경우 | 초기 성공 lease 없는 제어권 생성 금지, R5 backend/handle identity·cached lease 검증 유지. 실제 OS 보증은 없음 |
| **좁은 정적 보완** | **Resume 반환→normal budget after 검사→controller 상태 기록** | 사후 budget 예외가 관측 사실을 가리던 경계. 반환값/확실성만 먼저 기록하고 새 작업은 계속 차단 |
| 기존 R1 유지 | factory 모든 phase 및 native dispatch의 normal100/cleanup120 경계 | cleanup-only Delete/확정 handle 정리는 만료로 불필요하게 막지 않고 최종 nonzero. 늦은 정상 진행은 금지 |
| P1 미해결 | native close가 반환하지 않음·지속 OOM에서 receipt 생성 불가 | hard deadline/모든 오류의 완결 영수증 보증 불가. Windows 실행이나 broker 추가로 우회하지 않음 |
| P2/별도 미결정 | source/manifest·S5·Git executor·M1/M2/M3·관리 plane 예산 | 이번에는 정책 선택/collector API 구현0. 기존 gate 그대로 |

검토한 주요 파일은 `g2_job_list_native.py`, `g2_job_list_contract.py`, `g2_controller_contract.py`, `g2_single_helper.py`, `g2_safety_contract.py`다. 실제 WinAPI adapter·owner 모듈은 **텍스트로만 읽었고 import하지 않았다**. fake는 실제 shared factory/controller를 사용하지만 native backend는 사용하지 않는다.

## 4. 실제 diff와 관측 의미

기존 코드는 `previous = normal('RESUME', owner.resume)` 다음에 `resumePreviousCount/resumed`를 기록했다. normal은 호출 후 다시 예산을 검사한다. fake clock이 Resume 반환 후100초를 넘으면 after 검사에서 예외가 발생하므로 반환값 기록에 도달하지 못한다. 이 **변경 전 동작은 source에서 도출한 것**이며 baseline OS 실행이나 별도 baseline suite를 수행했다고 주장하지 않는다.

변경 후에는 `resume_recorded()`가 owner.resume 경계의 관측 상태를 남긴다.

| 관측 | 새 필드/기존 값 | 다음 동작 |
|---|---|---|
| 정상 budget before에서 중단 | resumeOutcome=NOT_ATTEMPTED, count 없음 | owner.resume 호출0. 기존 lease 기반 cleanup만 |
| owner.resume 진입 후 반환 안 됨/예외 | RETURN_UNKNOWN, count 없음, resumed=false | **false를 미실행 증거로 사용 금지**. 성공/실패를 추정하지 않고 firstFailure·기존 custody 기반 cleanup |
| 반환값이 실제 기록됨 | RETURN_OBSERVED, resumePreviousCount=반환값 | exact int1이면 resumed=true. 사후 budget 만료면 snapshot/READY0·최종FAIL |
| 관측된 예상 밖 count | RETURN_OBSERVED, count 보존, resumed=false | int1 외에는 UNEXPECTED_SUSPEND_COUNT. 재Resume/재시도0 |

`resumed`는 count1이 관측됐다는 기존 양성 표시에 한정된다. UNKNOWN에서 false인 것은 “아직 성공을 관측하지 못함”이지 thread가 실제 suspended라는 보증이 아니다. owner.resume 경계에 들어갔다고 native dispatch가 실제 발생했다는 뜻도 아니다. Python 상태 기록 사이 중단/OOM은 여전히 미해결이다. 새 필드는 native atomic 관측이나 영속적 crash-proof receipt를 만들지 않는다.

순수 fake의 `True`가 Python 동등성 때문에1로 통과하지 않도록 exact int 검사도 추가했다. 실제 ResumeThread ABI 반환은 정수이며 이 검사는 테스트 경계의 오염을 fail-closed로 거부한다. cleanup 권한·lease·handle 값·Job/Attribute 수명·종료 정책·실제 API/프로토콜은 변경하지 않는다. native entrypoint/owner/adapter gate도 그대로다.

## 5. 순수 검증과 증거

고정 source **`f3daf3bd9daa42b830ba5396397be1512acf8b47`**, runId **`c7399b42e0cd4b1b94e5866ddfd92ee2`**에서 `python -B -`의 단일 unittest suite를 실행했다. 자동 retry0이다. 새 tests8개와 기존 ControllerTests/StaticTests/ReviewTests/BudgetTests/CustodyTests178개를 **명시적으로 한 suite에 추가**했으며 module 전체 discovery로 imported class를 중복 실행하지 않았다.

| 범위 | 실제 결과 |
|---|---|
| 신규 ResumeProvenanceTests | **8 PASS**: 정상, budget before, 반환 후만료, fake 부작용 후 KeyboardInterrupt/UNKNOWN, 최초 resume 오류+cleanup 오류, count2, bool count, native import 부재 |
| 기존 R1/R5·UNKNOWN·cleanup/controller 회귀 | **178 PASS**, 이번 source에서 실행. 과거 PASS 전이 아님 |
| 전체 suite | **186/186 PASS_SYNTHETIC_ONLY**, FAIL0/ERROR0/SKIP0/NOT_RUN0, exit0, suite1회/retry0 |
| AST | StaticTests1개 내부에서 **24/24**, 평가1회.186에 별도24 test를 더해210이라고 세지 않음 |
| 경과 시간 | suite 관측0.0774794초. 실제 Worker·native 성능/CPU/물리 I/O 수치 아님 |
| import 경계 | `g2_single_helper`, `g2_job_list_native`, `g2_marker_helper`, `g1_empty_job`, ctypes, subprocess import 없음을 결과에 기록 |

재현의 핵심 명령은 다음과 같다. **이번 보고서를 이유로 재실행하지 않는다.** 이 명령은 evidence writer를 생략한 동일 class 조합의 pure 검증 예시이며 실제 원장은 이번에 사용한 one-shot writer가 raw bytes로 남겼다.

```powershell
@'
import sys, unittest
sys.dont_write_bytecode = True
sys.path.insert(0, 'scripts')
from test_g2_resume_provenance_synthetic import ResumeProvenanceTests
from test_g2_budget_custody_synthetic import ControllerTests, StaticTests, ReviewTests, BudgetTests, CustodyTests
suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(c) for c in
    (ResumeProvenanceTests, ControllerTests, StaticTests, ReviewTests, BudgetTests, CustodyTests))
result = unittest.TextTestRunner(failfast=True).run(suite)
raise SystemExit(0 if result.wasSuccessful() else 1)
'@ | python -B -
```

새 [원시·sanitized 실행 원장](g2-resume-provenance-c7399b42e0cd4b1b94e5866ddfd92ee2-evidence.json)은 private 경로/stack/credential 없는 case별 JSON 원본이며 SHA256은 **`0100a8462725b28f1f85a0f5824616b39d4dab76a06ea7dbf33da6bf1a03fa4c`**다. 기존 원장20개·보고서6개의 byte hash 일치를 실행 전에 확인하고 결과에 보존했다. 보고서는 그 파일을 수정하지 않는다. source/tool11개와 Python image hash/version, fail-fast·import 부재·실제 case ID가 포함돼 있다.

이전 전체292/P2 wire suite는 **NOT_RUN**이다. 이번 변경이 source collector/schema를 수정한 것은 아니므로 영향을 받는 shared controller/R1/R5178과 새8개만 검증했다. 과거178/292/AST24 원장은 그대로다. 기존 standalone15·JUnit17의 실제 Windows 실행 결과를 이번 pure PASS로 대체하지 않는다.

## 6. 자원·미검증·남은 gate

실제 Job/process/fixture/socket0, fake handles/clock/in-memory receipt만 사용했다. Python -B와 dont_write_bytecode로 새 cache 생성을 차단했고 clean source를 고정했다. Python controller의 CPU/RSS·OS Job membership을 측정/집행했다는 주장은 없다. OS probe를 하지 않았으므로 해당 센서는 NO_SENSOR다. payload read0이며 source/기존 원장 해시용 metadata 읽기와 suite의 source 정적 읽기는 물리 I/O 측정이 아니다. 새 파일은 작은 code/test/report/evidence이고16MiB 한도를 늘리지 않았다.

Windows resource active1/512MiB/CPU1·heap128MiB와120초/handshake5초는 실제 Windows 실행을 승인하지 않는 기존 gate다. 이번 pure fake가 그 OS 집행을 검증했다고 주장하지 않는다. 실제 PS/Git collector/WinAPI/Job/helper/native/G1/G2/JVM/JUnit/Gradle/Blender/서버/Worker, 설치/다운로드/service/ACL 변경 모두0회다. 외부 프로세스 제어·새 broker/watchdog/anchor 추가0이다.

해결한 것은 **late Resume 반환 관측의 정적 손실과 fake bool count 오인**이다. UNKNOWN에서 guessed PID reopen/terminate하지 않고, R5 초기 확정 lease만 cleanup에 쓰는 계약과 R1 사후 작업 차단을 이번 pure 회귀로 유지했다. Attribute List backing의 강한 참조, 창조자 사망·native hang/지속 OOM의 전체 회수, retained Job handle은 여전히 P1이다. firstFailure/secondary·cleanup 보존은 이번에 실행한 fake 경계만 증명한다.

다음 최소 작업은 사용자 정책 Q1(P-Job 관리 영역 회계/집행)과 Q2(보증·metadata 범위)를 검토하는 것이다. 이 제안은 실제 G2/Windows 실행 승인이나 executor 구현 승인이 아니다. PR #205 Draft·미병합, G2 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고를 유지하고 리뷰를 기다린다.
