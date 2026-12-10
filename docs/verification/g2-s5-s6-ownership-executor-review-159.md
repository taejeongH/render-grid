# S5 소유권 / S6 외부 Git·자원 경계 정적 판단

## 결론과 수행 범위

**S5 P1 미해결, S6 P1 미해결이며 G2 실행 NO-GO다.** 현재 source의 확인 항목만 추가로 비교해 통과시킬 수 있는 협소한 결함이 아니라, 누가 디렉터리와 외부 실행을 소유·집행하는지에 관한 계약이 부족하다. 실제 Windows/FS/Git 동작 확인 없이 가정적인 owner/executor를 구현하거나 합성 PASS로 승인하지 않는다. 이번 변경은 이 보고서, README, 독립 정적 원장뿐이다.

고정 검토 source는 PR #205 **`582cd4747eb39612054ca452abc7b9115f243594`**다. 시작 시 remote HEAD와 main/base **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**, OPEN Draft, 소유 checkout clean을 대조했다. 동일 native 대화의 이번 turn이 진행 중이고 활성 agent는 자신뿐임을 확인했다. 다른 thread/PR/worktree를 생성·변경하지 않았다.

새 코드/계약/TEST runner 수정0, 새 unit·synthetic suite0회, AST suite0회다. 실제 PS/.NET parser/serializer/collector, Git preflight, WinAPI/Job/helper/G1/G2/JVM/JUnit/Gradle/Blender/Worker/서버 실험0회다. 코드가 그대로이므로 기존292 회귀를 불필요하게 재실행하지 않았다. 과거292 PASS_SYNTHETIC_ONLY는 과거 실행 source `f4c6ef787e2d5a27c50861e7ecf3f656393dab1f`의 근거로만 유지한다. 이번 정적 판단을 새 PASS로 표기하지 않는다.

## 위험별 근거와 확실성

P0 신규 확인 없음은 전체 안전성 입증이 아니다. 아래의 코드 사실과 조건부 반례를 실제 사고/침해 관측으로 해석하지 않는다.

| ID / 등급 | source·함수 | 확인된 사실 / 조건부 반례 | 판단 |
|---|---|---|---|
| S5-1 **P1** 배타 생성 미입증 | PS runRoot Test-Path→Directory.CreateDirectory→marker/evidence CreateNew | 디렉터리가 사전 검사 뒤 선점되면 .NET 생성은 기존 directory를 반환할 수 있다. marker가 아직 없으면 두 파일 CreateNew 모두 성공할 수 있음. 공식 계약과 코드로 설명되며 실제 race는 미실행 | root를 배타 생성했다는 근거가 아님. **BLOCKED** |
| S5-2 **P1** parent·root identity 수명 | PS parent/ancestor reparse 검사, Python `source_checkpoint.bounded` | path 검사 뒤 parent/root 교체 가능성을 파일 객체 handle/identity로 고정하지 않음. lexical 경로와 nonce가 같아도 다른 객체일 수 있음 | 재검사 횟수 추가만으로 해결 불가. **BLOCKED** |
| S5-3 **P1** writer/ACL·hardlink | PS FileShare.None은 쓰는 동안, Python marker·hash는 읽는 순간 | handle close 후 writer 배제/ACL·같은 사용자 프로세스 충돌/추가 hardlink 경로를 검증하지 않음. 내용이 맞는 marker를 다시 쓸 수 있다는 가능성은 소유권과 별개 | hardlink/reparse·권한의 실제 검증 없음. **BLOCKED** |
| S5-4 **P2** marker 증거 범위 | `.g2-preflight-owned` = 공개 runId32B, exact expected_root | 잘못된 경로/runId/변경된 내용의 snapshot은 거부하지만 작성자 인증이나 exclusive owner proof는 아님 | 현재 content binding을 유지하고 권한 증거로 승격하지 않음 |
| S6-0 **P1** 수집기 승인 gate의 위치 | PS entrypoint와 G2 `execution_gate` | PS source는 인자 검증 뒤 Read-Git으로 진입하는 경로가 있다. **Python G2의 기계적 BLOCKED가 독립 PS 수집기까지 차단하지 않는다** | 이번 실행 승인 없음. 실제 수집 전 별도 기계적/운영 승인 경계 검토 필요 |
| S6-1 **P1** 실행 이미지·설정 신뢰 | PS `Read-Git`의 `& git ...` | command resolution을 absolute git.exe/hash로 고정하지 않음. alias/function/PATH/profile·config/attribute 출처도 attestation하지 않음 | 인자 배열과 read-only command만으로 안전 executor가 되지 않음. **BLOCKED** |
| S6-2 **P1** 출력·시간·RAM/프로세스 | `$lines = & git ...`, LASTEXITCODE, join | stdout를 반환 후 검사하며 byte cap/stream backpressure·Git process ownership/종료 감시·timeout이 없음. Job은 Python G2에서 나중에 생성 | 사후 출력 검사/TTL로 native 자원을 소급 제한할 수 없음. **BLOCKED** |
| S6-3 **P1** 합산 저장 공간 책임 | PS preflight root, `G2Artifacts.owned_bytes/write` | 각자 자기 파일/root를 계수하지만 두 root·외부 raw/log/staged/final 전체에 대한 공유 reservation이 없음 | 개별 한도는 전체16MiB 증명이 아님. 실제 peak/초과 관측은 없음. **BLOCKED** |
| S6-4 **P2** 시계·증거 수명 | PS beforeMs/afterMs·expires, Python CooperativeBudget | 첫 Git 호출은 beforeMs 이전.30초 UTC freshness와100/120초 monotonic cooperative는 다른 actor/start·목적 | freshness를 실행 timeout/cleanup deadline으로 취급 금지 |

Source 링크는 고정 HEAD 기준이다: [PS Read-Git/읽기 예산](https://github.com/taejeongH/render-grid/blob/582cd4747eb39612054ca452abc7b9115f243594/scripts/prepare_g2_source_preflight.ps1#L18), [Git 호출/시각](https://github.com/taejeongH/render-grid/blob/582cd4747eb39612054ca452abc7b9115f243594/scripts/prepare_g2_source_preflight.ps1#L64), [parent/root/marker](https://github.com/taejeongH/render-grid/blob/582cd4747eb39612054ca452abc7b9115f243594/scripts/prepare_g2_source_preflight.ps1#L115), [Python marker·source checkpoint](https://github.com/taejeongH/render-grid/blob/582cd4747eb39612054ca452abc7b9115f243594/scripts/g2_single_helper.py#L246), [G2 root 별도 계수](https://github.com/taejeongH/render-grid/blob/582cd4747eb39612054ca452abc7b9115f243594/scripts/g2_single_helper.py#L93), [G2 Job 생성](https://github.com/taejeongH/render-grid/blob/582cd4747eb39612054ca452abc7b9115f243594/scripts/g2_single_helper.py#L314).

## S5: 보장, 조건부 추론, 미검증

**공식 계약으로 보장되는 좁은 사실:** FileMode.CreateNew는 대상 파일이 이미 있으면 실패한다. Directory.CreateDirectory는 기존 directory를 반환할 수 있다. Win32 CreateDirectoryW는 이미 존재하는 이름에 ERROR_ALREADY_EXISTS를 반환하는 별도 계약이다. 하지만 atomic한 생성 성공 하나도 이후 parent/root 교체, 다른 writer 배제, 모든 후속 path open의 identity까지 자동 보장하지 않는다. [FileMode](https://learn.microsoft.com/en-us/dotnet/api/system.io.filemode), [Directory.CreateDirectory](https://learn.microsoft.com/en-us/dotnet/api/system.io.directory.createdirectory), [CreateDirectoryW](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createdirectoryw)

**정적 반례의 순서 — 실행한 시나리오가 아니다:**

1. collector가 `Test-Path(root)=false`를 읽는다.
2. 제3자가 같은 root를 marker 없이 먼저 만든다.
3. .NET CreateDirectory가 그 directory를 반환한다.
4. collector의 marker CreateNew와 evidence CreateNew가 둘 다 성공할 수 있다.
5. Python은 예상 경로·runId marker·SHA가 맞는 snapshot을 볼 수 있다. 이 사실만으로 root 생성 주체를 구분할 수 없다.

이 반례는 기존 marker overwrite가 수정되지 않았다는 뜻이 아니다. overwrite는 CreateNew로 방어하는 좁은 계약이고, 새 파일을 어느 directory에 만들었는지가 별도 문제다. 사전 Test-Path나 이름의 UUID 엔트로피는 배타 생성/소유권 증명이 아니다.

parent/root가 검사 뒤 교체되면 같은 문자열 경로로 다른 객체에 접근할 수 있다. reparse 검사·canonical string hash를 다시 읽어도 마지막 검사와 open 사이의 race가 남는다. NTFS hardlink는 여러 이름이 같은 파일을 가리키므로 reparse 검사만으로 모든 alias를 배제할 수 없다. 기존 marker 경로에 있던 hardlink도 CreateNew는 거부하지만 **생성 후** 다른 link를 통한 변경을 차단했다는 증거는 없다. [Hard Links and Junctions](https://learn.microsoft.com/en-us/windows/win32/fileio/hard-links-and-junctions)

### S5 최소 안전 계약 후보 비교 — 전부 미구현/미검증

| 후보 | 성립하려면 필요한 사실 | 한계/선택 |
|---|---|---|
| A 현재 path+marker+재검사 유지 | trusted parent에 경쟁 writer가 없다는 외부 전제 | 현재 코드가 그 전제를 증명하지 못한다. 소유권 보호 계약으로 단독 채택 **NO-GO** |
| B 외부에서 독점성이 확인된 private parent를 한 run 동안 임대 | 어느 actor가 언제 부여했는지, 다른 동일 사용자 process/제3자 writer·rename/delete 권한을 어떤 threat model로 배제하는지, 임대 종료/cleanup 책임 | ACL 이름만으로 증명 불가. 현재 marker-less run root의 선점 방지를 별도로 해결해야 함. 사용자 판단·플랫폼 검증 전 **HOLD** |
| C 원자적 exclusive root 생성+지속 identity/권한 수명 | 이미 존재한 root와 새로 만든 root를 구별하는 생성 결과, parent/root의 실제 identity와 후속 작업이 같은 객체에 결합됨, writer/교체 배제의 범위 | Win32 생성 API 추가만으로 끝나지 않는다. 반환 UNKNOWN/생성 후 handle 획득 사이·native 수명도 새 위험이다. 이번에 native/JNA/ACL 구현을 넣지 않음. **HOLD** |
| D 이미 생성된 root를 marker만으로 받아 사용 | 이전 owner/root 사용 이력·임대 증거 | 현재 정책을 완화하는 우회다. **금지** |

handle 기반 설계도 최종 component의 reparse 처리와 ancestor traversal을 구별해야 한다. `FILE_FLAG_OPEN_REPARSE_POINT` 같은 단일 flag를 전체 경로·writer 안전성으로 확대할 수 없다. 실제 FS handle/identity 정책은 별도 검증 대상이다. [CreateFileW](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilew)

필수 계약은 최소한 **새 root 생성의 확정 결과 + trusted parent/namespace의 임대 수명 + 같은 객체에 대한 작업 결합 + 명확한 cleanup 주체**다. 어떤 항목이든 UNKNOWN이면 root를 소유했다고 기록하지 않고 실패/BLOCKED로 보존한다. 생성 UNKNOWN에서 경로를 추측해 삭제하거나 marker를 덮어 복구하지 않는다. 부분 파일이 남았을 때도 identity/소유권이 불명하면 자동 cleanup하지 않는다.

## S6: 외부 명령은 별도 실행·신뢰 단계다

PowerShell command resolution에는 alias/function 등이 관여한다. 현재 `& git`는 absolute executable 선택이나 image hash attestation이 아니다. Git과 이름이 같은 function이 다른 출력을 내거나 LASTEXITCODE를 갱신하지 않는 경우도 별도 위협 가정이다. 명시적 argv가 shell 문자열 조합 위험을 줄이는 것과 실제 실행 프로그램을 고정하는 것은 다르다. [PowerShell command precedence](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_command_precedence)

Git의 `--no-optional-locks`/`GIT_OPTIONAL_LOCKS=0`는 **optional locking 작업을 하지 않게 하는 옵션**이다. sandbox, process limit, read-only filesystem capability, config/DLL 검증, timeout이 아니다. `core.fsmonitor=false`와 untracked cache 설정도 Git의 다른 모든 확장 기능을 차단하지 않는다. [Git options](https://git-scm.com/docs/git#Documentation/git.txt---no-optional-locks)

filter에는 외부 clean/smudge 또는 장기 process driver가 설정될 수 있고, hook 설정과 attribute/filter는 별개다. 현재 명령이 모든 hook/filter를 반드시 실행한다고 주장하지 않는다. 명령·Git 버전·파일 상태·config에 따른 실제 경로가 이 리뷰에서는 미검증이라는 뜻이다. submodule의 dirty/untracked 상태도 재귀 범위가 있을 수 있다. 현재 checkout에 이런 설정/실행이 존재했다는 관측은 없으며, 다른 사용자 config를 조사하거나 수정하지 않았다. [gitattributes filter](https://git-scm.com/docs/gitattributes#_filter), [Git config](https://git-scm.com/docs/git-config), [git status](https://git-scm.com/docs/git-status)

### 호출 수와 child0/active1 경계

정상 source에는 Read-Git 호출 지점이 **6개**다: top-level1, HEAD2, status2, ls-files1. 모두 조건을 통과했을 때의 정적 호출 지점 수이며 실제 PID나 실행 횟수 관측이 아니다. 현재 수집기·Git preflight 실제 실행은0회다.

실행 이미지가 진짜 git.exe라면 외부 stage는 Git 프로세스를 시작한다. 순차6회라는 사실은 filter/submodule 등 간접 child나 종료 뒤 남은 process를 포함한 peak1을 보장하지 않는다. PowerShell 수집기와 Git은 Python G2 Job이 만들어지기 전 actor이므로 **G2 active1/commit512MiB/CPU1 제한 안에 있다고 가정할 수 없다.**

기존 실제 G1의 child0 기준선, 미래 G2의 단일 non-Java helper, 외부 Git 수집은 세 가지 다른 scope다. G1 PASS를 외부 Git 생성 승인으로 쓰지 않는다. 외부 단계도 child0을 요구한다면 **현재 PS 수집기 방식은 사용 불가**다. 이를 Git1 허용으로 묵시적으로 바꾸지 않는다. watchdog/anchor/추가 helper·Job 밖 child를 넣어 이 모순을 우회하지 않는다.

### 출력·메모리·시각

`$lines = & git ...`는 stdout 결과를 materialize한 뒤 LASTEXITCODE와 문자열을 검사한다. 큰 dirty 출력이 최종 clean 검사에서 거부돼도 그 전에 든 메모리·실행 시간은 돌려받지 못한다. 나중에 문자열 길이를 잘라내는 것은 상한 집행도 정당한 evidence도 아니다. stdout와 stderr의 별도 cap, decoder 경계, 보존할 원본 digest/중단 이유, process 종료 관측을 신뢰 actor가 책임져야 한다. 현재 PS에 그런 bounded process I/O 수명은 없다.

| 시간/자원 | 현재 범위 | 대체할 수 없는 것 |
|---|---|---|
| PS30초 freshness | 첫 Git top-level 이후 beforeMs부터 afterMs·expires. UTC snapshot 시효 | 첫 호출 hang, 전체 collector 실행 종료, stdout allocation 상한 |
| G2 정상100초+cleanup20초 | Python started/monotonic 기준 cooperative checkpoint. native hang hard deadline 아님 | collector의 이전 시간·외부 Git cleanup/종료 |
| source read16MiB 예약 | Read-Bounded의 file byte+EOF probe와 Python metadata reader의 각 scope | stdout strings·PS/.NET/Python heap·모든 root의 합계 |
| G2 Job active1/512MiB/CPU1 | 승인·실행됐다면 연결된 helper의 Job 범위 | controller/PS/Git가 자동으로 그 Job 안에 있다는 주장 |

첫 Read-Git이 beforeMs 이전에 반환하지 않으면30초 판정까지 가지 못한다. 나머지 호출이 늦게 반환해30초 거부가 발생해도 그동안의 자원 사용은 이미 일어났다. 30초 시효가 만료됐다고 자동 수집·재시작·시간 재설정을 하면 안 된다. native hang/creator 사망에서120초 강제 종료 보장은 여전히 없다.

기존 active≤1/Job commit≤512MiB/단일 CPU affinity, Java heap≤128MiB(미사용), 새 host logical≤16MiB, 전체120초 cooperative(정리20초 포함), handshake≤5초를 늘리지 않는다. child0 단계에 임의 Git1을 더하지 않으며 source payload0과 metadata 읽기/출력/RAM을 같은 항목으로 뭉치지 않는다. 이번에 실제 제한을 집행하거나 센서로 측정한 것은 아니다.

### 합산 logical16MiB 책임

전체 새 파일 footprint는 개념적으로 `H(t)=C(t)+G(t)+L(t)+T(t)`다. C는 preflight root의 marker/evidence/metadata, G는 G2 root의 files/receipt/helper 기록, L은 별도 raw/private log, T는 동시에 존재하는 staged/tmp/복사본이다. 같은 파일을 중복 산정하지 않되, 어느 root에도 포함되지 않은 기록을 누락하면 안 된다.

PS가 evidence64KiB를 제한하고 G2Artifacts가 자기 root를16MiB 아래로 계수하는 것은 **공유된 H(t)≤16MiB ledger**와 동일하지 않다. 기존 ROOT_RESERVE를 외부 root까지 포함한 승인된 예산으로 소급 해석하지 않는다. 실제 합산 초과가 관측됐다는 보고도 아니다. 필요한 것은 생성 이전의 통합 reservation과 phase 간 반환/보존 책임이다. metadata 논리 읽기량·host 새 파일량·RAM commit은 서로 다른 센서/한도다.

## 최소 승인 전제와 중단 조건 — 설계만, 실제 gate 구현 없음

| 순서 | 필요한 계약/증거 | 현재 결론 |
|---|---|---|
| S5-A | threat model: parent에 누가 쓰고 교체할 수 있는지. 동일 사용자 병렬 process도 포함/제외를 명시 | 미확인 → BLOCKED |
| S5-B | exclusive 생성 결과와 객체 identity/임대 수명. existing root·marker만 있거나 UNKNOWN이면 소유 승격 금지 | 미구현/Windows 미검증 |
| S6-A | PS collector 자체의 승인 gate와 G2 gate를 분리. 외부 Git 프로세스가 허용되는지부터 명시 | 현재 별도 PS 기계적 gate 없음, 실행 승인 없음 |
| S6-B | 실제 Git 절대 image/bytes/runtime dependency 신뢰, command/config/attributes/env 범위, 허용 명령과 실제 child graph | 미고정. hooks 한 종류만 비활성화해서 해결했다고 주장 금지 |
| S6-C | 기존 신뢰 caller가 소유 process·bounded stdout/stderr·종료/cleanup을 관리. 실제 제한·권한·한도 충족이 불명확하면 시작하지 않음 | 현재 수집기에는 보장 없음. 새 watchdog/helper/native 우회 구현 금지 |
| S6-D | 두 root·raw/staged/final·controller RAM·metadata read를 분리한 통합 예산. 기존 한도 증액 없음 | 공유 reservation 설계 필요 |
| S6-E | collector/source freshness와 G2 started의 서로 다른 시계를 기록하고 전체 cooperative 예산·cleanup 잔여를 명시 |30초를 timeout으로 쓰지 않음. hang 잔여 위험 별도 |
| S6-F | collector 성공 exit·완결된 신규 파일·원본 byte SHA·source/run/owner binding·정리 결과를 한 run에 연결 | 수동 재hash/재분류로 실패를 성공 처리 금지 |

다른 선택지인 Git metadata 직접 parser는 subprocess0 장점이 있지만 refs/index·linked worktree·attributes/filter·submodule을 포함한 실제 clean 의미의 동등성 증명이 필요하다. 간단한 HEAD 파일 읽기를 Git clean 증명으로 바꾸는 우회는 권고하지 않는다. 이 PR에서 구현하지 않는다.

안전한 소유 process 실행기를 새로 제안하더라도 Create/Job membership/UNKNOWN cleanup은 기존 미해결 P1과 연결된다. 그 실행기를 이미 검증된 것으로 가정해 G2 gate를 bootstrap하지 않는다. 구현·실험·정책 완화 대신 지금은 설계 의존성과 미검증을 명시한다.

중단 조건은 parent/root/identity/ACL 신뢰 UNKNOWN, marker-less existing root, 생성 결과 불명, image/config/child graph 불명, 출력·메모리·시간·합산 저장 상한 미집행, stale/dirty/mismatched/partial evidence, collector exit/cleanup 미확정이다. 최초 원인과 정리 불확실성을 따로 보존한다. 다른 PID를 재open/추측 terminate하거나 경로를 추측 삭제하지 않는다. 첫 이상 뒤 자동 재시도0 원칙은 유지한다.

## 정적 원장과 이번 검증 수

독립 [정적 원장](g2-s5-s6-static-582cd4747eb3-evidence.json)의 reviewId는 `S5_S6_582cd4747eb3`다. 이는 실행 runId가 아니며 상태는 **BLOCKED_NO_RUNTIME_VALIDATION**이다. source byte SHA, 검토 시점, 과거 증거 hash, S5/S6 판정과 실행0 범위를 기록한다. 원장 SHA256은 **`0ec7395db0cf524821ddfbb22ee97706b87b6a35739c07a9eb188b6b2b5caf76`**다.

- 신규 테스트0회/신규 synthetic0회/AST suite0회. 정적 source와 공식 계약 읽기, Git diff 공백·변경 파일 경계 확인만 수행했다.
- 기존292 원장 SHA `ac41f499fb9b692b18fb42200838d7a193834877f68f02866ae1433e2183b8c4` 및 이전272·두 FAIL·G1·PID2·합성48/37/37/63/68/178의 주요 원장 SHA를 재확인한다. 과거 원본은 새 문서/원장과 별개로 보존한다.
- 실행 코드/TEST runner/정책/예산 변경0이므로 새 source의292 PASS를 만들거나 과거292를 재실행한 것으로 기록하지 않는다. 실제 WinAPI/Job/helper/native/G1/G2/JVM/JUnit/Gradle/PS/.NET parser/serializer/Git collector 실험0회, 실제 process/fixture cleanup 대상0이다.
- 제품/Worker/SourceSession/View/Capability/opener/Path/SHA/ACK/fencing/Gradle deps/DB/API/config 변경0. A full SHA/B 비권고, C1 HOLD/D2 미착수, #157/#159 OPEN, PR #205 Draft·미병합, G2 기계적 BLOCKED를 유지한다. 별도 PS collector의 기계적 gate 부재와 이번 실행 승인 없음을 혼동하지 않는다.

S5/S6와 기존 UNKNOWN/creator death/hang/OOM/Attribute List·Job 미회수 P1이 남아 있어 실제 G2 NO-GO다. 새로운 위험 수용·지원 플랫폼·집행 책임은 사용자가 명시 판단할 영역이며 이번 검토가 대신 승인하지 않는다. 보고 후 ready/merge/issue close/후속 실행 없이 리뷰를 기다린다.
