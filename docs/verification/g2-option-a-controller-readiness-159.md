# A안 Controller 신뢰·관리 회계와 G2 준비 상태 (#205)

## 1. 이번에 승인된 것과 승인되지 않은 것

검토 source `e372d7e900c8622c09403e0919134b7e7216b5d5`, main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. A안은 **next design baseline candidate**로만 승인됐다. 기존 Controller를 신뢰의 기점으로 가정하여 검토하고 대상 workload Job 밖에 둔다는 뜻이다. 신뢰 검증 완료, 관리 비용 면제, PJ-256 채택, 실제 실행 또는 G2 gate 해제를 뜻하지 않는다.

초기 원격/base/clean checkout가 예상과 일치하고 같은 chat의 현재 turn 외 활성 agent는 없었다. 과거 bridge request `rendergrid-pr205-pjob-scope-g2-native-p1-testonly-targeted-fixes-20261210`의 failed 상태와 후속 대조/복구 completed를 구분했다. 기존 증거는 고치지 않았다.

**결론:** 추가 launcher 없이 A를 검토할 수 있다. 그러나 Controller의 신뢰·관리 자원 처분과 독립 preflight/S5가 비어 있어 지금 실행 가능한 상태는 아니다. 새로운 UNKNOWN enum이나 범용 executor를 더 작성하는 것이 현재 우선순위는 아니다.

## 2. Controller trust checklist: 사실, 가정, gap

고정 source 링크는 [G2 owner](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_single_helper.py#L233), [native adapter](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_job_list_native.py#L22), [source contract](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_source_contract.py#L7)다. 아래 '확인'은 정적 코드 관측이지 이 source의 native 실행 성공이 아니다.

| 경계 | 확인된 코드/근거 | 가정·미확인·승인 필요 |
|---|---|---|
| 실행 이미지/버전 | owner.prepare는 sys.executable의 기대 SHA를 대조하고 Python version/build/ABI를 확인하도록 작성됨 | image hash가 실행 중 매핑 이미지·loaded DLL·표준 라이브러리·site/custom import/config의 무결성을 보증하지 않는다. 정확한 배포/import closure와 실행자 책임은 필요 artifact다. 이번에는 로컬 interpreter/OS probe 없음. |
| source SHA/clean | source_checkpoint는 외부 evidence SHA, 고정 SOURCE_FILES byte manifest, source/run/checkout/runtime binding, 30초 시효, double sweep을 검증하도록 작성됨 | sourceCommit 인자 하나는 Git 관측이 아니다. 외부 collector는 미실행/BLOCKED. 이미 import된 code와 재해시 파일의 동일성·검사 뒤 TOCTOU·Python/DLL injection은 불완전하다. |
| principal·권한 | 제품 NFR-015는 초기 trusted project, architecture는 OS 파일 sandbox 비보장 | 실제 Controller SID/token·elevation·ACL·부모/시작 주체가 이번 검토로 검증된 것은 아니다. 제품 프로젝트 신뢰가 Controller 무결성/권한 승인이 되지 않는다. 관리자나 같은SID 비협조 writer를 제외한 threat model은 승인되지 않았다. |
| parent/outer Job | G1 summary는 controllerOutsideThisJob=true를 기록 | '대상 Job 밖'은 '어떤 Job에도 속하지 않음'이 아니다. 상위 Job/affinity/commit/breakaway 및 실행 호스트의 실제 소속 proof가 필요하다. 예상과 다른 상위 제한이면 중단하며 breakaway 우회 금지. |
| S5 경로·writer | checkpoint는 expected root/marker·symlink/junction·파일 크기/읽기 경계를 검사 | marker는 인증된 독점 lease가 아니다. 같은SID writer의 선점·rename·parent 교체·열린 writer/하드링크·ACL 의미를 배제하지 못한다. independent OwnedParentLease issuer/identity 수명은 미해결이다. |
| custody/최초 오류 | factory/controller는 반환 TRUE/FALSE/UNKNOWN, cached custody, firstFailure/secondary/cleanup을 분리 | 실제 native 반환 직후 Python 기록 전 중단, pin MemoryError, creator death, hung call, persistent OOM에서 완전 회수/receipt 보장은 없다. 소유 불명 PID/handle 제어 금지. |
| operator 처분 | BLOCKED gate와 실패 증거 보존 계약 | 누가 partial/unknown·미회수 상태를 인수하고 새 run을 금지/수동 조사하는지, 어떤 권한·retention 상한을 갖는지 미확정. operator/service가 존재한다고 가정하지 않는다. |

참조 제품 경계: [NFR-015](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/docs/requirements.md#L74), [Blender 실행·제약](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/docs/architecture.md#L200), [복구 한계](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/docs/architecture.md#L283). 제품 `BlenderExecution`의 ProcessBuilder와 G2의 Python TEST helper는 별개다. 제품 Worker에 Job-list opener를 연결하지 않았다. A 신뢰 가정의 검토 승인을 실제 제품 Worker의 보안 보증으로 일반화하지 않는다.

## 3. 관리 자원 회계: 측정 후보와 집행 한계를 구분

불변 workload 한도는 Job active≤1, commit≤512MiB, affinity1bit다. [G1 summary](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-summary.json)는 빈 Job 기준선과 controllerOutside를 확인했을 뿐 Controller peak나 G2 부하 한도를 측정하지 않았다. PJ-256 관리1/256MiB, 총768MiB/peak2, 동일CPUbit, host RAM1.5GiB/disk64MiB는 **미채택·미측정 제안**이다.

| Controller 비용 | 추가 launcher 없이 가능한 향후 관측 설계 | 상한/센서·owner gap |
|---|---|---|
| process 수/수명 | 자기 PID+creationTime, run 시작/종료·spawn 시도 계수, 단일 Controller+한 helper의 phase별 graph | Controller1+helper1=2는 설계상 actor 수이지 host-wide 측정 proof가 아니다. Python import/PS/Git 간접 child를 숨기지 않는다. 현재 PS+Git 동시 비용도 별도다. |
| commit / RSS | 자기 process handle만으로 GetProcessMemoryInfo의 PrivateUsage/PeakPagefileUsage와 WorkingSetSize/PeakWorkingSetSize를 구분해 관측하는 후보 | commit과 RSS는 다르다. polling의 순간값만으로 lifetime commit peak를 보완했다고 할 수 없다. 어떤 OS metric을 ledger에 쓸지와 manager 상한은 미승인이다. heap cap은 Python total commit cap이 아니다. |
| CPU / affinity | 자기 GetProcessTimes kernel+user delta / common elapsed, 자기 affinity 관측 후보 | CPU 누적시간과 affinity 한 비트는 다른 제약이다. workload affinity가 Controller에 적용되지 않는다. 관측/협조 중단은 커널 CPU 집행이 아니며 관리 CPU 상한 미정이다. |
| files/temp/log | controller/preflight/G2 raw+tmp+staged+final의 run-scoped reservation·쓰기 전 예약·실제 전환 | G2Artifacts owned_bytes/peak는 확인 범위 안의 논리 byte다. preflight와 통합 ledger·Python/시스템 temp·Git 부수 파일에 자동 확장되지 않는다. global16MiB를 센서 없이 충족했다고 하지 않는다. |
| handles/threads | 자기 handle count와 API별 acquired/closed/pinned inventory, thread 생성/종료 기록 후보 | count와 custody identity는 다르다. RETAINED_OWNERS는 정리/상한/안전 보장이 아니다. import/runtime가 만든 handle까지 exact accounting한 증거 없음. |
| lifetime / receipt | 공통 monotonic normal100/cleanup20·phase timestamp·writer 실패 구분 | cooperative 검사다. native hang·OOM·creator death 시 강제120초 및 반드시 쓰는 영수증은 불가. watchdog/서비스로 보완하는 승인은 없다. |

공식 metric 근거는 [PROCESS_MEMORY_COUNTERS_EX](https://learn.microsoft.com/en-us/windows/win32/api/psapi/ns-psapi-process_memory_counters_ex)와 [GetProcessTimes](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocesstimes)다. 각각 메모리 통계와 process timing 계약이며 resource cap 또는 현재 로컬 측정 결과가 아니다. 이 API도 이번에 호출하지 않았다.

**지금 가능한 것은 저장된 source/receipt 정적 대조뿐**이다. 향후 자기 process의 read-only 관측은 별도 승인과 센서 구현/검증이 필요하다. 새 launcher 없이도 process affinity 설정 등 개별 제어 후보가 있을 수 있으나, '관리 actor가 태어나기 전부터 통합 Job commit/process cap 집행'은 이미 실행 중인 자기 관측으로 성립하지 않는다. 자기 자신을 관리 Job에 넣는 안은 상속/active1 문제를 다시 만들며 승인된 해결책이 아니다. 작업별 샘플링·상한 초과 후 협조 중단을 hard management cap으로 바꾸어 표기하지 않는다.

A에서도 실제 Controller가 상위 Job에 있으면 helper가 그 제한을 상속할 수 있다. 대상 Job를 추가해도 ancestor 제한을 제거하지 않는다. breakaway flags는 활성화하지 않는다. 정상 CreateProcess 계열 자손의 Job 상속과 모든 외부 경로/의도적 탈출을 차단하는 security sandbox는 동일하지 않다. active1 초과/알 수 없는 member/관측 실패는 stop+firstAnomaly 보존 대상이며 helper 외 프로세스를 추측 조사·종료하지 않는다. 공식 [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects), [Nested Jobs](https://learn.microsoft.com/en-us/windows/win32/procthread/nested-jobs) 계약도 특정 adapter의 안전성을 보증하지 않는다.

## 4. 현재 G2 준비 매트릭스

| 항목 | 정적/pure로 준비된 것 | OS proof 필요한 것 / 별도 blocker |
|---|---|---|
| G1 | 과거 1회 PASS_JOB_BASELINE_ONLY, layout/limits·child0·close receipt | G2 child admission proof 아님. PID2 과거 FAIL 원인 미확정, JUnit17 실제 PASS 아님. |
| factory/native | Job List descriptor/STARTUPINFOEX·buffer 강한 참조/상태 구분·Create→Assign 금지; [factory](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_job_list_contract.py#L56) | ABI/Initialize/Update/Create/Delete·ReturnLength/last-error·creation-time membership 실제 검증 없음. owner/native 입구와 dispatch BLOCKED. |
| R1/Resume/custody | 100초 정상 전후 검사, cleanup 보존, late result 기록·최종 실패, R5 같은 backend/handle cached custody; [budget](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_safety_contract.py#L9) | 실제 native error/partial PI/Resume count·동일 handle 정리/종료 확인 증거 필요. Job close는 child exit 관측 성공과 별개. |
| Init/Update/Delete/pin | 반환 불명에서 release 추정 금지·backing/borrowed Job 참조 보존; [pin/close](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_single_helper.py#L464) | UNKNOWN 이후 실제 자원 상태, pin 실패·creator death/hang/OOM, retained owner 누수는 미해결 P1. static 보완은 새 반례 없으면 종료한다. |
| controller/handshake | create lease→custody→Resume→snapshot→READY/release→exit→cleanup/receipt의 공유 pure orchestration; [controller](https://github.com/taejeongH/render-grid/blob/e372d7e900c8622c09403e0919134b7e7216b5d5/scripts/g2_controller_contract.py#L1) | 5초 handshake 실제 동작·native blocking·partial 저장·cleanup provenance는 미검증. count/명령 추적은 runtime proof 필요. |
| source admission | 고정 manifest·safety module 포함, SHA/clean 외부 증거·시효/두 번 읽기·변경 거부 | PowerShell/Git 수집기 미실행. 동일SID writer/S5/독립 executor와 loaded Python/DLL attestation은 미해결. freshness30과 normal100은 서로 대체 못 함. |
| byte/resources | host logical16MiB·explicit metadata read16MiB 검사와 candidate 센서 경계 | 전역 reservation과 Controller 관측 없음. M1/M2/M3·stream cap·management 예산 미결정. Git6×5+tail>freshness30 충돌은 앞선 admission 식대로 사전 거부 대상. |

292/186/76 등은 각 실행 source에 한정된 과거 합성 결과다. 이번 source의 회귀 PASS로 승계하지 않았다. 완성이라고 부를 수 있는 것은 pure/정적 계약과 차단 장치까지이며 native 준비 완료가 아니다.

## 5. 실제 다음 착수에 필요한 artifact 세 개

1. **Controller admission/cost record**: 실행자·principal·image/import/outer Job·관리 resource metric/상한·증거 owner와 UNKNOWN 인수 책임. 신뢰를 선언하는 JSON 하나가 아니라 독립 검토/배포 근거와 실제 관측이 필요하다. 현재 센서와 승인 값이 없어 비어 있다.
2. **독립 source/S5 admission artifact**: clean source·G1 receipt·image·run/owner binding, 신뢰 parent identity/lease, 시효와 파일 예산을 충족하는 외부 collector 근거. 미검증 G2 native를 Git 실행기의 신뢰 근거로 삼고 그 Git 결과로 같은 G2를 신뢰하는 순환은 금지한다. 현재 구현의 선행조건이므로 증거 없이 생략/우회하지 않는다.
3. **제한 native 검증 계획/판정 artifact**: G-A creation-time membership/ABI·single child와 G-B 실제 오류/cleanup, 불가능한 회수 보장의 처분, G-C 관리/owner 및 G-D clock·evidence·byte gate가 각각 열릴 조건. 독립 코드 리뷰와 공식 OS 계약은 선행 근거이고, 승인된 Windows 실측은 별도다. 관리/safety 조건이 미충족이면 시험 자체 NO-GO다.

별도 trust principal이 무조건 필요한 것은 아니지만 같은SID hostile writer를 현재 principal로 배제할 수 없고 이를 제외할 승인도 없다면 S5 때문에 멈춘다. 독립 executor가 필요하다면 그 검증은 별도 과제로 분리해야 한다. 기존 G2 native 구현을 복사해 independence를 만들지 않는다.

C1/D2 목적은 동일 보호 source와 parser/hash/part/HTTP consumer의 수명·복구·full SHA 계약 보존이다. 제품 Windows Blender 격리나 범용 Git executor 완성이 자동 선행 기능은 아니다. 그러나 현재 #205가 요구하는 collector/S5 조건을 지우고 C1을 활성화할 수는 없다. #205를 BLOCKED로 정지·분리하고 제품 inactive/A full SHA를 유지하는 것이 범용 인프라를 무한 확장하는 것보다 현실적인 종료 선택이다. D2 착수 승인은 별개다.

## 6. 사용자에게 필요한 정책 결정 최대 두 개

**결정 1 — 관리 영역은 관측+협조 중단으로 우선 평가할지, OS-enforced cap을 선행 필수로 둘지.** 권고는 A 검토 단계에서 controller 자체의 read-only 계측을 먼저 준비하되, 관측이 한도 집행을 대체하지 않는다는 기준을 유지하는 것이다. 정상/중단 threshold의 숫자와 owner를 사용자가 확정하기 전에는 측정 실행도 허가하지 않는다. OS 통합 cap을 선행 필수로 요구하면 현재 A의 코드/배포 근거만으로는 부족하고 독립 parent/환경 과제로 분리·STOP한다. PJ-256을 자동 채택하지 않는다.

**결정 2 — 제한된 Controller 신뢰·실패 인수의 승인 범위.** 검토 source/image·권한·시작 owner·partial 증거 보존과 operator 인수 책임을 특정하고, UNKNOWN/creator death/hang/OOM에서 완전 회수/120초 hard-stop/receipt를 보장할 수 없음을 명시적으로 처분해야 한다. 권고는 이 범위를 고정한 뒤 제한 시험 계획을 심사하는 것이다. 같은SID 공격자·S5를 임의 제외하거나 불명 결과를 성공으로 승격하지 않는다. 수용 불가/owner 부재면 G2/collector 계속 NO-GO다.

이 두 결정을 해도 독립 source/S5 artifact와 실제 native gate는 닫혀 있다. 위험 수용은 사용자의 결정이며 이 보고서는 대신 수용하지 않는다.

## 7. 다음 단일 승인 제안과 stop 조건

가장 작은 다음 승인 후보는 **기존 G2 Controller에 연결할 TEST-only 자기 process 관리회계 수집 경계 구현과 OS 비의존 오류 주입 검증**이다. 새 launcher/service/child 없이 자기 PID/creationTime·commit/RSS·CPU·handle inventory와 run file ledger의 기록 경계를 다루되, native dispatch와 G2 gate는 닫은 채 둔다. 새 enum/descriptor 반복보다 현재 source의 실제 센서 공백을 메우는 작업이다. 기존 runner/native 생성을 실행하지 않고 pure fake로 metric 단위/불명·실패·firstFailure 보존을 검증하는 좁은 코드 작업만 후보로 제안한다. **이번 턴에는 이 코드·테스트도 승인되거나 실행되지 않았다.**

이 작업은 관리 cap이나 Windows sensor 정확성을 입증하지 않는다. 실제 자기 process read-only 측정도 이후 별도 승인과 명시한 resource budget이 필요하다. 사용자 결정1이 OS hard cap 필수라면 센서 구현조차 그 blocker를 해결하지 못하므로 착수하지 말고 별도 containment 과제로 분리한다. 판단 없이 새로운 self-Assign/관리 Job·breakaway·외부 watchdog을 추가하지 않는다.

정적 Init/Delete/UNKNOWN 반례가 새로 없으면 해당 반복 보완은 종료한다. 정책·admission artifact가 없으면 실제 시험을 요청하는 단계로 넘어가지 않는다. 독립 collector/S5 해결을 G2 자체 proof로 대신할 수 없다면 #205는 Draft/BLOCKED로 유지한다.

## 8. 원장/검증 범위

새 정적 원장 `g2-option-a-e372d7e900c8-static.json`은 runId가 아닌 review 식별자다. 기존 원장26개(앞선25+직전 원장), 보고서12개(앞선11+직전 보고서), tool11개·reviewed source5개의 byte hash를 대조했다. Git 상태·문서 해시 계산은 repo 문서 관리이며 WinAPI/OS containment 실험이 아니다. 기존 bridge failed 및 복구 provenance를 보존했다.

코드/runner/test/config/제품/Gradle 변경0, 신규 suite/AST/합성0. 실제 PS/Git collector·OS child 실험·WinAPI/Job/helper/native/G1/G2·JVM/JUnit/Gradle·Blender/server/worker·설치/다운로드/service/ACL 변경0. 과거 원장 수정·재실행·재분류0. G2 entrypoint/owner/native adapter 및 collector/I3 BLOCKED, C1 HOLD, D2 미착수, PR205 Draft·미병합, #157/#159 OPEN, A full SHA/B 비권고 유지. 승인 없는 정책 채택/후속 구현/실행/ready/merge/issue close 없음.