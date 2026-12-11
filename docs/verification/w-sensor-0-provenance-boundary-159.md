# W-SENSOR-0 invocation 소유권과 provenance 기록 결합 (#205)

기준 PR HEAD `2e5404fee3bf93d5fa03c74e3a7c165696cd7b0f`. 실행 source는 먼저 `0dfa4bf5983a34d6d3ab216d75a526b27ade91ee`로 커밋하고 clean을 확인했다. 이후 커밋은 새 raw/evidence/보고서만 추가한다. 기존49/62/43/76/186/292는 이번 source에서 NOT_RUN이며 PASS로 승계하지 않는다.

## 최소 diff와 구조적 거부

| 파일 | 변경 |
|---|---|
| `controller_self_windows.py` | 명시 fake gate의 `SensorInvocation`이 context와 주입 API/clock/writer를 한 번 묶는다. capture가 내부 baseline/raw 복사본과 opaque ticket·발급 진단 view를 보유한다. record는 같은 owner ticket·그 view 객체·타입까지 같은 내부 snapshot·미소비 상태·fresh context를 확인한 후에만 내부 복사본으로 변환/기록한다. |
| 같은 파일의 native 후보 | `bind_windows()` 첫 실행문은 여전히 무조건 raise다. 미도달 반환 후보도 raw API dictionary 대신 `_from_native(table)` 경계로 연결했지만 **그 경계 역시 항상 raise**다. 현재 native owner는 발급될 수 없고 어느 인자/환경/state나 Mock callback도 승인된 코드 경로에서 ctypes/DLL에 도달시키지 않는다. |
| `controller_os_observation.py` | `same_record`가 bool/int처럼 값만 같은 타입 변조도 거부한다. legacy/partial writer 모두 apiExecutionVerified/sourceAttested 등의 성공 표기를 거부한다. optional receipt_binding은 내부 runId/sourceCommit과 row context·writer 응답을 대조하며, 잘못된 binding은 writer 호출 전에 거부한다. |
| `test_w_sensor0_provenance.py` | 위 변경에 직접 대응하는35개 custom pure Mock/정적 경계 사례. 이전 subset이나 G2/collector를 import하지 않는다. |

새 provenance 시스템·서비스·launcher·정책을 추가한 것이 아니다. 내부 owner의 한정 수명은 capture1회/record1회다. baseline 실패 뒤 window를 시작하지 않는다. 정상 Mock에서만 기존3+7 direct API callback 후보를 수행한다. phase/시효가 잘못되면 callback 전에 거부한다. 자기 pseudo handle은 borrowed/no-close, source/run/clock 및 API 변환 계약은 재사용한다. 실제 WinAPI callback은 주입하지 않았다.

다른 owner의 ticket, dictionary로 흉내 낸 ticket, 복사/직렬화 후 재구성한 view, 같은 byte라도 과거 invocation이 발급한 view, mode/source/raw/성공 flag 변조, ticket 재사용은 거부한다. 단순 origin 문자열로 native 실행을 증명하지 않는다. summary는 복사본이므로 caller의 사후 수정이 내부 receipt나 증거가 되지 않는다. 원본 opaque ticket은 공개 JSON에 직렬화하지 않는다.

## 보증 범위: 소프트웨어 결합과 OS attestation은 다르다

이 ticket/view 경계는 **협조적인 Python 모듈 사이의 혼입·재사용 방지**다. private attribute·registry를 reflection/monkeypatch로 바꾸거나 interpreter를 장악한 공격자에 대한 비위조성을 보증하지 않는다. byte가 동일한 데이터의 과거 이력을 암호학적으로 판별하는 장치도 아니다. 새 invocation이 수집한 내부 복사본을 사용하고, 다른 발급 객체를 거부하는 제한된 근거다. caller 제공 expected context도 외부 신뢰 admission을 대신하지 않는다.

현재 생성 가능한 owner는 MOCK_ONLY다. 내부 invocationBinding의 ownerScoped는 그 소프트웨어 결합만 나타낸다. nativeBinderInvoked/nativeExecutionProven/apiExecutionVerified/sourceAttested/runtimeImageAttested는 모두 false다. fake/native origin 표기를 바꿔 true가 되거나 complete/PASS admission이 되지 않는다. threadCount·global file reservation·metadata-read 계측은 여전히 unsupported, complete=false/NOT_ADMITTED다.

향후 실제 binder invocation이 성공하더라도 별도 owner mint를 허가하려면 exact runtime/DLL·ABI·자기 identity·허용 API/오류/raw receipt의 연결과 사용자 실행 승인이 먼저 필요하다. 현재 `_from_native`는 이를 구현 완료했다고 주장하지 않고 차단한다. OS execution proof와 서명된/attested provenance도 별개다. 이 변경은 G2/collector 안전의 독립 신뢰 근거가 아니다.

## 오류·receipt

canonical row에는 내부 context의 runId/sourceCommit을 넣고 writer 응답도 같은 binding을 요구한다. 원시 API return/lastError·baseline/window·partial 오류는 그 invocation의 내부 raw에 묶인다. 실제 raw bytes SHA/파일 쓰기·flush/fsync는 수행하지 않는다. fake writer의 short write·fsync None·잘못된 run/source 응답은 실패한다. 수락되더라도 durabilityProven/reservationVerified/globalBudgetVerified=false다.

API 첫 오류 뒤 clock·변환·writer·cleanup 오류는 secondary다. capture의 사전 guard 오류는 예외로 전파하며 새 API를 시작하지 않는다. record의 거부는 첫 오류로 보존하고 해당 발급 ticket을 재시도해서 성공으로 바꾸지 않는다. 확인되지 않은 PID/handle 재open/terminate·소유권 추정은 없다. persistent OOM/native hang/creator death에서 반드시 record를 만들거나120초 안에 완전 회수한다고 보장하지 않는다.

workload Job active1/commit512MiB/CPU1, normal100+cleanup20 cooperative, handshake5, freshness30, logical16MiB/explicit read16MiB는 불변이다. 관리 hard cap/PJ-256/768MiB·S5·독립 preflight는 채택/해결하지 않았다.

## 단일 검증과 import 경계

실행 전 소스 전체의 직접 import/call closure를 수동·텍스트로 검토했다. test는 builtin sys·새로 연결한 로컬2파일만, adapter는 순수 관측 파일만, 관측 파일은 import0이다. ctypes/WinDLL은 무조건 raise 뒤에만 존재한다. 테스트는 binder나 native mint를 호출하지 않고 code constant/무인자 signature와 sys.modules의 ctypes/psutil/subprocess/G1/G2 부재를 확인했다. 별도 AST suite0이다. 악의적 Python 변조까지 막는 증명은 아니다.

- runId `2cbd1e6607d24b11a64eea8a8d6125da`
- 실행 source `0dfa4bf5983a34d6d3ab216d75a526b27ade91ee`
- 명령 `python -B -S -E scripts/test_w_sensor0_provenance.py`
- **suite1/retry0/CASE35/PASS35/FAIL0/ERROR0/SKIP0/NOT_RUN0**, exit0, PASS_SYNTHETIC_ONLY.
- elapsed0.0511821초는 Python 시작·출력 포착을 포함한 외부 Stopwatch 값이다. 실제 센서 CPU/RSS/commit·Windows ABI/loaded DLL·관리 cap은 NO_SENSOR/NOT_TESTED다.

owner/ticket/view 혼입·동일 byte old raw replay·mode/raw/source/bool-int/성공 flag 변조·record/capture 재시도·시효/epoch·baseline 실패 후 중단·borrowed handle allowlist·first API→clock→writer→cleanup·short/fsync/receipt run/source 불일치·legacy flag 승격·import 부재를 직접 검증했다. cleanup 오류는 fake journal 주입이며 실제 OS cleanup을 검증하지 않았다.

[raw](w-sensor-0-provenance-2cbd1e6607d24b11a64eea8a8d6125da-raw.txt) SHA256 `676857fe51c6b8dfa06b55b50d5c1eba6f5779176ba74d2116b93ada01d4ec1f`.
[evidence](w-sensor-0-provenance-2cbd1e6607d24b11a64eea8a8d6125da-evidence.json) SHA256 `8a56d68ae243c9b9159cf9f012a486ed1b91d99fe88d62c1061db733d5418b72`.
실행 tool·Python image SHA와 import 검토·raw byte 수는 원장에 기록했다. -B/-S/-E를 사용하고 새로운 bytecode/cache를 만들지 않았다.

## 보존·차단과 다음 실행 전 조건

기존 원장32/raw artifact·보고서16/tool11/reviewed source5를 사전·완료 대조했다. 이전 binder 준비 보고서,49 raw/evidence 및 변경 금지43/62/49 테스트 byte hash도 대조한다. G1/PID2/과거 FAIL/PASS와 usageLimitExceeded failed·별도 복구 completed는 소급 수정하지 않았다. 이번 code diff는 허용한 TEST-only2파일+신규 직접테스트1파일뿐이고 기존 G2 owner/controller/runner/native factory/Job List/collector/제품/DB/API/Gradle/config 변경0이다.

실제 binder/DLL/WinAPI/자기센서/Job/helper/G1/G2/PS/Git collector/OS process 실험/JVM/JUnit/Gradle/Blender/server/worker/network·설치/service/ACL0. 승인된 pure Python test process1회만 실행했다. 새로운 fixture/helper/Job/thread0이고 정리할 임시 테스트 자원은 없다. raw/evidence는 보존한다.

첫 제한 실측 전에는 native 경계 변경의 별도 리뷰/실행 승인, exact source/runtime/ABI/DLL·principal/owner/outer Job, 자기 identity와 공통 clock·예산/partial receipt 인수, S5/독립 source 증거 및 native UNKNOWN/hang/OOM/creator death 잔여 위험 처분이 필요하다. 단순 software ticket으로 이를 대체하지 않는다. sensor/G2 owner/native/entrypoint 및 collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합 유지. 자동 실행/정책 채택/ready/merge/close/다음 작업 없음.