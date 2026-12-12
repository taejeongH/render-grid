# W-SENSOR-0 D1/D2 정책 범위와 admission 구체안

기준 source/PR HEAD `9b1a295c1eab8f29a53f1c91e448276262c26671`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. **방향 선택을 구체화할 승인만 받음. ADOPTED=NONE, Native first1 NO-GO.** 현행 신규 actor 금지/target Job0 및 모든 실행 차단은 실제 정책 변경 전까지 그대로다.

근거는 [직전 정책 결정안](w-sensor-0-supervisor-policy-decision-159.md), [기존 Controller의 hard120 공백](w-sensor-0-existing-controller-hard120-159.md), [M/J/T 수명 계약](w-sensor-0-owner-job-target-lifecycle-159.md), [최초 실측 수신 책임](w-sensor-0-first-native-custody-readiness-159.md), [최종 opaque 비교](w-sensor-0-opaque-heapalloc-comparison-159.md)다. SDK/정렬을 재조사하지 않았다. opaque alignment NOT_VERIFIED/P1, 코드 변경 필요 UNKNOWN과 확정 ABI mismatch 없음이라는 한정 결론을 유지하며 반복 조사는 종료한다.

## 1. D1: 120초 숫자와 완료 의무는 유지하고 적용 장애를 명시한다

T0는 승인된 단일 run clock의 시작이다. P/M bootstrap, preflight, root, T 생성·측정·저장·정리·R 인수 비용까지 포함한다. D100=T0+100초, D120=T0+120초이며 reset/연장0이다. T0 전 준비 작업도 무료가 아니다. 승인 artifact 작성·정적 자산 검토인지, 해당 run의 실행 준비인지 구분하고 후자를 T0 밖으로 빼지 않는다. M 시작 전 clock/시작 책임은 P가 맡아야 하나 현재 미확정이다.

아래 “범위 내 강제 보장”은 **승인안이 요구할 의무**이지 현재 달성 판정이 아니다. 조건부 보장도 OS가 항상 유한 시간 안에 반환한다는 보장이 아니다. 어느 표의 조건도 이번에 위협 모델에서 자동 제외하지 않는다.

| 실패 | 제안 분류 | 필요한 집행·관측/중단 규칙 및 현재 상태 |
| --- | --- | --- |
| T Python 무한 대기/일반 hang | 범위 내 강제 보장 요구 | T와 독립된 M이 생성 handle/creation identity·J lease를 보유하고 종료·wait/graph·자원 의무·R 인수 완료 시각을 확인해야 함. 같은 T thread/timer는 대체 불가. 현 M 미구현, NO-GO |
| T DLL/API 미반환 | 범위 내 강제 보장 요구, 달성은 조건부 | M이 실행 가능하고 OS termination/wait 경로가 진행해야 함. T 비협조를 “제외 장애”로 숨기지 않음. pending kernel/I/O가 종료를 지연할 가능성의 유한 상한은 미입증, NO-GO |
| T fsync/nonreturning I/O | 범위 내 강제 보장 요구, 달성은 조건부 | M의 별도 오류 인수와 정확 target 종료 관측 필요. kill로 모든 I/O/close/receipt가 D120 내 끝난다고 가정하지 않음. pending I/O 상한 부재, NO-GO |
| T OOM/crash | 범위 내 강제 보장 요구 | J commit 제한과 M의 독립 메모리/오류 저장 여력·종료/누락 관측 필요. target OOM과 host-wide 지속 OOM을 구별. Python MemoryError 처리 성공만으로 회수 증명 불가 |
| T 자손/escape 시도 | 범위 내 강제 보장 요구 | child0·creation-time J와 active1·상속/복제/breakaway 금지·outer Job 조건의 실제 graph 검증. 탈출/소유 미확정이면 STOP/UNKNOWN, 임의 PID 제어0 |
| M 단독 crash/OOM | 미검증 NO-GO | M=R이면 수신자도 사망. last Job handle close가 기대돼도 exit/wait·receipt 인수 완료를 증명 못함. 검증된 별도 P의 관측/책임 없이는 이 실패를 포함한 강제 완료를 충족 못함. host outage로 묶어 자동 제외하지 않음 |
| clock discontinuity/epoch 불일치/절전 영향 불명 | 미검증 NO-GO | P/M/T의 공통 domain·elapsed와 wall-clock 관계·정지 구간 처리 증거가 필요. 불명은 admission 거부, 진행 중 불명은 STOP/UNKNOWN. epoch 재발급0 |
| 일반 scheduler starvation/과부하 | 조건부 보장, 현재 미검증 NO-GO | M이 필요한 시각에 실행될 수 있다는 검증 범위와 한계 필요. host power loss를 제외해도 Windows 일반 scheduling의 strict completion 상한은 입증되지 않음. 우선순위/affinity 설정만으로 해결 선언 금지 |
| access denied/terminate 실패/wait 미완료 | 미검증 NO-GO | P가 사전 권한·보호된 exact handle을 증명해야 함. 실패 시 최초 오류와 미회수 의무를 보존. D120 미완료는 DEADLINE_MISSED/UNKNOWN, 재시도·guessed PID reopen/kill0 |
| host 전원 상실/OS·kernel 전체 정지 | 별도 장애 제외 **제안** | 동일 host에서 강제 종료·관측·receipt 필달이 근본적으로 불가능한 집합을 D1 변경안에 명시. 제외하더라도 성공으로 보고하지 않으며 사후 증거는 UNKNOWN/누락으로 인수. 현재 미채택 |
| M과 R 및 관리 경계의 동시 불능 | 별도 장애 제외 **검토 제안**, 원인·범위 확정 필요 | 같은 host 전체 불능과 단순 M 단독 장애를 구별해야 함. M=R이므로 M 단독 사망까지 이 명칭으로 자동 제외할 수 없음. 사용자 위험 disposition 없이는 NO-GO |

**완료 기준:** D120까지 exact T 종료/잔여 graph·handle/J 의무와 receipt 수신 사실을 모두 확인해야 하는 요구를 유지한다. terminate 요청/BOOL 반환만 있는 상태는 완료가 아니다. D120 후 exit 또는 receipt는 늦은 증거이며 시간 충족으로 소급하지 않는다. missing/partial/unknown은 FAIL/PARTIAL/UNKNOWN 또는 DEADLINE_MISSED로 인수해야 하며 새로운 성공 상태가 아니다. 증거 수신자도 동작 불능이면 해당 기록 자체를 보장할 수 없다. host outage 제외만으로 일반 scheduling·pending I/O의 D120 보장이 생기지 않으므로 **현재 여전히 NO-GO**다. Job 자원 제한은 wall-clock deadline 집행기가 아니다.

## 2. D2: 최소 역할과 M 자원 상한·집행 표

제안은 M1+T1 최소2 actor, T용 Job J1이며 M은 J 밖이다. T self Python1/child0와 shell/helper/service/추가 worker 금지는 유지한다. “총 프로세스1”에서 “측정 대상 T1 + 관리 M1”로 범위를 바꾸고 Job0→Job1을 허용하는 **정책 변경 제안**이다. M=R 최소안은 독립 receiver가 아니다. 별도 R이나 process형 P가 있으면 actor/비용/수명에 추가하며 존재를 가정하지 않는다. Spring/Worker/JVM을 M 또는 P로 재분류하지 않는다.

아래 상한 미정은 무제한 허용이 아니라 **admission BLOCKED**다. 담당자는 아직 지정되지 않은 책임 슬롯이다. PJ-256/768MiB·임의 host 여유 수치를 채택하지 않는다. M 관측값을 T의512MiB Job cap 안에 있다고 계산하지 않는다.

| M 비용/단위 | 최댓값 후보 또는 산정 규칙 | OS-level 강제 후보 / 관측 방법 | 미검증 조건·책임 |
| --- | --- | --- | --- |
| 동시 process / 개 | B 자체 M1+T1; P/R이 별도 process면 추가, 정확 전체 peak는 미정 | P가 생성 전 승인 graph·기존 상위 경계를 집행해야 함. 현재 경로 미구현 | actor를 bootstrap 외부 비용0로 숨기지 않음. P/사용자 승인 필요 |
| CPU affinity / bitmask | 허용 CPU 집합·mask 미정, proposed pending validation | M 대상 affinity/제공된 상위 Job restriction 후보와 requery. 실제 설정·관측0 | T affinity1bit를 M에도 자동 적용하지 않음. P가 권한/host 적합성 인수 |
| CPU time / kernel·user ns, CPU rate / % | 각각 미정, pending measurement. 서로 다른 cap | Job CPU time/rate 등 해당 정책을 지원하는 검증된 상위 OS 경계가 후보. GetProcessTimes 계열은 관측일 뿐 강제 아님 | CPU time과 elapsed120, affinity와 사용률을 혼동하지 않음. 현재 집행 코드 없음 |
| committed/private bytes / bytes | loader·runtime·JSON·buffers·failure path 측정 기반 상한 미정 | 검증된 관리용 상위 Job commit 경계 후보; memory API 관측의 정확 필드/버전은 기존 센서 조사 범위 | T의 J가 M을 제한하지 않음. 별도 관리 Job은 추가 정책·bootstrap 승인 대상이며 현재 없음 |
| RSS/working set / bytes | 미정; commit과 별도 관측값 | process memory 관측 후보. working-set 조절을 commit/host RAM hard cap으로 쓰지 않음 | true lifetime peak·상한 미측정. 책임 P/M 자원 owner 미지정 |
| handles·threads / 개 | 정상/오류/cleanup high-water 및 여유 산정 전 미정 | 정확 handle 관측 후보는 기존 self API 조사. threadCount unsupported, 단순 Python count fallback 금지 | 정확 thread 센서·birth-time OS hard count cap 미구현/미검증. 관측+cooperative stop은 OS 강제 대체 아님 |
| image/import/runtime/DLL / bytes·load cost·elapsed | exact images/manifest 고정 후 측정 필요, 미정 | 사전 source/runtime evidence와 별도 승인된 loader 비용 관측 계획 | M import 전에 스스로 검증했다는 순환 금지. P 검증·서명/인수 필요 |
| root/temp/receipt/log / logical bytes | run 공통16MiB 안의 M 몫과 동시 T 몫 배분 미정; 별도16MiB 재발급0 | M=ledger owner 제안, write 전 reservation/byte 확인. disk quota OS 집행은 미구현 | partial/final/raw/report/evidence/복사·unknown 잔액 포함. root owner/R 책임 미확정 |
| source/evidence 명시 read / bytes | run 공통 누적≤16MiB, M 몫 미정 | bounded reader/EOF probe·공통 ledger 후보, 현 통합 없음 | Git 내부/전체 I/O M1/M2/M3는 별개 미결정, 이 문서로 채택하지 않음 |
| 기동~인수~종료 / elapsed·wall-clock | T0+100/120 불변; 각 구간 유한 상한은 미입증 | P의 시작시각 인수와 독립 M deadline 확인 후보 | P가 M 시작 전부터 보유하는 clock/수명 경로 없음. M/R의 hang/OOM/죽음은 자체 timer로 해결 못함 |

**결정적 집행 공백:** M은 target J 밖이므로 그 J의 cap으로 제한되지 않는다. M 스스로 사후 설정/관측하는 것만으로 M birth-time 제한·M 사망 회수·독립 수신을 보장할 수 없다. 기존 신뢰 P/상위 OS boundary가 입증되지 않았고, 별도 관리 Job/launcher/service가 필요하다면 B의 target J1 승인에 묵시적으로 포함할 수 없다. 관리 Job active1에 M을 넣고 T가 그대로 상속되면 제한 충돌 가능성이 있으므로 breakaway/nested 관계를 확인 없이 허용하지 않는다. 해결 경계와 권한이 미정이면 **상한 숫자만 정해도 구현·admission 금지**다.

## 3. P: 현실적 bootstrap 후보와 증거 인수

| 후보/현재 확인 사실 | 가능한 책임·한계 | 승인/제출 시점 |
| --- | --- | --- |
| 이 대화의 사용자/지정 human operator | 정책·파일/이미지 manifest·owner와 보존 위치를 승인할 수 있는 후보. 실제 SID·권한·host 상태·on-call 인수는 미확인 | 구현 전 이름/책임·위험 disposition 명시. human 서명은 API/ABI attestation이나 hard deadline 집행 증거가 아님 |
| 연결된 Codex/desktop/일반 shell | 현재 repo 읽기·문서 commit 수단이라는 사실만 있음. exact target handle·Job custody·강제 cap·M 사망 수신 주체로 검증된 바 없음 | 이 도구를 자동 P/monitor로 채택하지 않음. 기동을 맡기려면 별도 배포·권한·수명 증거 필요 |
| 제품 Worker/BlenderExecution/SubmissionRecovery | [기존 Controller 검토](w-sensor-0-existing-controller-hard120-159.md)의 ProcessBuilder/복구 코드는 W-SENSOR M bootstrap 및 native pre-start containment 증거가 아님 | 기존 Worker/JVM을 trusted P로 전용하지 않음. 제품 실행·변경0 |
| 사용자 보유 상위 OS 관리 boundary | 실제 배포물·owner·버전·권한·M 생성 전 containment/사망 관측 artifact가 공급된 경우만 후보 | 현재 실재·검증 증거 없음. 기존 서비스/Job이 있다고 가정하거나 host probe로 찾지 않음 |

P는 **M 실행 전** clean HEAD/sourceCommit·byte manifest·M/T executable/Python image·OS build/ABI·허용 DLL/export·principal/SID·parent/outer Job 및 승인 정책·T0를 인수해야 한다. 제출자가 생성한 SHA와 P의 독립 확인·사용자 승인 서명은 서로 다른 증거다. M은 권한이 확인된 경로로 받은 artifact와 실행 직전 identity/시효를 대조하고 이후 변화를 기록해야 하지만, 이미 로드된 DLL/TOCTOU/source attestation은 현재 입증되지 않았다. 사용 전 검증이 없거나 변경·unknown이면 거부한다. M의 자기 선언으로 P 검증을 대체하지 않는다. M 단독 사망 시 누가 target 회수와 missing receipt를 인수할지 지정되지 않으면 실행 불가다.

## 4. T/J와 deadline 집행 책임

| 순서/주체 제안 | 필수 증거·STOP |
| --- | --- |
| P→M 인수 | exact run/source/runtime/clock·예산/권한과 M 수명 custody. 실제 P 부재이면 시작 금지 |
| M→J 구성 | active1/Job commit512MiB/affinity1bit 설정·requery, 상위/nested Job·breakaway·inherit/duplicate holder 정책 증거. J 제한은 T에만 적용. CPU rate는 별개 |
| M→T 생성 | creation-time Job-list + suspended, 완전 PI process/thread handle lease·creation identity·membership 확인 후에만 resume 후보. CREATE UNKNOWN/불완전 PI이면 resume0, 임의 PID reopen/kill·Create→Assign fallback·retry0 |
| T 수집→M=R | 같은 J0·단일 binder 내부 call_preowner·handoff dict 인수, baseline3+sample7 direct sensor API≤10, attempt1/retry0. M 관리/loader/identity 호출 비용은 별도 승인·회계하며 무료로 숨기지 않음 |
| D100/D120 집행 M | normal 종료·강제 종료 요청 시각과 wait/exit/graph·handle/J 정리 확인·R ack를 분리. D100부터20초로 완료할 상한 없음, 미확인 deadline은 DEADLINE_MISSED/UNKNOWN. M이 미실행/죽으면 이 의무를 누가 인수할지 P 증거 필요 |
| J 마지막 handle/사망 | 단일 owner/borrower·상속/복제/leak와 close 결과를 입증. kill-on-last-close는 last holder가 실제 사라진 조건이며, wait/receipt까지 보장하지 않음. UNKNOWN pin은 완전 회수 아님 |

현재 코드의 `controller_self_windows.py:85,232` 두 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED와 `w_sensor0_caller.py:185–186` MOCK_ONLY 검사는 그대로다. 실제 M/J/T 경로로 연결하지 않았다. G1 empty/PID2/과거 pure/파일 fixture는 이 새 구조의 native PASS·hard120 증거로 전이하지 않는다.

## 5. Root·M=R receipt·global owner

| 책임 슬롯 제안 | 필요한 운영 artifact/미구현 공백 | 실패 시 |
| --- | --- | --- |
| 사용자 지정 root issuer/owner, M은 lease 인수 | canonical parent/root identity·SID/ACL/reparse·same-SID hostile writer 범위·생성/인계/보존/정리 권한. TEMP adapter의 순간 검사는 lease/배타 ACL 입증 아님 | 교체/권한/lease 불명이면 접근·삭제 STOP. 추측 cleanup/기존 원본 overwrite0 |
| T J0→M=R | firstFailure/secondary·partial staging·pre-Journal 오류와 target death 시 누락을 M이 별도 결과로 인수할 경로 필요. snapshot 뒤 secondary/late cleanup은 기존 final에 자동 반영되지 않음 | 원형 최초 오류 유지, 후속은 secondary. 저장 파일 성공을 측정 성공으로 바꾸지 않음. M도 죽으면 receipt UNKNOWN |
| M=R final custody | create-only·정확 bytes·flush/fsync/close/no-overwrite publish/readback과 상태/receipt ack를 분리. accepted final을 지우는 현재 fixture cleanup은 실측 성공 경로에 재사용 금지 | short/partial/unknown/인수 거부 STOP/retry0. local storedClaimOnly·fsync ack는 독립 수신/전원장애 durability proof 아님 |
| M=run ledger owner 후보, root issuer가 보존 인수 | global logical16MiB의 동시 partial/final/raw/report/evidence/복사본과 UNKNOWN 예약, 실제 byte 전환·확인된 cleanup 뒤 반환. 명시 read16MiB 별도 누적. M/T 공유 ledger·전역 OS quota는 미구현 | local reservedBytes/2×payload를 global proof로 승격 금지. 예산 부족·unknown 예약은 새 실행/쓰기 거부. J0 RAM·M commit/RSS/loader 비용은 파일 예산과 별도 계상 |

운영 receiver/root custody·crash/power-loss durability·M 사망 시 외부 수신은 아직 없다. 이 기능을 새 서비스로 자동 만들지 않는다. 독립 S5/전체 Git preflight/collector의 별개 P1을 센서 self-only 결과로 해결하거나 우회하지 않는다.

## 6. 최종 승인 단위 두 개와 그 전에 필요한 한 단계

| 승인 단위 — 이번 미채택 | 사용자가 확정해야 할 것 | 값/owner 부족 시 |
| --- | --- | --- |
| **A: D1 적용 범위·잔여 위험** | 표1의 host 전체 불능 제외 제안과 M 단독 장애 등 포함 범위, scheduling/pending I/O·clock의 미입증 D120 상한을 어떻게 처분할지 명시. D120까지 회수 확인+receipt 인수 의무와 늦은 결과 실패는 유지 | 제외 범위가 모호하거나 일반 hang/OOM에서 요구를 충족할 근거가 없으면 NO-GO. 단순 UNKNOWN 기록을 hard 완료 대신 수용하려면 그것도 명시 정책 변경이며 이번에 수용하지 않음 |
| **B: D2 구조·자원·P/R·OS 검증 계획** | M1+T1/target J1 변경, 실제 P·M death owner·R=M·root/ledger owner, M 상한·집행/관측 경계·actor/outer Job graph 및 증거 확보 계획. 필요 추가 actor/관리 Job은 별도 명시 | 자원 값/owner/기동 전 집행 증거 미정이면 BLOCKED, 구현 금지. 방향 선택만으로 정책 채택/Native 실측 허용하지 않음 |

**부족한 값:** M cold start/import/loader·baseline/수집·최종 직렬화/저장·실패/cleanup 구간의 commit/RSS/CPU/handle/thread/byte high-water와 overhead, P의 실제 권한·강제 boundary·M death custody, scheduling/termination/I/O/수신 완료의 상한 증거다. 측정 계획은 고정 OS/runtime/source·공통 T0·구간별 관측 단위/빈도·센서 비용/오차·최악값과 여유 산정 규칙·abort/증거 인수를 사전에 정해야 한다. 샘플 peak가 true lifetime peak/OS cap/절대 시간 상한은 아니며, 아직 한 번도 실측하지 않았다. 이 자료를 채우는 실측은 별도 프로세스/native/파일 비용과 실행 승인이 필요하다.

**다음 가장 작은 안전 단계 하나:** 사용자가 P 후보·기존 상위 집행 배포물의 존재/owner와 증거를 제출하도록 지정한 뒤, **그 증거에 한정한 M 자원 측정·중단·인수 계획의 사전 승인 artifact**를 작성/검토하는 작업만 별도 승인한다. 제출 항목은 exact image/버전·M 생성 전 OS 제한·권한/handle 인수·M 사망 수신 주체·상한을 채울 구간별 측정 방법이다. 이 단계에는 구현·host 탐색·측정 실행을 포함하지 않는다. 실재 경계가 없으면 계획을 가짜 기존 인프라로 채우지 않고 STOP한다. 새 bootstrap/관리 Job/actor가 불가피하면 B에 포함되지 않은 추가 정책 변경으로 먼저 명시해야 한다. artifact 검토 승인도 A/B 최종 채택·최초 Native1회 승인이 아니다.

## 7. 변경·보존 및 현 상태

- 시작 원격/로컬 HEAD·base 일치, 소유 worktree clean, root agent만 활성. 같은 native thread는 직전 요청 completed/이번 요청만 진행 중이며 별도 경합 없음. 이전 usageLimitExceeded 실패/별도 recovery와 과거 PASS/FAIL을 재분류하지 않았다.
- **새 문서1개, 코드/테스트/config/기존 문서·원장 변경0; suite/import/AST/Native/실제 file fixture0.** 정책 ADOPTED=NONE. Git/hash/문서 기록은 receipt I/O 검증이 아니다. 최종 문서 SHA와 PR HEAD는 자기 참조 없이 완료 보고에 기록한다.
- 직전 정책안 SHA `8eb1c09998d7d729b82ed08437474dadc09c61b8f420092a90810e042768e555`, opaque 비교 SHA `11effc61c08bfb15b22ff2edd0fdfa8c3f6091162777605ecc19c15a397cc1bc` 불변.
- pure33 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` / evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`, prior FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` / evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 원형 보존. 과거 결과를 이번 source PASS로 승계하지 않음.
- 현행 self target Python1/child0/Job0·신규 actor 금지/attempt1/retry0/센서 direct3+7≤10, workload active1/512MiB/CPU1, normal100+cleanup20 no reset, handshake5(if applicable), freshness30, global logical/read16MiB 불변. PJ-256/768MiB 미채택.
- 두 unconditional native gate, caller MOCK_ONLY/canProceed=false/stop=true, proof=false/complete=false/NOT_ADMITTED/threadCount unsupported 유지. Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합. **Native first1 NO-GO**, 정책 채택/실측/ready/merge/close/자동 다음 단계0. 사용자 리뷰 대기.
