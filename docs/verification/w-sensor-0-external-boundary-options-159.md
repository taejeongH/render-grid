# W-SENSOR-0 외부 관리 경계 최소 대안 — 설계만, ADOPTED=NONE

검토 source/기준 PR HEAD `9de9d41ee058e5d8ca03703a288656046418edd2`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.

**현재 판정: Native 최초1회 NO-GO.** hard120 요구는 완화하지 않는다. A~C는 승인받을 수 있는 설계 후보이지 현재 조건을 충족한 실행 구조가 아니다. 신규 actor/Job/서비스/receiver/코드 구현0, 정책 채택0, ADOPTED=NONE. 기존 trusted Controller가 실재·기동·소유한다는 가정도 추가하지 않았다.

## 1. hard120의 검증 가능한 완료 조건과 충족 불가능한 범위

제안하는 해석 명료화는 기존100+20 요구를 강화·약화하거나 새 운영 정책으로 확정하는 작업이 아니다. 외부 owner가 관리 자원·작업을 시작하기 전 공통 run 시작 T0를 고정하고, D100=T0+100초, D120=T0+120초로 기록해야 한다. 준비·source 검사·기동·DLL·저장 비용을 숨기거나 target sample 직전에 epoch를 리셋할 수 없다. exact wall-clock 요구와 현재 monotonic clock을 어떻게 결합하고 sleep/clock discontinuity를 처리할지는 미결정이므로 시간 불명 시 NO-GO다. freshness30초는 별도 source 시효이며 D120의 연장이 아니다.

| 시간/사실 | hard120 충족 여부 | 요구되는 증거 |
|---|---|---|
| D100 이내 정상 작업 중단, 그 이후 cleanup만 수행 | 필요한 단계일 뿐 완료 아님 | 공통 clock/phase, no new measurement/launch/retry, 남은 시간·소유 자원 목록 |
| D120에 terminate **요청** | 불충족. cleanup20을 이미 소비한 뒤 요청만 한 것 | 요청 시각·결과·오류를 별도로 기록하되 종료 성공으로 표시하지 않음 |
| target signaled exit를 D120 이내 관측 | target 종료 근거의 일부 | 생성 시 보유한 같은 process handle+creation identity, wait 결과/관측 시각/exit code; PID 이름만으로 대체 불가 |
| target 및 허용 graph의 실행 종료, 자기 process/thread/Job handle·attribute backing 정리, receiver의 최종 결과·receipt 인수까지 D120 이내 확인 | 요구 후보의 완료 조건 | 각 의무의 관측/close/인수 시각, 미확정0, 상호 일치하는 run/source/owner, 남은 외부 자원 없음. kernel 내부 모든 물리 자원 반환을 user-space 관측으로 증명했다고 확장하지 않음 |
| D120 뒤 exit/receipt를 확인 또는 생성 | 불충족. 늦은 사실은 보존하지만 성공으로 소급 변경 불가 | deadline 실패와 실제 확인 시각을 함께 인수. 최종 상태는 계속 NOT_ADMITTED |
| kill/access/wait/fsync/receiver 상태가 미확정 | 불충족/UNKNOWN | 실패·부분 자료와 미완료 의무. UNKNOWN은 hard 요구를 만족시키는 예외가 아님 |

정상 경로도 `T준비+T기동+T센서+T저장 ≤100`, 그리고 `T종료요청+T종료확인+T소유자원정리+T수신 ≤20`의 안전한 상한 근거가 필요하다. 현 source에는 각 비협조적 native/파일/스케줄 지연의 상한이 없으므로 이 부등식이 항상 성립한다고 주장할 수 없다. 더 일찍 kill을 요청해도 상한 부재가 사라지지 않는다.

**불가능성 경계:** host 전원 상실, kernel 전체 정지, manager와 receiver의 동시 사망 또는 영구적인 실행/기록 불능을 허용하는 모든 경우에 대해, 동일 host의 유한한 코드가 D120 내 회수와 확인 기록을 항상 완료한다는 보장은 성립하지 않는다. target만 둔 구조는 target이 D120 전까지 전혀 스케줄되지 않거나 native에서 반환하지 않는 반례만으로도 실패한다. 외부 manager도 host 정지에는 실행할 수 없다. 독립 receiver가 살아 있으면 관측 부재를 남길 수는 있어도 target 회수를 증명하지는 못한다. 이 실패들을 자동 위협 모델 제외로 처리하지 않는다. **이를 포함한 무조건적 완료 요구가 유지되는 한 모든 후보 NO-GO**이며 더 많은 watchdog/Mock으로 닫을 수 없다.

## 2. 실제 source의 현재 부품과 없는 부품

아래 파일·라인은 위 source SHA의 본문을 읽은 근거다. [고정 소스 트리](https://github.com/taejeongH/render-grid/tree/9de9d41ee058e5d8ca03703a288656046418edd2). 최신 외부 Windows 계약·배포 지원을 새로 조회/실증하지 않았으므로 정확한 OS 버전·Job 중첩/last-handle/비협조적 종료 시간은 후속 정적 계약 검증 및 별도 승인 OS proof가 필요하다.

| 실제 source | 있는 것 | 없는 것/확정 금지 |
|---|---|---|
| `controller_self_windows.py:82/85,229/232,165` | bind와 native mint의 첫 unconditional BLOCKED. 미도달 binder는 내부 call_preowner1회로 handoff dict를 반환하는 후보다. | Native 전체 진입점은 없다. 외부에서 binder를 다시 call_preowner로 감싸면 안 된다. source/DLL loader/table closure는 검증된 실행 owner가 아니다. |
| `w_sensor0_caller.py:7,22,115,185,166` 및 `controller_os_observation.py:266~320` | 같은 Journal/one-shot/MOCK_ONLY capture-record, 유효 관측 staging, save1회, latest firstFailure/secondary 반환. | Native handoff admission은 불가. canProceed=false/stop=true. pre-Journal 오류와 snapshot 후 secondary의 독립 수신은 미연결이다. |
| `g2_job_list_contract.py:3~4,57~118`, `g2_job_list_native.py:149~196` | JOB_LIST_ATTRIBUTE/CREATE_FLAGS, attribute size→init→update→Create→Delete/보존, borrowed Job과 process/thread handle 분리 후보. | pre-start association을 목표로 하지만 실제 Windows 증거가 아니다. source flag를 복사해서 독립 supervisor가 검증됐다고 할 수 없다. UNKNOWN/creator death/backing lifetime P1이 남아 있다. |
| `g2_single_helper.py:232~239,314~327,411~452,479` | 제한 Job 생성/requery, lease-based terminate/wait/close 후보. 생성자·dispatch에서 차단한다. | 운영 가능한 manager가 아니며 wait_exit는 cooperative다. 현재 flags/limits가 wall-clock 종료 장치를 제공한다는 코드/증거가 없다. Job 자원 제한과120초 deadline 집행은 별개다. |
| `worker/.../BlenderExecution.java:135~140,178~192`, `SubmissionRecovery.java:280~297` | Blender ProcessBuilder/Process 소유, kill 요청, PID/start 재확인·wait. | W-SENSOR와 연결되지 않았다. 무기한 wait나 handle별10초 대기를 run 전체의 hard120으로 읽을 수 없다. 제품의 PID 재조회 로직은 센서/G2의 guessed PID 금지 대체물이 아니다. |
| `w_sensor0_filesystem.py:26~59,100~143,153~164` | TEMP UUID root/identity 검사, create-only, fsync 반환, Windows rename 후보, local readback/accept, fixture cleanup. | 운영 lease/독립 receipt ack/power-loss durability가 아니다. cleanup은 final도 삭제한다. 상주 owner/OS-enforced 전체 file quota/global ledger는 없다. |
| G1 receipt `g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json:134~150` | 그 빈 Job의 active1/512MiB/CPU1 및 controllerOutsideThisJob, cooperative120의 과거 증거. | 상주 supervisor, target 실행·회수, 새 Job 구조, 자기 Python cap 또는 hard120의 증거가 아니다. |

## 3. A~D 후보와 정책 충돌

| 후보 | 최소 owner/actor/OS 관계 | 현재 적합성·필요 승인·비용 |
|---|---|---|
| A. 이미 존재하는 trusted outer controller+target handle lease+OS limits | 기존 manager가 생성 전 target identity·제어 handle을 소유하고 target은 별도 제한 boundary 안에 둔다. manager가 target과 고장을 공유하지 않아야 한다. | 재사용할 실제 배포 manager/권한/한도·deadline·receiver 근거가 없다. 제품 JVM에 새 target 관리 코드를 넣는 것은 별도 제품 변경이다. OS boundary/Job·권한이 이미 있다는 증거 없이는 Job0를 유지하며 active1/512MiB/CPU1을 보장할 수 없다. 관리자 비용도0이 아니다. **현재 확인 불가/NO-GO.** |
| B. 좁은 supervisor+creation-time Job association | manager M이 target용 J를 생성·limits/requery한 뒤 Job List+STARTUPINFOEX 또는 검증된 동등 경로로 target T를 suspended 생성한다. shell/service/별도 helper 없이 M과 자기 센서 T만 두는 설계 후보다. | target T의 child0는 유지할 수 있는 설계이나 전체 actor는 M과T로 증가하고 target Job0는 변경된다. active1/512MiB/CPU1은 J에만 적용하며 M의 별도 CPU/RAM/process/파일·수명 budget은 미정이다. 기존 G2를 그대로 실행할 수 없으며 독립 검토·검증 비용이 필요하다. **가장 작은 실효 containment 후보이나 현 정책 부적합/미승인. hard120 보증은 여전히 미입증.** |
| C. 검증된 상위 OS supervisor/host를 외부 제공 | 실제 공급된 owner/권한·수명·격리·실행/수신 계약을 target과 결합한다. | 지금 공급된 배포물/attestation 없음. 숨어 있는 daemon/VM/서비스·Job·receiver 비용을 외부 비용0으로 둘 수 없다. 기존 Job 중첩·parent·breakaway 제약도 검증 필요다. 공급자 SLA만으로 무조건120초를 증명할 수 없다. **확인 불가/NO-GO.** |
| D. self-only thread/timer | T 한 프로세스 내부 timer/try-finally/clock check | native 미반환/process OOM/creator 사망과 고장을 공유한다. 외부 OS ownership이 없다. **탈락.** 새 actor/Job 없이 일반적인 비협조적 실패까지 hard 종료를 보장할 경로가 없다. |

| 제약 | 현재 보존 사실/승인 상태 | B 또는 외부 manager 도입 시 필요한 정책 diff proposal |
|---|---|---|
| self Python1/child0/Job0 | 미래 self-only 실측조차 미승인. 총 시스템1개인지 target1개인지 미확정 | T만1개·T child0로 범위를 정하고 M을 별도 계상할지 결정 필요. 총 actor1이 필수면 B 불가. J 사용은 Job0→제한 Job1의 명시 변경 필요 |
| workload active1/512MiB/CPU1 | 제한 Job에 관한 기존 요구이며 자기 Python에 집행됐다는 증거 없음 | target J에 정확 limits를 생성 시점부터 적용·requery하는 후보. manager M은 J 밖이어야 독립 관리 가능성을 검토할 수 있지만 M의 상한/owner/센서는 별도 승인 필요. 기존 outer Job 상속·중첩 충돌도 admission 필요 |
| hard120/attempt1/retry0/no guessed PID/no overwrite | **보존 필수** | 변경 제안 없음. 종료 요청·사후 receipt를 기한 내 회수 확인으로 완화하지 않음 |
| management budgets/receiver | PJ-256/768MiB 등 미채택 | M의 image/import/DLL/CPU/commit/RSS/handles/process/로그·파일 및 receipt 수신 수명 비용의 상한·센서·owner가 필요. 수치를 임의 채택하지 않음 |
| global logical/read16MiB·freshness30 | 보존 필수. global reservation/read 합산 미구현 | M/T/receipt/raw/보고서/evidence 동시 보유 합산과 읽기 출처를 묶을 책임자 필요. metadata M1/M2/M3/Git 실행 정책을 이 설계로 채택하지 않음 |

B의 최소 receiver R은 **T와 독립된 M 자신**으로 둘 수 있다는 설계 후보다. 이는 M 사망에 독립된 receiver가 있다는 뜻이 아니며 M까지 죽으면 인수는 UNKNOWN이다. M과T가 겹치는 구간의 명시 actor는 적어도2개다. 별도 R/daemon을 숨겨 추가하지 않는다. target commit 상한512MiB만 정해져 있으므로 전체 commit은 `T 실제 commit + M 실제 commit + 기타 허용 actor 비용`으로 계상해야 하며768MiB를 보장/승인하지 않는다. M의 최초 기동·신뢰 검증·자원 admission 주체도 아직 없으므로 bootstrap gap이 남는다. 그 근거를 G2 native나 M의 자기 선언으로 대체할 수 없다.

## 4. 가장 작은 후보 B의 수명 계약 — 구현·실행 계획이 아닌 적합성 조건

이 순서는 A/C에도 요구할 증거 목록이다. API 이름은 기존 후보 소스에서 읽은 것으로 실제 성공·지원·상한 보증이 아니다. CREATE_SUSPENDED만으로 Job 연결 전 공백이 없어졌다고 보지 않으며 Create→Assign fallback은 금지한다.

| 순서 | owner/인계·필수 증거 | 중단/UNKNOWN 처리 |
|---|---|---|
| 1. run admission | 지정 M이 T0/runId/source/runtime/정확 image·principal/parent/outer Job을 결합. root issuer/receiver와 byte reservation을 먼저 확보 | identity/권한/시효/잔여 budget 미확정이면 생성0. 없는 actor·검증 도구를 가정하지 않음 |
| 2. root/receiver 준비 | root lease 발급자가 exclusive 생성·지속 identity/ACL·인수와 정리 책임을 맡고 M이 final 보존 의무를 갖는다. global ledger는 같은 run 소유자에게 하나만 존재 | reparse/동일 SID writer/UNKNOWN 생성이면 STOP. unsafe path 재사용·추측 삭제 금지. root 이전 실패도 M이 기록할 수 있어야 하지만 M 사망 시 보장은 별도다 |
| 3. target 생성 전 containment | M이 J를 소유하고 exact active1/512MiB/CPU1/kill-on-close 후보를 set/requery. borrowed Job array/attribute buffer/startup/command/PI가 native 수명 끝까지 유지됨을 증명 | Initialize/Update/Create/Delete UNKNOWN은 실패/보존, 임의 재호출·PID reopen 금지. Job-list 지원 조건·attribute lifetime와 부모/상위 Job 영향은 미검증 |
| 4. 생성·handle lease | 생성과 동시에 Job에 연결되는 검증 경로로 suspended T 생성. M이 반환 process/thread handle·creation identity·run marker를 확인하고 membership을 검증한 뒤 resume | FALSE/TRUE+incomplete/UNKNOWN 분리. 알 수 없는 handle close나 PID 추측 control 금지. owner 반환/기록 전 중단은 현재 G2 P1과 같은 검증 난점이며 복사로 해결되지 않음 |
| 5. T 내부 호출 | T는 준비된 같은 Journal을 binder 내부 call_preowner1회에 넘기고 handoff dict를 한 번 소비한다. baseline3→sample7 이하, API 오류면 후속 측정 중단, raw/firstFailure/secondary 보존 | 두 native gate와 MOCK_ONLY는 현재 그대로다. 향후 Native 연결 diff/ABI 검토·별도 실행 승인이 필요. 새 invocation/Journal로 재시도하지 않음. sensor API≤10은 loader/관리 API 전체 호출 수가 아님 |
| 6. deadline·종료 | M이 T와 독립된 clock/OS 제어 handle로 normal100 종료와 cleanup20을 관리하고 wait 결과/exit/graph·handle 정리를 확인 | termination 요청 성공은 완료가 아니다. API·kernel·scheduler 지연의 유한 상한이 없으면 D120 이전 완료 admission 불가. 시간 초과 후 늦게 성공해도 deadline 실패 보존 |
| 7. 인수·보존 | receiver가 final bytes/run/source와 M의 종료 결과·최신 secondary를 대조해 별도 ack. M/receiver가 cleanup 허용 여부를 결정 | local storedClaimOnly와 독립 ack를 구분. snapshot 후 오류는 파일과 별도로 인수. final 자동 삭제 금지. 미인수/late/partial는 계속 NOT_ADMITTED |

위 순서는 새 공통 실행 프레임워크를 요구하지 않는다. 그러나 **현재 없는 M/J/receiver·권한·회수 신뢰를 새로 만들거나 있다고 가정해야 한다면 현 승인 범위를 벗어난다.** 작은 구현이라는 이유로 hard 보장 검증을 면제하지 않는다.

## 5. 실패별 회수·보존 한계

| 실패/위협 | 필요한 대응 후보 | 절대 보장/현재 gap |
|---|---|---|
| M이 먼저 사망, Job handle duplicate/leak | 마지막 Job handle과 inherit/duplicate 정책, kill-on-close의 정확한 조건·custody를 입증하고 receiver가 M 사망을 인수 | 마지막 handle이 남으면 옵션만으로 종료를 추정할 수 없다. 모든 handle/attribute storage 해제 및 receipt를120초 내 보장했다는 증거 없음 |
| T hang/OOM, kill failed/access denied | M의 적법한 같은 handle·권한으로 종료 요청·wait·exit 확인; 실패 원형/phase 보존 | target Job cap이 M을 보호한다는 보장 아님. M RAM·OS 전체 OOM/미반환 API가 포함되면 hard 완료는 미입증 |
| Create UNKNOWN/PI incomplete/PID reuse | 생성 시 획득한 handle lease가 확정된 경우만 제어. 불명 결과는 보존·STOP, 재시도0 | PID만으로 권한/소유 승격 금지. M도 죽으면 실상 확인 owner가 없을 수 있음 |
| breakaway/간접 child/unknown membership | pre-start Job 연결, breakaway·상속·nested Job의 지원 조건과 active graph를 독립 검증 | active1이 source에 적혀 있다는 이유로 실제 child 탈출0을 주장하지 않음. 미확정이면 NO-GO |
| same-SID hostile writer/reparse/root 교체 | root principal/ACL/열린 object identity/lease와 승인 위협 모델, 충돌·교체 시 저장 중단 | TEMP 문자열·marker·순간 lstat만으로 배제 못함. 별도 trust principal이 필요해지는 경우 이번 범위에서 추가하지 않음 |
| publish 뒤 cleanup으로 final 소실 | existing cleanup을 실측 성공 경로에서 자동 실행하지 않음. receiver 인수/보존 기간·정리 owner 명시 | 인수 전에 삭제된 자료는 local ack로 복구됐다고 할 수 없음. power-loss durability 미입증 |
| snapshot 이후 오류/M crash before receipt/nonreturning fsync | receiver가 M/T 상태·오류를 별도 인수하고 partial/UNKNOWN·기록 실패를 구분 | receiver도 실패하거나 host가 멈추면 필달을 항상 보장 불가. 별도 receiver를 추가해도 무조건 완료 약속은 불가 |
| global16MiB/읽기·예약·source/DLL attestation 누락 | 하나의 run ledger/읽기 계산과 고정 hash manifest, 실패/UNKNOWN 예약 보존·source/runtime 재검사 | caller의2×payload 및 adapter write/read 누적은 전체 ledger가 아니다. 메모리·DLL 비용도 별도다. 실제 admission 시점/TOCTOU·이미 로드된 module은 미검증 |

## 6. 분리할 정책 결정과 다음 한 단계

1. **유지할 것:** hard120 내 성공적인 회수 확인, attempt1/retry0, 임의 PID 제어 금지, no overwrite/과거 증거 불변, proof=false/NOT_ADMITTED. host outage/kernel hang/controller·receiver 사망까지 포함한 무조건 보장을 요구하는 경우 모든 후보 NO-GO에서 종료한다. 이 경우 설계를 반복하거나 실패를 허용 상태로 재명명하지 않는다.
2. **최소 별도 승인 묶음 제안:** 요구를 약화하지 않은 채 후보 B의 외부 actor1과 target Job1을 **설계 검토 대상으로만** 허용할지, 또는 실제 증거가 공급될 경우 A/C의 기존 boundary만 검토할지 선택한다. 실제 process/Job 생성·정책 채택·OS 실행은 포함하지 않는다. management CPU/RAM/process/byte/owner와 receiver 계약은 별도 미결정으로 남긴다.

따라서 사용자 의사결정은 두 개 이내다. **(a) 무조건적 실패 집합에 대한 hard 완료 요구가 필수라면 현재 Native 실행 검토 중단을 유지할지, (b) 별도 검증이 가능한 기존 boundary 또는 B의 actor/Job 정책 diff 설계까지만 검토할지**다. (b)를 택해도 hard120 입증 실패는 NO-GO이며 GO로 바꾸지 않는다. 운영 실패 범위를 제한하는 변경은 이 문서에서 제안·채택하지 않았다.

**권고/다음 가장 작은 한 단계:** B가 가장 작은 실효 containment 후보지만 현재 정책에 부적합하므로, 별도 승인 전 코드/테스트를 시작하지 않는다. 승인이 있다면 **최외곽 owner–target Job handoff 계약 한 개의 source-only 적합성 설계**만 한다. M/J/T handle·death 책임·실행 예산·receiver를 한 장의 소유 표로 고정하고, absolute120을 입증할 상한이 없으면 개발 전 STOP한다. 별도 기존 boundary가 실제 공급되면 같은 기준으로 대체 평가할 수 있으나 있다고 가정하지 않는다.

G2 helper upload/제품 통합, 전체 독립 Git executor·S5 migration·C1/D2는 센서 단독 설계의 별개 후속 작업이다. 전체 G2 인프라를 먼저 만들어야 한다고 확대하지 않지만 self-only root의 실제 신뢰/byte/source/인수 조건 자체는 생략할 수 없다. G2 미검증 native 코드로 supervisor를 증명하거나 Git preflight로 자기 신뢰를 증명하는 순환은 금지한다.

## 7. 이번 검토와 증거 보존

- 새 설계 문서1개 외 코드/테스트/config/기존 문서/원장/PR state 변경0. suite/AST/Python import/native/API/DLL/OS 실험/실제 receipt filesystem fixture/root 생성·조사·cleanup0, tests=NOT_RUN. source/metadata/hash 읽기와 문서 commit만 수행했다. 최신 외부 Windows 계약 검증=NOT_VERIFIED, 실제 배포 환경/권한 조사0.
- 같은 thread의 이전 요청 completed/현재 요청 running과 root agent만 활성, clean checkout/remote HEAD/base 일치 확인. ADOPTED=NONE. usageLimitExceeded 실패와 별도 recovery 사실을 재분류하지 않았다.
- 직전 `w-sensor-0-existing-controller-hard120-159.md` SHA `dbae4bf68218f8dd62f2445cb2a7ad2bb572a09997aa2b76d6b18e16a787e27a`, 이전 readiness SHA `943b4976ac50aebb301bb03ec33be4806bdc6ceeae6d0220bace4688156f004a` 불변.
- pure33 source `5fb0bf4d1c30632a34355aa6058a48a4007bc3b9` raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f`, evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed` 일치. 이전 FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d`, evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 불변. 이번 source PASS로 승계·재실행하지 않았다. 기존 도구7/원장39/보고서20/보호도구11/최근 기록10 해시 일치 확인.
- normal100+cleanup20/handshake5(if relevant)/freshness30/global logical/read16MiB/workload active1/512MiB/CPU1 불변. self Python1/child0/Job0/직접 센서 API≤10/attempt1/retry0의 미래 실측은 미승인. PJ-256/768MiB 미채택.
- 두 native 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED, consume_handoff MOCK_ONLY/canProceed=false/stop=true, 모든 native/source/runtime proof=false, threadCount unsupported, complete=false/NOT_ADMITTED 유지. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합. ready/merge/close/실측/자동 다음 단계0. 사용자 리뷰 대기.
