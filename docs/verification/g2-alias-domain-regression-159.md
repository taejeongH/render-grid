# G2 AST alias 출처 분리: 단일272개 순수 회귀

## 결과와 경계

**272/272 PASS_SYNTHETIC_ONLY**, FAIL0/ERROR0/skip0/NOT_RUN0이다. 새 소스에서 순수 suite를 정확히1회 실행했고 자동 재실행0회다. 이번 결과는 TEST checker의 한정된 계약 검증이며 **G2/native 실행 허가가 아니다. G2 BLOCKED와 C1 HOLD를 유지한다.**

시작 시 원격 PR #205 HEAD `10470fbdcc48db50f32d8e57d76a6b7b22452d7c`, main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, OPEN Draft 및 소유 checkout clean을 대조했다. 동일 native 대화의 이번 turn과 활성 agent가 자신뿐임을 확인했다. 새 대화·PR·병렬 작업을 만들지 않았다.

실행 소스는 clean 커밋 **`0ba1d6360fa260b94f43df89c18d148fc38ee178`**이다. 이후 변경은 이 문서, README, 새 원장뿐이다. 이전 두 FAIL 원장의 source/결과/해시는 불변이며 이번 PASS로 소급 변경하지 않는다.

## 무엇을 최소 변경했는가

변경한 실행 소스는 `scripts/check_g2_static.py`와 `scripts/test_g2_source_synthetic.py` 두 TEST 파일뿐이다. 제품/Worker/SourceSession/View/Capability/opener/Path/SHA/ACK/fencing/Gradle deps/DB/API/config 및 G2 controller/native 수명 코드는 바꾸지 않았다.

`analyze_calls()`의 핵심 수정은 alias 전파의 **출처 영역**을 명시적으로 한정한 것이다.

| 입력/값 | 새 분석에서의 취급 | 호출 판정 |
|---|---|---|
| `os/subprocess/multiprocessing/builtins/importlib/asyncio` 등 위험 namespace 유래 import | 알려진 출처로 추적 | 금지 callable 또는 위험 동적 receiver를 거부 |
| `system/Popen/OpenProcess/eval/exec/__import__` 등 알려진 callable | from-import, import alias, 단순 대입 alias, 속성·상수 getattr/subscript를 통해 전달 | `ast.Call` 대상이면 금지 |
| 일반 `Path(...)` 결과, `item = path`, `item = item.parent` | 위험 namespace/callable 출처로 추정하지 않아 alias 테이블에 넣지 않음 | 데이터 순회로 분석 상한을 소모하지 않음 |
| `mask, system = C.c_size_t(), C.c_size_t()`와 `C.byref(system)` | `system`은 데이터 인자이며 금지 호출 대상이 아님 | 허용 |
| 일반 함수가 반환한 callable, dictionary indirection, 출처 불명 호출 | 안전한 것으로 확정하지 않고 unresolved에 기록 | 완전한 의미론 증명 아님 |

위험 후보는 재대입 후에도 합집합으로 남긴다. `runner = os.system; runner = harmless; runner(...)`가 앞선 위험 alias를 지워 숨기지 못한다. scope별 정밀 자료 흐름을 증명하는 분석은 아니므로 보수적 false positive는 여전히 가능하다.

**8회 반복, 후보32개/길이256 경계와 truncation 거부는 유지했다.** 단순 상한 증액이나 truncated 검사 삭제가 아니다. 기존44개 중 분석 상한 testcase는 원래 일반 객체 예시 대신 위험 출처 `import os; runner = os; runner = runner.next; runner()`로 바꿨다. 위험 출처에서 분석이 끝나지 않으면 같은 상한으로 명시 거부하는 의미는 유지한다. 원래의 일반 객체 자기 순회는 새9개 반례에서 별도로 허용·unresolved 경계를 검증했다. 과거44개가 동일 byte 입력이었다고 주장하지 않는다.

`os.system.__call__`처럼 위험 callable 뒤에 속성을 붙이는 경우에도 경로의 위험 segment를 남긴다. `kernel.OpenProcess`처럼 receiver를 몰라도 알려진 위험 callable을 alias에 대입하면 추적한다. 위험 namespace의 동적 getattr/subscript는 보수적으로 거부한다. native export/dispatch의 OpenProcess 고정 문자열 거부도 유지했다.

## 실제 실행된 전체 suite

| 그룹 | 고유 testcase 수 | 이번 결과 |
|---|---:|---|
| P2 fake source/Git/manifest/시효/예외·오류 보존 | 39 | PASS39 |
| source import closure·고정 목록 / native 전 검증 순서·모듈 import 부재 | 2 | PASS2 |
| 기존 호출 검사 반례: 금지33, 정상 데이터7, 한계·재대입·원래 오탐·상한4 | 44 | PASS44 |
| 새 alias 출처 분리 반례 | 9 | PASS9 |
| 기존 controller/R1/R5/UNKNOWN/cleanup 회귀 | 178 | **현재 소스에서 PASS178** |
| 합계 | **272** | FAIL0/ERROR0/skip0/NOT_RUN0 |

272개의 실행 ID도 모두 고유했다. 기존178은 이전 source 결과를 재인용한 것이 아니라 이번 suite에 포함해 다시 실행했다. 별도 구조 조건24/24는 testcase에 포함된 AST 확인이며 272에 더해296개의 독립 테스트로 합산하지 않는다.

새9개는 일반 path.parent 순회, 실제 owner 소스의 상한 오탐 방지, 일반 호출 결과와 namespace 분리, 불명 receiver의 OpenProcess alias, `os.system.__call__`, import/getattr/subscript alias, 반환 callable의 불확실성, 일반 자기 순회의 unresolved, 동적 importlib receiver 거부다. 모든 코드 조각은 문자열→AST로만 읽었으며 import/호출을 실행하지 않았다.

금지33개에는 직접·aliased import·from-import·대입 연쇄, subprocess/Popen/spawn/multiprocessing/async process, eval/exec/import 우회, OpenProcess의 attribute/getattr/dispatch/export/subscript, module dictionary 경계가 포함됐다. 전체 목록과 testcase별 결과는 새 원장에 있다. 정상 CPU affinity 변수와 실제 `source_checkpoint.bounded()`의 `item.parent`도 각각 검증했다.

## 이전 두 FAIL과의 구분

| run / 실행 source | 당시 사실 | 이번 처분 |
|---|---|---|
| `e2ffede98a9f470fac4e8ad9aa1fb56c` / `5119179…` | 41실행/40 PASS·1 FAIL. 식별자 system 오탐. 회귀178 미도달 | JSON/해시/보고서 불변 |
| `e6469357ee59455e8ce986a0df7826ca` / `5d1c53b…` | 41실행/40 PASS·1 FAIL. 일반 경로 alias 확장 상한. 신규44·회귀178 미도달 | JSON/해시/보고서 불변 |
| **`8d7c0490658345f5971328ec56aa1527`** / **`0ba1d63…`** | **272실행/272 PASS**, 새 alias9 포함 | 이번 별도 source/run 결과. 이전 FAIL 재분류 아님 |

## 실행 원장과 정적 확인

- runId: **`8d7c0490658345f5971328ec56aa1527`**. suite 호출1회, 재실행0회. 실행 직전 외부 Git로 고정 source/clean을 확인했다. PowerShell preflight collector를 실행한 것이 아니다.
- [새 원장 JSON](g2-alias-domain-8d7c0490658345f5971328ec56aa1527-evidence.json)의 SHA256: **`ab30c7fed2547c0a977ae1b13399222b4707af6dda1aa004044e449c6f1a1bc0`**.
- 실제 `importAbsenceAssertionsReached=true`, 끝의 모듈 관측 `nativeModulesImported=false`. 예전 fail-fast 지점 뒤의 G2 entrypoint/native/helper import 부재 assertion에 모두 도달했다.
- source manifest의 Python10개 모두 Call 분석 완료. forbidden0, aliasAnalysisTruncated=false였다. 위험 출처 외 정상 객체는 alias로 전달하지 않지만 해석 불명 호출은 숨기지 않는다. **unresolved 합계1,216개**를 파일명·line·고정 reason으로 보존했다. 이 수는 실제 위험 호출1216회 또는 native 실행 수가 아니다.
- 실행 전에는 두 변경 파일의 AST 구문과 직접 local import closure, 소유 diff만 읽었다. checker는 local import0, runner는 pure 계약/controller/fake/checker만 import하도록 되어 있다. G2/native/helper 모듈을 import하거나 실행하지 않았다.
- Python `-B`/3.12.1, 실행 이미지 SHA256 `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`. runtime DLL·stdlib·이미 로드된 code object의 전체 무결성을 보증하지 않는다.
- controller 명령 관측 경과0.4441184초, 원장158,939B. 순수 검증의 관측이며 제품 성능/OS 물리 I/O 측정이 아니다. 새 데이터는 소형 source/JSON뿐이고 payload fixture0이다. host/read 상한을 올리지 않았고 OS Job 메모리/CPU를 집행·측정했다고 주장하지 않는다. `.pyc`0, 소유 process/Job/socket 정리 대상0이다.

## 해석 한계와 남은 차단

이 분석은 실제 Python 실행 의미론의 완전한 증명이나 sandbox가 아니다. import된 위험 module/callable의 알려진 전달만 좁게 검사한다. dictionary 값 전달, monkey patch, 동적 attribute/반환 callable, 정밀 scope/타입 정보가 없는 호출은 unresolved일 수 있다. **forbidden0은 unresolved가 모두 안전하다는 뜻이 아니다.** P2 source 스냅샷과 G2 실행 gate는 독립적으로 유지한다.

PowerShell collector의 실제 동작과 외부 Git 사전검사 통합은 NOT_TESTED다. HEAD/파일 TOCTOU, already-loaded Python/DLL 무결성도 입증하지 않았다. UNKNOWN native 반환·creator death·native hang·지속 OOM·Attribute List backing/Job handle 미회수 P1은 그대로다. 이번 합성 PASS로 native 안전성이나 사용자 실행 승인을 추론하지 않는다.

실제 Windows/WinAPI/Job/helper/G1/G2/JVM/JUnit/Gradle/Blender/서버/Worker/collector/서비스/네트워크 실행0회다. G2 entrypoint/owner/native adapter BLOCKED, C1 HOLD, D2 미착수, A full SHA/B 비권고, #157/#159 OPEN을 유지한다. PR #205 Draft·미병합으로 보고 후 리뷰를 기다리며 ready/merge/issue close/실제 G2/후속 자동 실행을 하지 않는다.
