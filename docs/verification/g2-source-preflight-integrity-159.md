# G2 실행 전 소스 증거 P2: 구현과 실패 원장

## 판정

**P2 계약을 TEST-only로 구현했으나 검증 전체는 FAIL이며 완료 승인 대상이 아니다. G2 BLOCKED를 유지한다.** 순수 suite1회가 fail-fast로 중단됐고 자동 재실행0회다. 기존178 PASS를 이번 변경에 대입하지 않는다. 외부 PowerShell 수집기·실제 Git 수집 흐름·G2/native/helper/G1/JVM/JUnit/Gradle은 실행하지 않았다.

시작 시 원격 PR #205 HEAD `77659142cafcb9d369bea96f962a74a01ae92583`, main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, OPEN Draft와 소유 checkout clean을 대조했다. 같은 native 대화의 이번 turn과 agent 목록(자신만 running)을 확인했다. 새 대화/PR을 만들거나 다른 worktree를 조사·변경하지 않았다.

검증 소스는 clean 커밋 **`5119179f211f78bf7d20612024f1d32fdd64510d`**다. 이후 변경은 이 문서, README, 새 실패 원장뿐이며 실행 코드를 실패 뒤 수정하거나 재실행하지 않았다.

## 왜 외부 사전검사를 분리했는가

기존 G2 `prepare()`는 sourceCommit 문자열을 인자로 받고 일부 파일만 hash했다. 새 `g2_safety_contract.py`가 목록에서 빠졌으며, 인자 자체는 실제 clean Git HEAD의 증거가 아니었다. G2 내부에 git/subprocess를 넣으면 단일 helper·active1 정책 및 금지된 별도 프로세스 경로가 생기므로 그렇게 하지 않는다.

외부 수집기는 **별도 승인 후 G2 실행 전** intended checkout의 Git metadata를 읽는 후보 도구다. 이번에 실행하지 않았다. G2는 외부 결과의 byte SHA와 source/runId/환경을 바인딩하고 현재 파일 byte를 재확인할 뿐, Git 명령이나 새로운 외부 사전검사를 자체 실행하지 않는다.

## 변경 파일과 책임

| 파일 | 변경 책임 |
|---|---|
| `scripts/g2_source_contract.py` | OS/Git/파일 접근 없는 순수 manifest·증거 검증. byte reader/시각은 주입값이며 source 불일치·불명확 시 예외 |
| `scripts/prepare_g2_source_preflight.ps1` | G2 밖의 read-only Git 수집기 후보. 실제 실행/OS 통합 NOT_TESTED |
| `scripts/g2_single_helper.py` | `source_checkpoint()`와 필수 CLI binding 추가. prepare에서 native API 준비 전, Job 생성 전, backend 생성 시 검증. 고정 manifest를 원장에 기록 |
| `scripts/g2_job_list_native.py` | constructor와 Create dispatch에 caller source guard 요구. 기존 BLOCKED 유지. source guard 없는 직접 wrapper는 차단 뒤에도 무조건 거부 |
| `scripts/check_g2_static.py` | 기존 retained backend 구조 조건을 source guard 인자가 추가된 실제 호출과 맞춤. 조건 수24 유지 |
| `scripts/test_g2_source_synthetic.py` | fake Git/파일/G1 anchor/시각, AST, 기존 순수 회귀를 한 fail-fast suite에 배치 |

제품 Worker/SourceSession/View/Capability/보호 opener/Path/SHA/ACK/fencing/Gradle 의존성/DB/API/config 변경0이다. 기존 pure controller의 ownership/cleanup 처리와 factory lifecycle 정책은 바꾸지 않았다.

## 고정 manifest와 외부 관측 계약

고정 목록은 Python 소스10개와 외부 수집기1개다. 테스트·AST checker는 실행 도구 의존 목록이 아니며 별도 test 원장의 hash 목록에 기록한다.

```text
g1_empty_job.py
g2_controller_contract.py
g2_job_list_contract.py
g2_job_list_native.py
g2_lifecycle_contract.py
g2_marker_helper.py
g2_safety_contract.py
g2_single_helper.py
g2_source_contract.py
prepare_g2_source_preflight.ps1
windows_job_model.py
```

각 파일은 원래 byte의 길이와 SHA256을 기록한다. `파일명:길이:소문자SHA\n`을 위 순서대로 합친 ASCII byte의 SHA를 manifestSha256으로 쓴다. 행 추가/누락/중복 JSON key, 잘못된 크기/해시, manifest digest 불일치는 거부한다. Git의 줄바꿈 정규화와 실제 디스크 byte를 혼동하지 않으며 검증에는 실제 byte SHA를 사용한다.

외부 수집기의 후보 순서는 다음과 같다. 실행 결과가 아니라 코드로 작성한 절차다.

1. intended checkout은 수집기 자신의 `scripts/` 상위로 고정한다. Git 최상위 경로가 다르면 중단한다. 다른 worktree를 탐색하지 않는다.
2. `GIT_OPTIONAL_LOCKS=0`, `--no-optional-locks`, `core.fsmonitor=false`, `core.untrackedCache=false`로 Git 관측을 분리한다. HEAD와 전체 porcelain clean 상태를 읽는다. 추적 목록/skip-worktree·assume-unchanged 표식도 보수적으로 거부한다. 읽기만 하는 Git 명령의 정상 동작 자체는 이번에 실험하지 않았다.
3. 위11개 파일의 고정 byte manifest, 실행 Python 이미지 SHA, 기존 G1 receipt·summary 실제 SHA를 읽는다. reparse 경로·크기 불일치·조기 EOF는 거부한다. 이미 존재하는 파일/원장을 고치지 않는다.
4. HEAD와 clean 상태를 다시 읽는다. 두 HEAD 모두 인자로 고정한 sourceCommit과 같고 두 status 모두 빈 값이어야 한다. 수집 시작/종료·만료 시각은 정수 UTC ms로 기록한다. 최대 유효기간은 **수집 시작부터30초**, 연장·자동 갱신 없음이다. 이는 전체100/120초 budget의 확대가 아닌 추가 보수적 증거 시효다.
5. checkout 외부의 사용자가 소유한 parent 아래 신규 `g2-preflight-<runId>`만 만들고 marker와 `source-preflight.json`을 CreateNew로 쓴다. 출력은 경로 없이 runId/소스/manifest·증거 SHA만 공개한다. 기존 root가 있으면 덮어쓰지 않고 실패한다. 부분 기록 실패는 nonzero이며 자동 삭제·재시도하지 않는다.

G1 receipt `ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e`와 summary `bf2edb458a32544be8cfe06eb63efe9f64a4a113e12c042a3ace973bb6ef4cd0`는 소스에 고정한다. 새 G1 실행이 아니며 기존 빈 Job PASS를 child admission 승인으로 쓰지 않는다.

수집기의 예시는 별도 승인 전 **실행 금지**다. `SourceCommit/RunId/PythonImage/ExpectedPythonSha256/ExpectedWindowsBuild/OwnedParent`를 사전 고정해야 한다. 수집기는 Python/G2/Job/helper를 시작하지 않는다. 수집 결과의 evidenceSha256과 소유 파일 위치를 이후 G2 인자 `--source-preflight`, `--expected-source-preflight-sha256`으로 전달하는 계약만 추가했다. CLI 인자를 제공해도 G2 BLOCKED는 해제되지 않는다.

## G2 측 검증과 변경 감지

`verify_source_evidence()`는 evidence byte SHA→엄격 schema→sourceCommit=두 HEAD→두 clean 상태→runId/checkout token/Python SHA/build→시각→고정 manifest/G1 anchor→현재 byte 두 sweep 순으로 검증한다. checkout token은 정확한 canonical 경로 문자열의 UTF8 SHA이며 파일시스템 객체 identity나 ACL 증명이 아니다. UNKNOWN/미래/만료 시각은 거부한다.

`G2ControllerOwner.source_checkpoint()`는 외부 evidence의 정확한 UUID 경로/marker와 reparse 여부를 검사한다. 실제 읽는 source와 현재 Python executable byte를 제한된 읽기로 다시 hash하며, 검증 끝에도 시효를 확인한다. source 파일과 G1을 두 sweep 읽어 사이에 관측 가능한 변경도 거부한다. 현재 증거가 깨지면 새 manifest를 만들어 소급 승인하지 않는다. 원장의 `hashes`는 검증된 고정 manifest에서 복사하며 이후 독립 목록으로 덮지 않는다.

prepare의 source 검증은 `G2Api` 생성/OS preflight/Job 생성보다 앞이다. setup_job은 CreateJobObject 직전에 재검사한다. native backend constructor와 CreateProcessW dispatch도 같은 source guard를 요구한다. 기존 entrypoint/owner/native constructor/dispatch의 `execution_gate()/deny_native()`는 그대로 더 앞에 있으므로 이번 구현으로 실제 OS 경로가 열리지 않는다. R1의100초 정상 예산 검사는 별개이며 source 검사에 시간이 걸려도 native 직전 예산 거부가 남는다.

source/G1 재검사 한 번의 byte 합계 상한은12MiB, evidence64KiB, 단일 metadata 파일4MiB다. controller 측 신규 metadata 누적 읽기는16MiB 제한이다. 최종1B 크기변경 확인도 예산에 예약한다. 외부 수집기 총 metadata 읽기는16MiB, 생성물은 marker·64KiB 이하 증거로 제한한다. 이 범위는 logical payload0과 별개인 metadata 읽기다. 실제 제한 집행/실행 시간/Windows Job 메모리 측정은 하지 않았다. 이번 순수 suite는 작은 메모리 byte/자기 소스·새 JSON만 사용했다.

## 중요한 신뢰·TOCTOU 한계

- 외부 JSON은 **서명된 원격 증명이나 적대적 collector에 대한 attestation이 아니다.** 신뢰한 caller가 검토된 수집기를 실행하고 digest를 별도로 고정한다는 전제다. 증거·인자·현재 파일·관측 Git 상태를 모두 일관되게 위조하는 주체를 이 SHA만으로 판별할 수 없다. 임의로 sourceCommit 문자열만 바꾸는 불일치는 거부하지만 전체 위조 방지로 표현하지 않는다.
- 두 Git 관측은 비원자적 snapshot이다. 관측 후 HEAD/index/clean 상태 변경을 G2 내부가 새 Git 명령으로 조사하지 않는다. 현재 source byte mismatch는 거부하나 metadata만 바뀌거나 ABA로 복원되는 변경은 검출되지 않을 수 있다. 시효30초는 freshness를 제한할 뿐 이 문제를 제거하지 않는다.
- 두 파일 sweep 뒤 마지막 읽기와 실제 C 호출 사이에도 race가 있다. file size/mtime/경로 token이 내용 불변을 보장하지 않는다. callback이 관측 때 같은 byte를 반환했다가 뒤에 바뀌는 반례는 새 testcase에서도 **실행 허가 false/TOCTOU 제거 false**로 남긴다. 이런 경계를 완전히 fail-closed로 집행하는 source lifetime은 미구현이며 G2 BLOCKED를 유지한다.
- Python 모듈은 검증 전에 이미 import됐을 수 있다. disk byte hash는 이미 로드된 code object와 같다는 증명이 아니다. executable SHA도 loaded DLL/stdlib/site customization/OS 공급망 전체 hash가 아니다. 외부 Git 실행 이미지/환경 자체도 별도 신뢰 경계이며 이번에 검증하지 않았다.
- UNKNOWN native 반환, creator 사망, hang, 지속 OOM, attribute backing/열린 Job pin의 회수 P1은 이 P2와 별개다. 증거가 잘 결합됐다고 이를 회수 성공으로 바꾸지 않는다. [잔여 P1 리뷰](g2-native-residual-risk-review-159.md)의 NO-GO는 그대로다.

## 단일 실행 결과와 중단

- runId **`e2ffede98a9f470fac4e8ad9aa1fb56c`**, 실행 source **`5119179f211f78bf7d20612024f1d32fdd64510d`**. 실행 전 실제 checkout HEAD/clean을 외부 Git 확인으로 고정했다. 이것은 외부 수집기 통합 실행이 아니다.
- **suite1회 / tests41 / PASS40 / FAIL1 / ERROR0 / skip0 / exit1**. fail-fast로 이후 기존178개는 **NOT_RUN**이며 skip counter0과 구별한다. 재실행0, 실패 뒤 코드 수정0.
- source 계약39개는 실행 PASS였다. safety 누락/HEAD·dirty·source/run·시효·환경·manifest digest·missing file·두 sweep 변경·G1 불일치·증거 오류와 fake controller의 source 거부/최초 오류 보존/empty Job 모델 정리를 확인했다. G1은 source testcase에서만 fake anchor로 치환했고 원본을 고치지 않았다.
- 새 AST testcase2개 중 import closure/PS 고정 목록 대조1개는 PASS. 두 번째 `SourceStaticTests.test_source_checks_before_native_and_no_git_subprocess_in_g2`는 FAIL이다. 원장은 AssertionError 유형만 공개하며 경로·stack은 기록하지 않는다.
- 정적 원인: 검사가 호출 여부 대신 모든 Name/Attribute 식별자에 `system`을 금지한다. `g1_empty_job.preflight`의 `mask, system = C.c_size_t(), C.c_size_t()`와 affinity 출력 변수도 걸린다. 이는 OS 명령 실행 관측이 아니다. 검사 수정은 **Call의 callee 판정**으로 제한해야 하며, 수정·재검증은 별도 후속 승인 전 진행하지 않는다. 단순히 `system` 전체 금지를 삭제해 실제 `os.system`도 놓치게 해서는 안 된다.
- 위 testcase는 뒤쪽 `sys.modules` 부재 assertion까지 도달하지 않았다. 원장의 `nativeModulesImported=false`는 runner의 정적 import 설계 표기이며 그 assertion이 실행됐다는 독립 증거가 아니다. 실행 script는 pure contract/controller/fake만 import했고 native/G2/helper/외부 수집기를 import·호출하지 않았다.
- 기존 구조 AST24조건은 실패 뒤 자료 수집에서24/24였다. 새 testcase FAIL을 상쇄하지 않으며 전체 PASS로 재분류하지 않는다. 사전 Python AST parse5개와 초기 PS parse(errors0)는 실행 전 정적 점검일 뿐 collector 실제 실행이 아니다. PS parse 뒤 추가된 작은 코드까지 OS/runtime 지원이 검증됐다는 주장도 없다.
- Python `-B`/3.12.1, executable SHA `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`. 외부 명령으로 감싼 pure test 경과0.312153초는 제품 성능이나 hash 비용 측정이 아니다.

[새 FAIL 원장](g2-source-preflight-e2ffede98a9f470fac4e8ad9aa1fb56c-evidence.json)의 SHA256은 **`0da3a53d44b32c53653f4156c65a0255ee597367f22277e99ace657b38bae322`**다. testcase별 상태와 도구별 실제 byte hash가 들어 있다. 기존178/AST24, G1 PASS, PID2 FAIL, 합성48/37/37/63/68, 모든 이전 raw/receipt/summary는 diff 밖이며 기존 SHA 불변을 다시 대조한다. 실제 Windows/WinAPI/Job/helper/G1/G2/JVM/JUnit/Gradle 실행0회, 서비스/네트워크/DB/S3/Blender0회다.

## 다음 검토 gate

현재 필요한 최소 후속은 실패한 새 AST 검사의 false positive를 call-site 단위로 재현·보완하고, 미도달178 회귀를 포함한 **별도 승인된 순수 검증**을 새 원장으로 수행하는 것이다. 이번에 자동 착수하지 않는다. 그 뒤에도 외부 PS 수집기/runtime/실제 clean Git 수집 흐름은 NOT_TESTED이며, 사전 source 불변성·import/DLL 신뢰 경계와 기존 회수 P1을 해결 또는 별도 사용자 판단 없이 G2를 열 수 없다.

원격 Draft PR #205만 갱신한다. C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. PR ready/merge/issue close/실제 G2/후속 실행은 하지 않고 리뷰를 기다린다.
