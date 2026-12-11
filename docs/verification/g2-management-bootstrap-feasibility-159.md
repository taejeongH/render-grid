# 관리 actor의 생성 전 제한: bootstrap 경로와 freshness admission

## 1. 직접 답변과 범위

**Windows primitive로 제한된 관리 process를 생성하는 코드는 구성 가능한 후보다. 그러나 현재 repository와 확인된 운영 근거만으로 신뢰 가능한 bootstrap 경로가 존재한다고 입증하지 못했다. 현재 PJ-256의 모든 조건을 그대로 충족하는 실행 경로는 NO-GO다.** 부족한 것은 또 하나의 UNKNOWN enum이 아니라 (1) 최초 launcher의 신뢰・자원 경계, (2) 관리 Job에서 workload Job을 분리할 수 있는 승인된 경로, (3) freshness를 만족하는 전체 admission 계획이다.

고정 source/검토 HEAD **`1bcebfa2b2f1c5dfb594d4cebad4e3a62b1fff2d`**, main/base **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**에서2026-12-11 원격 OPEN Draft・소유 checkout clean・같은 native 대화의 이번 turn만 진행 중임을 대조했다. [정책 후보](g2-windows-entry-policy-159.md)는 미채택이며 이 문서가 자동 보완・채택하지 않는다. 코드/runner/test/config 변경0, 신규 suite/AST/합성/OS/native 실행0이다. 새 문서와 정적 원장만 추가한다.

직전 bridge 실패 `rendergrid-pr205-pjob-scope-g2-native-p1-testonly-targeted-fixes-20261210`는 failed/usageLimitExceeded로 재확인했고 재개 완료 provenance와 구분했다. 기존 문서・원장은 수정하지 않았다. 새로운 Initialize/Delete 소스 반례가 없으므로 정적 상태 확장은 재개하지 않는다.

## 2. 먼저 실행돼야 하는 주체와 source의 실제 공백

명칭은 L=admission launcher, M=관리 actor, W=Git 또는 G2 helper, Jm=관리 Job, Jw=workload Job이다. L이 child를 만드는 user-mode 코드라면 **L은 M보다 먼저 실행되고 Job/Attribute/PI handle을 소유해야 한다.** kernel이 Job 한도를 집행한다는 사실은 L의 코드・권한・메모리・수명 검증을 대신하지 않는다.

| 현재 source/근거 | 실제 확인한 범위 | 없는 것 |
|---|---|---|
| [G1 receipt](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json) | controllerOutsideThisJob=true, workload512MiB/active1/CPU1의 빈 Job baseline | controller 자신이 생성부터 제한됐다는 증거 없음 |
| [G2 setup_job](https://github.com/taejeongH/render-grid/blob/1bcebfa2b2f1c5dfb594d4cebad4e3a62b1fff2d/scripts/g2_single_helper.py#L314) | 이미 실행 중인 Python owner가 Job 생성/한도 후보를 수행. gate BLOCKED | 이 Python owner를 누가 생성 전에 제한하는지 구현/증거 없음 |
| [native constructor/gate](https://github.com/taejeongH/render-grid/blob/1bcebfa2b2f1c5dfb594d4cebad4e3a62b1fff2d/scripts/g2_job_list_native.py#L23) | borrowed Job을 받아 ABI/함수 binding하는 미실행 후보, self refs 유지 | 신뢰할 수 있는 외부 L이 아님. source hash/pure PASS로 승격 불가 |
| [factory descriptor](https://github.com/taejeongH/render-grid/blob/1bcebfa2b2f1c5dfb594d4cebad4e3a62b1fff2d/scripts/g2_job_list_contract.py#L4) | flags0x08080004, Job List1개, inheritHandles=false, workload active1/512MiB | management256MiB・peer-job bootstrap・DuplicateHandle 인계・별도 principal admission 구현 없음 |
| PS collector | 이미 실행된 PS가 Git을 호출, source timestamp는 top-level Git 뒤에 설정 | 관리 actor 제한・독립 executor・전체 공통clock/byte ledger 없음 |

`CREATE_SUSPENDED`는 primary thread 실행을 미루는 수단이다. process 객체・주소공간・quota가 생성 전 제한돼 있다는 뜻은 아니다. **Create suspended→Assign**는 이번 요구의 생성 전 containment를 충족하는 fallback으로 채택하지 않는다. 이미 실행 중인 Python의 self-Assign도 startup 이전 사용량과 loader 활동을 소급 제한하지 않는다. [Process creation flags](https://learn.microsoft.com/en-us/windows/win32/procthread/process-creation-flags), [AssignProcessToJobObject](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-assignprocesstojobobject)

creation attributes・STARTUPINFOEX/Job List는 생성 경로에 제한을 결합하는 primitive 후보지만, 반환 UNKNOWN・Python 기록 전 중단・권한/ABI・Attribute backing/Job 수명을 별도 검증해야 한다. **현재 G2의 그 코드는 미검증**이므로 preflight의 신뢰 기반으로 호출/복사하지 않는다. [UpdateProcThreadAttribute](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute)

## 3. 새로 드러나는 구조적 충돌: Job 상속과 active1

Jm에 M 하나가 있고 Jm.active=1/Jm.commit=256MiB라 하자. M이 W를 일반 child로 생성하면 기본 Job 상속으로 W도 Jm에 소속되는 경로가 있다. W를 추가 Jw에 연결해 nested hierarchy가 되더라도 조상 Jm의 한도를 무시할 수 없다. 즉 **별도 Job을 하나 더 만들었다고 manager1+workload1・256+512=768이 자동 성립하지 않는다.** Jm의 active1 또는 aggregate memory 제약과 충돌한다. [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects), [Nested Jobs](https://learn.microsoft.com/en-us/windows/win32/procthread/nested-jobs)

현재 flags0x2218은 관리 Job에서의 breakaway를 허용하는 배포 정책이 아니다. 별도 root L이 W를 sibling Job으로 생성하거나, 허용된 parent/breakaway 생성 정책으로 Jm 상속을 끊고 **처음부터 Jw에 소속**시키는 독립 근거가 필요하다. 후자는 management-plane breakaway라는 새로운 정책/OS 조합 검증을 요구한다. workload 자체의 escape/child 허용과도 구분해야 하며 이번에는 어느 쪽도 허용하지 않는다. flag 조합의 해당 OS 지원・atomic membership・실패 처분을 확인하지 않고 “둘 다 설정하면 안전”이라고 쓰지 않는다.

이것은 운영 정책 후보가 구현됐다고 주장한 source 버그가 아니라, **미구현 PJ-256 구조의 선행 적합성 gap**이다. 앞선 정책 문서를 소급 수정하지 않고 이 구현 의존성을 명시한다.

## 4. 최소 아키텍처 세 경로와 실제 수명

### A. 별도 L이 관리 Job 생성부터 M을 제한 — primitive 관점 우선 후보

제안 순서는 L의 사전 신뢰/admission→Jm 생성・256MiB/active1/CPU1/kill-on-close 설정・requery→Attribute backing 준비→Job List를 통해 M 생성・suspended PI 확보→membership/identity/limit 검증→필요한 handle custody의 제한된 인계→M resume・준비 관측→L의 인계 완료/종료 확인이다. Job/Attribute/PI가 UNKNOWN이면 다음 phase0・추측 handle/PID 제어0・Job/backing 보존 후보다. L의 native 경계도 G2와 같은 P1 검증을 새로 받아야 한다.

| phase | 존재 actor・비용 | 마지막 handle/custody와 conflict |
|---|---|---|
| L 시작 | L1. image/loader/commit/CPU/root・권한 비용부터 발생 | L이 생성 전 제한돼야 한다면 더 먼저 신뢰된 parent가 필요. 현재 없음 |
| M 생성/준비 | **L+M=2**, 둘 다 관리 역할 | PJ-256의 관리 actor1과 충돌. peak2라는 총량만 맞는다고 통과 불가. L commit도256/768 계산에 없으므로 공짜 제외 금지 |
| L 유지, W 생성 | **L+M+W=3** | run peak2와 충돌. L이 M/W sibling Job 소유자가 되면 lifetime은 명료해질 수 있지만 정책 변경 필요 |
| L 종료 후 M만 유지 | M1, 이후 M+W=2를 노릴 수 있음 | 마지막 Jm handle을 L이 닫기 전에 M 또는 지정 owner에게 확정 인계해야 함. 안 그러면 kill-on-close 조건에 걸릴 수 있음. 인계 자체도 native UNKNOWN P1 |
| M이 W 생성 | M+W2 후보 | Jm 상속/active1/256MiB 조상 제한 충돌이 남음. 승인된 peer 생성 방식 없으면 W0-M 이후에도 collector는 NO-GO |

handle 인계의 primitive 후보는 제한된 `DuplicateHandle` 또는 명시적 handle-list 전달이다. 이는 실제 권한과 target handle 값・ACK・마지막 owner・source close의 순서를 검토해야 하며 **추측한 정수 전달이 아니다**. 현재 G2 descriptor의 blanket inheritHandles=false를 임의 true로 바꾸지 않는다. Duplicate의 native 반환과 source close가 불명인 경우에도 신규 제어권을 만들지 않는다. [DuplicateHandle](https://learn.microsoft.com/en-us/windows/win32/api/handleapi/nf-handleapi-duplicatehandle)

L을 M으로 재명명하고 같은 process를 self-Assign하면 새 child는 줄지만 L의 초기 loader/메모리는 제한 전이다. “역할 이름을 바꾸면 생성 전 제한”이 되지 않는다. L을 완전히 종료해2개 cap을 지키는 시간적 분리는 **확정된 custody 인계와 L exit 관측이 있을 때만** 가능하다. UNKNOWN에서 L을 일단 죽여 process 수를 맞추는 것은 허용하지 않는다. M이 L의 identity/종료를 관측할 수단까지 필요하며 watcher process를 추가하지 않는다.

**판정:** 정확한 primitive와 순서를 설계하는 최소 후보로는 A를1순위 권고한다. 그러나 현재 TCB root L의 신뢰・별도 비용/수명과 management1/peer 생성 정책이 미결정이므로 **현재 실행 경로로는 미충족/NO-GO**다. 새 L 구현・권한・설치 승인이 아니다.

### B. 기존 SCM/service・Scheduler・Sandbox를 parent로 사용하는 경로

SCM은 등록된 service를 시작하고 상태를 관리하는 OS 주체다. 표준 service startup 계약은 caller가 지정한 Jm256MiB/active1/affinity를 임의 service의 **생성 시점**에 적용하고 특정 run custody 영수증을 반환한다는 근거를 제공하지 않는다. service 안에서 Job을 만들거나 self-Assign하면 최초 startup 제한 문제는 남는다. 기존 배포 service가 이미 독립적으로 제한・검증돼 있다는 운영 자료가 있다면 별도 후보지만 현재 그런 service/reviewer가 있다는 근거는 없다. [Service startup](https://learn.microsoft.com/en-us/windows/win32/services/service-startup)

Task Scheduler의 execution limit도 생성 전 Job cap・handle 인계・source lease 계약을 대신하지 않는다. Windows Sandbox/Hyper-V/container는 OS 격리 경계를 제공하지만 host runtime/VM/process・disk/RAM・guest/host source binding이 추가되고 현256/768MiB/run peak2에 맞는다는 근거가 없다. 이 조사 결론은 [실제 제품 비교](g2-executor-product-survey-159.md)를 따른다. Task Scheduler가 이미 설치돼 있다는 사실로 현재 gate를 열지 않는다. [ExecutionTimeLimit](https://learn.microsoft.com/en-us/windows/win32/taskschd/tasksettings-executiontimelimit)

**판정:** OS 제공 primitive/서비스는 실재하나 **요청한 특정 admission 경로는 확인 불가/미충족**이다. 기존 운영 플랫폼의 exact 지원/권한/resource 자료 없이 바로 채택 불가. 서비스 생성/계정/ACL/VM/image/runtime 설치・추가 비용은 별도 승인이다.

### C. 기존 G2 owner/launcher를 독립 검토・검증해 승격하는 경로

재사용할 수 있는 것은 pure descriptor/schema・오류 분류・budget/firstFailure・custody 불변식의 **요구 명세/oracle 후보**다. 기존 native path를 복사하거나 hash/clean source・76/186/292 pure PASS로 신뢰한다고 선언할 수 없다. 실제 승격에는 구현자와 구분된 리뷰, exact Windows build/ABI/native 조합・반환/중단/PI・parent/Job ownership・배포 hash・관측 증거가 필요하다. 그 과정 자체는 별도 승인 작업이며 reviewer가 현재 존재한다고 가정하지 않는다.

승격되더라도 기존 Python controller가 이미 실행된 뒤 Jw를 만드는 구조만 검증하면 **M 자신을 누가 admission했는가**는 해결되지 않는다. S5 같은 SID 비협조 writer・checkout binding과 독립 Git executor도 별개다. G2 source를 검증하는 preflight가 다시 G2 native를 신뢰해야 하는 순환은 끊기지 않는다.

**판정:** 한정 native primitive 검증의 경로로는 조건부 가능하지만 **bootstrap 단독 해법으로는 미충족**이다. G2 BLOCKED 해제나 SOURCE_PROOF=안전 승인으로 연결하지 않는다.

### 세 경로의 현재 충족 표

| 요구 | A 새 L | B 기존 OS/runtime | C G2 승격 |
|---|---|---|---|
| M 생성부터256MiB/active1/CPU1 | Job List 후보, 자체 L admission은 미충족 | 특정 요청 cap의 startup 적용 근거 미확인 | 현재는 Python 시작 뒤 Job 생성, 미충족 |
| 관리1+workload1/총768MiB | L 포함 시 관리2 또는 총3 충돌. L 인계/종료・peer 생성 전 검증 | runtime/service 비용이 제안 밖. 적합성 미확인 | 기존 controller가256에 포함되지 않음 |
| UNKNOWN/creator death/hang/OOM/last handle | 새 P1 검증 필요. 절대 회수 불가 | 공급자 조건부 계약과 실제 배포 자료 필요 | 기존 미해결 P1 유지 |
| workload graph/breakaway | peer 생성의 명시 정책・OS 조합 근거 없으면 불가 | runtime graph/escape 정책 검증 필요 | 현재 flags의 명시된 경로만, 새 management 경계 없음 |
| S5・동일 SID・source | 별도 principal/parent lease 공급자 필요 | host mapping・권한・source provenance 별도 | marker/clean hash로 대체 불가 |
| 독립성/현재 사용 | 독립 L이 실제 검증되기 전 미충족 | 설치/사용 가능한 신뢰 배포물 미확인 | source 검토만으로 승격 불가 |

## 5. 최소 implementation slice 제안 — 이번에는 구현0

현재 권고는 full executor가 아니라 **A의 bootstrap admission contract 정적 prototype와 pure 판정만**을 다음 별도 승인 후보로 삼는 것이다. 생성 경로 자체의 배포/권한부터 풀지 못했는데 native DLL wrapper를 더 작성하지 않는다.

제안 파일은 OS import 없는 `bootstrap_admission_contract.py`, 해당 pure 테스트1파일, exact API/권한・actor 수명 검토 문서다. 실제 launcher/SCM 설치/native adapter/process 실행0으로 제한할 수 있는 범위다. 함수 후보는 `plan_admission(actor_inventory, parent_attestation, job_topology, custody, budgets, time_plan)`이며 성공 실행 권한 대신 `ELIGIBLE_FOR_REVIEW` 또는 `ROOT_TRUST_UNPROVEN/ACTOR_LIMIT_CONFLICT/INHERITED_JOB_LIMIT_CONFLICT/CUSTODY_UNCONFIRMED/FRESHNESS_NO_BUDGET` 같은 검토 결과만 반환한다. 새 오류 enum은 G2 native의 UNKNOWN 상태 추가가 아니다.

상태 후보는 PLAN→ROOT_BOUND→LIMITS_DESCRIBED→M_CREATE_PLAN→HANDOFF_PLAN→REVIEW_COMPLETE이며 현재 상태는 PLAN/BLOCKED다. 실제 나중에 A를 구현한다면 required native 순서는 **trusted L preflight→CreateJob→Set/requery limits→Initialize/Update attributes→Job List Create M→PI/identity/membership→Delete attributes→필요 handle 인계/ACK→Resume M→M ready→L exit 관측**이다. 각 실패/UNKNOWN에서 다음 phase0・retry0, 알려진 handle 외 제어0이다. L/M 인계가 불명인데 L exit를 정상 완료로 처리하지 않는다.

필수 artifact는 root 주체의 운영 신뢰/자원 정책・exact image/runtime/ABI・actor별 PID/start/Job membership 설계・handle role/마지막 사용자 matrix・256/512와 creator graph의 산식・schema/source/run/root binding・freshness 계획이다. **현재 missing artifact를 임의 attested=true로 채워 test를 통과시키면 안 된다.** pure prototype의 현재 실제 환경 입력 결과는 BLOCKED여야 한다. W0-M처럼 W가 없어도 L/M 관리2와 자기 startup admission의 답이 필요하다.

최소 작업은 **2–3회 요청/리뷰 왕복의 계획 추정**이다:1) exact descriptor와 정상/충돌 입력 범위 고정,2) pure 반례 검증/정적 리뷰,3) 필요하면 reviewer의 blocked 근거 확인. 비용/완료일/OS 실행 성공 보장은 아니다. 이 승인에는 PJ-256 채택/관리자 권한/신규 서비스/추가 host 자원/native 실행이 포함되지 않는다. root/peer-job 정책 gap을 메울 근거가 없으면 prototype 완료를 운영 준비로 부르지 않고 NO-GO로 종료한다.

**다음 단일 승인 권고 문구:** “독립 bootstrap admission의 OS 비의존 descriptor/prototype와 pure 충돌 검증만 한정 구현해도 됨. 실제 launcher/native/서비스/OS 실행과 PJ-256 정책 채택은 금지.” 이번에는 이 승인도 받은 것으로 취급하지 않는다. 사용자가 더 많은 모델을 원하지 않으면 코드 없이 현재 NO-GO에서 종료할 수 있다.

## 6. freshness30초와 Git6×5초: 정확한 admission 식

### 6.1 공통 clock과 예약의 정의

단위는 초다. 공통 run monotonic elapsed를 **e**, 최초 source-sensitive 관측 시각을 **f0**, normal deadline을 **100**, cleanup deadline을 **120**으로 둔다. freshness deadline은 **D_F=f0+30**이다. cross-process clock provenance가 불명하면 계산 전 BLOCKED다. raw monotonic 값을 다른 clock에서 그대로 비교하지 않는다. 최초 Git source 관측 후에 f0를 다시 잡아 시효를 늘리는 것은 금지다.

현재 PS source는 top-level Git 호출 뒤 beforeMs를 잡는다. 따라서 아래 **6개 전부를 f0 이후에 넣는 보수적 계획은 미래 제안**이며 현 collector가 이미 이렇게 집행한다는 뜻이 아니다. 기존 schema・timestamp를 이번에 수정하지 않는다.

남은 정상/시효 창은 **B(e)=min(100−e, f0+30−e)**다. Git i의 cooperative cap을 c_i≤5, 남은 hash/검증/저장/handoff의 phase별 예약 합계를 H_i, scheduler/clock 판단 여유를 δ>0으로 둔다. 모두 source별 근거와 단위가 있어야 하고 unknown upper-bound는 실행 허가의 숫자가 아니다.

**초기 보수적 admission:** `Σ(c_1..c_6) + H_0 + δ ≤ B(e_start)` 이고 모든 소유권/byte/resource gate가 참일 때만 계획 후보가 성립한다. 각 phase 진입 시 재검사한다. Γ_i를 i 뒤의 Git cap 합계와 그 뒤 tail 예약의 합으로 정의하면 **`c_i + Γ_i + δ ≤ B(e_i)`**가 필요하다. deadline_i는 **`min(e_i+c_i, 100−Γ_i−δ, f0+30−Γ_i−δ)`**이며 진입/반환 후 `e < min(100,D_F)`와 남은 예약을 재검사한다. normal 만료 후 남은 cleanup20초로 freshness/정상 작업을 구제하지 않는다.

이는 **admission 계산・cooperative 중단 식**이지 native hang의 hard 종료 수식이 아니다. cap을 넘긴 native call이 반환하지 않으면 deadline을 집행 못한다. H_i도 검증된 최악시간이라고 입증하지 못하면 “항상 완료 가능” 보증에 사용할 수 없다. 제한 실행 계획의 예약값/phase 중단 기준으로 쓰려면 별도 승인이 필요하다.

### 6.2 충돌과 실행 전 실패 예시 — 산술 예시, 실측 아님

| 입력 계획 | 산식 | 판정 |
|---|---|---|
|6개 모두5초, tail6초, δ0.5초, source창30초 |30+6+0.5=**36.5>30** | **초기 admission 거부**.6×5는 최대 허용 cap이지 실제 모두5초라는 측정값은 아니지만 이 최악 계획으로 완료를 보장 못함 |
| 명시적으로 더 짧은 cap3초씩을 승인한 별도 후보, tail6/δ0.5, e_start=f0=20 |18+6+0.5=**24.5≤min(80,30)** | 산식상 후보. 여유5.5초.3초 cap은 이번에 적용/채택하지 않으며 실제 충분성・phase bounds 검증 필요 |
| 위3초 계획, f0=12인데 e_start=20 |24.5>min(80,22)=**22** | 시작 전 거부. freshness를 새로30초로 재시작하지 않음 |
| source창은 남지만 e_start=94, f0=90 |24.5>min(6,26)=**6** | normal budget 부족으로 거부. cleanup20초 사용 불가 |

tail6초는 예시로 hash/검증2초+저장1초+handoff2초+기타1초를 가정한 **미측정 planning allocation**이다.16MiB 읽기가2초 내 완료한다는 주장이 아니다. δ0.5초도 OS scheduler/native를 hard bound하는 값이 아니다. source upper-bound 자료가 없으면 현재 guaranteed-completion admission은 BLOCKED다.3초 cap으로 자동 단축하거나 timeout을 늘려 통과시키지 않는다.

대안으로 cap을 remaining budget에서 분배하는 설계는 가능하지만 **각 command에 항상5초를 주는 보장과는 다르다**. 예를 들어 남은 Git k개에 `c=min(5,(B−H−δ)/k)`를 배정할 수 있으나 c≤0/최소 유효시간 미달/분배 근거 불명이면 dispatch0이다. 이 방식도 retry/시효 갱신을 자동 허용하지 않는다. 현재 문서에는 선택지만 남기며 실행 정책을 바꾸지 않는다.

## 7.256/768MiB와 host 여유의 근거 수준

256MiB 관리 cap・총768MiB・run peak2・동일CPU1bit는 아직 정책 후보다. 앞선 host 가용 RAM/commit1.5GiB와 disk64MiB는2배/4배 reserve의 계산값이며 현재 가용량 조회나 실제 peak 관측이 아니다. kernel/SCM・기존 tool・새 L의 비용이 그 수식에 자동 포함되지 않는다. L이 추가되면 `Commit_live = Commit_L + Commit_M + Commit_W`를 실제 actor별 상한과 비교해야 하고 L cap이 없으면768 이내라고 승인할 수 없다.

file logical16MiB reservation・M1/M2/M3 read 범위・stdout/stderr cap・source freshness・S5・독립 Git executor는 미승인/미입증인 그대로다. 잘 만든 시간 수식이 다른 gate를 대신하지 않는다. inherited Jm에 W가 함께 묶이는 구조에서는512와256을 더해768이라고 계산하는 것조차 실제 OS limit topology와 다르므로 거부해야 한다.

## 8. blocker 세 개와 종료 기준

1. **Root admission/신뢰/custody:** M을 만들기 전에 실행되는 L/OS service의 신뢰・자원・handle owner가 없다. 추가 process/관리권한・기존 신뢰 parent의 정책 예외를 몰래 가정할 수 없다.
2. **Job topology/process 수명:** L+M은 관리 actor1과, L+M+W는 peak2와 충돌한다. L exit 후에도 Jm 상속・active1/256MiB 문제가 남는다. peer 생성/breakaway/parent 선택을 검증・승인할 근거가 없으면 현재 구조는 NO-GO다. create→Assign로 우회하지 않는다.
3. **Admission proof:** Git6×5와 tail이30초 안에 들어가는 source별 예약/clock・byte/owner 증거가 없다. 산식이 실패하면 실행 전에 거부한다. 시간/메모리 값을 실측으로 소급하지 않는다.

이 세 항목의 exact 입력/권한/배포 근거 없이 새 native 코드를 시작하는 것은 권고하지 않는다. 단순 UNKNOWN 목록 확대는 종료한다. management-only W0-M조차 root admission 답이 없으면 실행 금지다. creator death/hang/OOM/retained handle 위험 수용과 실제 Windows 검증은 별도 사용자 승인 사항이며 이번 문서로 해결/허가되지 않는다.

## 9. 정적 원장과 완료 상태

새 [정적 원장](g2-bootstrap-1bcebfa2b2f1-static.json)의 reviewId는 `BOOTSTRAP_FEASIBILITY_1BCEBFA2B2F1`, status는 **NO_PROVEN_BOOTSTRAP_WITH_CURRENT_POLICY**다. SHA256은 `eb78805bfcf9884e48349e7fc8a9c579d4cd0cebdb7a14d5e47860b90e9231db`다. 기존 원장24개/보고서10개・tool11개/reviewed source5개의 byte hash 보존을 기록한다. 원장은 실제 실험 runId가 아니며 수식 예시는 실행한 benchmark/합성 test가 아니다.

코드/runner/test/config/제품/Gradle 변경0, 신규 suite/AST/합성0, 실제 OS child/WinAPI/Job/G1/G2/helper/native/PS/Git collector/JVM/JUnit/Blender/서버/Worker・설치/다운로드/서비스/ACL 변경0이다. 기존292/186/76/G1/PID2/FAIL/raw/receipt/summary는 수정・재실행・승계하지 않았다. 새 문서와 정적 원장만 추가하며 문서 diff를 확인한다.

PR #205 Draft・미병합, G2 entrypoint/owner/native adapter BLOCKED, collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. 별도 reviewer・service・owner가 있다고 가정하지 않고, 실행/ready/merge/issue close/후속 구현・prototype을 자동 진행하지 않은 채 사용자 리뷰를 기다린다.
