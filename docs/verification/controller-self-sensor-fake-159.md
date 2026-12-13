# TEST-only 자기 Windows 센서 adapter와 OS 관측 경계 (#205)

## 변경 전후와 실행 source

기준 HEAD `128f20a08a7728d5b21183c39c4f06e5e84af163`에서 시작했다. 이전에는 synthetic snapshot 계약과 API 연결 조사만 있었다. 이번에는 세 파일의 **미연결 TEST-only adapter / 순수 관측 변환 / fake-binding subset**을 추가했다. 기존 `controller_accounting_contract.py`와43개 pure 테스트는 그대로다. G2 owner/controller/native/runner/collector 또는 제품 Worker에 연결하지 않았다.

실행 버전은 먼저 `2afb3ddd14c40a648e59f588c1f71a9b2c455bc6`으로 커밋하고 clean 상태를 확인했다. 이후 변경은 새 raw·원장·이 보고서뿐이다. 최종 PR HEAD는 별도 문서 커밋이므로 실행 source와 구분한다.

## 파일과 인수조건

| 파일/함수 | 실제 구현 | 이번 검증 범위/한계 |
|---|---|---|
| `controller_self_windows.py / SelfWindowsAdapter` | `fake_only=True`와 정확한 API table을 명시해야 동작한다. self handle→PID-before→times-before→memory→handles→PID-after→times-after 순서로 수집하며 첫 API/clock 오류 이후 추가 API를 시작하지 않는다. | 주입된 Fake callback만 호출. 자기 process pseudo handle 후보를 빌려 쓰고 close/duplicate/OpenProcess 경로는 없다. fake table의 임의 함수가 실제로 안전하다는 인증 장치는 아니며 이번 고정 테스트 table만 정적으로 검토했다. |
| 같은 파일 `bind_windows()` | 첫 executable statement가 무조건 SensorError다. 뒤에는 미실행 ctypes Windows x64 FILETIME/80B Memory 구조체·System32 DLL·API signatures와 callback binding 후보를 둔다. | 테스트는 이 함수도 호출하지 않았다. import 시 ctypes/DLL 조회 없음. 어떤 환경/CLI 승인 인자도 gate를 열지 않는다. 실제 sizeof/offset/provider/loaded DLL/호환성은 NOT_TESTED다. |
| `controller_os_observation.py / api_value, ticks, cpu_ns, observation` | API BOOL/DWORD/HANDLE/SIZE_T 범위와 raw data를 검사한다. FILETIME는 high/low DWORD를 결합하고 CPU100ns만100배한다. creation은 identity100ns로 유지한다. | fake 데이터만 검증했다. CPU signed64 ns overflow, BOOL bool 타입 혼입, stale lastError·반환 FALSE, PID/start/phase/time 회귀를 분리한다. |
| 같은 파일 `ObservationJournal` | fake writer 수락과 observation 오류를 별도로 기록한다. 최초 API 오류→후속 clock/변환→writer 오류 순서를 firstFailure/secondary로 보존한다. 이후 record 재시도는 거부한다. | writer True는 fsync/receipt·지속성 proof가 아니다. partial은 보존할 수 있지만 성공 admission은 아니다. OOM 중 record 자체의 생성/저장을 보장하지 않는다. |
| `test_controller_self_windows_fake.py` | builtin sys와 새 로컬2모듈만 import하는 custom pure subset. testcase를 한 번 순회하고 첫 오류에서 nonzero로 중단한다. | JUnit/Gradle/기존43 또는 전체 G2 회귀 discovery가 아니다. bind 함수 호출·OS 센서 실행 없음. |

실행된 fake schema 변환 예시는 commit50B/working set80B, kernel1300ns/user1600ns, startIdentity1000(100ns단위), handle count8이다. 이 수치는 **소형 합성 상수**이며 Controller 실측값이 아니다. Fake 성공 행의 lastError123도 API return이 성공이면 진단값으로 보존하고 오류로 오인하지 않는 사례를 검증했다. API FALSE에서는 값 사용/다음 API를 중단하고 원래 lastError를 raw event에 보존한다.

## provenance·불승인 경계

출력 origin은 `OS_REPORTED_UNATTESTED` 관측 schema지만 **bindingMode는 반드시 FAKE_BINDING**이다. 실제 OS 조회가 발생했다는 뜻이 아니다. native mode는 아직 승인되지 않으며 pure 관측 경계도 이를 거부한다. `SYNTHETIC_FAKE`로 바꿔 기존 계약을 통과시키거나 TRUSTED로 자동 승격하지 않는다.

각 event에 phase/API 이름·returnValue/lastError/data를 남긴다. identity-before/after와 caller 제공 공통 clock의 before/after window를 기록하며 atomic=false다. expected PID/start/run과 실제 주입 반환의 일치를 검증하고 PID 재사용·다른 generation을 거부한다. CPU/elapsed는 ns, 메모리는 bytes, start identity는 FILETIME100ns다. float/음수/overflow·역행·단위 주입은 거부한다. 여기서 clock은 Fake가 주입한 값이며 현 G2 budget과 실제 epoch가 연결된 것은 아니다. 미래 연결은 동일 run clock을 사용해야 하고 freshness를 갱신해서는 안 된다.

threadCount는 항상None/unsupported다. fileLedger·global reservation·metadata read 계측도 unavailable다. 따라서 정상 API 변환이어도 **complete=false / admission=NOT_ADMITTED**다. sourceAttested/runtimeImageAttested/trustedSensorProven/osResourceCapProven/actualLifetimePeakProven은 false다. Memory API의 peak 필드 후보는 `osReportedPeak...` 진단값으로만 분리하며 샘플 최고값·전역 lifetime peak·cap 증거로 바꾸지 않는다.

순수 observation의 normal100초와 cleanup120초 경계 검사는 caller가 준 time window에 대한 검사일 뿐 실제 timeout 집행이 아니다. 기존 G2 normal100+cleanup20·handshake5·freshness30·workload active1/512MiB/CPU1을 수정하지 않았다. PJ-256/768MiB/관리256MiB 및 관리 cap은 채택하지 않았다.16MiB file/read 예산을 새로 발급하지 않았고 통합 reservation은 미구현이다.

## import·source 경계의 사전 정적 검토

소스를 읽고 import/call 문자열을 대조했다. test는 builtin sys 및 새 adapter/관측 파일만, adapter top-level은 순수 관측 파일만, 관측 파일은 import0이다. ctypes import/WinDLL과 signature bind는 bind_windows의 무조건 raise 뒤에만 있다. 테스트 소스에는 bind_windows 호출이 없고 callable 확인만 있다. Fake table은 메모리 값/리스트·예외 주입만 수행한다. 실제 process/native/helper/G1/G2/collector import가 없다.

이는 수동 source closure 검토이며 별도 AST suite는0이다. 실행 중의 native-import 부재 testcase도 ctypes/psutil/subprocess/G1/G2 모듈이 sys.modules에 없고 module-global C/kernel이 없음을 확인했다. CPython 자체 bootstrap·이미 load된 DLL까지 attestation한 것은 아니다. -B/-S/-E로 bytecode 생성을 막고 site 자동 import 및 Python 환경 변수 영향을 제한했다. 실제 interpreter image SHA/file version은 원장에 별도 기록했다.

## 단일 실행과 결과

- runId `2d3ea3201fc14f1f9f3d23aaf8cc81bc`
- 실행 source `2afb3ddd14c40a648e59f588c1f71a9b2c455bc6`
- 명령 `python -B -S -E scripts/test_controller_self_windows_fake.py`
- **suite1 / retry0 / CASE62 / PASS62 / FAIL0 / ERROR0 / SKIP0 / NOT_RUN0**, exit0, **PASS_SYNTHETIC_ONLY**.
- elapsed0.0576598초: interpreter startup·출력 포착을 포함한 외부 Stopwatch 값. 실제 센서/OS CPU·RSS·commit·handle peak·물리I/O는 NO_SENSOR/NOT_TESTED다.
- pure Python interpreter 실행1. 실제 bind/DLL/WinAPI/센서/Job/G1/G2/helper/collector/OS process 실험/JVM/JUnit/Gradle/Blender/server/worker/네트워크 실험0. 새 helper/thread/Job/fixture0. raw와 원장은 보존할 파일이며 별도 temp 자원 정리 대상은 없다.

범주는 정상값/단위·FILETIME high-low 및 CPU overflow·creation identity 보존·API TRUE/FALSE/stale error·DWORD/BOOL/size·memory/handle 오류·PID/start/run mismatch·non-atomic clock/기간/phase·partial/missing/순서·writer/firstFailure/secondary·origin/complete/trust 위조 거부·import side-effect 부재다.62개 고유 testcase 결과는 [raw](controller-self-sensor-2d3ea3201fc14f1f9f3d23aaf8cc81bc-raw.txt)에 있다.

raw SHA256 `52d7d2665753787476ed937e1ae411455fee8bfe278b0cacb6b6e8ec4d98c3f5`.
[새 evidence](controller-self-sensor-2d3ea3201fc14f1f9f3d23aaf8cc81bc-evidence.json) SHA256 `6e5e178cdaf81f593a7eae49badd96d22b1a7167fbb8ba14862a5933f17a8fad`.

실행 파일 byte SHA:
- adapter `f00d59d08d734dde2f4504206ff8be9b02b7ccfcaccd8f34fe445a96fc2031ff`
- observation `3c73fc774c71d421fd8059e810626b5aca66a480017f8ff8871b677247d90375`
- test `ae5cddbfcfca883d5db1d4185a0e7830ee88f77b8252f9fb85f59898b4e0d8d5`

## 보존과 남은 blocker

이전 원장29/raw artifact·보고서14/tool11/reviewed source5 및 직전 보고서·원장, 기존43 코드·raw/evidence SHA를 사전/완료 대조했다. G1 PASS/PID2 FAIL/292/186/76/43은 재실행·재분류·수정하지 않았다. 과거 usageLimitExceeded failed와 후속 복구 completed를 별개로 보존했다. 이 새 subset의 PASS는 이전 회귀 PASS를 승계한 것이 아니다.

기존 실행 경로·제품·config·Gradle·DB/API 변경0, 신규 TEST-only 코드3파일과 raw/evidence/보고서만 추가했다. 실제 native ABI/Windows 관측·관리 비용/상한/Controller 신뢰·S5 동일SID writer·독립 source preflight 및 native UNKNOWN/creator death/hang/OOM/retained Job·attribute P1은 미해결이다. threadCount 미지원으로 full snapshot admission은 막혀 있다. Python 객체/기록 자체도 비용이 있지만 실제 process 자원 상한을 측정/집행하지 않았다.

G2 owner/entrypoint/native adapter 및 collector/I3 BLOCKED, sensor bind BLOCKED, C1 HOLD, D2 미착수, A full SHA/B 비권고, #157/#159 OPEN, PR205 OPEN Draft·미병합 유지. 다음 실제 센서 측정·정책 채택·owner 연결·후속 구현·ready/merge/issue close는 승인하지 않았고 자동 시작하지 않는다.