# W-SENSOR-0 비활성 binder 준비 경계와 단일 Mock 검증 (#205)

기준 HEAD `c6e28b594081486529f9ac061dba6f52687d8044`. 실행 source를 먼저 `a4a4e33832bebf5eb2a7118bfee808e925a3ca7a`로 커밋하고 clean을 확인했다. 실행 뒤 커밋은 보고서/raw/원장만 추가하므로 최종 PR HEAD와 실행 source를 구분한다.

## 가장 작은 변경 세 지점

| 파일 | 변경 전 → 변경 후 |
|---|---|
| `controller_self_windows.py` | fake7phase 수집만 있던 경계에 `collect_baseline()`의 명시 fake3call과 `prepare_w_sensor0()`를 추가했다. 준비 함수는 source/run/runtime hash 문자열·clock context·동일 callback identity·정적 ABI를 대조하고 BLOCKED 계획만 반환한다. clock/API/binder를 호출하지 않는다. FILETIME/MEMORY 필드와5종 signature 선언을 정적 검토와 미도달 ctypes 후보가 공유한다. |
| `controller_os_observation.py` | 기존 `observation()`은 FAKE_BINDING만 받는 의미를 유지했다. 새 `prepared_observation()`은 baseline PID/creation/self pseudo와 관측 전후를 비교하고 OS_REPORTED_UNATTESTED 선언도 표현한다. `validate_context/seconds_ns`는 epoch/source/freshness 분리, `record_partial()`은 주입 fake writer의 구조화된 수락/byte/flush/fsync 주장을 검증한다. |
| `test_w_sensor0_preparation.py` | 위 변경에 직접 대응하는49개 custom pure testcase다. 기존62/43 테스트를 import하거나 실행하지 않는다. 새 launcher/모델 실행기·owner 상태·G2 연결은 없다. |

**bind_windows 첫 실행문은 여전히 무조건 `raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')`다.** ctypes import/WinDLL/API lookup은 그 뒤 미도달 코드뿐이다. 인자나 환경 변수로 gate를 열 수 없다. 준비 함수가 반환하는10call 후보(3baseline+7sample)는 미승인 실행 계획이며 자동 실행되지 않는다. 실제 API를 호출할 수 있게 만든 것이 아니다.

## 준비·관측 계약

- baseline과 sample은 caller가 명시 fake table을 주입하고 각각 호출할 때만 동작한다. baseline의 PID+creation FILETIME·반환 self pseudo와 sample을 대조한다. self handle은 borrowed/no-close이며 OpenProcess/duplicate/terminate 경로를 추가하지 않았다. baseline 오류/부분 기록은 먼저 보존한다.
- caller context는 runId/sourceCommit/pythonImageSha256/clockId/startedSeconds와 source 관측·만료 Unix ms를 포함한다. 별도의 expected context와 정확히 대조한다. 기대값 자체의 신뢰/clean Git/실행 image 일치는 외부 admission 책임이며 문자열 일치가 attestation은 아니다.
- `clock is budget_clock` 비교는 호출 없이 같은 객체인지 확인한다. 초 epoch를 같은 축의 정수ns로 양자화하며 새0 epoch를 만들지 않는다. float clock의 실제 ns 정밀도를 주장하지 않는다. source 시효≤30초는 monotonic elapsed와 별도이고 fake sample 성공으로 갱신하지 않는다. 기존 G2 budget을 import·연결하지 않았다.
- 기존 FILETIME high/low·CPU100ns→ns signed64 overflow, creation100ns identity, PrivateUsage commit/WorkingSetSize, BOOL TRUE/FALSE와 stale lastError 처리는 재사용한다. 새 subset은 관련 직접 경계만 검증했다. 전체 과거 suite 회귀 성공을 뜻하지 않는다.
- OS provenance 경계는 **보고값 선언의 구조 검증**이다. 테스트에서 OS 모드를 선언한 record도 fake로 만든 값이며 `apiExecutionVerified/sourceAttested/runtimeImageAttested/trustedSensorProven=false`다. fake를 SYNTHETIC_FAKE로 바꿔 기존 계약에 넣거나 TRUSTED/full admission으로 승격하지 않는다.
- threadCount/fileLedger/global reservation/metadata-read measurement는 unsupported다. 모든 관측은 complete=false/NOT_ADMITTED, cap/actualLifetimePeak proof=false를 유지한다. 실제 source/DLL·동일SID writer/S5 증거를 만들지 않는다.

## partial receipt와 오류 우선순위

기존 fake writer True 방식은 그대로다. 새 `record_partial(row, expected_bytes)`는 별도 주입 writer의 `accepted/writtenBytes/flushConfirmed/fsyncConfirmed` 구조만 대조한다. 거부·partial/short write·flush/fsync None/False·잘못된 타입이면 실패한다. 실제 파일 생성·flush/fsync·rename은 구현·호출하지 않는다. expected byte 수는 caller가 제공한 주장일 뿐 실제 serialization byte 측정이 아니다.

API 첫 오류를 clock/변환·writer·cleanup 오류가 덮지 않는다. sample raw와 baseline 이벤트를 partial 기록에 보존하고 후속 오류는 secondary다. 실패 후 다음 writer 재시도는 금지한다. fake 수락이 모두 맞아도 저장 record의 durabilityProven/reservationVerified/globalBudgetVerified는 false다. 지속 OOM에서 오류 record/receipt 자체가 반드시 생성된다고 보장하지 않는다.

16MiB byte 수 검사는 기존 공유 상한을 참조할 뿐 새 예산·reservation을 발급하지 않는다. 기존 workload active1/512MiB/CPU1, normal100+cleanup20 cooperative, handshake5, freshness30, file/read16MiB를 바꾸지 않았다. PJ-256/768MiB·관리 cap은 미채택이다.

## 정적 ABI·import 사전 검토

공유 필드 선언을 정수 정렬로 계산해 FILETIME8B(low0/high4), MEMORY80B(private offset72), DWORD/BOOL4·pointer8 후보를 대조한다.32비트/불일치 ABI는 거부한다. 이 계산은 **source-only ABI 검증이며 실제 ctypes/Windows layout proof가 아니다**. native 후보도 동일 필드·signature 선언을 쓰지만 함수는 실행하지 않았다.

실행 전 전체 직접 import/call closure를 수동·텍스트로 검토했다. test는 builtin sys와 두 로컬 파일, adapter는 순수 관측 파일만 import한다. 관측 파일 import0이다. ctypes는 무조건 raise 뒤에만 있으며 테스트는 bind_windows를 호출하지 않고 code constant와 무인자 signature만 확인한다. fake callback/clock/writer는 메모리 값과 예외 주입뿐이다. 테스트의 sys.modules 확인도 ctypes/psutil/subprocess/G1/G2 native import 부재를 확인했다. 별도 AST suite는0이며 loaded Python/DLL의 신뢰를 입증하지 않는다.

코드 편집 중 PowerShell의 미정의 토큰 오류1건이 있었지만 외부 command는 실행되지 않았고, 수정 결과를 정적으로 확인한 뒤 source를 커밋했다. suite 실행 전의 편집 명령 오류이며 테스트 실패/재실행이 아니다. 기존 원장은 변경하지 않았다.

## 단일 실행 근거

- runId `087f80b12dd44969b09185f0409b8a4e`
- 실행 source `a4a4e33832bebf5eb2a7118bfee808e925a3ca7a`
- 명령 `python -B -S -E scripts/test_w_sensor0_preparation.py`
- **suite1 / retry0 / CASE49 / PASS49 / FAIL0 / ERROR0 / SKIP0 / NOT_RUN0**, exit0, PASS_SYNTHETIC_ONLY.
- elapsed0.0508539초는 interpreter 시작·출력 포착을 포함한 외부 Stopwatch 값이다. 실제 OS CPU/RSS/commit/센서 비용·Job resource 수치는 NO_SENSOR/NOT_TESTED다.
- native bind/ctypes DLL/WinAPI·self 측정·Job/G1/G2/helper/collector/외부process 실험/JVM/JUnit/Gradle/Blender/network0. 승인된 pure Python interpreter만1회다. fixture/helper/새 thread/Job0, 정리할 임시 테스트 자원0이며 raw는 보존한다.

사례는 ABI 크기·offset/32비트 거부·signature allowlist, 준비 함수 무호출·clock callback identity·epoch/source/run/image/시효 불일치, baseline3+sample7 fake 호출·PID reuse/pseudo mismatch, OS 선언 미입증·기존 fake mode 분리, 단위/CPU overflow·FALSE/stale error, short/rejected/불명 fsync/flush·writer 오류·첫 API→clock→writer→cleanup 순서·재시도 금지, unsupported 및 admission/예산 승격 거부다.49개 개별 결과는 [raw](w-sensor-0-preparation-087f80b12dd44969b09185f0409b8a4e-raw.txt)에 보존했다.

raw SHA256 `7a9df985a217cc4723818539b97e11fc80fda23f5d713ef6fad191cfc37dd14a`.
[원장](w-sensor-0-preparation-087f80b12dd44969b09185f0409b8a4e-evidence.json) SHA256 `799f8a74772f334b0319d954454ff4c2901e0ce1d8f738469da42d61aa58c538`.
실행 tool byte SHA는 원장에 있다. Python image/file version 및 flags도 원장에 별도 기록했다. -B/-S/-E로 bytecode/site/Python 환경 변수를 제한했으며 OS attestation으로 주장하지 않는다.

## 보존·남은 gate

사전 기존 원장32/raw artifact·보고서16/tool11/reviewed source5 및 accounting/sensor5 hash를 대조했다. 수정 허용된 adapter/관측2파일 이외의 기존 도구와 raw/evidence·보고서는 완료 시도 대조한다. 기존62/43/76/186/292는 이번 source에서 NOT_RUN이며 PASS로 승계하지 않는다. G1/PID2와 bridge usageLimitExceeded failed·별도 복구 completed 사실도 보존한다.

기존 G2 owner/controller/runner/entrypoint/native/Job List/collector/제품 Worker/server/DB/API/Gradle/config 변경0이다. 이번 변경은 기존 TEST-only2파일·신규 직접 테스트1파일과 새 raw/evidence/보고서뿐이다. source context/partial receipt 준비가 운영 root/S5·독립 preflight·관리 상한/신뢰 정책을 해결하지 않았다. creator death/native hang/OOM·Attribute backing/Job handle P1은 그대로다.

첫 W-SENSOR-0 실제 자기 API 관측1회는 **별도 실행 승인과 exact source/runtime/DLL/owner/예산·receipt 인수 조건**이 필요하다. 현재는 native sensor bind 및 G2 owner/entrypoint/native adapter·collector/I3 BLOCKED다. C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합 유지. 실제 probe/정책 채택/ready/merge/close/후속 작업을 자동 진행하지 않는다.