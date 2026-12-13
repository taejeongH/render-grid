# 독립 Windows 실행기 직접 개발의 실현 가능성과 검증 비용

## 1. 판단 요약과 범위

검토 source는 **`2d5b1cca697e5a1b3824133b26177eea0661a50f`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. PR #205 OPEN Draft·소유 checkout clean·같은 native 대화의 현재 turn만 진행 중임을 대조했다. 검토일은 2026-12-10이다. [I0/I3](g2-i0-i3-trust-feasibility-159.md), [제품 조사](g2-executor-product-survey-159.md), [운영 계약 제안](g2-s5-s6-operational-design-159.md)은 변경하지 않는다.

**작은 executor 코드 자체는 개발 가능한 후보지만, 요청한 독립 신뢰 기반을 제공하는 일은 작은 helper 추가가 아니다.** 별도 principal·broker 권한·OS 생성·소유권/회수·S5·증거·배포 검증이 필요하다. 운영 수준이란 지원하는 조건을 명시하고 불명 결과를 fail-closed로 보존하는 것이지 모든 native hang/OOM/creator death를 유한 시간 안에 반드시 회수한다는 뜻이 아니다. 그 절대 보증이 필수이면 현재 후보 A/B/C 모두 **NO-GO**이며, 이를 사용자 대신 완화하지 않는다.

**권고는 신규 executor 개발을 즉시 승인하는 대신, 먼저 프로세스 회계 범위와 허용 가능한 보증의 경계를 결정하는 것**이다. RenderGrid 원래 목표인 C1 연결/전송 안전성에 비해 독립 service 개발의 범위가 커졌다. 정책 선택 전 A와 G2를 병렬 구현하면 같은 native P1을 두 번 개발·검증할 위험이 높다. 이번에는 설계·비용 비교만 수행하며 코드·runner·test 구현0, suite/AST/합성/OS/native 실행0이다.

## 2. 프로세스 한도: 실제 집행과 후속 해석의 분리

### 2.1 source와 원장이 증명하는 것

| 근거 | 확인한 사실 | 증명하지 않는 것 |
|---|---|---|
| [G1 receipt](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/docs/verification/g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json#L134) | `controllerOutsideThisJob=true`, childProcessesCreated0, scope G1_EMPTY_JOB_ONLY. class9 activeProcessLimit1 | controller 포함 host 전체 process≤1을 집행한 원장 아님. child admission 실증 아님 |
| [G1 run 설명](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/docs/verification/g1-empty-job-run-159.md#L55) | controller RSS/CPU가 Job peak0에 포함되지 않는다고 명시 | controller 비용0 또는512MiB에 포함됐다는 뜻 아님 |
| [G1 verify_limits](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/scripts/g1_empty_job.py#L216) | Query class9의 Job active1/memory/affinity 검사 | 모든 host process와 관리자를 세는 enforcement 아님 |
| [G2 controller result](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/scripts/g2_controller_contract.py#L44) | controllerOutsideThisJob 및 activeProcesses1을 별도 기록하는 모델 | G2 실제 child1 실행 성공은 아직 BLOCKED/미검증 |
| [I0/I3 후속 해석](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/docs/verification/g2-i0-i3-trust-feasibility-159.md#L62), [제품 조사](g2-executor-product-survey-159.md) | wrapper+Git도 합산하면 peak≥2가 될 수 있으므로 보수적으로 탈락시킨 설계 판단 | 그 해석이 최초 Job limit의 API 의미나 G1 실측이었다고 소급하지 않음 |

Microsoft의 `JOB_OBJECT_LIMIT_ACTIVE_PROCESS`는 **해당 Job에 동시에 소속된 process 수**의 상한이다. affinity는 소속 process의 CPU 집합 제약이며 전체 host CPU시간 한도가 아니다. [공식 BasicLimit 계약](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_limit_information)

이 문서는 과거 문서를 고치거나 오류 원장을 재분류하지 않고 범위 차이를 보충한다. PID 목록2를 실행 JVM2 또는 host process 정책 위반으로 확정하지 않는다. G1 child0는 G1의 실제 범위이고 외부 Git 허용과 별도다.

### 2.2 선택 가능한 회계 모델 — 이번에 채택하지 않음

| 모델 | 의미와 구현 가능성 | 비용/승인 gate |
|---|---|---|
| **P-Job** workload Job active≤1 유지 + 관리 영역 별도 집행 | supervisor/controller가 Job 밖에서 Git 하나를 제어할 수 있음. workload512MiB/단일 CPU는 그대로다 | supervisor 수·commit/RSS·CPU·IPC·보관 및 시작/종료 수명을 **별도 상한·센서·host capacity**로 정해야 함. 임의로 관리자를 제외해0비용으로 만들지 않음 |
| **P-Task** run 소유 manager/controller+Git까지 동시에≤1 | 일반적인 supervisor+child 구조는 동시에2이므로 불가능. manager가 완전히 대체/종료되면 custody/stream/증거 owner가 사라지는 문제 | 기존 OS service를 안 센다는 예외를 임의 도입하지 않음. 이 해석을 고수하면 A는 NO-GO; B도 실제 management graph를 포함해 재평가 필요 |
| **P-Host literal** 기존 OS/system process까지 머신 전체≤1 | 정상 Windows 자체와 양립 불가. 실제 원장이 뜻한 범위도 아님 | 현실적 제안이 아니라 scope 모호성을 막는 구분. 이를 사용자 의도로 단정하지 않음 |

P-Job은 workload 한도를 낮추지 않으면서 관리 영역을 정직하게 계상할 설계 후보다. 그러나 **새 관리 자원 허용이 필요한 정책 결정**이다. 이번 요청이 이미 그 자원을 승인했다고 해석하지 않는다. 관리 plane도 별도 Job/OS boundary에 넣을지, 이미 있는 운영 supervisor의 검증된 cap을 사용할지 결정해야 하며, 새 Job/process/서비스를 자동 추가하지 않는다. P-Task에서 A가 불가능하다고 판정해도 안전을 위해 manager를 숨기지 않는다.

## 3. 기존 G2와 신규 실행기의 공통 안전 기능·차이

| 경계 | 기존 G2의 현재 상태 | 신규 독립 executor에서 필요한 것 | 재사용 가능 범위 |
|---|---|---|---|
| creation 전 Job membership | [Job List contract](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/scripts/g2_job_list_contract.py#L54), native dispatch BLOCKED | CREATE 이전 한도 설정·Job List 또는 동등 공식 경로·정확한 handle custody. Create→Assign fallback0 | 문서화한 위험/반례 목록. 미검증 native 구현을 신뢰 기반으로 복사 금지 |
| CREATE TRUE/FALSE/UNKNOWN | PI complete/cached custody·attribute state 모델, native 미검증 | syscall 결과와 process/thread/attribute buffer의 반환·중단 경계를 별도 감사. UNKNOWN에서 PID reopen/추측 control0 | pure 상태 schema·oracle 후보. copied tests PASS를 native 증명으로 쓰지 않음 |
| creator death/last handle | pin·KILL_ON_JOB_CLOSE 조건, 독립 P1 | service가 caller보다 오래 살아도 service 자신 사망·handle 상속/복제·마지막 close 확인은 별도 | 공식 primitive 계약과 소유권 표를 공통 사양으로 사용 가능 |
| hang/persistent OOM | [budget](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/scripts/g2_safety_contract.py)100/120 cooperative, metadata 기록도 실패 가능 | supervisor도 native hang/OOM 가능. bounded data와 failure reserve·INCONCLUSIVE. 모든 실패에서 영수증 생성 보장 불가 | deadline 산식·실패 우선순위. hard timeout으로 승격 금지 |
| 제한과 graph | helper1,512MiB,CPU1; Python controller 밖 | Git1과 간접 child0, 관리 plane 예산/서로 다른 principal, 잘못된 argv/IPC 요청 거부 | 계수 불변식 재활용 가능, actor별 실제 집행 증거는 새로 필요 |
| I/O | fixed READY/release 파일 handshake·payload0 | Git stdin 닫기, stdout/stderr raw streaming/cap·EOF·decoder·backpressure·partial hash·exit 결합 | G2 payload0 원장을 Git pipe 검사로 전환 금지 |
| source/owner | [source_checkpoint](https://github.com/taejeongH/render-grid/blob/2d5b1cca697e5a1b3824133b26177eea0661a50f/scripts/g2_single_helper.py#L246) snapshot/manifest·S5 미해결 | source lease·작업root·실행image/DLL/config/환경과 run binding. 불명에서 root 재사용0 | byte canonical schema·strict parsing 후보. 인증/OS identity는 새로운 근거 필요 |
| cleanup/증거 | firstFailure·secondary/custody 합성 보완; 실제 G2 미실행 | 프로세스/Job/pipe/root/보관·service/IPC의 마지막 사용과 종료 영수증. Job close≠exit 확인 | 하나의 공통 책임 명세, actor/배포별 증거는 중복 계상하지 않음 |

신규 executor가 Rust/C++ 등 작은 compiled service여도 allocator·handle·ABI·OS 호출이 사라지지 않는다. native가 Python보다 자동으로 안전하거나 managed .NET이 자동으로 atomic containment를 제공한다고 쓰지 않는다. 언어/IPC/배포 선택은 별도 설계다.

## 4. 독립 신뢰성과 순환 의존성

```mermaid
flowchart LR
    G[미검증 G2 native] -. 복사하거나 호출해 executor를 신뢰 .-> E[새 Git executor]
    E -. clean snapshot으로 G2 안전 승인: 잘못된 순환 .-> G
    O[공식 OS primitive의 한정 계약] --> R[명세와 별도 구현 검토]
    I[구현자와 구분된 독립 리뷰] --> R
    F[승인된 fault injection 및 Windows 배포 검증] --> R
    R --> T[특정 source·binary·플랫폼의 한정 보증 자료]
    T --> E
    E --> S[정확한 source snapshot과 실행 provenance]
    S --> C[G2의 소스 증거 검사만 지원]
```

Git clean은 source snapshot 사실이지 native resource 회수 보증이 아니다. clean source여도 코드는 잘못될 수 있다. source evidence가 G2를 승인하는 마지막 권한자가 되면 안 된다. 독립 리뷰는 같은 코드의 자기 설명을 반복하는 것이 아니며, 프로젝트 사용 실적도 특정 UNKNOWN 경계 검증과 다르다. 별도 reviewer·audit 범위·플랫폼·fault matrix·배포 hash와 미검증 목록이 필요하다. 이번에는 독립 reviewer를 추가하거나 리뷰를 수행한 것으로 주장하지 않는다.

공식 Job List와 KILL_ON_JOB_CLOSE는 설계 근거지만 Python/native 호출의 기록 전 중단·handle pin·abrupt termination의 완전 회수 증명은 아니다. fault injection도 시험한 interleaving만 입증하며 모든 crash/hang을 증명하지 못한다. [UpdateProcThreadAttribute](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute), [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)

## 5. 세 가지 아키텍처의 비용·안전 경계

| 항목 | A 별도 principal의 작은 OS service/broker | B 검증 external platform/sandbox 도입 | C G2 보완을 선행하고 분리 재검토 |
|---|---|---|---|
| 목표/범위 | 인증된 고정 요청만 받는 broker가 parent/ledger/Job·Git를 소유. arbitrary shell0 | 기존 검증 플랫폼 계약을 가져오고 source/evidence integration만 최소화 | 현재 TEST G2의 P1 명세·작은 제한 검증을 먼저 좁힘. executor라고 재명명하지 않음 |
| creation | 처음부터 Job member·한도 적용을 별도 작은 native 경계로 구현/검토 | 공급자의 before-containment 경로 증거 필요. OS VM isolation만으로 graph/custody 보장 아님 | 기존 Job List gate는 유지. 개선 코드·fake PASS만으로 native 안전 승인 불가 |
| creator death/UNKNOWN | caller 사망과 broker 사망 분리. broker도 죽으면 마지막 Job handle/OS 소속·PI custody 조건 확인 | daemon/VM/runtime 사망과 host mount·수명·증거 책임이 공급자 계약에 있어야 함 | G2 UNKNOWN·pin 수명·cleanup은 계속 P1. 별도 승인이 있어도 무조건 회수 불가 |
| hang/OOM | native hung call·service 지속 OOM의 hard120초/원장 생성 절대 보증은 못함 | 하이퍼바이저/host가 죽거나 hung이면 절대 보증 못함. 공급자 hard limit의 정확한 범위 필요 | cooperative budget의 한계 명확화. 이 반례를 끝없이 테스트해 hard 보증 만들기 불가 |
| last handle/graph | 상속·복제·service control/IPC 권한, Git filter/submodule child0, pipe handler 수명 새 감사 | runtime graph/manager overhead·breakaway와 guest/host 관측이 분리됨 | 기존 controller/cached custody failure matrix로 좁힌 테스트, 실제 graph 미검증 |
| S5 같은 SID writer | 별도 principal이 root를 소유하고 client 직접 쓰기/권한 변경을 금지해야 가능성 있음. checkout/source도 같은 신뢰 경계 필요 | guest 내부 private namespace가 host 원본을 보호하지는 않음. copy binding·host writer 별도 | 같은 principal의 marker 기반 G2를 고쳐도 공격적 같은 SID writer 배제 못함 |
| I/O/증거 | pipe stdout/stderr raw cap·bounded reader/ledger와 pinned image/DLL/config 정책을 새로 구현 | 플랫폼 로그/rotation≠요청한 raw cap/lease/schema. adapter 필요 | READY file handshake를 Git streams 검사로 오인 금지. 새로운 adapter는 별도 범위 |
| 자원/권한 | P-Job+관리 budget 승인·service 설치/보안·자원 책임 필요. P-Task이면 불가 | image/runtime/VM/disk·manager/process cap의 별도 승인 필요. 조사에서 적합 솔루션未확인 | 현재 resource 기준을 유지할 수 있는 좁은 검증만. 추가서비스0, 신규 executor0 |
| 실현 가능성 | 조건부 가능, 비용 높음. 완전한 독립 subsystem이며 지금 착수 비권고 | 이미 검증·적합한 조직 플랫폼이 있다면 integration 절약 가능. 없으면 큰 평가/도입 비용 | 좁은 G2 회귀 목적에는 효율 가능. **신규 독립 executor 신뢰를 만들어주지는 않음** |

A의 broker 계정/IPC·service control 권한·descriptor·root writer 배제는 운영 설계의 핵심이다. service 등록은 관리 권한/공격 표면을 추가한다. 관리자/시스템 침해까지 방어하는 절대 보증은 없다. [Service security](https://learn.microsoft.com/en-us/windows/win32/services/service-security-and-access-rights), [Windows access control](https://learn.microsoft.com/en-us/windows/win32/secauthz/access-control-model)

B의 구체 후보/한계는 기존 [공급 조사](g2-executor-product-survey-159.md)의 WinSW/Shawl/BuildXL/Sandboxie/Windows Sandbox/container/Hyper-V/Task Scheduler/experimental API를 따른다. WinSW나 Shawl를 단순 추가해 A의 회수 근거로 쓰지 않는다. BuildXL의 공식 [설치 문서](https://github.com/microsoft/BuildXL/blob/main/Documentation/Wiki/Installation.md)는 외부 binary build 비용을, [sandbox 문서](https://github.com/microsoft/BuildXL/blob/main/Documentation/Specs/Sandboxing.md)는 별도 native/engine 경계를 보여준다. Windows Sandbox의 [설치 요건](https://learn.microsoft.com/en-us/windows/security/application-security/application-isolation/windows-sandbox/windows-sandbox-install)은 현 작은 예산과 다른 host 요구를 가진다. 이번에 공급자 자료를 새 runtime proof로 바꾸지 않는다.

## 6. byte·memory·clock의 실제 집행 가능성

| 경계 | 가능한 구현/측정 | 미확인·NO-GO 조건 |
|---|---|---|
| logical file16MiB | issuer 소유의 run ledger로 reserve→write 실제byte→검증된 cleanup 후 반환. preflight/G2/raw/tmp/staged/final/실패자료 합산 | 관리자가 별도 로그/tmp를 쓰거나 same-SID 외부 writer가 변조하면 단일 ledger로 강제 못함. UNKNOWN은 예약 보존 |
| M1 explicit reads16MiB | 자신이 연 file/EOF probe와 checkpoint 두 sweep 등 누적 예약 | Git 내부 config/index/worktree/DLL 읽기를 포함한 측정이라 표현 금지 |
| M2 Git metadata/M3전체I/O | 공급자/OS의 별도 관측·차단 경계가 필요 | Git 원시stdout/Job commit만으로 집행 불가. cache/물리disk byte와 logical byte도 다름. 기존 예산 안에서 증거 없으면 BLOCKED |
| stdout/stderr | streaming raw cap과 queue/window·partial/EOF/exit bind. cap은 제안 범위를 별도 확정 | cap을 넘은 prefix hash를 전체 hash로 사용 금지. blocked pipe·decoder/object 복사·thread stack이 별도 RAM 소비 |
| Job commit512MiB | OS가 소속 workload process에 적용. CPU affinity1도 workload에 적용 | supervisor/controller의 commit/RSS/CPU는 별도 승인·센서 필요. Java heap128MiB 미사용을 cap 대용으로 쓰지 않음 |
| time100+20/freshness30 | run 시작을 공유하고 normal expiry 이후 신규Create/Git0. cleanup reserve20·handshake≤5, receiver가 remaining/clock provenance 검사 | phase별120초 리셋 금지. freshness는 expiry이지 hard stop 아님. native hung call/OOM에 hard guarantee 요구하면 NO-GO |

Git6회는 exact image/argv/config/env를 고정하고 sourceCommit/runId/owner·checkout binding과 각 raw/exit receipt를 연결해야 한다. image hash만으로 loaded DLL을 인증하지 않으며 attributes/filter/submodule semantics를 바꿔 clean으로 만들지 않는다. 이미 import된 Python/DLL·hash 후 교체·ABA는 별도 한계다. 신규 syscall-level sensor나 driver를 만들자는 승인은 아니다.

## 7. 작업량 추정 — 실측·요금 견적 아님

**왕복1회**는 사용자의 한정 작업 요청→고정 source의 산출물/증거→리뷰 결과가 나오는 한 작업 단위다. tool call1회나 테스트1회가 아니다. 아래 수치는 현재 gap을 기준으로 한 **계획 추정 범위**이며 사용량/토큰/가격/완료일 약속이 아니다. 독립 리뷰 대기·운영자 권한 제공·실패 후 새 승인 대기는 포함하지 않는다. 같은 작업에서 최초 예상 밖 실패면 STOP하고 추가 검증은 별도 승인이므로 상한은 보장하지 않는다.

### 7.1 A를 선택한 경우의 최소 검토·검증 체인

| 단위 | 변경 예정/의존·승인 | acceptance·중단/롤백 | 예상 왕복 |
|---|---|---|---|
| K0 정책/보증 freeze | 코드0. P-Job/P-Task·관리budget·M1/M2/M3·같은 SID 위협·hard timeout 경계 | 실제 집행 가능한 계약/공급자 책임이 없으면 종료/BLOCKED. 구현 전 | **1–2** |
| K1 독립 spec·수명/배포 검토 | broker principal/IPC/parent lease·OS ABI·Job/pipe graph·trust DAG. 별도 구현 승인 필요 | 복사한 G2를 독립 검증으로 취급하면 반려. reviewer·지원 OS·binary provenance 계획 필요 | **2–4** |
| K2 최소 구현/정적 리뷰 | 소유권·ledger·strict request 및 frozen source/policy, 좁은 native boundary. 서비스 설치0 단계 | arbitrary command/PID reopen/fallback/retry0, gate기본BLOCKED. fail path 범위가 크면 분리/중단 | **3–5** |
| K3 pure synthetic·오류주입 | 가짜 clock/handles/allocator/IPC/stream·lease·source. 기존 oracle 재활용은 source별 실행 구별 | 최초 오류 보존·UNKNOWN·OOM allocation failure·경계 caps·cleanup. native 성공 주장0. 실패 시 STOP | **2–4** |
| K4 별도 승인 Windows 최소 검증 | 사전 compile/resource/설치 권한과 고정 source/run. 새 baseline/비파괴 최소 Git gate | 생성 전 limit/identity/원시 stream/exit/cleanup 증거. 기존 G1을 새 실행으로 표시 금지. 첫 실패 STOP | **2–4** |
| K5 별도 승인 제한 fault matrix | 각 경계별 좁은 승인: creator death/pipe cancel·exit unknown 등 소유 process만 | hang/OOM을 실물에서 무리하게 강제해 OS 피해 금지. 불가능한 경계는 NOT_TESTED/NO-GO. 근거 부족 시 중단 | **3–6** |
| K6 독립 리뷰·배포/upgrade 증거 | reviewer·지원 build/image/DLL/config·service 권한·host budget·동일 SID·source binding | 한정 운영 보증과 미검증 명확화, binary hash/policy 일치. 필요한 회귀 미실행이면 ready 아님. 비활성 rollback·기존 raw 보존 | **2–4** |
| K7 collector handoff/G2 별도 판정 | 확정 source/run/lease/clock/raw SHA. 실제 Git6회·handoff는 별도 승인 | source evidence가 G2 native 승인권을 대신하지 않음. 기존 G2 P1은 독립 gate. 실패 시 G2 BLOCKED | **1–3** |

단순 합은 **16–32왕복**이다. 정상 범위의 최초 최소 chain 추정이며 변경/실패·추가 플랫폼·독립 audit 깊이·조직 권한의 반복은 별도다. K4~K7이 성립하지 않으면 구현 비용만 지불하고 운영 가능 결론을 얻지 못할 수 있다. 코드를 몇백 줄로 줄여도 review/fault/deployment 비용은 사라지지 않는다. 신규 서비스/ACL/컴파일·런타임 dependency·한도 변경은 각각 별도 승인이다.

### 7.2 B/C 비용과 선택 효율

| 선택 | 계획 범위 | 추정 왕복/불확실성 | 종료조건 |
|---|---|---|---|
| B 검증 플랫폼이 이미 존재 | 공급자 보증/identity/resource 적합성→adapter pure 검증→별도 Windows 확인→handoff | **8–18**. 플랫폼 증거·운영자가 실제 준비된 경우에만. 신규 플랫폼 설치·평가면 **12–26+**로 커질 수 있음 | 현재 조건에 맞는 공급자가 안 나오면 조기 중단. 요구를 낮춰 후보를 통과시키지 않음 |
| C G2를 제한 보완해 목적 재평가 | 정책 scope/미해결 P1 spec→작은 pure 회귀→별도 승인 native gate→독립 리뷰 | **6–12**는 최초 제한 묶음 추정. native 검증 승인/성공은 보장 안 됨. executor 개발·S5 완성은 제외 | G2 자체의 한정 증거가 목적일 때만. 이를 새 executor 신뢰로 승격하면 중단 |
| 실행 계속 BLOCKED, pure 계약 범위만 | 필요한 owner/budget/evidence oracle만 정리·선택적 구현 검증 | **2–5**. 실제 구현은 별도 승인. 같은 문서를 재작성하는 비용은 피함 | 운영 실행 능력 획득0을 명시. 계약 가치가 없으면 구현 없이 종료 |

비용이 무한히 늘거나 유한 완료를 약속할 수 없는 의존성은 다음과 같다. 임의 native hang/OS 실패에서 hard120초와 완전 회수를 증명하는 일, 지속 OOM에서도 영수증을 항상 기록하는 일, 관리자/시스템 침해나 동등 권한 writer를 marker만으로 배제하는 일, 현 센서로 Git 전체 I/O hard16MiB를 집행하는 일, 공급자 없는 독립 audit/권한·플랫폼 지원을 기다리는 일이다. 해당 조건이 필수이고 대체 근거가 없으면 더 많은 테스트가 아니라 NO-GO/정책 리뷰로 종료한다. 사용자의 동의 없이 조건을 제외하지 않는다.

## 8. 공통화와 순차/병렬 전략

공통화 후보는 **한 개의 요구사항/오류·소유권 matrix, pure byte manifest/strict schema oracle, budget/firstFailure·custody 불변식, fault scenario ID와 trace 비교 규칙**이다. 기존292를 새 source PASS로 가져오지 않고 필요한 회귀를 실제 source별 기록한다. 공통 fake에 두 구현이 모두 통과해도 같은 누락을 공유할 수 있어 독립 리뷰와 Windows trace가 필요하다. deployment·principal·pipe·source binding이 다른 두 실행기의 native 증거를 합산하지 않는다.

**권고 순서는 정책 확정→단일 선택→필요 최소 구현/검증**이다. A와 C를 병렬 구현하면 native ownership·UNKNOWN·cleanup을 이중 변경하고 원장 관리/사용자 승인 왕복이 늘어난다. 현 작업은 같은 PR·공유 기존 증거를 보호해야 하므로 병렬 수정은 권고하지 않는다. 별도 read-only 독립 리뷰가 의미 있어도 이번에 agent/리뷰 작업을 자동 추가하지 않는다.

RenderGrid 원래 목표에 가장 작은 경로는 우선 **프로세스 회계와 hard 보증 경계를 확정하고, 운영 executor가 정말 필요한지 결정하는 것**이다. 좁은 Worker C1 연구 증거만 필요하다면 C 또는 실행 BLOCKED+pure 계약이 A보다 비용이 작을 수 있다. 실제 안전한 Git collector를 배포해야 한다면 C만으로는 부족하므로 A/B를 별도 인프라 범위로 승인해야 한다. 비용이 작다는 이유로 안전 요구사항을 낮추지 않는다.

## 9. 사용자 결정 최소 세 가지

| 결정 | 이미 정해진 것 | 이번에 필요한 별도 선택 | 선택 전 상태 |
|---|---|---|---|
| **Q1 회계·집행 scope** | workload Job active≤1/512MiB/CPU1, controller는 밖이라는 원장 사실 | P-Job으로 관리 영역의 명시 cap·센서·lifetime을 별도 승인할지, P-Task로 전체 소유 graph1을 요구할지. 새 관리 자원을 공짜로 계산 금지 | 실행 BLOCKED. P-Task이면 A 개발 승인 비권고 |
| **Q2 달성할 보증 경계** | 안전 완화 없음, UNKNOWN/P1 미해결,100+20 cooperative/30초 freshness | native hang/지속 OOM/creator death의 미회수 가능성이 남는 한정 운영 계약을 검토할 수 있는지, 절대 회수가 필수인지. M1/M2/M3·동일 SID/관리자 범위도 명시 | 위험을 대신 수용하지 않음. 절대 보증 필수이면 현안 NO-GO |
| **Q3 목표·투자 범위** | A full SHA/B 비권고/C1 HOLD/G2 BLOCKED, 외부 Git 조건부 설계 방향 | pure 계약/제한 G2 검증 목표(C)인지, 검증 플랫폼(B)인지, 신규 broker 인프라(A)에16–32왕복 이상 투자할지 | 구현·OS 실행·설치 승인 없음 |

가장 작은 우선 권고는 **Q1/Q2를 문서로 결정하는 한 번의 제한 리뷰**다. 이를 구현 승인으로 묶지 않는다. 결정 후에도 source/byte hash·runId·resource·scope·중단 조건을 고정한 단계별 실행 승인이 필요하다. 기존 Draft가 길어졌다는 이유로 merge/ready하거나 G2 gate를 여는 것은 해결이 아니다.

## 10. 이번 정적 원장과 산출물

새 [정적 원장](g2-executor-cost-2d5b1cca697e-static.json)의 reviewId는 `EXECUTOR_COST_2D5B1CCA697E`, status는 **DESIGN_COST_ESTIMATE_POLICY_GATES_OPEN**다. SHA256은 `9b69ec210c656cc7333a2f494a7a5527fa40f9f4faa34b57589c25f0ad9ec67d`다. 기존 원장19개·보고서5개·직접 검토 source8개의 byte hash 일치를 기록한다. 추정 왕복은 실측 benchmark/요금 견적이 아니며 새 test PASS를 만들지 않는다.

변경은 새 설계 보고서와 원장 두 파일뿐이다. 코드/runner/test/제품/설정/Gradle/DB/API/Worker/SourceSession/View/Capability/opener/Path·SHA·ACK·fencing 변경0이다. 신규 suite/AST/합성0, 실제 PS/Git collector/OS 자식 process/WinAPI/Job/helper/native/G1/G2/JVM/JUnit/Gradle/Blender/서버/Worker 실험·설치·다운로드·서비스/ACL 변경0이다. 문서 diff 범위·공백 검사만 한다.

기존 모든 raw/receipt/summary/FAIL/PASS·G1/PID2/292 원장은 불변이다. PR #205 Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED, C1 HOLD, D2 제품 통합 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. UNKNOWN native/creator death/hang/OOM/Attribute List backing·Job handle 미회수 P1은 미해결이다. 구현·실행·ready/merge/issue close/후속 자동 작업 없이 사용자 리뷰를 기다린다.
