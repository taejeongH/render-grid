# PR #205 PID decoder·오류 보존의 순수 합성 검증

## 판정과 범위

**PASS_SYNTHETIC_ONLY — Python unittest가 발견한48개 고유 메서드 중48개 실행·성공, 실패0/오류0/스킵0이다.** 합성 decoder29개와 상태/오류 보존19개다. 한 메서드 내부의 여러 assertion·작은 입력 반복을 별도 test count로 부풀리지 않았다.

실제 Windows QueryInformationJobObject/Job/프로세스 조사와 javac/JVM/JUnit/Gradle/서비스/네트워크는 **0회**다. 이전 Job PID 목록 길이2의 원인은 아직 미확정이며 JUnit17개는 계속 NOT_TESTED다. 이 결과가 active1 집행이나 C1 보호를 입증하지 않는다.

시작 시 원격 main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, PR HEAD `55c2543ef2ad62338d601db9fa442e3ef6687c8e`가 요청과 일치했고 소유 worktree는 clean이었다. worktree 정보와 현재 chat의 병렬 agent 상태는 읽기 전용으로 확인했다. 별도 agent는 실행 중이지 않았고 다른 worktree/프로세스를 조작하지 않았다. 이번 지시의 금지 범위에 맞춰 새 실물 프로세스 probe도 하지 않았다.

## 실제 원장

| 항목 | 근거 |
|---|---|
| run | `2ea66a1f0ff24d7e882dd8ddf51a8bbf` |
| clean 실행 source | `7d1a98992a0cddfadaa7721376ca9a932be165c5` |
| runtime | CPython3.12.1, `python -B`, dont_write_bytecode=true |
| 실행 횟수/exit | 1회/0, 자동 반복0 |
| unittest discovery/execution | 48/48, 모두 PASS_SYNTHETIC_ONLY |
| 측정 구간 | 0.0110646초. unittest suite 구간이며 Python 기동·결과 직렬화·hash 시간을 포함하지 않음 |
| 합성 입력 | 메모리 버퍼 합계65,979B, 단일 최대65,536B. 제품 payload 파일 읽기0B |
| raw evidence | [새 독립 JSON](windows-job-model-2ea66a1f0ff24d7e882dd8ddf51a8bbf-evidence.json) |
| raw SHA256 | `26777a5f85501c24429a7bd420bb68a510276504694cdf050f9753673a8d59c2` |

JSON은 자기 run root 원본의 동일 바이트 복사본이며 원본을 덮어쓰지 않았다. 48개 case 이름·상태·관측 요약·경과 시간과 실행 소스4파일 hash가 있다. source commit은 외부 controller가 clean git 상태에서 고정해 인자로 주었다. 테스트 내부에서 git/subprocess/network를 호출하지 않았다.

새 Job/helper/JVM/서비스/fixture 파일은 만들지 않았다. 합성 buffer와 가짜 writer는 메모리에만 존재한다. raw evidence 폴더는 증거 보존용으로 남겼다. scripts 내 새 pyc가 없고 git 상태에 생성 cache가 없음을 읽기 전용 확인했다. Python 한 프로세스의 순차 unittest이며 자식 프로세스는 만들지 않는다.

기존 active1/Job512MiB/CPU1/Java heap128MiB/host16MiB/read16MiB/120초/handshake5초 설정은 변경하지 않았다. 이번에는 Job·Java를 전혀 사용하지 않으므로 그 한도의 실제 집행·PID membership·RSS·affinity를 새로 측정한 것으로 주장하지 않는다. Python RSS/affinity 센서는 null이다. 메모리 합성 입력과 소형 증거 파일은 기존 데이터 예산 안이고 성능 실험은 아니다. `subprocessCallsInTest=0` 등은 import guard·소스 경계의 근거이며 독립 OS telemetry가 아니다.

## 최소 분리와 실제 호출 연결

새 [windows_job_model.py](../../scripts/windows_job_model.py)는 copy/struct만 사용하는 OS 비의존 module이다. ctypes, WinAPI, Path, 파일·프로세스·Job·네트워크 접근을 포함하지 않는다.

* `decode_pid_list(raw, return_length, success, winerror, pointer_bytes, dword_bytes, pid_offset)`는 raw bytes를 해석한다. API 실패 버퍼도 안전하게 경계를 확인할 수 있으면 원시 값은 보존하지만 조회 허가를 주지 않는다. 큰 listed는 길이 산술만 계산하고 경계 확인 전 배열·format을 생성하지 않는다. Python 정수의 wrap을 가정하지 않는다.
* 기존 [query_pid_list](../../scripts/windows_job_diagnostics.py)는 동일한 class3 API를1회 호출한 뒤 실제 buffer/ReturnLength/layout을 순수 decoder에 전달하도록 바꿨다. ABI를 지어내거나 실제 API를 fake로 교체한 것은 아니다. 이 wrapper 자체는 실행하지 않았다.
* `complete`는 API/배열/count의 완결성이다. **정리·다음 실행·프로세스 접근 허가와 같지 않다.** 예를 들어 중복/0/범위 초과 PID는 raw 값과 complete를 보존해도 `processQueriesAllowed=false`다. 구조가 정상인 두 PID는 read-only 진단 대상으로 남기지만, active1 조건의 `observation_is_acceptable`은 거부한다.
* 불완전한 dict가 complete=true만 주장해도 정상 판정하지 않도록 실제 success/bounded/count/PID 조건을 다시 검사한다. 정상 Windows x64 반환의 의미는 유지하고, 불명·잘못된 입력은 보수적으로 거부한다. 32bit pointer를64bit로 추정하지 않는다.
* [실제 runner](../../scripts/test_source_session_jupiter.py)는 기존 inlined capture/failure 판단 대신 같은 순수 state reducer와 coordinator를 참조한다. 파일 writer와 OS snapshot은 실제 runner 안의 경계로 남겼다. 이번 unit에서는 그 경계를 가짜 함수로 대체했으며 **실제 runner는 import/실행하지 않았다.**

정적 AST 대조를 별도 unit으로 포함해 실제 query wrapper가 decoder를 호출하며 API 호출은1개인 것, runner가 테스트한 capture/acceptance/failure/cleanup 함수를 참조하는 것을 확인했다. 이는 wrapper의 Windows 동작이나 filesystem atomic replace 성공을 입증하는 테스트가 아니다.

## Decoder matrix — 29개 실제 수행

| 분류 | 메서드 수 | 확인한 결과 |
|---|---:|---|
| 정상1/2 PID, 빈 Job, DWORD 최대 PID | 4 | bounded/complete=true, 원시 PID 보존. 실제 PID가 아닌 합성 값 |
| 반환 길이7/음수/버퍼 초과/배열 일부/32bit 길이 초과/bool | 6 | bounded/complete=false, 후속 가짜 조회0 |
| 빈 bytes/짧은 header/ff·비균일 malformed/비bytes 입력 | 5 | header 보존 가능 범위와 None을 구분. 실패를 정상 header로 추정하지 않음 |
| listed=0xffffffff/64KiB 배열 경계 초과 | 2 | 큰 requiredBytes를 wrap 없이 계산, 큰 배열 생성 없이 거부 |
| assigned>listed/assigned<listed | 2 | 가능한 raw PID는 보존, complete=false/추가 조회 거부 |
| 중복/0/PID DWORD 범위 초과 | 3 | raw 값 보존, 추가 조회 거부 |
| API 실패 raw/ERROR_MORE_DATA/실패·미반환 | 3 | 성공으로 추측하지 않고 error/raw 정보를 분리 |
| pointer4/pointer16/DWORD8/offset16 불일치 | 4 | 환경 불일치 거부. 실제32bit 또는64bit OS probe가 아님 |

각 case는 bounded/complete/rawPids/원시 header/count/조회 허가를 실제 assert했다. 추가 조회는 단순한 메모리 list append fake로 모델링했다. 따라서 “조회0”은 실제 OpenProcess telemetry가 아니라 **분기 허가 조건**의 검증이다. 임의 모든 malformed 입력에 대한 fuzz 증명도 아니다.

## 상태·오류 matrix — 19개 실제 수행

[test_windows_job_model.py](../../scripts/test_windows_job_model.py)의 실제 unittest 메서드로 다음을 확인했다.

| 주제 | 검증한 사실 |
|---|---|
| import/실제 연결 | 순수 module import 중 ctypes/subprocess/socket/실제 runner·OS helper import를 guard로 차단. AST로 실제 wrapper의 순수 helper 참조 확인 |
| 정상/불완전 관측 | 정상1개 수락, 구조상 정상2개는 raw를 지우지 않고 active1 진행 거부. 누락 section/layout 불일치/예산 미조회/부분 decode 거부 |
| legacy 차이 | raw `[101]`과 trigger legacy `[101,202]`를 별도 보존. 입력·후속 변경이 과거 snapshot을 바꾸지 않음 |
| primaryFailure | 최초 phase/type을 후속 failure가 대체하지 않음. reducer는 입력 state를 변경하지 않음 |
| firstJobAnomaly | deep copy와 첫 값 보존. snapshot12개 상한 이후 누락 수는 기록하지만 첫 이상은 유지 |
| 가짜 snapshot 실패 | diagnosticFailure 유형과 첫 snapshot을 보존하며 정상 관측으로 인정하지 않음 |
| 가짜 writer 성공/실패 | writer가 받은 payload를 바꿔도 state가 변하지 않음. writer 실패의 원래 예외 객체와 diagnosticWriteErrors·기존 primary 보존 |
| secondary/cleanup | 원래 primary를 유지하고 오류를 별도 수집. cleanup 단독 실패도 PASS_NARROW_ONLY→FAIL, 같은 예외 객체 재전파 |
| 실패 재분류 금지 | 뒤에 정상 diagnostic capture가 와도 FAIL이 PASS가 되지 않음 |
| KeyboardInterrupt/SystemExit | snapshot 중 중단은 그대로 전파. writer 중 중단은 failure로 반환해 caller가 같은 객체를 재전파할 수 있고 FAIL 유지 |

19는 unittest 메서드 수다. 표의 주제·내부 반복·assertion 수와 같지 않다. 실제 record_failure의 private 로그 파일 쓰기, cleanup WinAPI, final evidence 파일 교체 실패는 수행하지 않았다. 이번에 검증한 것은 그 경계 **전후의 순수 상태 계약과 가짜 action coordinator**다.

## 과거 증거와 다음 gate

이전 `75af3dbad86c4788b9039c21064abf25`의 FAIL/exit1, 실행 source `cf7896c636f737478698aad0d28b2f2ba2c532e7`와 raw SHA `c60aef894e7486c6dcafb3f5e31a11b597ddb305085fb69b85b3ce26ab7be9e3`는 그대로다. 이번 PASS로 과거 실패를 고치거나 Jupiter17개 성공으로 대체하지 않았다.

미검증은 실제 API의 ReturnLength/정렬/Accounting/종료 경합, suspended→Assign→resume hook, PID 재사용 시 Windows handle 동작, OS 조회 비용, actual active1 집행, javac 완료와 Jupiter17개 discovery/execution이다. C1 HOLD/A 전체 SHA/B 비권고/D2 보류와 #157/#159 OPEN을 유지한다. GitHub CI 성공도 주장하지 않는다.

다음 최소 gate는 새 진단을 실제 Windows 경계에 연결할 **별도 승인된 제한 실행 계획**의 리뷰다. 합성 PASS만으로 OS/JVM 재실행을 자동 승인하거나 기존 예산을 늘리지 않는다. 제품 코드/Worker/SourceSession/SourceView/SourceCapability/보호 opener/Path·SHA·ACK·fencing/Gradle deps/DB/API/config 변경0이며 기존 모든 raw는 보존했다. 최종 문서/evidence commit은 위 실행 source 뒤의 docs-only 변경이다. 기존 PR #205를 Draft로 두고 리뷰를 기다린다.
