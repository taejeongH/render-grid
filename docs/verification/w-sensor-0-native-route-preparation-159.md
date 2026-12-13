# W-SENSOR-0 차단된 native binder 후보의 최소 코드 연결 (#205)

기준 HEAD `5ea7d56eff21bb3da0a70b7cd527063cfbdfbfa9`. 실행 source는 먼저 `83996fed40d5a2388e1276b0614de57b5de6d278`로 커밋하고 clean을 확인했다. 이후 커밋은 신규 raw/evidence/이 보고서만 추가한다. 실제 native 실행을 허가한 변경은 아니다.

## 최소 변경: 기존 코드1파일+직접 테스트1파일

`controller_self_windows.py`만 코드 수정했다. 관측 변환·기존 G2/owner/runner/collector·제품/config는 수정하지 않았다. `test_w_sensor0_native_route.py`는 기존 provenance35 파일의 Fake/context 정의만 재사용한다. 새로운 Mock 모델/launcher/service/Job/실행 프레임워크는 없다.

| 함수/연결 | 준비한 후보 코드 | 현재 실행 가능성 |
|---|---|---|
| `bind_windows(...)` | context/expected context·동일 clock·budget clock·writer·now를 명시 keyword로 전달받는다. 준비 검증 뒤 기존 ABI/5export binding 후보를 거쳐 native owner factory에 같은 참조를 넘긴다. | 첫 실행문46행이 항상 `raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')`. ctypes import50행/WinDLL63행과 이하 후보는 미도달이다. |
| `SensorInvocation._from_native(...)` | 같은 context/clock/writer를 확인하고 native 관측 mode의 내부 collector/owner를 구성하는 미실행 후보를 연결했다. fake constructor를 호출하거나 fake 결과를 native로 재분류하지 않는다. | 첫 실행문180행도 같은 무조건 raise다. 인자/환경/스위치/private arg로 활성화하지 않는다. |
| 공통 `collect_baseline/collect` | public Mock constructor는 FAKE_BINDING을 고정한다. 미도달 native factory는 OS_REPORTED_UNATTESTED를 고정하도록 하여 기존3+7collector·api_value 검증을 재사용한다. | 현재 정상적으로 생성 가능한 owner는 Mock뿐이다. native owner/수집은 NOT_TESTED다. |
| 기존 `capture/record_partial` | native 후보도 향후 같은 ticket/view·one-shot·baseline PID/start·run/source receipt 및 firstFailure 경계를 거치도록 연결했다. binder 본문이 owner 반환까지 실제 도달했을 때만 내부 binder-call 관측 표시를 붙이는 후보를 둔다. | 현재 native 표시는 false다. 표시는 OS attestation이나 API 실행 proof가 아니다. nativeExecutionProven/apiExecutionVerified/sourceAttested/runtimeImageAttested는 여전히 false다. |

field와 signature 선언은 기존 FILETIME_FIELDS/MEMORY_FIELDS/SIGNATURES/static_abi를 재사용한다. 자기 pseudo handle은 borrowed/no-close다. 타 PID/OpenProcess/terminate/snapshot/Job·새 thread는 없다. GetProcessTimes FILETIME·CPU100ns→ns overflow, memory PrivateUsage/WorkingSetSize, BOOL/lastError·partial 변환은 기존 순수 경계를 그대로 쓴다. threadCount unsupported·complete=false/NOT_ADMITTED를 유지한다.

Python private attribute를 악의적으로 바꾸는 공격까지 이 내부 경계가 막는 것은 아니다. source/runtime 자체가 바뀌지 않았다는 전제에서 도달 불가를 검토했다. fake table에 임의 위험 코드를 주입해도 안전하다는 포괄 보증은 하지 않는다. 이번 실제 import/call closure의 fixture는 메모리 값과 예외만 주입하며 native binder를 호출하지 않는다.

## 순서와 남는 활성화 gate

향후 별도 승인 후의 후보 순서는 **고정 source/runtime/owner·budget admission → binder 준비 검증 → ABI/DLL/export binding → native owner 반환 → 명시 baseline3 → 단일 sample7 → 기존 opaque ticket 검증 → run/source에 결합한 record_partial**이다. 현재는 첫 두 native 경계에서 항상 멈춘다. 새 자동 CLI/수집기나 외부 process를 만들지 않았다.

현재 승인을 실행 허가로 바꾸는 설정은 없다. 실제 활성화에는 최소 **bind_windows의 첫 무조건 차단과 _from_native의 첫 무조건 차단, 두 source 지점**을 함께 별도 코드 리뷰/명시 실행 승인으로 다뤄야 한다. 단순히 raise 두 줄을 삭제하면 안전 검증이 끝난다는 뜻이 아니다. 조건이 충족되지 않으면 그대로 둔다.

그 전 필수조건은 exact Windows11 x64/Python3.12.1 image/build·실제 ctypes ABI/offset·loaded DLL 경로/출처 검토, 자기 principal/parent·outer Job/own root/operator·receipt 인수, 공통 clock과 남은normal100+cleanup20·freshness30/5초handshake·global file/read16MiB의 admission이다. binder 자체의 DLL/export 실패가 owner 반환 전 발생할 때도 승인된 caller가 partial raw/최초 원인을 보존하는 계획이 필요하다. 후보 코드 연결과 Mock 성공으로 그 실패 회수/receipt까지 실증했다고 주장하지 않는다.

관리256MiB/PJ-256·768MiB·관리 hard cap은 미채택이다. 새 Python process의 import/DLL·CPU/commit/handle/file 비용은 별도 측정 비용이다. workload Job active1/512MiB/CPU1이 이 관리 process에 집행된다고 하지 않는다. native hang/OOM/creator death에서120초 hard-stop·완전 회수·영수증 필달을 보장하지 않는다. 독립 G2 preflight/S5와 self-only sensor 조건은 별개이며 센서로 그 신뢰를 순환 생성하지 않는다.

## 정적 안전성 검토와 승인 검토 이력

실행 전 source 전체의 직접 import/call closure를 읽었다. 신규 test는 builtin sys·센서 모듈·기존35 파일의 fixture 정의만 import한다. 그 파일의 `if __name__ == '__main__'`는 들어가지 않으므로 과거35 suite는 NOT_RUN이다. 관측 파일은 import0이며 ctypes/WinDLL은 무조건 raise 뒤에만 있다. 테스트에서 두 native 함수를 호출하지 않고 code constant/keyword signature와 sys.modules의 native import 부재를 확인한다. 정적 ABI 계산도 Windows runtime layout proof가 아니다. 별도 AST suite0이다.

최초 git commit 요청은 자동 승인 검토에서 native owner 경계가 열릴 가능성을 이유로 거부됐다. 우회하지 않고 source-only로 두 함수 첫 실행문46/180행이 각각 무조건 raise인 것을 재대조했다. ctypes/DLL/owner 본문이 그 뒤 미도달이라는 근거와 사용자 승인 범위를 제출한 재검토에서 같은 커밋이 허용됐다. gate/권한을 완화하지 않았으며 이 이력은 test 실패나 native 실행으로 재분류하지 않는다.

## 정확한 단일 검증 결과

- runId `54a136f12f15453e8776a4e1b8e4927e`
- source `83996fed40d5a2388e1276b0614de57b5de6d278`
- 명령 `python -B -S -E scripts/test_w_sensor0_native_route.py`
- **suite1/retry0/CASE12/PASS12/FAIL0/ERROR0/SKIP0/NOT_RUN0**, exit0, PASS_SYNTHETIC_ONLY.
- elapsed0.043246초는 Python 시작·출력 포착을 포함한 외부 Stopwatch 값이다. 실제 OS CPU/RSS/commit·센서 자원 비용은 NO_SENSOR/NOT_TESTED다.
- 검증 범위: Mock mode/binder 표시false·공유3+7collector·allowlist/borrowed handle·baseline 실패 후 중단·API→clock→writer 우선순위·ticket replay·native 표시 위조 거부·run/source receipt·unsupported/cap/proof 유지·두 gate signature·정적 ABI·native import 부재.

[raw](w-sensor-0-native-route-54a136f12f15453e8776a4e1b8e4927e-raw.txt) SHA256 `779aade32893df6be54e71fa373f757ca1fdcd8999f2191032684c484b61a757`.
[evidence](w-sensor-0-native-route-54a136f12f15453e8776a4e1b8e4927e-evidence.json) SHA256 `fd8dbf540d19c8c1b0a335b8c641571cde23666ddbbe23fd2fbd7ee9b0f02ba5`.

신규 테스트의 fixture 재사용은 과거35/49/62/43/76/186/292 PASS의 승계가 아니다. 모든 과거 suite는 이번 source에서 NOT_RUN이다. 기존 원장32/raw artifact·보고서16/tool11/source5와 최근35 raw/evidence/report, 관측 파일·기존 fixture byte hash를 대조/보존했다. 과거 usageLimitExceeded failed와 별도 복구 completed도 유지한다.

실제 native 후보 본문/bind/DLL/WinAPI·OS self 실측·G1/G2/Job/helper/PS/Git collector/JVM/JUnit/Gradle/Blender/server/worker/network·설치/서비스/ACL0. 허용된 pure Python test process1회만 실행했다. 새 fixture/helper/Job/thread0이며 raw/evidence 외 정리할 임시 자원은 없다. sensor native bind·G2 owner/entrypoint/native adapter 및 collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합 유지. 정책 채택/ready/merge/close/후속 자동 착수 없음.