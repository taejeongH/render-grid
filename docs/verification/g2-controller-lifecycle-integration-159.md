# G2 Job List lease와 controller 수명 통합 — TEST-only / 실행 BLOCKED

> [후속 실행 전 안전성 리뷰](g2-pre-execution-safety-review-159.md)는 budget/UNKNOWN/creator 사망 blocker를 구체화하고 snapshot 원인 보존만 최소 수정했다. 기존61/63 원장은 그대로이며 새로운68 합성 PASS가 실제 G2 실행 승인은 아니다.

## 결론과 변경 경계

Job List factory의 suspended creation lease를 G2 controller의 정상·실패 정리 흐름에 **코드로 연결했다**. 기존 사후 Create→Assign 실행 본문과 그 native binding은 제거했다. legacy Create/Assign 요청은 명시 거부하며 fallback은 없다. 이 문서의 Job은 Windows 자원 관리 Job이며 RenderGrid 도메인 Job/DB 실험이 아니다.

**실제 G2/WinAPI/Job/helper 프로세스 검증은0회이고 native 안전성은 여전히 NOT_TESTED다. G2 실제 실행은 BLOCKED/NO-GO다.** 공유 orchestration은 fake IO로 실행했지만 실제 IO owner와 native adapter는 import하지 않았다. 제품 Worker/SourceSession/View/Capability/opener/Path·SHA·ACK·fencing, Gradle 의존성, DB/API/config 변경0이다.

시작 시 remote main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, PR #205 remote/local HEAD `569ebd3708b6f4c371b31ee4e9baaf680885ea60`가 일치하고 소유 checkout이 clean이었다. git worktree 메타데이터를 읽었고 비소유 worktree를 수정하지 않았다. OS process/Job/Docker probe는 하지 않았다. 다른 active agent는 없었다.

## 실제 연결된 호출 흐름

최종 검증 소스는 `eb9ed4932e637b14f79f98d467a3e3984ec0828f`다. 이후 변경은 문서/README/새 원장뿐이다.

```text
G2 execute(args, started)
  ├─ execution_gate() → BLOCKED/exit4 (현재 실제 진입은 여기서 끝남)
  └─ run_controller(G2ControllerOwner(...)) (연결된 코드, 실제 미실행)
       prepare / setup_job / FRESH_EMPTY snapshot
       owner.new_creation_backend() → 보관된 NativeJobList
       create_suspended(backend, request) → Job List lease
       SUSPENDED snapshot / Resume / POST_RESUME snapshot
       READY → release → exit wait → EXIT_WITH_HANDLE / result binding
       finally: custody / known child cleanup / reference retention
       AFTER_HANDLES(정상 조건일 때만) / Job close 또는 보류
       cleanup metadata → receipt → final deadline / exitCode

동일 run_controller + create_suspended
  └─ 합성 suite에서만 FakeOwner / CreationFake / memory writer를 주입해 실제 함수 실행
```

| 핵심 코드 | 책임/소유권 |
|---|---|
| [execute](https://github.com/taejeongH/render-grid/blob/eb9ed4932e637b14f79f98d467a3e3984ec0828f/scripts/g2_single_helper.py#L426) | gate가 owner 생성·공유 절차보다 먼저 적용. CLI 승인 flag로 해제되지 않음 |
| [G2ControllerOwner](https://github.com/taejeongH/render-grid/blob/eb9ed4932e637b14f79f98d467a3e3984ec0828f/scripts/g2_single_helper.py#L217) | 실제 파일/시간/API 경계. 모든 메서드 첫 부분에 deny_native. constructor도 차단 |
| [run_controller](https://github.com/taejeongH/render-grid/blob/eb9ed4932e637b14f79f98d467a3e3984ec0828f/scripts/g2_controller_contract.py#L41) | native owner와 fake가 공유하는 순서·분기·오류 보존. OS import 없음 |
| [new_creation_backend/custody](https://github.com/taejeongH/render-grid/blob/eb9ed4932e637b14f79f98d467a3e3984ec0828f/scripts/g2_single_helper.py#L268) | factory 호출 전에 backend 참조 저장. 관측된 TRUE+완전한 같은 반환 handles만 cleanup 권한으로 인정 |
| [snapshot acceptance](https://github.com/taejeongH/render-grid/blob/eb9ed4932e637b14f79f98d467a3e3984ec0828f/scripts/g2_controller_contract.py#L7) | class1/3/9 길이·한도·집계·PID·identity·exitTimeValid를 공통 재검사 |
| [reference retention](https://github.com/taejeongH/render-grid/blob/eb9ed4932e637b14f79f98d467a3e3984ec0828f/scripts/g2_single_helper.py#L389) | pending owner/backend를 최대1개 registry에 유지. registry는 안전성 보증이나 watchdog가 아님 |

G1은 조회 정의/고정 ABI/preflight만 재사용한다. G1 execute와 기존 javac→Jupiter runner를 호출하거나 연결하지 않는다. 기존 `check_g2_static.py`는 없어진 legacy call site 가정을 제거하고 현재 공유 경로를 읽도록 갱신했다. 이전 AST17 원장은 그 당시 소스의 근거로 그대로 보존한다.

## 생성·신원·수명 계약

caller는 신규 자기 Job의 생성부터 active1/commit512MiB/CPU1 affinity/KILL_ON_JOB_CLOSE 설정·재조회·마지막 close까지 소유한다. G2 prepare는 지정 Windows build/NTFS, 자기 UUID canonical parent/marker, 자기 Python executable hash, 고정 G1 receipt/summary hash, tool source hash를 확인하도록 연결했다. source commit/clean 여부는 실행 전 외부 read-only preflight가 고정해야 하는 선언이며 G2 내부에서 git/subprocess를 실행하지 않는다.

factory는 JOB_LIST/STARTUPINFOEXW 생성만 담당한다. 실제 constructor·dispatch gate는 유지했고 expected x64 ABI를 이번에 평가하지 않았다. [이전 factory 계약](g2-job-list-creation-contract-159.md)의 aligned attribute buffer와 단일 Job HANDLE 배열 수명을 유지한다. returned process/thread handle과 attribute storage 해제는 별개다. factory의 FALSE·TRUE incomplete·UNKNOWN은 같은 결과로 취급하지 않는다.

신원 확인은 같은 반환 handle에 한정한다. SUSPENDED의 class3 목록이 온전하고 기대 PID일 때만 own handle의 membership/PID/creation/image를 읽는 기존 observer를 사용한다. 이후 snapshot에서 creation/image/wait가 같은지 재검사한다. 모르는 PID를 OpenProcess로 조회하지 않는다. 라이브 GetProcessTimes exitTime은 공개하지 않고 두 wait가 모두 signaled인 경우만 exitTimeValid를 허용한다. 실제 provider/예외/race는 미검증이다.

READY/result는 runId/source/Python SHA/helper SHA/PID/phase 결합을 검사한다. READY에는 isolated/no-site/no-bytecode flag도 요구한다. release는 고정 binding 파일이며 arbitrary command·shell·listener가 없다. handshake/exit wait는 각각≤5초 cooperative이고 native 호출/파일 IO 자체가 반환하지 않으면 hard deadline이 아니다.

## 통합된 ownership / cleanup matrix

| 상태/실패 경계 | 제어·진행 | 정리·증거/한계 |
|---|---|---|
| prepare/setup/빈 snapshot 실패 | factory 생성 전 중단 | 이미 관측된 자기 Job handle만 close. native CreateJob 결과 불명까지 보장하지 않음 |
| Init FALSE 확정/Update 실패/Create FALSE 확정 | Resume/handshake0 | factory의 확정된 attribute 정리 결과를 따른다. 완전 handles가 없으면 child 제어0 |
| Init UNKNOWN/Create UNKNOWN/Delete UNKNOWN | 정상 다음 단계0 | backend/storage/Job 참조 pin. **storage 해제가 불명이면 Job close도 보류**. cleanup pending·nonzero |
| TRUE+incomplete handles | 권한 없는 개별 handle 추측 제어0 | childCleanupRequired 유지. attribute 해제가 확정됐으면 Job close는 가능하지만 child exit 확인으로 표시하지 않음 |
| TRUE+complete handles | 같은 backend의 process/thread lease만 허용 | 신원 snapshot→Resume→정상 protocol. 나중의 로그/metadata 실패와 native 결과 불명을 구분 |
| factory reply 전 Python 중단, backend에 TRUE 관측+complete info가 이미 기록됨 | 제한적으로 동일 반환 handles cleanup 가능 | `last_create` 기록 전 중단/부분 output은 포함하지 않는다. 모든 예외 경계를 해결했다는 뜻이 아님 |
| Resume 예외/count≠1 | 재Resume0, POST_RESUME/READY 진행0 | same handle wait; live이면 자기 handle에 Terminate1회 및≤5초 exit wait |
| class1/3/9/identity/PID2 불명 | 최초 row를 firstAnomaly로 복사한 뒤 원장 write 시도, 이후 정상 진행0 | snapshot write/cleanup 실패가 첫 오류를 덮지 않음. 관측은 비원자적이며 PID2=프로세스2 실행으로 단정하지 않음 |
| READY/marker/runtime flags/release write/exit wait 실패 | release 반복0/새 Create0 | 같은 known child만 정리. helper의 원격 작업 취소나 exit를 추측하지 않음 |
| 정상 exit/result | exit0·exact binding을 각각 검사 | wait와 exit code 확인 후 thread→process handle close 각1회. 마지막 native 사용자 뒤에만 close |
| Terminate/exit wait 실패 | 종료 확인 false | known handles의 close는 각1회 시도하되 parent Job close와 child exit를 분리. cleanup 오류·pin·nonzero |
| thread/process close 실패 | 재close0 | 마지막 반환/close 결과 불명은 성공 취급하지 않음. 참조 유지와 pending 상태 기록 |
| 정상 body+known exit+handles close 완료 | AFTER_HANDLES의 class1/3/9를 딱1회 검사 | total1/active0/terminated0/PID[]/exact limits가 아니면 FAIL. 유리한 상태가 될 때까지 poll하지 않음 |
| attribute storage 해제 확정 | Job close1회 가능 | Job close 성공이 child exit 관측을 대신하지 않음. close 불명/실패면 pin+nonzero |
| pin 실패 | 최초 오류 유지, secondary/cleanup에 추가 | 강한 참조 유지가 확정됐다고 주장하지 않음. 여전히 BLOCKED/미회수 |
| receipt/late deadline 실패 | 최종 nonzero | 먼저 기록된 candidate receipt는 matching successful summary 없이는 authoritative가 아님. 과거 파일을 덮지 않음 |

`RETAINED_OWNERS`는 참조를 잃지 않기 위한 TEST 장치다. interpreter 종료/강제 종료/MemoryError/native hang까지 해결하지 않는다. attribute 수명 불명 때 Job을 닫지 않고 남기는 것은 완전 cleanup이 아니라 **보수적으로 중단한 미회수 상태**다. 이 경로가 해결되지 않은 이상 실제 실행 준비 완료를 선언하지 않는다. public 결과에는 raw handle 주소·image 경로·command line·stack 원문을 남기지 않는다.

## 검증 횟수와 독립 원장

이번 합성 suite는 **총2회, 소스별1회** 실행했다. 같은 실패에 대한 blind rerun은 없었고 두 번째는 첫 PASS 후 정적 검토에서 강화한 Job 수명 조건의 검증이다. 61+63을124개 독립 사례로 합산하지 않는다. 이전 합성48/lifecycle37/Job List37은 이번에 재실행하지 않았다. 이전 Job List test 모듈의 fake 정의만 import해 재사용했고 해당 suite는 실행하지 않았다.

| 원장 | source / 결과 | 이유 |
|---|---|---|
| [첫 실행 fde30c56…](g2-controller-synthetic-fde30c56f1a344bdaea64dbd66dc1fd9-evidence.json) | `774f23ea87e2f2a4d6dc1be541c67fa107bc47ad`, **61/61 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0, AST20/20 | 최초 공유 통합 검증. 이 시점에는 pending attribute에도 Job close를 시도하는 의도 모델이었다 |
| [최종 실행 31ae1daf…](g2-controller-synthetic-31ae1daf523e47979d8837a0e5fa9beb-evidence.json) | `eb9ed4932e637b14f79f98d467a3e3984ec0828f`, **63/63 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0, AST20/20 | attribute 불명 시 Job close 보류, pin 실패·확정 FALSE 정리를 보강. 최종 소스 검증 |

첫 JSON SHA256: `2251d07c04ba3f8e70068d5508af56c8a9f730d7995eb6c9559ed81a292ff462`.
최종 JSON SHA256: **`093f983a70eef8f8134dced55de171bb541f8eea696ede84f4101e7ad54193d8`**.

20개 AST 조건은 suite 안의1개 testcase에서 검사하고 JSON 작성 때 다시 수집한 동일 구조 조건이다. 별도의20 native 테스트나40개의 독립 검사가 아니다. AST 문법 읽기는 IO 모듈을 import하지 않고 수행했다. `collect_checks()`도 소스 text/AST만 읽는다. raw는 testcase별 판정/고정 source/tool byte hash를 담으며, 개별 모델 상태·call trace는 테스트 내부에서 assert한 메모리 자료다. 실물 API trace로 주장하지 않는다.

최종 suite는 정상 공통 경로, factory9개 오류 단계, TRUE/FALSE/incomplete/UNKNOWN, bridge interrupt, attribute retention, Resume/count, snapshot·PID2·membership·birth/image·exitTime·ReturnLength, READY/result binding, release·exit wait, terminate/close/metadata/receipt·late deadline, 최초/secondary/cleanup 보존을 확인했다. 부정 사례의 testcase PASS는 orchestration이 예상대로 FAIL/nonzero/미회수로 끝났다는 뜻이다.

Python -B/3.12.1을 사용했다. [첫 런타임 metadata](g2-controller-synthetic-fde30c56f1a344bdaea64dbd66dc1fd9-runtime.json)와 [최종 런타임 metadata](g2-controller-synthetic-31ae1daf523e47979d8837a0e5fa9beb-runtime.json)는 각각 suite 이후 자기 executable103,192B를 읽은 별도 기록이며 suite 재실행이 아니다. executable SHA256은 `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`, 최종 metadata SHA256은 `0663ec1068d9b2e7e733caf14b760c5fe1def6f32d759ae69307a4ce76111ea2`다. loaded DLL/완전한 runtime 공급망/이전 실행 image 불변성의 입증은 아니다.

## 실제 미검증·예산·다음 gate

실제 G2/G1/WinAPI/Job/helper/Java/JVM/JUnit/Gradle 실행0회다. JUnit17은 여전히 NOT_TESTED다. 실제 ABI·Job membership·Accounting timing·PID2 원인·kernel atomicity·native close/Terminate·5초 종료시간·OS cleanup은 입증하지 않았다. fake peak0/가짜 PID/예산 상수를 실측 CPU/RSS/Job peak로 표현하지 않는다. 소스·원장 파일만 생성했고 fixture/payload0·pycache0, 실물 정리 대상0이다.

미래 경로의 계약은 active1/Job commit512MiB/CPU1, Java128MiB 미사용, 신규 host logical16MiB(raw/staged/final/metadata 포함), payload0, 전체120초 cooperative(정리 reserve20초 포함), handshake5초다. Python controller는 Job 밖이며 이번 순수 검증에서 실제 Job 제한을 집행한 것이 아니다. write는 조용한 truncation 대신 예산 초과에서 중단하도록 기존 G2Artifacts에 연결했다. peak logical bytes는 receipt 이전 관측값이고 receipt 자체는 write 시 예산에 다시 합산한다. 물리 allocation 센서는 없다.

실행을 검토하려면 native API 반환 불명·partially initialized list·Job close 보류·registry 유지 실패·creator 종료 때 허용할 수 있는 수명 계약을 먼저 리뷰해야 한다. 코드 통합이나 합성 PASS가 그 위험 수용을 대신하지 않는다. G2 entrypoint/owner constructor/API dispatch/NativeJobList constructor와 dispatch의 BLOCKED는 그대로다. native hang에 hard timeout 보장이 없고 watchdog/Job 밖 child/한도 증액/재생성 우회도 없다. 이번에는 어떤 경우에도 실제 실행 승인이 없으며 G1 위험 수용을 승계하지 않는다.

G1 run `3e42d8…`, PID2 FAIL `75af3d…`, 합성48, lifecycle37, Job List37 및 기존 raw/receipt/summary는 불변이다. A full SHA/B 비권고/C1 HOLD/#157·#159 OPEN/D2 미착수, Draft #205 리뷰 대기를 유지한다. 자동 ready/merge/issue close/실제 G2/후속 gate는 진행하지 않는다.
