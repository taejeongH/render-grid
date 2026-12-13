# W-SENSOR-0 후보 B의 Owner–Job–Target 수명 계약

검토 source/기준 PR HEAD `0b1492228a94bae75af40cd6de20dd27b2a76c8d`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.

**SOURCE-ONLY 제안, ADOPTED=NONE, 첫 Native 호출 NO-GO.** 후보B는 최소 외부 Supervisor M과 Target T, T 제한용 Job J를 전제로 하므로 현행 신규 actor 금지와 target Job0를 충족하지 않는다. 아래 P/M/J/T/R은 책임의 이름이며 새 프로그램·서비스·실행 객체를 만들었다는 뜻이 아니다. 절대120초 요구는 완화하지 않으며 host/kernel 정지·관리자 사망까지 포함한 무조건적 완료를 이 계약으로 입증하지 않는다.

## 1. 실제 소스와 후보의 경계

라인은 [검토 SHA에 고정한 소스](https://github.com/taejeongH/render-grid/tree/0b1492228a94bae75af40cd6de20dd27b2a76c8d) 기준이다. 함수 본문과 호출을 읽었으며 import/실행하지 않았다.

| 파일·함수·라인 | 현재 있는 것 / 재사용할 개념 | 실제로 없는 것·검증 수준 |
|---|---|---|
| `g2_job_list_contract.py:3~6,21~39,56~168` | Job-list 속성/flags, x64 expected layout, borrowed J, initialize/update/create/delete/release 상태와 최초·후속 오류 분리 후보 | OS-free 계약과 Fake의 근거다. descriptor는 **g2_marker_helper.py 전용**이며 W-SENSOR 실행 명령이 아니다. startup104/startup_ex112/PI24 등 source 상수는 실제 Win32 layout 증거가 아니다. |
| `g2_job_list_native.py:7~25,73~88,147~196` | 생성자/dispatch 차단, native init/update/create/delete 후보, backing 유지와 PI output | NativeJobList/deny_native는 BLOCKED다. Windows 지원 버전/ABI/함수 반환·Job-list 원자성·UNKNOWN 복구를 실제 검증한 Supervisor가 아니다. |
| `g2_single_helper.py:232~239,314~349,411~452,464~483` | owner의 J 생성/requery, lease/backend identity, 같은 handle wait/terminate/close, retained 참조 후보 | constructor와 native 경로가 차단됐다. RETAINED_OWNERS는 회수·외부 신뢰·OOM 안전 보장이 아니다. |
| `g2_controller_contract.py:165~181,203~281` | 성공·완전 custody만 cache하고 finally 재검증/종료·close, attribute 미해제 시 pin/Job close 보류 모델 | 실제 T/M 프로세스 수명 증거가 아니다. 초기 UNKNOWN을 뒤늦은 조회로 성공 승격하지 않는 개념만 참고한다. |
| `controller_self_windows.py:44~85,159~165,229~247,260~306` | binder 내부 call_preowner1회, 같은 Journal의 handoff dict, self pseudo handle/센서5 export, capture/record1회 후보 | bind L85와 _from_native L232의 첫 unconditional BLOCKED. Native caller가 없다. borrowed 자기 pseudo handle은 M의 target 제어 handle이 아니다. |
| `w_sensor0_caller.py:7~22,38~46,115~255` / `controller_os_observation.py:266~320` | MOCK_ONLY 한 handoff, J0 staging, 저장1회, identity 변경 시 중단, firstFailure/secondary | Native owner는 거부한다. pre-Journal 실패와 저장 뒤 오류의 독립 인수는 미연결이다. canProceed=false/stop=true 유지. |
| `w_sensor0_filesystem.py:26~59,67~143,153~164` | UUID TEMP root, identity 검사, create-only/flush/fsync/close/rename/readback/accept, fixture 정리 | 운영 ACL/lease/receiver가 아니다. cleanup은 final도 삭제한다. power-loss durability와 global ledger 증거도 아니다. |
| `worker/.../BlenderExecution.java:135~140,178~192`, `SubmissionRecovery.java:280~297` | 제품 Blender ProcessBuilder/kill/wait 및 PID/start 복구 | Windows target의 생성 전 handle lease가 아니다. wait 일부는 무기한이며 W-SENSOR 연결0. 제품 PID 재조회 코드를 임의 kill 허가로 전용하지 않는다. |
| G1 receipt `g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json:134~150` | empty Job의 controllerOutsideThisJob, active1/512MiB/CPU1 및 cooperative120 과거 관측 | M 실재/기동·T containment·hard120·새 구조의 실측 근거가 아니다. |

확실성 구분: **현재 코드로 확인**되는 것은 gate·함수·상태 분기다. **설계 가정**은 M/J/T/R 역할과 새 수명 계약이다. **별도 공식 OS 계약·실증 필요**는 정확 Windows build/ABI/Job-list·nested Job·last handle·kill/회수의 실제 동작이다. 이번에 외부 최신 문서를 새로 검증하거나 Windows API를 호출하지 않았으므로 해당 보장을 확정하지 않는다.

## 2. 시작 전 신뢰·소유 graph

`P(독립 admission 권한자) → M(관리 owner) ─owns→ J, T의 process/thread handles`이며 `J ─contains→ T`, `M ─borrows J to→ attribute backend`, `T ─owns→ J0/센서 invocation`, `R ─accepts→ run 결과/최종 파일`을 제안한다. P는 기존 권한을 가진 실제 주체가 제시돼야 하며 새 bootstrap 서비스가 있다고 가정하지 않는다. parent/child라는 OS 관계만으로 신뢰·cleanup 책임이 자동 발급되지 않는다.

| 주체 | 시작/확인·인계 책임 | 종료·사망 때 책임의 끝과 gap |
|---|---|---|
| P | M 시작 전 image byte hash/정확 executable·SID/권한·parent/outer Job, 정책 버전, runId/source/clock/예산을 확인하고 T0를 발급한다. M이 자기 선언으로 P 역할을 대체할 수 없다. | P의 실재·권한·clock/기동 기록 전달은 미확보다. M main 진입 전 bootstrap 비용을 M이 뒤늦게 제외할 수 없다. P도 관측 불능이면 승인 불가/UNKNOWN이다. |
| M | P의 승인을 확인하고 J/attribute backend/T handles의 단일 owner가 된다. target 시작 전부터 종료 확인·handle close·receipt 인수까지 책임진다. 실행 중 image/정책/outer Job 변경이나 source 시효 상실을 허용하지 않는다. | M의 고장을 누가 알아낼지 실제 owner가 없다. 최소안 R=M은 M 사망에 독립적이지 않다. M 자기 pin/로그만으로 사망 뒤 책임을 채웠다고 할 수 없다. |
| J | M이 생성/설정/재조회한 정확 handle 하나로 식별한다. T용 resource containment 후보이며 clock owner가 아니다. | 마지막 Job handle의 정확한 owner·상속/복제/유출·outer/nested Job 영향을 입증해야 한다. M이 죽으면 항상 D120 내 T 종료·receipt까지 완료된다고 추정하지 않는다. |
| T | 고정 Python image/source/run context만 실행하고 child0/API≤10/attempt1/retry0를 지킨다. 내부 binder handoff와 Journal은 한 객체·한 호출로 인수한다. | T가 죽어도 M이 같은 process handle로 종료를 관측할 수 있어야 한다. T 메모리 J0/후속 오류가 사라졌으면 M/R은 누락을 UNKNOWN/PARTIAL로 인수하며 복원 성공을 꾸미지 않는다. |
| R | T와 독립된 인수 주체다. 최소 actor안에서는 R=M으로 둔다. run/source/파일 bytes/hash/종료 결과/최신 secondary·인수 시각을 확인한다. | R=M이면 총 명시 actor는 M+T 최소2개이고 M 사망 시 ack 없음/UNKNOWN이다. M 사망에도 독립적인 R을 요구하면 실제 기존 receiver 근거 또는 별도 actor/예산 승인이 필요하다. 이를 몰래 제3프로세스로 추가하지 않는다. |

M bootstrap의 신뢰 기점·권한과 M 자체 자원 상한은 현재 공백이다. G2 candidate/자기 source hash/Git preflight로 M 신뢰를 순환 증명할 수 없다. 실제 M 배포물이나 시작 주체가 없으면 이 표를 실행할 수 없으며 NO-GO다.

## 3. 단일 수명 순서와 handle lease

단계명은 설계 문서의 설명이며 코드 enum/신규 모델을 추가한 것이 아니다. 모든 생성/dispatch 전에 남은 normal budget과 정책·신원·source freshness를 확인한다. 오류·만료 뒤 새 측정/생성/재시도는 금지하며 확정 자기 자원 정리 의무만 남는다.

| 순서 | 입력·확정 증거·소유권 인계 | 실패/UNKNOWN 및 다음 단계 허가 |
|---|---|---|
| 0. admission/bootstrap | P가 T0/clock identity·epoch/정책 버전·runId/sourceCommit·M/T image/runtime/DLL 검증 출처·예산/owner를 고정한다. M 시작 비용까지 run 계상한다. | 주체/clock/권한/outer Job/입력 hash 불명이면 M/T 실행 승인 없음. source freshness30을 새 시각으로 덮거나 시작 epoch를 리셋하지 않는다. |
| 1. root/예산/receipt | root issuer가 canonical parent·object identity·SID/ACL·reparse/동일 SID writer 정책·exclusive UUID root lease를 제공한다. 하나의 run ledger와 R의 인수 의무를 먼저 확보한다. | Journal 이전 실패를 M이 인수할 준비가 필요하다. root 생성 불명/충돌이면 재사용·삭제 금지, 저장 필달 주장 금지. root/receiver 없음은 T 생성 전 NO-GO다. |
| 2. J 생성·limits | M이 anonymous J handle을 얻어 처음부터 active1/commit536870912B/affinity1bit/kill-on-close 후보 limits를 set하고 class9로 같은 값·ABI/returnLength를 requery한다. | Create/Set/Query 실패·UNKNOWN이면 T 생성0. 새로운 다른 J 생성으로 retry 금지. last handle/custody 불명은 보존·STOP한다. Job 제한은 OS wall-clock deadline 장치와 별개다. |
| 3. attribute 준비 | M 소유 backend가 borrowed J handle array1개, aligned buffer, STARTUPINFOEXW/명시 lpApplicationName/수정 가능한 UTF-16 command/PI storage를 강한 참조로 유지한다. 상속 handle은 허용하지 않는 후보를 검토한다. | size query FALSE+122/필요 길이→실제 Initialize→Update의 정확 반환·ABI를 입증해야 한다. source expected x64 수치만으로 OS 지원을 승인하지 않는다. 별도 buffer 재사용/임의 fallback 금지. |
| 4. 생성 시 Job 연결 | 검증된 PROC_THREAD_ATTRIBUTE_JOB_LIST+EXTENDED_STARTUPINFO_PRESENT+CREATE_SUSPENDED 또는 입증된 동등 경로 하나만 사용한다. CREATE_SUSPENDED→사후 Assign은 불허한다. | Create dispatch 전에 UNKNOWN 경계를 기록한다. TRUE/FALSE/TRUE+incomplete/UNKNOWN을 나눈다. PID/부분 PI를 근거로 handle ownership을 만들어내지 않는다. |
| 5. suspended lease 확정 | TRUE와 complete PI가 확정된 경우에만 M이 backend identity+process/thread handle+PID/creation identity+run/image·Job membership을 묶어 단일 lease를 봉인한다. Resume 전 limits/outer Job·breakaway/graph·시간/신원 검사도 필요하다. | membership/identity/권한/PI/수명 불명은 resume0. 확인되지 않은 suspended T가 있을 가능성을 숨기지 않는다. UNKNOWN에서 PID reopen/추측 terminate/handle close 금지. |
| 6. attribute 종료와 resume | Initialize 확정 및 Update/Create 결과가 확정된 때만 적법한 Delete(VOID) 완료를 관측하고 backing을 release한다. borrower가 Job을 닫지 않는다. lease와 attribute release가 확정된 뒤에만 같은 thread를 한 번 resume한다. | Delete 반환 기록 전 중단/Update·Create UNKNOWN이면 storage+borrowed J pin/retain 후보이며 release·J close를 안전하다고 추정하지 않는다. 이는 hard 회수 완료가 아니라 미해결 의무다. Resume 오류/count mismatch도 추가 resume/retry 없이 STOP한다. |
| 7. T 내부 한 번 관측 | 같은 J0를 binder 전에 보유한다. binder 내부 call_preowner1회가 `{owner,error,journal,ownerReturned,...}`를 반환하고 caller가 한 번 소비한다. owner.capture1→baseline3/sample7 이하→owner.record1→유효 row staging→save1회다. | 외부 call_preowner로 binder를 다시 감싸지 않는다. preowner 오류면 capture0. 현재 두 native gate와 MOCK_ONLY는 닫혀 있어 이 Native 연결은 미구현이다. source/context/J0 교체·시효/API FALSE·partial은 다음 측정 중단/NOT_ADMITTED다. |
| 8. 종료/인수/close | M이 T 정상 종료 또는 cleanup 중 강제 종료를 요청하고 같은 handle의 wait/signaled·exit/graph를 관측한다. 마지막 Resume/관측/lease 사용 뒤 thread handle, 마지막 wait/exit 뒤 process handle을 각1회 닫는다. J/attribute 의무가 끝난 뒤 J를 닫고 R이 최종 결과를 인수한다. | kill 요청과 signaled exit는 별도다. lease 불명/close UNKNOWN이면 handle 숫자 재사용·재close 금지. J close 성공도 T exit 관측을 대체하지 않는다. 모든 의무 확인 전 완료로 판정하지 않는다. |

### 반환·backing 수명 계약

| 반환 경계 | 허용하는 인식·정리 | 금지/잔여 P1 |
|---|---|---|
| Initialize FALSE 확정 | 정상적인 size-query FALSE+122와 실제 Initialize 실패를 구분. 기존 계약은 초기화 실패가 확정되면 storage release 후보로 본다. | 직후 Python 기록 전 중단은 FALSE 확정과 같지 않다. Initialize UNKNOWN을 미초기화로 가정해 Delete/release하면 안 된다. |
| Update TRUE/FALSE 확정 | 초기화된 list가 존재하므로 적법한 Delete 완료 후 backing release 검토 | Update UNKNOWN이면 Job array/backing/borrowed J를 조기 해제하지 않음. pin 자체가 안전/회수 보장이 아님 |
| Create FALSE 확정 | 반환 실패 사실/last error 보존, 적법한 attribute 정리. 부분 output을 권한으로 승격하지 않음 | native 반환 전후 중단/OOM이면 FALSE 확정으로 재분류 불가 |
| Create TRUE+complete / TRUE+incomplete | complete만 같은 handle lease·cleanup 권한 후보. incomplete는 소유 불명/미완료 의무로 STOP | incomplete를 성공으로 승격하거나 missing handle/PID를 추측 보충 금지 |
| Create UNKNOWN | storage/Job 참조·partial PI·첫 오류를 보존하고 독립 owner가 미확정 자원을 인수할 수 있어야 함 | 생성 시 Job 연결 기대만으로 항상 회수했다고 주장하지 않음. M도 사망하거나 pin 실패면 기록/수명 자체가 불명 |
| Delete VOID 완료/UNKNOWN | 완료 관측만 `deleted` 사실. 이후 backing 참조 해제와 Job borrower 종료 검토 | VOID를 BOOL/last-error 성공으로 재해석하지 않음. Delete 실제 완료 뒤 Python 기록 전 중단도 UNKNOWN이며 재Delete/release가 안전하다고 추정하지 않음 |

J handle은 M이 소유하고 attribute backend에 빌려줄 뿐 T에게 넘기지 않는 후보다. T 자기 GetCurrentProcess pseudo handle은 borrowed/no-close다. process/thread handle의 수치 일치만으로 lease를 재생성하지 않는다. 같은 backend·creation outcome·열린 handle identity와 마지막 사용 시점이 확정돼야 한다. 기존 cached custody 모델은 성공·완전 PI의 같은 lease만 보존하며 최초 UNKNOWN을 나중에 성공처럼 보이는 조회로 승격하지 않는 참고 근거다. 실제 native close·ref pin과 관리자 사망의 OS 수명은 여전히 검증 필요다.

## 4. D100/D120와 완료 증거

P가 발급한 T0부터 bootstrap/preflight/root/launch/binder/API/staging/storage/정리/수신 비용을 모두 포함한다. D100=T0+100초, D120=T0+120초다. exact wall-clock과 monotonic clock domain/정지·절전·시각 변화의 관계도 계약/검증 대상이며 이번에 확정하지 않는다. 서로 다른 epoch나 늦은 시작점으로 예산을 늘리지 않는다.

- D100에는 normal이 끝나야 한다. 남은20초는 종료 요청·wait/exit·graph 확인·handle/attribute/Job 의무·R 인수용이다. 정리 시간 상한을 입증하지 못하면 더 이른 종료 요청의 안전 시점도 보장할 수 없다.
- **D120에 terminate 요청만 한 경우 실패다.** 요청 시각/반환, exit 관측 시각, graph 비활성/handle close, R ack 시각을 개별 기록한다. 요청 수락≠종료, Job close≠exit 관측, fsync 반환≠power-loss durability다.
- D120 전에 위 완료 의무가 모두 관측되고 불명0이어야만 제한된 수명 완료 후보로 볼 수 있다. 그렇더라도 센서 snapshot은 complete=false/NOT_ADMITTED, proof=false다. D120 뒤 receipt나 exit를 확인하면 늦은 사실만 보존하며 기한 내 성공으로 소급 변경하지 않는다.
- UNKNOWN/PARTIAL/DEADLINE_MISSED는 이 문서의 결과 설명이다. 새 코드 enum/허용 성공 상태가 아니다. D120에 확인하지 못했으면 실행 완료 요구 불충족이다. R까지 사망하면 그 판정 자체의 기록도 보장하지 못한다.
- 비협조적인 DLL/WinAPI/fsync, CPU starvation, kernel hang/host loss, M 고장/지속 OOM을 포함한 모든 경우에 대해 **단일 host의 유한한 코드가120초 내 회수·확인·receipt를 항상 완료한다는 증거는 없다**. host가 실행·관측할 수 없는 반례는 새 supervisor/Job으로 없어지지 않는다. 이 무조건적 요구를 유지하면 모든 후보 NO-GO이며 실패 집합을 조용히 제외하지 않는다.

보존해야 할 accepted receipt는 R이 맡는 증거 자산이다. 이를 runtime 자원 회수와 어떻게 구분해 예약·보존할지는 명시 승인이 필요하다. 만약 “전부 회수”가 D120까지 모든 파일 삭제를 뜻한다면 final 보존/수신 요구와 충돌한다. 현 fixture cleanup으로 이 모순을 숨기거나 receipt 삭제를 성공으로 보고하지 않는다.

## 5. Root/receipt/global 예산·attestation

| 의무 | owner 제안과 검증·인수 단위 | 현재 공백/STOP |
|---|---|---|
| root lease | 실제 권한 있는 issuer가 parent/root object identity·SID/ACL·reparse chain·same-SID 비협조 writer 경계, UUID/run/source·lease 만료/인계/정리를 증명. M이 생성 전/사용 중 재검증하고 R이 증거 보존 위치를 인수 | TEMP 문자열/marker/create-only만으로 권한 배타성·지속 identity가 입증되지 않는다. 생성/교체 UNKNOWN이면 저장·cleanup 중단. 별도 principal/service가 필요해도 이번에 도입하지 않음 |
| J0와 오류 | T가 최초 phase/code/exceptionType와 validated partial/raw를 같은 J0에 보존. 원형 예외는 private caller가 보유, 후속 writer/clock/cleanup 오류는 secondary. M/R은 T 사망·전송 누락도 독립 결과로 인수 | prepare/root 이전 Journal 없음과 native gate 전 오류 자동 미기록은 현재 한계다. T 메모리만 남은 자료를 영속 증거라고 할 수 없음 |
| 최종 파일 | create-only temp→정확 UTF-8 bytes→flush/fsync/close→no-overwrite publish→내용/run/source/size/hash readback→R ack. M의 종료 결과·최신 secondary도 R이 함께 받음 | local storedClaimOnly≠독립 수신. snapshot 뒤 오류는 기존 final에 자동 반영되지 않음. fsync/rename/수신이 미반환/UNKNOWN이면 실패, 원본 overwrite·자동 재저장·retry 금지 |
| 보존/정리 | R의 보존 기간·정리 허가와 원본 identity를 확인한 owner만 정리. 최종 자료와 cleanup 실패도 인수 | 현재 ReceiptFilesystem.cleanup은 accepted final까지 삭제하므로 실제 성공 경로에 자동 연결 금지. M 사망 직후 기록 소실, R도 사망하면 인수 UNKNOWN |
| global logical/read16MiB | 하나의 run ledger owner가 M/T/partial/final/raw/report/evidence/복사본의 동시 파일 bytes를 쓰기 전 예약. UNKNOWN/미확인 파일은 예약을 반환하지 않음. explicit read는 같은16MiB 한도에서 누적 | J0 자체 RAM은 파일 바이트가 아니다. J0의 JSON snapshot·raw/복사 파일은 계상한다. caller2×payload/adapter 누적16MiB는 전역 ledger 아님. global quota·actual byte·read 범위·M1/M2/M3 미결정을 새 예산으로 덮지 않음 |
| M/T 자원 | J는 T active1/512MiB/CPU1 후보. M의 image·Python/runtime/DLL/JSON·buffers·CPU/commit/RSS/handles/threads/로그·수명을 별도 계상. R=M 최소 actor2, 별도 R이면 추가 비용/수명 필요 | M 상한·센서/집행·최초 bootstrap owner 미승인. PJ-256/768MiB/host 여유 수치 미채택. affinity1bit를 wall-time deadline이나 CPU 사용률 상한으로 과장하지 않음 |
| 실행 무결성 | P가 fixed HEAD/clean·byte manifest/M/T binary/runtime/DLL/export·정확 OS/ABI/principal/parent/outer Job의 출처와 검증 시점을 지정. M은 사용 직전 재대조하며 T 관측 PID/creation과 대조 | 입력 sourceCommit/hash 및 self 보고만으로 admission/attestation을 증명 못함. 이미 로드된 DLL/import·TOCTOU·ABA는 별도 미검증. parent/Job 조사 API를 sensor10회 밖에 숨겨 추가할 수 없음 |

## 6. 실패·사망·불명 결과 인수 표

| 상황 | 누가 어떤 관측을 받아야 하는가 | 중단/표시·금지 |
|---|---|---|
| J configure/requery 실패·길이/값 불일치 | M이 native 결과/phase/returnLength/기대·실제 한도를 인수 | T 생성0, FAIL/UNKNOWN. 새 J 재시도0 |
| CREATE UNKNOWN/PI incomplete/suspended 소유 공백 | M이 최초 outcome·부분 output·backend/backing/borrowed J 상태를 인수하고 R에 미확정 의무 전달 | resume0, UNKNOWN/PARTIAL. guessed PID reopen/terminate/임의 handle close·Create→Assign fallback 금지 |
| access denied/terminate 실패/PID reuse | M이 같은 lease의 권한·API 반환/오류와 wait 결과를 인수 | 요청 실패/회수 미확정은 FAIL/UNKNOWN. PID 숫자만 일치하는 다른 프로세스에 제어 금지 |
| M death/hang/OOM | 독립 P/R이 실제 존재하면 M 생존·ack 누락과 마지막 승인·목격을 받아야 함 | R=M이면 인수 주체도 소실해 UNKNOWN. kill-on-close 기대만으로 완료 승격 금지. 무단 추가 watchdog0 |
| T hang/OOM/crash | M이 생성 시 handle로 wait/exit와 Job accounting/graph의 정확 범위를 대조하고 R에 종료·누락 자료 전달 | 정상 종료와 비정상 종료, 요청과 관측 분리. 최신 J0 누락을 성공으로 대체하지 않음 |
| Job handle duplicate/leak·attribute pin 실패 | M/P가 전체 허용 handle 보유자와 close outcome·마지막 사용자·pin 실패를 인수 | last-handle 조건 불명, 무기한 retention도 회수 아님. deadline 불충족/UNKNOWN. 추측 close·재close0 |
| nested/outer Job 충돌/breakaway | P/M이 정확 상위 관계·사전 Job 연결/정책·membership 및 허용 graph 확인 | resume 전 거부. 미확인 membership/자손은 NO-GO. active1 source 상수를 탈출 방지 실증으로 승격 금지 |
| CPU starvation/clock 불명 | M/R이 공통 시계와 실행 가능·관측 시점의 유효성을 인수 | D120 확인 없으면 DEADLINE_MISSED/UNKNOWN. 스케줄되지 못한 M이 반드시 kill한다고 보장 불가 |
| root same-SID hostile writer/reparse race | M/root issuer/R이 object identity/lease 상실·조회 실패를 인수 | 파일 접근·정리 STOP, 원본 보존. 권한 변경·ACL 조작·추측 복구0 |
| quota 부족/short write/fsync/close/publish UNKNOWN | ledger owner/M/R이 예약/실제 byte·소유 handle·첫 오류와 후속 오류를 인수 | 다음 기록/측정 중단, 부분파일·예약 보존, 기존 final overwrite0/retry0 |
| late secondary/receiver failure | M/R이 저장 snapshot 시각과 최신 메모리 오류·accept/cleanup 상태 차이를 인수 | 파일에 자동 반영됐다고 주장 금지. 인수 불명은 PARTIAL/UNKNOWN, D120 뒤 인수는 deadline 성공 아님 |
| host/kernel failure/R도 사망 | host 밖의 별도 관측 주체가 없다면 관측 자체가 없을 수 있음 | 단일-host 무조건 completion 불가/NO-GO. 사후 복구 자료가 생겨도 기한 내 성공으로 재분류0 |

firstFailure는 최초 원인을 유지하고 secondary/cleanup은 그 뒤로 붙인다. 이미 부작용이 생긴 콜백/kill/rename을 되돌렸다고 주장하지 않는다. 오류 결과의 빈칸을 정상 종료나 receipt 수락으로 추정하지 않는다.

## 7. 정책 diff 제안과 다음 가장 작은 단계

| 보존 필수 | proposed / not adopted |
|---|---|
| hard120 내 확인·attempt1/retry0·global logical/read16MiB·no guessed PID/no overwrite·과거 원본 보존 | 현 self Python1/child0/Job0/신규 actor 금지와 B의 M+T 최소2/target Job1은 충돌. actor 수의 범위, target Job0→J1, M 운영 CPU/RAM/process/byte/권한·death/receipt owner를 별도 승인해야 함 |
| normal100+cleanup20, handshake5(if applicable), freshness30, target active1/512MiB/CPU1, 센서 baseline3/sample7≤10 | M/T bootstrap·관리/identity API·loader 비용은 센서 API≤10과 별도 계상 대상이며 숨긴 호출·예산 면제 불가. 기존 outer Job/parent와 새 제한의 적합성 검증 필요 |
| proof=false/complete=false/NOT_ADMITTED, 두 native gate/Mock guard, C1/D2·G2 차단 | 정책 버전·P/root issuer/R의 실재와 승인 artifact 필요. 한정한 운영 실패 집합으로 hard 요구를 몰래 축소하지 않음. ADOPTED=NONE |

**현재 GO/NO-GO:** 신규 actor/Job 금지가 유지되는 현재 B는 부적합이다. 이를 설계상 허용해도 무조건120초 회수·수신 보장은 입증되지 않았으므로 Native NO-GO다. 최신 Win32 계약 검증은 지원·ABI·조건부 OS primitive를 확인하는 작업이며, bootstrap 신뢰 기점·권한의 실재와 모든 실패에 대한 절대 완료 가능성은 별개다. 공식 API가 있다는 사실로 나머지 두 문제를 해결됐다고 할 수 없다.

**다음 가장 작은 단계 한 개:** 별도 승인하에 **M–J/T handle lease와 creation-time association의 source-only ABI/공식 계약 적합성 검토만** 수행한다. expected layout/flags·borrowed J array·Init/Update/Create/Delete 반환·backing/handle 마지막 사용을 고정된 OS/runtime 범위와 대조하고, 근거가 없거나 실제 검증이 필요한 항목은 NO-GO로 남긴다. 구현/순수 테스트/OS 실험·gate 활성화는 포함하지 않는다. 실제 M bootstrap owner·actor/Job 정책 diff와 hard120의 미충족을 결정하기 전 개발을 시작하지 않는다. 무조건 host/kernel 장애 완료를 필수로 유지하면 더 많은 설계 반복 대신 Native NO-GO에서 멈춘다.

## 8. 이번 검토 기록

- 새 문서1개만 추가. 코드/제품/test/runner/config/기존 문서·원장 변경0. suite/AST/Python import/native/API/DLL/OS 실험/G1/G2/실제 receipt filesystem fixture/root 생성·조사·cleanup0, tests=NOT_RUN. 새 정책/actor/Job/서비스/권한/receiver 구현0.
- 시작 remote HEAD/base와 clean checkout 일치, 같은 thread의 이전 요청 completed/현재 요청 running, root agent만 활성 확인. 이전 usageLimitExceeded 실패·복구 및 G1/PID2/과거 PASS/FAIL을 혼합·재분류하지 않았다.
- 직전 options 문서 SHA `ff9bdd9a854dee78bbd8dbb12d26a4891135c594b772eff1a16a314a1f6f40e3`, existing-controller-hard120 SHA `dbae4bf68218f8dd62f2445cb2a7ad2bb572a09997aa2b76d6b18e16a787e27a` 불변.
- pure33 source `5fb0bf4d1c30632a34355aa6058a48a4007bc3b9`의 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` / evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`, 이전 FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` / evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 모두 원형 보존. 현 도구7/기존 원장39/보고서20/보호도구11/최근 기록10 hash 일치 확인. 이번 실행 PASS로 승계하지 않는다.
- Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합, A full SHA/B 비권고 유지. 모든 proof=false, threadCount unsupported, complete=false/NOT_ADMITTED, canProceed=false/stop=true. 기존 한도·PJ-256/768MiB 미채택 상태 불변. ready/merge/close/실측/자동 후속 진행0. 사용자 리뷰 대기.
