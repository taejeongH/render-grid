# Windows 제한 검증 진입을 위한 정책 결정안과 admission checklist

## 1. 결론・고정 source・승인 범위

검토 source HEAD는 **`8f830a9a08f775b5a08b07519a07507d3ee208f7`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. 2026-12-11 PR #205 OPEN Draft, 자기 checkout clean, 같은 native 대화의 이번 turn만 진행 중임을 대조했다. 직전 bridge의 failed/usageLimitExceeded와 이후 재개 완료는 구분해 보존했다. 이 문서는 [정적 보완 종료 검토](g2-initialize-delete-review-159.md) 이후 **실행에 필요한 결정값을 제안**한다. 이전 문서와 원장은 변경하지 않는다.

**권고 패키지는 P1=PJ-256, P2=보증 범위 한정안, P3=M1이다. 모두 미채택 제안이다.** 사용자는 각 항목에 동의/거부/수정할 수 있으며, 동의하더라도 신규 코드・서비스・Job・process나 실제 Windows 검증을 승인한 것이 아니다. 모든 gate의 구현/증거와 별도1회 실행 승인이 있어야 한다. 현재는 **POLICY_NOT_ADOPTED / G2・collector NO-GO**다.

이번 변경은 새 정책 문서와 정적 원장 두 파일뿐이다. 코드/runner/test/제품/config 수정0, 새 suite/AST/합성/OS/native 실행0이다. 추가 UNKNOWN 상태를 만들지 않는다. source 반례가 없는 Initialize/Delete 정적 보완은 종료 상태를 유지한다.

## 2. P1: P-Job과 관리-plane의 수치 후보

### 2.1 원래 사실과 새로운 결정

[G1 원장](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json)의 Job activeProcessLimit1/commit512MiB/단일 affinity, controllerOutsideThisJob=true, child0는 실제 관측이다. 빈 Job의 한도 set/requery가 검증됐으며 actual child 부하 집행까지 입증한 것은 아니다. Win32 active process limit는 **Job 소속 process** 상한이다. [BasicLimit 계약](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_limit_information)

후속 문서의 manager+Git 합산peak1은 보수적인 P-Task 해석이지 G1의 OS 집행 사실이 아니다. 그렇다고 관리 actor를 자동 제외해 자원을 공짜로 계산하지 않는다. P-Job 채택 시 workload와 관리 plane의 한도・회계・권한을 별도로 승인해야 한다.

### 2.2 PJ-256: 우선 정책 후보 — 아직 구현/승인 없음

| actor/경계 | 제안 상한 | 집행/관측 책임과 artifact | 현재 상태 |
|---|---|---|---|
| workload slot | **active≤1, Job commit≤512MiB, affinity mask의1bit** 유지 | 향후 승인된 execution owner가 생성 전 Job 제한 및 class9 requery・membership・accounting 증거 제공 | 기존 G1은 빈512MiB Job 기준선만. G2/실제 Git admission 미입증 |
| 관리 plane | **단일 actor≤1, 별도 commit cap256MiB** 제안. controller/supervisor/collector는 그 한 process의 역할 | 신뢰 admission owner가 관리 actor의 limit/membership을 작업 전에 집행하고 peak Job commit + process private commit/RSS + PID/start identity를 기록 | cap・owner・집행 방법 미구현/미검증. 이를 설정하는 미검증 G2 코드를 신뢰 근거로 재사용 금지 |
| PowerShell | 단일 관리 actor가 PS인 경우에만 그1개에 포함. Python+PS 동시 관리 process는 불허 후보 | actor inventory에 실제 image/runtime/parent와 동시 process 수 기록 | 별도 PS runner를 띄우는 구조는 이 후보에 안 맞음 |
| Git 또는 G2 helper | workload slot1개를 **순차** 사용. Git6곳은 sequential command6개 | 정확 image/argv/identity, 간접 child0/breakaway 금지. Git 완료・종료 확인 전 helper 실행0 | Git과 G2는 각각 독립 gate. Git 조건부 방향은 실제 승인 아님 |
| run 소유 process 합계 | **관리1+workload1=peak≤2**라는 신규 후보. manager의 숨은 helper/watchdog/anchor0 | RunBudgetOwner가 공통 inventory와 phase/custody owner를 기록 | 원래 active1을 바꿨다고 처리하지 않음. host run 합계2는 **사용자 신규 결정 필요** |
| CPU | 두 actor 모두 **동일한 허용 logical CPU1bit mask** 후보. CPU시간도 actor별 관측 | admission owner가 affinity를 재조회하고 process/Job CPU usage를 분리 기록 | affinity1은 CPU시간・rate cap 아님. 현재 source는 management CPU 집행 증거 없음 |
| 동시에 약속한 commit | **512+256=768MiB** 후보. kernel/cache/외부 OS process 포함 보장 아님 | host admission 담당자가 한도 합계와 여유를 확인 | workload512MiB를 management까지 집행했다고 주장하지 않음. 전체768도 승인 전 사용 금지 |
| 시작 전 host 여유 | 가용 RAM과 commit headroom을 각각 **≥2×768=1536MiB**, 디스크 여유 **≥4×16=64MiB**로 검사하는 보수적 후보 | 승인된 preflight가 실제 값・시각・측정 종류를 기록. 외부 기존 process는 건드리지 않음 | 실측 peak 예측이나 완전 보호 보장 아님. 계산상2배/4배 reserve의 초기 제안이며 이번에 조회/채택0 |

256MiB는 관리 actor의 작은 byte buffer・manifest・runtime을 위한 **상한 제안**이지 Python/PS가 그 안에서 실제 동작한다는 측정값이 아니다. cap 아래에서 기능이 안 되면 더 큰 수치로 자동 재시도하지 않고 BLOCKED다. Java heap128MiB는 이 관리 cap의 근거가 아니고 Java0을 유지한다. RSS와 committed memory는 다르며 admission 결정에는 둘을 구별해 기록한다. JobMemoryLimit는 Job이 commit할 수 있는 virtual memory 한도다. [ExtendedLimit 계약](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_extended_limit_information)

단일 CPU affinity는 두 actor를 같은 logical CPU로 제한하는 후보일 뿐 wall-clock 종료를 보장하지 않는다. CPU rate 제어는 별도 OS 정책이고 이번에 새 rate/동작을 추가하지 않는다. [CPU rate 계약](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_cpu_rate_control_information)

**필수 미충족점:** 현 Python controller는 Job 밖이고 관리 cap/membership proof가 없다. 관리 actor를 누가 안전하게 admission하는지도 미확정이다. 기존 서비스가 있다고 가정하거나 미검증 G2 Job wrapper를 앞에 놓아 해결하지 않는다. 새로운 service/process/Job/배포물 구현・설치는 별도 승인 대상이다. kernel・SCM・이미 실행 중인 OS/development process는 이 run이 소유하지 않지만 host 여유와 baseline overhead에 포함해 확인해야 하며0비용으로 적지 않는다.

**대안 P-Task:** 관리 actor까지 전체 run graph peak≤1을 고수하면 정상적인 supervisor+workload 동시 구조와 충돌한다. 이를 선택하면 PJ-256은 거부되고 현재 Git/G2 admission은 계속 NO-GO다. manager를 Job 밖으로 옮겨 숫자에서 숨기거나 supervisor가 없는 순간 custody가 유지된다고 가정하지 않는다.

## 3. P2: 한정 운영 장애 보장 계약 후보

**권고 한정안:** 지원한 source/binary/OS/FS・권한・수명 범위에서 관측한 반환과 자기 소유권만 증거로 사용한다. 실패/UNKNOWN은 normal 진행0・재시도0・추측 제어0이며, 가능한 known cleanup과 불완전 증거를 남긴다. **관측 가능한 fail-closed 판정과 실제 모든 자원 회수는 같은 보장이 아니다.** 이 한정안을 검토하는 것과 미회수 잔여 위험 수용/실행 승인은 다르다.

| 상황 | OS의 조건부 계약 / 현 source 범위 | 실패・cleanup 권한 / 별도 검증 |
|---|---|---|
| Create TRUE+complete PI | 생성 API 정상 반환과 handle 값 관측. 현재 controller는 초기 확정 lease와 backend/handle identity를 재검사 | 자기 것으로 확정한 lease만 cleanup. actual membership・PID/start・exit/close provenance 검증 필요 |
| Create FALSE | 확정 FALSE와 불명 exception을 구분. PI에 값이 있어도 승격0 | Create retry/PI 추측/PID reopen0. 알려진 attribute cleanup만 후보 |
| Create UNKNOWN/incomplete | source가 custody를 만들지 않고 backing/Job 보존・pin 후보 | child가 실제 생겼는지・완전 회수 미확정. UNKNOWN 상태에서 guessed terminate0, admission BLOCKED |
| native 반환이 늦게 관측됨 | R1/R5/Resume 보완은 known result를 기록하고 post deadline 검사 | normal100초 초과 후 신규 normal 작업0, 전체FAIL. cleanup reserve에서 known resource만 처리 |
| pending native hang | native call이 복귀하지 않으면 Python deadline/finally가 실행 안 될 수 있음 | **120초 hard stop 불가**. 새로운 watchdog/anchor로 우회0. finite proof 요구 시 NO-GO |
| creator death | OS handle 정리는 process/handle 보유 조건에 따름. 마지막 Job handle・membership・상속/복제는 별도 | 원장・finally 완료를 보장 못함. known custody를 가진 독립 owner/OS contract의 실제 근거 필요. 존재 미확정이면 BLOCKED |
| persistent OOM | 한도는 실패를 유발할 수 있으나 failure/receipt 저장 메모리까지 보장 안 함 | 기록 불가를 성공으로 만들지 않음. 사전 reserve와 nonzero/INCONCLUSIVE 후보. 영수증 항상기록은 보장 불가 |
| Attribute backing・borrowed Job | Initialize/Update/Create/Delete UNKNOWN에서 보존하는 현재 source. Delete는 VOID | FALSE/known cleanup과 UNKNOWN 구분. live handle/배열/참조의 마지막 사용자 proof 필요 |
| retained pin | registry의 강한 참조는 OS 자원 회수 아님. pin 실패/creator 종료에서 보존 미확정 | 무제한 retention을 안전이라 부르지 않음. single pending owner, 새 run admission0, 미회수 책임자・후속 처분 기록 필요 |
| nested child/breakaway | Job child 소속은 API와 breakaway 조건에 의존 | workload active1・간접 child0 후보. child가 필요한 Git 기능은 지원불가. 예외 허용/분리 child0승격0 |
| cleanup/receipt 실패 | 원인은 firstFailure, 진단/cleanup은 secondary. Job close 성공≠exit 확인 | 원장 누락/부분/불명은 PASS0・후속 gate0. 별도 보존 승인 없는 삭제・재사용0 |

공식 Job 계약은 소속 process와 마지막 handle 조건에 관한 것이며 arbitrary native hang/creator death/OOM에서 모든 wrapper 자원을 유한시간 내 회수하는 약속이 아니다. [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)

### 3.1 시간과 retention 처분의 구체 후보

- run clock은 admission의 첫 작업 전 시작한다. **normal100초+cleanup20초=120초 cooperative**를 모든 actor가 공유한다. phase 전환 때 시간을 재발급하지 않는다. normal expiry 후 새 Job/Create/Git/hash/handoff 등 정상 작업0이며 알려진 cleanup-only는 source 계약대로 시도할 수 있다. native cleanup이 반환하지 않으면 전체120초 종료를 보장하지 않는다.
- 제어 handshake와 알려진 exit 대기는 **각≤5초 cooperative**, 남은 run budget과 교집합이다. 향후 Git command도 **각5초 상한 후보**로 좁히되 실제 종료 보장이 아니며 타임아웃 때 후속 명령0/자동 반복0이다. 현재 collector에 적용됐다는 뜻은 아니다.
- source freshness는 **최초 source 관측부터≤30초**다. collector 작업이 길면 handoff는 실패다. 종료시간120초와 freshness를 혼동하지 않고 freshness 만료 후 재수집/새 run 자동 시작0이다.
- cleanup reserve에서 회수를 확인 못하면 terminal verdict는 `FAIL_UNRECOVERED` 또는 evidence 자체가 불완전하면 `INCONCLUSIVE`로 기록하는 **후보**다. 현재 G2 status protocol은 바꾸지 않는다. 관리 owner는 그 즉시 추가 admission을 막고, 그 run의 단일 unresolved custody만 보존한다. owner가 살아있다면 보존 이유・resource 관측 시각・최초 실패・허용된 처리만 전달한다.
- receipt가 없거나 controller가 죽으면 “정리됐다”고 추정하지 않는다. operator가 미회수 사건의 owner를 맡고 evidence/known handles를 확인하는 별도 절차가 필요하다. **이 operator/절차도 아직 지정되지 않았다.** 보류를 계속 유지한다고 cap・수명・영수증이 보장되는 것은 아니다. 추가 승인 없이 kill/삭제/재시도0이다.

한정 보증안은 “고립/보존을 시도하고 모르면 모른다고 판정”하는 범위다. 완전한 containment/회수 proof가 부족한 상황에서 실행을 허용하자는 결론이 아니다. **모든 hang/OOM에서 절대120초 완전 회수와 영수증 기록이 필수이면 현재 안은 NO-GO**다. 테스트를 반복해 이 절대 조건을 증명했다고 주장하지 않는다.

## 4. P3: metadata read16MiB와 다른 byte/RAM 예산

| 정책 선택 | 계수/강제 대상 | 비용・gap・운영상 영향 | 권고/미승인 결과 |
|---|---|---|---|
| **M1** | 자신이 명시적으로 읽는 source/G1/image/evidence/checkpoint bytes와 EOF probe. 모든 actor의 누적≤16MiB | 공통 read ticket을 read 전에 예약하고 실제 반환 bytes로 정산. 현재는 actor별 counter라 합산 ledger 미구현 | **최소 집행 후보**. Git 내부 read가 포함되지 않음을 명시. 사용자 채택 전 BLOCKED |
| **M2** | M1+Git 내부 index/refs/config/worktree metadata/submodule 등 읽기 | stdout/Job memory 센서로는 못 셈. 지원 checkout inventory・Git semantics와 독립 I/O 관측/집행 근거 필요 | 현 센서로 hard16MiB 입증 불가. 선택하면 추가 승인/구현/검증 전 NO-GO |
| **M3** | M2+worktree/filter/runtime/DLL/loader 등 전체 실행 I/O | logical byte와 physical disk・OS cache의 의미부터 달라짐. driver/OS 계측을 새로 도입할 승인은 없음 | 현재 범위에서는 증거 없음/NO-GO. cap 숫자만 유지해 충족했다고 표시 금지 |

M1 권고는 Git 내부 I/O를 무제한 허용한다는 뜻이 아니다. Git image/config/환경・허용 argv6곳・지원 checkout/index 기능・간접 child0・CPU/메모리/시간이 별도 제한돼야 한다. 독립 Git executor와 S5/checkout binding이 미입증인 현재는 **M1을 선택해도 Git collector는 BLOCKED**다. 지원 source inventory・예상 내부 읽기 범위의 근거가 없는 큰 checkout은 dispatch하지 않는 acceptance가 필요하다. 이번에 내부 Git I/O를 측정하거나 예상 값을0으로 채우지 않는다.

### 4.1 공통 파일・stream・RAM 배분 후보

| 예산 | 수치/계산 후보 | 집행 책임 |
|---|---|---|
| run logical file 총량 | **16MiB 불변**, preflight+G2+raw/log/tmp/staged/final/marker/ledger 모두 동시 합산 | RunBudgetOwner 한 명, generation/version별 reservation. UNKNOWN write/delete는 예약 유지 |
| 내부 배분 | 실패・완결 receipt reserve **2MiB**, raw/log 및 일반 artifacts **10MiB**, tmp/staged/handoff 추가 footprint **4MiB**, 합계16MiB | 제안 배분이며 ticket 전용량이 부족하면 쓰기 전 실패. 이중 복사/보관도 계산. 자동 칸 이동・초과 허용0 |
| stdout/stderr | **각64KiB/command**,6곳 합산≤768KiB. 초과면 prefix는 partial로만 보존・후속 명령0 | 고정 argv 순차 executor. 정상 raw를 조용히 truncation해 성공 처리 금지 |
| stream buffer | raw read/queue **동시 합산≤256KiB** 후보. 양 stream drain・decoder 복사 모두 accounting | management cap256MiB 안의 하위 설계.256KiB가 interpreter/stack/RSS 전체라는 뜻 아님 |
| M1 explicit reads | **누적16MiB**, file별size+EOF 확인・double sweep・handoff 재읽기 포함 | BudgetOwner의 read ticket. read 전 최댓값 예약, size 변화/불명 반환은 보수적으로 소비 유지 |
| workload/management commit | **512MiB / 제안256MiB**, 합계768MiB 후보 | 각 OS 집행 boundary와 class9/commit 관측. 파일 byte를 RAM/commit으로 환산하지 않음 |

파일 삭제 확인 후만 reservation을 반환한다. 오래 보관할 원장은16MiB를 계속 점유하거나 승인된 custody로 인계해야 하며 그 copy도 한도에 포함한다. Windows 기본 event log・trace・임시파일 등 run이 유발하는 추가 기록을 관리 budget에서 누락하면 admission 불가다. 이미 있는 OS 환경 전체 footprint를 run file16MiB라고 주장하지 않는다. 무한 로그・registry・temp 생성 경로를 허용하는 executor는 지원하지 않는 후보다.

## 5. G-A~G-D: artifact와 owner가 명시된 gate

아래 gate는 **체크리스트 설계**다. state는 모두 현재 CLOSED/BLOCKED다. 정책 동의, test 구현 승인, 실제 단1회 실행 승인은 세 개의 별도 단계다. CLI 승인 flag나 collector exit0가 gate를 열지 않는다. 승인 artifact는 scope/source/policy digest/runId/시도수/한도/owner를 exact binding해야 한다.

| gate | 필수 artifact・수치・owner | 지금 있는 근거 | 부족한 근거/통과 조건 |
|---|---|---|---|
| **G-A OS/ABI/limit** | exact Windows build/NTFS/runtime+tool hash, x64 size/offset・ReturnLength, limits set/requery・PID/start・membership/phase. workload1/512MiB/CPU1 | G1 run3e42…의 빈 Job baseline, source・pure76/186/292 이력 | 새 management256MiB admission proof 없음. G1을 실제 child admission으로 확대 금지. future runner/OS source 검증과 별도 실행 승인 필요 |
| **G-B 장애 경계** | failure matrix・최초/secondary・known/UNKNOWN custody・owned exit/close・retention/disposition receipt, normal100/cleanup20・대기5 | R1/R5/Resume/Update pure 증거와 Initialize/Delete 정적 검토 | creator death/hang/OOM・실제 PI/attribute/last handle 회수 미입증. 한정 보증/절대 보증 처분과 operator 지정. absolute 요구 시 NO-GO |
| **G-C 관리/S5/독립성** | PJ-256 actor inventory・추가자원 승인, management1/cap256・동일CPU mask・host 여유, trusted OwnedParentLease principal/권한・ancestor/root identity・cleanup owner, 독립 executor 자료 | workload/controller 분리 사실과 공급 후보 조사 | 관리 owner/sensor/containment, 같은 SID writer 통제・독립 executor 없음. 미검증 G2를 신뢰 기반으로 재사용 불가. 자료 없으면 즉시 BLOCKED |
| **G-D 증거 admission** | clean HEAD/source/runId/image/DLL 검증 수준・G1 SHA・정확 manifest・owner/root binding, raw SHA/exit/EOF・single-use receiver ACK, 합산 ledger16MiB/read16MiB・freshness30・공통clock | strict source schema/manifest의 순수 증거, 기존 원장 보존 hash | 실제 PS/Git 통합・clock/lease 인계・S5/global ledger 미구현. hash/exit0만으로 G2 승인 금지 |

### 5.1 첫 제한 Windows 검증의 구체 후보와 현재 실행 불가 이유

**W0-M (management-only/no-workload) 후보**를 첫 실증으로 제안한다. 내용은 승인된 단일 관리 actor의 source/image/자기 PID/start와 management256MiB/active1/동일CPU1bit membership·limit set/requery를 확인하고, child0/Git0/network0 상태에서 자기 resource close・receipt를 남기는 범위다. 신규 workload process는 없고, 필요하다면 anonymous workload Job의 빈 baseline만 확인한다. total120초 cooperative/cleanup20, 파일16MiB/read16MiB, snapshot최대2/첫 이상 STOP/재실행0을 제안한다.

하지만 **현재 W0-M을 안전하게 실행하는 runner와 admission 근거가 없다.** 기존 `g1_empty_job.py`는 workload512MiB 빈 Job만 다뤘으며 controller256MiB를 집행하지 않는다. 그 스크립트를 재실행해 management gate PASS로 바꾸지 않는다. 관리 actor의 시작 전 containment를 누가 제공하는지 미해결이므로 현재 즉시 실행할 명령을 제시하지 않는다. W0-M은 새 코드/실행의 승인이 아니라 승인 가능한 최소 범위를 특정한 것이다.

다음 진입 순서는 다음과 같이 유한하게 정한다.

1. **정책 선택 P1~P3**와 미해결 위험 처분을 기록한다. 동의만으로 native gate 해제0이다.
2. 관리 admission/OwnedParentLease를 제공할 구체 주체・지원 배포물・source/binary와 G-A~D에 필요한 artifact 계획을 제출한다. 존재하지 않거나 현 한도에서 불가능하면 **NO-GO로 종료**한다. 같은 상태 설명을 다시 쓰지 않는다.
3. 사용자에게 **준비 코드/정적・pure 검증 범위**를 별도 승인받는다. 이번에는 그 코드도 구현0이다. 미검증 native를 검증됐다고 하는 순환은 금지다.
4. artifact가 실제 충족됐다는 별도 리뷰 후, W0-M **단1회 승인** 여부를 결정한다. 첫 예상 밖 FAIL/timeout/관측불명/cleanup 불명은 STOP・후속 snapshot/단계0・retry0, 자기 소유 자원만 cleanup, 타 process/공유 파일 비접촉이다. native hung call의 hard timeout 미보장은 그 승인에서 다시 분명히 설명해야 한다.
5. W0-M이 좁은 범위에서 PASS해도 actual child・Git・G2・JVM/Worker・서비스/ACL・network 허가는 없다. child1 admission과 collector6곳, G2 수명은 각각 별도 scope・source・실행 승인이다. 기존 G1을 불필요하게 반복해 이 증거로 대체하지 않는다.

현재 모든 OS child/Git/net/helper/Job/native 실행은 금지다. 각 gate의 필수 자료가 없는데 test 승인을 요청했다는 이유로 gate가 열렸다고 처리하지 않는다. 실행 source 변경/unknown manifest・owner mismatch・freshness expiry・공통clock 불명・예산 부족이면 dispatch 전 BLOCKED이며 조건 완화・자동 재수집0이다.

## 6. 사용자가 실제 선택할 세 가지 항목

| 선택 항목 | 권고 기본 후보 | 운영 영향・미승인 결과 |
|---|---|---|
| **P1 회계/상한** | **PJ-256 설계 채택 여부**: workload1/512MiB 유지 + 관리1/256MiB, 같은CPU1bit, 소유run peak2/합계commit768MiB, host 여유1.5GiB/디스크64MiB 기준 후보 | 관리 자원은 새 결정이다. 동의하더라도 owner/sensor・startup containment 미입증이면 실행0. P-Task를 유지하거나 거부하면 현재 supervisor+Git/G2 구조 NO-GO |
| **P2 보증/위협 범위** | 지원조건 내 known 반환・자기cleanup・UNKNOWN fail-closed의 **한정안 검토 동의 여부**. 잔여위험・미회수operator・동일SID/관리자 위협 처분을 명시 | 모든hang/OOM의120초완전회수/영수증을 요구하면 현재NO-GO. 한정안 동의도 S5/독립성 부족을 면제하지 않고 실행승인 아님. 위험을 자동수용하지 않음 |
| **P3 read 범위** | **M1 누적16MiB**: 직접read/EOF/double sweep/인계 재읽기, Git내부I/O는 NO_SENSOR로 명시 | M2/M3가 필수이면 현재sensor로 실행불가. M1동의도 미관측Git의 무제한자원・S5미해결・executor미검증을 승인하지 않음 |

사용자는 예를 들어 “P1 PJ-256 설계, P2 한정안의 위험·위협 처분 검토, P3 M1 범위에 동의하되 실제 실행은 별도” 또는 거부/수정으로 답할 수 있다. 이 문장은 승인 유도를 위한 실제 실행 요청이 아니라 결정 대상의 예시다. P2에서 위험 처분/책임자가 비어 있으면 미결정으로 남긴다. 아무 선택도 없으면 기존 gate 전부 CLOSED이며 자동 기본값 채택0이다.

이미 정해진 사실은 workload Job 한도와 controllerOutside 관측, A full SHA 유지, 기존 safety gate・증거 보존・실행 금지다. **추가 결정**은 관리 resource/peak회계, 한정 운영 보증/책임・위협 범위, metadata read 적용 범위다. 이번 문서는 그 결정을 대신하지 않는다.

## 7. 정적 원장과 완료 상태

새 [정적 원장](g2-entry-policy-8f830a9a08f7-static.json)의 reviewId는 `WINDOWS_ENTRY_POLICY_8F830A9A08F7`, status는 **POLICY_PROPOSED_NOT_ADOPTED_GATES_CLOSED**다. SHA256은 `82a4a5a3e6684f8c4abeb0a21c6a46c9a2740d75989b654913fc6f39a7cb73bc`다. 기존 원장23개/보고서9개와 도구11개・reviewed source5개의 byte hash 보존을 기록한다. 이는 신규 test suite가 아니다. bridge request의 failed/usageLimitExceeded와 재개 완료 provenance를 그대로 구분했다.

이번 CASE0/PASS0/FAIL0/ERROR0/SKIP0, 신규 suite/AST/합성/OS/native 실행0이다. 과거292/186/76과 G1/PID2/FAIL/raw/receipt/summary 불변이며 재실행/재분류하지 않았다. 코드/runner/test/제품/config/Worker/DB/API/프로토콜/Gradle/Path·SHA·ACK·fencing 변경0이다. 추가 process/서비스/ACL/설치/다운로드0이다.

새 정책 문서와 정적 원장만 PR #205에 추가한다. PR Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED, collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. P1~P3 미채택과 native UNKNOWN/creator death/hang/OOM/Attribute backing・Job handle/pin 미회수 위험을 보존하고, 추가 실행/ready/merge/issue close/후속 자동 지시 없이 사용자 리뷰를 기다린다.
