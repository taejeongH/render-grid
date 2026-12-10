# PowerShell 수집기 → G2 Python 증거 전달 경계 정적 리뷰

## 결론과 검토 범위

**코드로 확인된 좁은 결함4개를 TEST-only로 보완했고, 단일 순수 suite292개는 PASS_SYNTHETIC_ONLY다. 실제 PowerShell/Git 수집과 native 안전성은 입증하지 않았다. G2 BLOCKED/NO-GO를 유지한다.** 디렉터리 배타 소유권, 외부 실행 환경/자원, TOCTOU와 기존 미회수 P1은 여전히 해결되지 않았다. 위험 수용·실행 승인을 사용자 대신 결정하지 않는다.

시작 시 remote PR #205 HEAD `4fcc00777088c1a7929ca6ce29787bfa6a263ab7`, main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, OPEN Draft와 자기 checkout clean을 확인했다. 같은 native 대화의 현재 turn과 자신만 활성인 agent 목록을 대조했다. 다른 thread/PR/worktree를 만들거나 변경하지 않았다.

새 실행 source는 clean 커밋 **`f4c6ef787e2d5a27c50861e7ecf3f656393dab1f`**다. 이후 변경은 문서/새 원장뿐이다. 실제 PowerShell 스크립트·파서·수집기, Git preflight, WinAPI/Job/helper/G1/G2/JVM/JUnit/Gradle/Blender/Worker/서버 실험은0회다. 작업 사전 상태 확인·커밋을 위한 Git metadata 명령과 실제 수집기 실행을 구별한다.

## 위험 분류와 최소 수정

P0 신규 확인 없음은 전체 안전성 입증을 뜻하지 않는다. 아래 실제 장애/공격 재현은 없으며 코드·공식 계약·합성 모델의 범위를 구분한다.

| ID / 등급 | 파일·함수·입력 경계 | 반례/근거·확실성 | 이번 처분 |
|---|---|---|---|
| S1 **P1** marker 덮어쓰기 | PS runRoot의 Test-Path→CreateDirectory→WriteAllText | 사전 검사 뒤 다른 actor가 root/marker를 만들면 CreateDirectory는 기존 directory를 반환할 수 있고 WriteAllText는 기존 파일을 truncate한다. 공식 API 계약으로 확인한 경로이며 실제 race는 미실행 | marker도 **FileMode.CreateNew/Share.None+Flush**로 변경. 기존 marker를 덮는 좁은 경로만 차단. root 배타 소유권은 S5에 남음 |
| S2 **P2** JSON build 타입 | `g2_source_contract.verify_source_evidence` | Python에서 `22631.0 == 22631`이 참이었다. 기존 검사는 caller 값만 int 확인해 JSON float도 수용 | evidence `windowsBuild`도 정확히 int인지 확인. float/string/bool 거부를 순수 검증 |
| S3 **P2** 파일 읽기 예산 사후 검사 | PS `Read-Bounded`, G1 두 파일/image 읽기 | source 합계 뒤 G1을 읽고 나서 hash/전체 한도를 검사했다. 허용된 단일 크기들이 누적 상한을 넘기고 나서 거부되는 조건이 가능. 축소 숫자 모델로 설명, 실제 대형 파일0 | 모든 Read-Bounded 진입에서 length+EOF1B를 **읽기/할당 전에 누적 예약**.16MiB 초과면 시작 안 함. 실패 예약 환불/재시도 없음 |
| S4 **P1** checkout guard 순서 | PS 첫 Read-Git 이전 | source file의 ancestor reparse 검사가 원래 파일 hash 단계에 있어 첫 Git metadata 조회보다 늦었음. lexical GetFullPath만으로 junction 대상이 자기 checkout임을 보장 못함 | checkout directory/ancestor reparse 거부를 **첫 실제 Read-Git 전에** 이동. 검사 후 교체는 미해결 |
| S5 **P1 미해결** root 배타 소유권 | PS Test-Path/CreateDirectory/marker; Python expected_root/marker | CreateDirectory는 exclusive mkdir이 아님. marker가 없는 다른 actor의 directory 또는 경로 교체를 marker CreateNew만으로 소유 증명할 수 없음. ACL/상대 writer 배제는 미확인 | 현재 G2 BLOCKED 유지. 실제 실행 전 trusted parent와 exclusive 소유 수명 계약이 필요. ACL 변경/권한 실험/기존 파일 삭제는 하지 않음 |
| S6 **P1 미해결** 외부 실행·자원 신뢰 | PS `Read-Git`, 출력 수집/예산; collector→G2 두 root | `& git`의 실제 image/alias/config와 command 종료 시한을 여기서 attestation하지 않음. stdout는 `$lines`로 materialize하며 controller heap은 Job 밖. preflight root와 G2 root의 합산 host 책임도 명시 재검토 필요 | read-only라는 말만으로 child/시간/메모리 안전을 보증하지 않음. 실제 Git 설정/필터·submodule 동작은 미검증이며 실행 전 별도 gate 필요 |
| S7 **P2 미검증** PS 버전·인코딩·파이프 타입 | PS5.1/7.x, byte[] 반환, ConvertTo-Json | 소스 문자열/공식 문서는 검토했지만 실제 parser/serializer/line pipeline을 호출하지 않음. Unicode source·숫자/배열 직렬화의 실제 버전 차이는 미검증 | 모델 PASS를 cross-language runtime PASS로 쓰지 않음. 지원 버전/배포 인코딩의 별도 고정·검증 필요 |
| S8 **P2 잔여 관측 한계** 저장·정리 실패 원인 | PS Write/Flush/finally Dispose, env 복원 | 예외면 뒤의 summary를 출력하지 않는 구조. 다만 Dispose/env 복원까지 실패하면 최초 원인을 구조화해 보존하는 별도 collector 원장이 없음. 실제 ErrorRecord/내부 cause 형태는 미검증 | 성공으로 승격하지 않음. 부분 root/file은 자동 재실행/무단 삭제하지 않으며 cleanup 미확정으로 남겨야 함 |

공식 근거: [WriteAllText](https://learn.microsoft.com/en-us/dotnet/api/system.io.file.writealltext), [CreateDirectory](https://learn.microsoft.com/en-us/dotnet/api/system.io.directory.createdirectory), [FileMode.CreateNew](https://learn.microsoft.com/en-us/dotnet/api/system.io.filemode). 첫 둘은 기존 대상의 overwrite/비배타 directory 생성 조건을 설명하고 CreateNew는 기존 파일 거부 계약을 제공한다. 이 계약을 실제 Windows race/ACL 보호 PASS로 확대하지 않는다.

기존 UNKNOWN native 반환·creator death·native hang·지속 OOM·Attribute List backing/Job handle pin 미회수 P1도 독립적으로 그대로다. S1~S4 보완은 이 회수 보증을 제공하지 않는다.

## 양쪽 데이터 계약과 golden 모델

| 경계 | 정적 대조와 실제 순수 검증 | 남는 한계 |
|---|---|---|
| SOURCE_FILES | Python/PS 양쪽11개 순서·이름을 source 문자열로 대조. safety module 포함, hash callback의 파일 set 정확 일치 | 실제 PS 배열 생성/byte[] 전달은 미실행 |
| 파일 길이·SHA | 파일 원래 byte를 hash. Python은 int 길이/소문자64hex/크기/정확 set을 요구. PS는 bounded byte buffer와 SHA.ToLowerInvariant | FS read race/이미 로드된 code object와의 동일성은 아님 |
| canonical | `name:length:lowercaseSHA`에 **ASCII/LF**, 마지막 LF 포함. 고정 `abc`의 SHA `ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad`와11개 고정 이름의 Python 참조 모델 대조 | .NET/PS의 실제 문자열 interpolation·culture 동작은 검증하지 않음 |
| JSON 원본 byte | PS source는 UTF8.GetBytes(ConvertTo-Json -Depth10 -Compress). Python은 실제 raw SHA를 먼저 확인. 키 순서/공백/escaped key가 달라도 **각 raw의 SHA를 따로 고정**하면 같은 데이터로 파싱 가능 | 두 serializer가 같은 raw bytes를 낸다고 주장하지 않음. 다른 raw에 이전 SHA를 붙이면 거부 |
| JSON 엄격성 | nested duplicate key, BOM/불완전 JSON, build float/string/bool, manifest length 문자열, schema/time의 불명확 타입 거부 | unsigned caller/collector 전체를 일관되게 위조하는 actor에 대한 인증은 아님 |
| Git stdout | PS의 line join은 소스상 Trim/대소문자 변경 없음. Python 모델에서 empty/multiline/추가 newline과 exact HEAD 비교 | native stdout의 CRLF/PS 파이프 enumeration/locale은 미실행 |
| `ls-files -v` | 고정 pathspec 목록의11행/H prefix를 확인. lowercase assume-unchanged·S 등은 보수적 거부하는 의도 | H는 그 자체로 clean 증명이 아님. 실제 반환 파일명 확인은 명령의 filter/trusted Git에 의존하며 runtime 검증 없음 |

새 golden/fake20개 중12개는 canonical·JSON·타입/encoding,1개는 Git line-join 설명 모델,2개는 marker/partial write,2개는 budget 예약,3개는 PS source guard/직렬화 규칙·순서의 텍스트 확인이다. `abc` 외 실제 렌더/큰 파일은 없고 fake filesystem은 메모리 dictionary다. Windows file I/O를 구현·실행한 모델이 아니다.

PowerShell source의 `return ,$buffer`는 byte[]를 단일 객체로 전달하려는 패턴이며 `[ordered]`와 고정 순서를 사용한다. 이것이 실제 설치 버전에서 예상 타입을 반환함을 이번에 입증한 것은 아니다. JSON 의미와 byte fingerprint를 구별했기 때문에 runtime이 다른 encoding/타입을 내면 원본 SHA나 Python schema 검증에서 거부되어야 한다. 거부 동작의 전체 PS→Python 통합은 NOT_TESTED다.

공식 문서상 [ConvertTo-Json](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.utility/convertto-json)은 버전별 직렬화 차이가 있으며 [문자 인코딩](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_character_encoding)은 Windows PowerShell의 UTF-8 무BOM source 해석 차이를 설명한다. **source 파일 인코딩과 evidence UTF8 byte는 별개**다. 한국어 주석/메시지를 포함한 script의 PS5.1/7.x 지원은 아직 선언하지 않는다. [타입 변환](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_type_conversion)의 암시적 변환도 실제 버전·culture 증거로 대체하지 않는다.

## 관측과 인자 주장의 분리

| 값 | PS 수집기 source에서의 출처 | Python binding/검사 |
|---|---|---|
| sourceCommit / runId | 사전 고정한 caller 인자 | HEAD 두 값/source/run exact 일치. 다른 run/소스는 거부 |
| headBefore/After, statusBefore/After | 외부 Git stdout를 읽는 후보 코드 | 두 HEAD=source, 두 status='' 요구. 이번에는 실제 관측 안 함 |
| manifest 각 SHA/bytes | 외부 파일 read/hash 후보 코드 | 정확한11개 set, manifest digest, 현재 byte 두 sweep |
| checkoutToken | lexical GetFullPath 경로의 UTF8 SHA | Python resolve 기반 checkout 경로 문자열 SHA와 exact 비교. 파일 객체 identity 아님 |
| pythonSha256 | caller expected SHA와 외부 PythonImage 파일 byte hash 대조 | 실제 사용 중인 sys.executable byte를 다시 hash. 뒤 prepare에서도 expected image SHA 대조 |
| windowsBuild | **ExpectedWindowsBuild 인자 주장**, PS가 실제 OS build를 관측하지 않음 | 엄격 int binding 후, prepare가 sys.getwindowsversion과 별도 비교하도록 코드가 있음. 이번에 실행 안 함 |
| G1 receipt/summary | 고정된 과거 raw의 byte SHA | 양쪽 고정 SHA, prepare의 기존 baseline 추가 확인. 새 G1 PASS 아님 |
| 시각 | 외부 UtcNow 두 값 + 시작30초 만료 | before≤after≤now<expires, 최대30초, checkpoint 끝에도 만료 확인 |

증거는 인증 서명이 아니다. 외부 collector가 실제로 성공 종료했고 반환한 SHA가 그 run의 신규 파일과 같다는 handoff 책임을 caller가 가져야 한다. 현재 scalar 인자만으로 caller/collector를 cryptographically attestation하지 않는다. 실패한 collector가 남긴 bytes를 나중에 임의로 hash해 새 성공 증거로 소급 승인하면 안 된다.

두 Git 관측은 비원자적이며 status clean도 파일 불변을 잠그지 않는다. porcelain v1은 파싱 목적의 안정된 형식이지만 `--untracked-files=all`은 ignored 파일 전체를 보장하지 않는다. 고정 소스 목록은 별도 추적 여부/byte hash로 제한한다. Git 실행 image/config/filter·alias 신뢰와 실제 출력 상한은 이번에 보장하지 않았다. [git status](https://git-scm.com/docs/git-status), [git ls-files](https://git-scm.com/docs/git-ls-files)

## 경로·파일·오류 처분의 코드 검토

- checkout은 script parent로 정하고 Git top-level과 **case-sensitive exact 문자열**로 비교한다. Windows의 case-insensitive 경로가 같은 객체여도 case/8.3/resolve 표현이 다르면 거부될 수 있다. 이는 availability 측면의 보수적 false negative이며 경로를 느슨하게 바꿔 통과시키지 않았다.
- source와 parent ancestor reparse 검사를 source에 두고, 이번에는 첫 Git 앞에도 checkout guard를 두었다. `GetFullPath`는 파일 객체 불변성/ACL 소유권 증명이 아니며 검사 직후 symlink/junction/path 교체와 hardlink는 배제하지 못한다.
- OwnedParent는 caller 인자다. directory인지·checkout 내부가 아닌지·ancestor reparse가 아닌지 확인해도 caller의 **실제 배타 소유권**을 자동 입증하지 않는다. CreateDirectory 뒤 다른 actor가 만든 marker-less root에 들어가는 race도 남는다. marker와 evidence의 CreateNew는 기존 파일 덮어쓰기만 보수적으로 거부한다.
- 부분 marker/evidence, Flush 실패, read/JSON 오류는 summary 이전에 예외로 실패하는 후보 경로다. 자기 root 생성이 완결됐다는 증거가 없으면 외부/기존 자료를 정리하지 않는다. 실제 생성이 없던 이번 리뷰의 cleanup 대상은0이며 실제 저장·Flush·Close 성공으로 기록하지 않는다.
- 읽기 예약은 source뿐 아니라 G1/image를 포함하며 allocation/open 전 length+EOF1B를 계산한다. 실패 예약을 되돌려 무한 재시도할 경로는 추가하지 않았다. 그러나 Git stdout·.NET/Python controller heap·directory metadata·handoff root와 G2 root의 전체 자원을 이 파일 읽기 카운터 하나로 집행한다고 주장할 수 없다.
- PowerShell try/finally의 Dispose 또는 환경 복원도 실패할 수 있다. 최초 오류와 cleanup 오류를 collector 전용 structured receipt로 함께 보존하는 계약은 미구현이다. G2 controller의 기존 firstFailure/secondary/cleanup 회귀 PASS와 이 PS 경계를 혼동하지 않는다.

## source guard와 실행 차단 순서

`G2ControllerOwner.__init__`, 각 owner IO 메서드, native constructor/dispatch는 기존 `deny_native()`를 먼저 호출한다. `execute/try_create`는 execution_gate의 BLOCKED를 먼저 반환하며 직접 native wrapper의 fallback도 금지한다. 새 evidence 인자를 넣어도 이 gate는 열리지 않는다.

차단을 가정상 넘긴 코드 순서를 정적으로만 보면 `prepare.source_checkpoint`는 G2Api/OS preflight보다 먼저, `setup_job.source_checkpoint`는 CreateJobObject보다 먼저다. backend constructor와 CreateProcess dispatch에도 source_guard가 있다. 읽기/hash 검증은 Windows 호출을 새로 시작하는 허가가 아니며 `executionAuthorized=false`다. 이 순서와 G2/native/helper import 부재는 현재 suite에서 AST/모듈 상태로 확인했으며 실제 native 호출을 행사한 것은 아니다.

파일 double sweep와30초 freshness는 관측 가능한 mismatch/expired/dirty/missing/partial/cross-run/cross-checkout 증거를 거부한다. 마지막 read 뒤 변경·복원/HEAD 변화, clock 이상, 이미 import된 module, loaded DLL은 여전히 미증명이다. 검사 중 source mutation을 검출하는 것과 source generation의 불변성을 잠그는 것은 다르다.

## 새 검증 원장

- runId **`0ba01a798bac4c759a67e529bedb98e0`**, 실행 source **`f4c6ef787e2d5a27c50861e7ecf3f656393dab1f`**.
- **suite1회 / planned292 / executed292 / 고유292 / FAIL0 / ERROR0 / skip0 / NOT_RUN0 / exit0**. 자동 재실행0회.
- 새 WireTests20개와 기존272개를 **현재 소스에서 전부 실행**했다. 과거272 PASS를 대입하지 않았다. 기존 그룹은 P2 39, 구조 testcase2, Call44, alias9, R1/R5/UNKNOWN/controller178이다.
- 구조 AST 조건24/24. import 부재 assertion 도달=true, 실제 sys.modules의 G2/native/helper 없음. Python10개 source Call 분석의 unresolved1,217개는 별도로 남기며 모두 안전하다고 해석하지 않는다.
- [새 JSON](g2-preflight-wire-0ba01a798bac4c759a67e529bedb98e0-evidence.json)의 SHA256은 **`ac41f499fb9b692b18fb42200838d7a193834877f68f02866ae1433e2183b8c4`**다. source/tool byte hashes, 실행 case, golden 모델과 미실행 항목을 보존했다.
- Python `-B`/3.12.1, interpreter executable SHA `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5`. controller 관측 경과0.5052315초, 새 JSON162,914B는 순수 검증의 자료이며 제품 성능·물리 IO/CPU 개선 주장이 아니다.
- 이번 source 정적 구문 확인은 Python2개 파일의 AST/import 읽기뿐이다. **PowerShell parser/serializer·외부 수집기·실제 Git preflight/OS probe 실행0회**, native/Job/helper/G1/G2/JVM/JUnit/Gradle/서비스/DB/S3/Blender/Worker 실행0회다. 새 fixtures는 fake bytes/dictionary뿐이며 권한/버전 삭제/GC는 하지 않았다. 실제 Job 예산 집행 PASS도 주장하지 않는다.

## 다음 승인 전 조건

S5/S6의 소유권·외부 명령/자원 신뢰와 기존 native 미회수 P1이 남아 있으므로 이 결과로 실제 G2를 승인할 수 없다. 지원 PowerShell/.NET/Git/runtime image·source 인코딩, canonical path 정책, collector exit0/신규 파일 hash/summary 전달, 전체 host·controller resource 및 오류 보존 계약이 우선 검토돼야 한다. 실제 통합을 제안하려면 미검증·잔여 위험을 포함한 별도 명시 승인이 필요하며 이번에 요청하거나 실행하지 않는다.

기존272 원장과 두 FAIL/G1/PID2/합성48·37·37·63·68·178 및 모든 raw는 수정하지 않는다. 제품 변경0, A full SHA/B 비권고, C1 HOLD, D2 미착수, #157/#159 OPEN, PR #205 Draft·미병합/G2 BLOCKED를 유지한다. ready/merge/issue close/후속 자동 실행 없이 리뷰를 기다린다.
