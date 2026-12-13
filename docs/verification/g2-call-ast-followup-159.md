# G2 P2 Call 기반 AST 보완: 단일 FAIL과 미도달 회귀

## 결론

**보완 구현은 추가했지만 검증 전체 FAIL이다. P2 완료 또는 G2 실행 준비로 판단하지 않는다.** 이번 단일 순수 suite는 41개 중40 PASS/1 FAIL에서 중단했다. 재실행0회, 실패 뒤 실행 코드 수정0건이다. 기존178 회귀와 신규 금지 호출 반례는 미도달이므로 PASS라고 주장하지 않는다.

시작 시 원격 PR #205 HEAD `b0ebced95bdaaf669f82bd5dfb3726f5d290e0f2`, main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, OPEN Draft 및 자기 checkout clean을 확인했다. 같은 native 대화의 현재 turn을 확인했고 활성 agent는 자신뿐이었다. 새 대화/PR/별도 작업은 만들지 않았다.

이전 FAIL run `e2ffede98a9f470fac4e8ad9aa1fb56c`의 SHA256 `0da3a53d44b32c53653f4156c65a0255ee597367f22277e99ace657b38bae322`를 시작/실행 뒤 다시 확인했다. 이전 source `5119179f211f78bf7d20612024f1d32fdd64510d`의 40/1 결과를 수정하거나 재분류하지 않았다.

## TEST-only 변경과 호출 판정

변경한 실행 소스는 두 개뿐이다.

- `scripts/check_g2_static.py`: `analyze_calls()`를 추가했다. 기존 공유 AST 조건의 shell/process 우회 검사를 이 함수로 변경했다.
- `scripts/test_g2_source_synthetic.py`: P2 AST에도 같은 함수를 사용한다. 순수 AST 반례44개와 실제 import 부재 assertion 도달 여부, runtime 파일별 분석 결과, 기존178 실행 수를 새 원장에 기록한다.

기존에는 모든 `ast.Name`/`ast.Attribute` 중 `system`이 있는지 검사했다. 새 함수는 **`ast.Call.func`가 무엇을 호출하는지** 본다. `system`이라는 데이터 변수나 `.system` 속성 값을 읽는 것만으로는 금지 호출로 세지 않는다. 실제 `os.system(...)`, 이름이 `system`인 호출, subprocess 모듈 호출, `Popen/spawn/eval/exec/__import__/OpenProcess` 등은 보수적 거부 후보로 판정한다.

import/from-import alias와 단순 대입 alias는 제한된 고정점 반복으로 추적한다. 예를 들어 `from os import system as runner; runner(...)` 또는 `import os as platform; send = platform.system; send(...)`를 따라가도록 작성했다. 상수 `getattr`/위험 모듈의 subscript, `api.call('OpenProcess',...)`, 고정 ctypes export tuple도 검사한다. 이 문자열은 AST로만 읽으며 eval/exec/import/WinAPI를 실행하지 않는다.

scope를 정밀하게 구분하지 않고 alias 후보를 합집합으로 남긴다. 재대입으로 위험 alias를 지워 숨기는 것을 피하려는 선택이지만 false positive가 가능하다. 동적 컨테이너/반환 callable 등은 `unresolved`로 따로 남기며 `completeSemanticProof=false`다. unresolved를 안전하다는 증거로 쓰지 않는다. 임의 Python 데이터 흐름, monkey patch, reflection, 동적으로 조립한 코드까지 통과/차단을 보장하는 sandbox가 아니다.

## 새 실패의 정확한 경계

| 항목 | 실제 관측 또는 정적 근거 | 판정 |
|---|---|---|
| 기존 CPU affinity `system` 변수 | 이번 runtimeCallScan의 `g1_empty_job.py`는 forbidden=[]이고 aliasAnalysisTruncated=false였다 | 기존 식별자 오탐은 이 관측에서 재발하지 않음. 별도 전용 반례 testcase는 미도달 |
| 현재 실패 testcase | `SourceStaticTests.test_source_checks_before_native_and_no_git_subprocess_in_g2`에서 AssertionError | FAIL. 원장에 원본 경로/stack 없이 타입 기록 |
| 실패 대상 파일 | `g2_single_helper.py`: forbidden=[ALIAS_ANALYSIS_BOUND_REACHED], aliasAnalysisTruncated=true | 실행·native 동작 실패가 아니라 TEST AST 분석 상한 거부 |
| 정적 원인 | `source_checkpoint.bounded()`의 `item = path; ...; item = item.parent`가 대상이다. 일반 객체의 경로 순회도 alias로 전파하여 `path.parent.parent...` 후보가8회 동안 계속 증가한다 | 정적 코드로 설명되는 보수적 과대 분석. 실제 Windows 경로 순회를 실행한 것이 아님 |
| 파일 검사 진행 | manifest의 Python10개 중8개까지 결과가 기록됨. 나머지2개는 미도달 | 전체 소스 AST 성공 아님 |
| import 부재 assertion | `importAbsenceAssertionsReached=false` | NOT_RUN. 도달했다고 주장하지 않음 |
| 현재 모듈 상태 수집 | suite 끝의 실제 `sys.modules` 검사에서 G2/native/helper 모듈은 없음 | `nativeModulesImported=false`. 위 미도달 assertion과 별도 관측 |
| 기존 공유 AST 조건 | 24개 중23개 true, `no_lookup_shell_or_old_jvm_route=false` | 상한 거부가 이 조건에도 반영됨. 기존24/24 원장은 그대로 보존 |

실패 원장을 읽은 뒤 코드만 대조했다. 분석 함수를 수정·다시 호출하거나 suite를 반복하지 않았다. 이전 false positive를 없애기 위해 검사를 느슨하게 삭제하거나 반복 상한을 높이는 조치를 하지 않았다.

## 추가했지만 실행되지 않은 반례

새 `CallScannerTests`는 정의44개이고 **이번 실행0개**다. 다음 내용은 구현 명세이며 실제 PASS 목록이 아니다.

| 정의된 범위 | 개수 | 이번 결과 |
|---|---:|---|
| 금지 Call 문자열: 직접/alias/attribute chain, subprocess, spawn, eval/exec, import 우회, OpenProcess dispatch/export 등 | 33 | NOT_RUN |
| 정상 데이터 문자열: affinity 변수, 금지 이름의 단순 값, 속성 값/문자열, 무해한 호출 등 | 7 | NOT_RUN |
| 실제 G1의 과거 규칙 재현, dictionary indirection 한계, 위험 alias 재대입 보존, 분석 상한 거부 | 4 | NOT_RUN |

특히 dictionary indirection 사례는 숨은 호출을 완전히 해석할 수 없음을 드러내려는 TEST다. 경고 없는 안전성 증명으로 표현하지 않는다. alias 반례가 아직 실행되지 않았으므로 코드 구현만으로 해당 우회를 실증적으로 차단했다고 선언하지 않는다.

## 단일 순수 실행 원장

- clean 실행 source **`5d1c53bccace60f2bcabf504a8671d7bb11bcbef`**. 이후 변경은 문서/새 JSON뿐이다.
- runId **`e6469357ee59455e8ce986a0df7826ca`**. suite 호출1회, 자동 재실행0회.
- **tests41 / PASS40 / FAIL1 / ERROR0 / skip0 / exit1**. source fake 계약39개와 import closure·고정 manifest AST1개가 PASS였다.
- 기존178 회귀 **NOT_RUN**, 신규44 반례 **NOT_RUN**. fail-fast로 미도달한222개는 skip counter0과 구별한다. 전체 실행 계획263개를 실제 실행 수로 쓰지 않는다.
- Python `-B`/3.12.1. 실행 이미지 SHA256 `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`. DLL/stdlib/loaded module의 전체 무결성 보장이 아니다.
- 자기 controller 명령 경과0.4213978초는 순수 검증의 관측이며 제품 성능/전송 지연 측정이 아니다. 사전 Python AST parse는 두 파일만 읽었고 test/native import는 하지 않았다.
- [새 FAIL JSON](g2-call-ast-e6469357ee59455e8ce986a0df7826ca-evidence.json)의 SHA256은 **`1bc5e49166506d5f14f5dce6d67bbc43d45060c673f71a865b6025d06906e329`**다. testcase별 결과, 파일별 forbidden/unresolved, 도구 hash, 실행 소스 및 현재 import 관측을 보존했다.
- 실제 WinAPI/Job/helper/G1/G2/JVM/JUnit/Gradle/Blender/서버/Worker/PowerShell collector 실행0회다. 순수 Python 검사 외 프로세스 생성·서비스·네트워크·외부 자원 제어를 하지 않았다. `.pyc` 생성0, 소유 OS 정리 대상0이다. 예산을 늘리거나 실제 Job 제한을 집행했다고 주장하지 않는다.

## 다음 최소 검토 조건

현재 필요한 것은 일반 파일 경로 객체의 `.parent` 순회를 module/callable alias와 구분하는 좁은 설계다. 예를 들어 alias 전파를 **실제 import에서 유래한 위험 module 또는 식별된 callable**에 제한하는 방안을 검토할 수 있다. 일반 객체 경로에 대해서도 무한히 문자열을 늘리는 현 처리를 수정해야 한다. 이것은 제안이며 이번 실패 뒤 구현하지 않았다.

단순 상한 증액/경고 무시/조건 삭제는 권고하지 않는다. 기존 재대입·alias·동적 접근의 거부 의미를 보존하고, 일반 데이터 순회 허용을 별도 순수 반례로 확인한 뒤 새로운 명시 승인·소스·원장으로 전체263개 이상 계획을 검증해야 한다. 현재는 금지 호출 반례와 기존178 모두 미검증이다.

PowerShell collector 실제 동작, 실제 clean Git 수집, HEAD/파일의 TOCTOU, already-loaded Python/DLL 무결성은 여전히 NOT_TESTED다. UNKNOWN native 반환·creator 사망·hang·OOM·Attribute List backing/Job handle 미회수 P1도 별개로 남는다. TEST checker의 보완이 native 회수 보증이 아니다.

PR #205는 Draft·미병합/G2 BLOCKED/C1 HOLD/D2 미착수다. A full SHA/B 비권고, #157/#159 OPEN을 유지한다. 제품/Worker/SourceSession/View/Capability/opener/Path/SHA/ACK/fencing/Gradle deps/DB/API/config 변경0. 과거 G1 PASS/PID2 FAIL/합성48·37·37·63·68·178 및 모든 원본 원장을 수정하지 않는다. 기존 PR에 보고한 뒤 실제 실행·ready·merge·issue close·후속 자동 진행 없이 리뷰를 기다린다.
