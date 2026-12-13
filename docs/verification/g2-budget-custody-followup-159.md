# G2 R1 시간 예산 / R5 초기 확정 custody 보완

## 결론과 범위

PR #205의 **TEST-only cooperative 시간 계약과 cleanup lease를 보완했다.** 정상 checkpoint가100초 이상을 관측하면 새로운 정상 작업/Create를 거부한다. Delete와 확정 소유 자원의 cleanup-only 작업은 시간 만료만으로 차단하지 않고, 초과/clock 불명은 최종 FAIL/nonzero로 남긴다.

R5는 본문에서 확인한 동일 backend·반환 process/thread/PID 묶음을 내부 frozen lease로 보관한다. finally 재조회만 예외로 실패해도 같은 lease가 여전히 현재 것임을 확인하면 정리에만 사용한다. 조회 오류를 숨기거나 run을 PASS로 복구하지 않는다. 최초 UNKNOWN/FALSE/incomplete/미확정 custody는 finally에서 새 권한으로 승격하지 않는다.

**G2 실행은 계속 BLOCKED/NO-GO**다. 실제 G2/native/helper 모듈 import와 WinAPI/Job/helper 프로세스/G1/JVM/JUnit/Gradle 실행0회다. native 반환 불명·creator 사망·hang·지속 OOM·Kernel handle 유효성의 P1 보증은 미해결이다. 제품 Worker/SourceSession/View/Capability/opener/Path·SHA·ACK·fencing/Gradle deps/DB/API/config 변경0이다.

시작 시 remote main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, remote/local HEAD `1afbbe3c5bb6313f6842b036e001b98649693c50`가 일치했고 checkout이 clean이었다. 다른 worktree/process/Job을 조작하지 않았고 새 chat/PR을 만들지 않았다.

## 변경 파일과 연결

| 파일/함수 | 보완 |
|---|---|
| `g2_safety_contract.py:CooperativeBudget` | OS import 없는 started+주입 clock 기준 정상100/cleanup120 판정. 최초 초과/clock 오류와 bounded counters를 기록 |
| `g2_safety_contract.py:guarded_native` | 정상 dispatch 직전 차단과 반환 직후 관측. cleanup-only는 전후 관측하되 만료가 정리를 가로막지 않음 |
| `g2_safety_contract.py:CustodyLease` | 내부 frozen backend 참조/process/thread/PID. 값 범위 검사는 Kernel handle 유효성 검증이 아님 |
| `g2_job_list_contract.py:create_suspended` | budget 필수 인자. 모든 factory phase 전후 checkpoint와 예외 후 관측, Delete/release는 cleanup-only |
| `g2_job_list_native.py:invoke/query_class9/precheck/__init__` | 동일 budget을 필수 전달. native constructor/dispatch gate는 그대로. class9도 공통 guarded call 사용 |
| `g2_controller_contract.py:run_controller` | 정상 owner phase 전후 판정, finally cleanup 전후 관측, 최초 lease 봉인과 엄격 재사용, 공개 JSON에서 private lease 제외 |
| `g2_single_helper.py:G2ControllerOwner/G2Api` | 같은 started/monotonic budget을 factory까지 전달. cached 값으로 cleanup하고 직전 backend/값/close-attempt를 재검사 |
| Python fake/AST 도구 | 새 필수 budget·private lease interface로 이식. runtime feature flag나 production fallback 추가 없음 |

최종 실행 source는 **`96d0492ce7aed949336ec9d2a77bfbee91f4e664`**다. 최초 검증 source `2396c766ba3c4c8bbe24543f737d8eb9b3da8f79`의176개 PASS 뒤 정적 검토에서 반환 데이터 검증 실패를 조회 불능과 더 엄격히 분리했다. 최종 source 이후 변경은 보고서/README/새 원장뿐이다.

## R1: 전후 검사와 ownership 기록의 순서

| 경계 | 처리와 만료 결과 |
|---|---|
| factory PRECHECK, size query, allocate, Initialize, Update, Create, membership | 전후 정상 checkpoint. 99.99는 허용,100/100.01/101 관측은 거부. 예외 반환에서도 사후 시간 관측을 남김 |
| native constructor/precheck/class9/dispatch | 생성자·사전검사와 dispatch 직전 판정. BOOL/error/반환 정보를 얻은 뒤 사후 clock을 관측. 다음 정상 dispatch는 sticky 만료 상태에서도 거부 |
| 반환 후 정상 기한 만료 | native BOOL/initialized/handle receipt를 먼저 보존하고 factory의 post-check가 FAIL로 중단. 실제로 반환한 TRUE를 시간 오류 때문에 FALSE로 바꾸지 않음 |
| Create 직전 dispatch guard 만료 | callback이 실행되지 않았다는 제한된 증거로 `NOT_DISPATCHED_BUDGET`. native UNKNOWN으로 부풀려 불필요하게 attribute cleanup을 막지 않음 |
| Python/native 중단으로 Create 결과 자체가 불명 | 기존 UNKNOWN 유지. 위 budget-before-dispatch 증거와 혼동하지 않음. 추측 cleanup/재Create0 |
| Delete·storage release | cleanup-only.120초 이상/clock 오류여도1회 시도. 초과/불명은 별도 기록하고 최종 nonzero. VOID Delete를 BOOL로 해석하지 않음 |
| 확정 child wait/Terminate/CloseHandle/Job close | cleanup-only 전후 관측. 같은 own lease의 operation만1회. time 초과가 자체 누수를 만드는 별도 차단으로 작동하지 않음 |
| cleanup exit poll | 최대5초 및 started+120 기준으로 추가 poll을 중단. 늦게 이미 signaled를 관측했다면 exit 사실은 보존하되 budget 초과로 최종 FAIL |
| receipt | cleanup 결과 이후 시도. 기존 host16MiB·파일 write/deadline 정책을 유지하므로 늦으면 raw 미기록/미확정 가능. matching successful summary 없는 candidate receipt는 authoritative 아님 |

`guarded_native()`의 사후 관측은 **곧바로 throw하지 않는다.** 반환 직후 throw해서 caller가 initialized/handle ownership을 기록하기 전에 잃어버리는 일을 피하기 위해서다. factory는 반환 상태를 기록한 뒤 post-check로 중단한다. 다음 native 정상 호출의 pre-check도 만료를 거부한다. LastError는 native 반환 직후 clock 관측보다 먼저 읽는다.

cleanup sampler는 만료/clock 예외를 표시하고 필수 정리를 계속한다. 이는120초를 넘겨도 성공해도 된다는 정책이 아니다. `cleanupExpired`/`clockErrors`가 있으면 최종 FAIL이고, 추가 process/watchdog/한도 확대로 우회하지 않는다. **cooperative sampler와 C 진입 사이의 스케줄링 간극을 원자적으로 봉쇄하는 hard real-time 보증도 아니다.** native가 반환하지 않으면 post-check/finally 자체가 실행되지 않을 수 있다. 이 한계 때문에 실제 gate는 잠겨 있다.

### 기존101초 반례 재확인

이전 원장에서는 fake clock이 Update 뒤101초가 되어도 Create가 실행됐다. 새 원장의 `r1Witness`는 `factoryAcceptedExpiredFakeClock=false`, `fakeElapsedAtCreate=null`, `nativeDispatchHasDeadlineGuard=true`다. Update 사후 검사에서 멈춰 Create0이다. 실제101초 대기나 WinAPI 실행을 의미하지 않는다. 과거 반례 원장과 판정은 수정하지 않았다.

## R5: cache는 cleanup 권한의 확장이 아니다

초기 cache는 factory가 **SUCCESS_RETURN_OBSERVED + confirmedHandleCustody**를 반환한 뒤 본문의 custody가 TRUE와 완전한 private lease를 검증할 때만 생긴다. factory의 후속 Delete/budget 실패가 있어도 생성 반환 자체가 확정된 경우, 새 정상 작업 대신 cleanup을 위한 초기 metadata 확인은 할 수 있다. UNKNOWN receipt를 finally의 성공처럼 보이는 값으로 뒤집지 않는다.

| 상황 | 결과 |
|---|---|
| 초기 확정 lease, finally 재조회도 같음 | 동일 backend와 handle/PID 값, 아직 close-attempt가 없는 lease만 cleanup에 사용 |
| 초기 확정 lease, finally 재조회만 예외 | `lease_current`의 독립 로컬 확인이 TRUE이면 cached 값 사용. 조회 오류는 최초/secondary에 남아 최종 FAIL. cleanup 성공과 전체 PASS를 분리 |
| finally가 값을 반환했지만 wrong backend proof/malformed custody | 조회 자체의 불능과 구별한다. cache fallback 거부. actual owner가 여전히 같아 보여도 명시적 검증 오류를 가리지 않음 |
| 최초 custody 실패/false 후 finally TRUE | cache 없음. 새 권한을 만들지 않고 child handle 제어0, 미회수/nonzero |
| 최초 factory UNKNOWN/FALSE/incomplete 후 finally TRUE처럼 보임 | cache 발급0. PID/info/조작된 callback만으로 권한 승격0 |
| backend·process/thread/PID 변경, 이전 close-attempt | cache 불일치/무효. 추측 제어·double close0, FAIL·미회수 보존 |
| cached Terminate/Close 실패 | 자기 lease에서 각1회 시도, 나머지 정리는 가능한 범위에서 계속. 최초 오류 보존. Job close를 child exit로 대체하지 않음 |

실제 cleanup 메서드는 mutable `backend.info`를 다시 골라 쓰지 않고 **cache의 scalar handle 값**을 사용한다. 사용 직전 backend 참조/현재 반환값 묶음을 확인하고, role별 close/terminate attempt를 기록해 중복 호출을 거부한다. lease는 공개 JSON에 넣지 않으며 원장에는 boolean/고정 상태/PID 등 안전 투영만 남긴다.

이것은 단일 관리 owner의 로컬 수명 계약이다. 외부 CloseHandle·Kernel handle 재사용/ABA·unsafe Python mutation·다른 권한 주체에 대한 절대 보장이 아니며 handle range 검사도 Windows 권한 검증이 아니다. cold restart/worker recovery/receipt/auth와 연결하지 않았다. C1/제품 활성화는 HOLD다.

## 검증과 기존 회귀의 의미

순수 suite는 **총2회, 소스별1회**, 같은 소스 재실행0이다. fail-fast runner를 사용했다. 실패 후 blind retry가 아니라 최초 PASS 뒤 정적 검토에서 R5 반환 데이터 불일치 거부를 강화한 별도 소스 검증이다. 두 원장은 서로 덮어쓰지 않는다.

| 실행 | source / 결과 |
|---|---|
| `4945c727ccce4e5f9049828b89d91025` | `2396c766ba3c4c8bbe24543f737d8eb9b3da8f79`, **176/176 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0, AST24/24 |
| `24ecfe45f91b420e940b0a9f611e6ba0` | `96d0492ce7aed949336ec9d2a77bfbee91f4e664`, **178/178 PASS_SYNTHETIC_ONLY**, failures0/errors0/skipped0/exit0, AST24/24 |

176+178을354개의 독립 사례로 합산하지 않는다. 아래는 최종178의 구성이다.

| 구성 | testcase 수/조건 |
|---|---|
| 기존68 회귀 | 새 필수 budget/lease interface로 이식. 이 중 과거 UNKNOWN factory receipt가 finally flag로 cleanup 권한을 얻던1개 사례는 이번 명시 지시에 따라 승격 거부로 강화. 과거 원장의 PASS를 소급 재분류하지 않음 |
| R1 추가96 | factory7phase×전후×4시간=56, Create/class9 dispatch2×전후×4시간=16, Delete/release2×전후×4시간=16, controller/clock/반례 등8 |
| R5 추가14 | 마지막 조회만 실패, 최초 실패/false→나중 TRUE, factory FALSE/incomplete/UNKNOWN 위조 승격 거부3, backend/handle 변경, prior-close, Terminate/Close 실패, frozen identity, 반환 proof/malformed 불일치 거부2 |
| AST24조건 | 위 suite의 구조 testcase에 포함. native24회 또는 별도24개 safety 실행이 아님 |

시간 fixture는99.99/100/100.01/101, cleanup은119.99/120/120.01/121을 사용했다. 만료 후 Delete/storage release/known child close가 시도됐고 최종 nonzero가 되는지 확인했다. 모든 시간은 fake clock이며 실제 Windows 지연 측정이 아니다. 실제 WinAPI/Job/G2/helper/G1/JVM/JUnit/Gradle은0회이고 G2/native/helper module import0이다. Python controller와 pure dataclass/AST/fake만 실행했다.

[첫 독립 원장](g2-budget-custody-4945c727ccce4e5f9049828b89d91025-evidence.json) SHA256은 `1ca12a197ce0b732adba7137a22a5dd88e9f9bbbe0ec2aff590fa4886952af19`다. [최종 독립 원장](g2-budget-custody-24ecfe45f91b420e940b0a9f611e6ba0-evidence.json) SHA256은 **`20faad607d26fc43ca26aada02c20f2ab66d91966c35082994b22dcddf348f18`**다. testcase별 결과·source/tool hashes·Python3.12.1·interpreter executable SHA256 `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`·R1 재확인 자료를 보존했다. executable hash는 전체 loaded runtime 공급망 보장이 아니다. private 경로/command/stack/raw handle은 공개하지 않았다.

## 여전히 남는 blocker와 정리

R1의 checkpoint 누락과 R5의 마지막 로컬 재조회 실패로 인한 cleanup 누락은 **구현·순수 계약 범위에서 보완**했다. native 동등성/ABI/절대적인 자원 회수를 입증한 것은 아니다. UNKNOWN native 반환, creator 사망, native hang, 지속 OOM, attribute/Job pin 실패와 미회수의 P1은 여전히 남는다. 실제 API 검증/다른 실행 승인을 이 결과에서 추론하지 않는다.

active1/Job512MiB/CPU1, controller Job 밖, Java128MiB 미사용, host logical16MiB, payload0,120초 cooperative(정리20초 포함), handshake5초 예산을 증액하지 않았다. 순수 검증에서 실제 Job 제한을 집행/측정한 것은 아니다. 새 소스/JSON만 생성했고 실제 cleanup 대상 process/Job/fixture0, pycache0이다. 기존 G1/PID2 FAIL/합성48·37·37·63·68 원장은 그대로다.

제품 코드/기본값/검증 횟수/DB/API/config/Gradle 의존성 변경0, A full SHA/B 비권고/C1 HOLD, #157/#159 OPEN, D2 미착수다. G2 entrypoint/owner/Native adapter/dispatch의 BLOCKED는 해제하지 않았다. PR #205 Draft·미병합 리뷰 대기이며 ready/merge/이슈 종료/실제 G2/후속 gate 자동 진행은 없다.
