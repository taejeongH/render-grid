# S5/S6 해결 후보 비교 — 정책 선택 전 설계 판단

## 판정과 고정 source

**현재 S5/S6는 P1 미해결이고 G2 NO-GO다.** 이 문서는 후보와 필요한 계약의 비교이며 구현·실험·위험 수용·정책 선택의 승인이 아니다. 무조건 채택할 수 있는 하나의 해법은 없다. 외부 Git 허용 여부와 parent/writer 위협 모델을 사용자가 결정한 뒤에만 아래 조건부 권고를 좁힐 수 있다.

고정 검토 HEAD는 **`8231b964557992e7a03e7400146773853d09b265`**, remote main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. 시작 시 원격 HEAD/base·OPEN Draft·소유 worktree clean이 일치했다. 같은 native 대화에서 이번 turn만 진행 중이고 활성 agent는 자신뿐이었다. 새 thread/PR/worktree 생성·다른 worktree 변경은 없다.

이번 변경은 **새 보고서와 새 정적 원장 두 파일만**이다. README/이전 보고서/코드/TEST runner/설정/제품 파일 수정0이다. 새 unit·synthetic·AST suite0회, 실제 OS/PS/.NET parser/serializer/Git collector/WinAPI/Job/helper/G1/G2/JVM/JUnit/Gradle/Blender/Worker/서버 실험0회다. 과거292 PASS는 새 검증이 아니며 반복 실행하지 않았다.

## 1. 근거 수준과 child0의 정책 분기

| 구분 | 확인한 근거 | 이번에 말할 수 있는 범위 |
|---|---|---|
| **실제 과거 관측** | [G1 run 문서](g1-empty-job-run-159.md), [고정 receipt](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json)의 `scope=G1_EMPTY_JOB_ONLY`, `childProcessesCreated=0` | G1 빈 Job 한정 PASS. 외부 단계 전체의 영구 child0 정책을 증명하지 않음 |
| **현재 source 사실** | [G1 도구 경계](g1-empty-job-tool-159.md), [G2 도구 경계](g2-single-helper-tool-159.md), `execution_gate()` | G1은 생성 API 없는 child0 경로. G2 단일 helper 설계는 있어도 native 미검증/BLOCKED |
| **현재 요청의 명시적 제한** | 이번 docs-only 요청 | 이번에는 모든 후보의 실험·외부 process 실행0. 과거 승인으로 우회 불가 |
| **미결정인 미래 정책** | 외부 Git은 별도 actor/phase인데 실행 허용을 확정한 근거 없음 | G1 child0을 전역 금지로 확대하지도, PS source가 존재한다고 Git1 허용으로 간주하지도 않음 |

현재 PS 정상 경로에는 `Read-Git` 호출 지점6개가 있다. 이는 실제 process6개/peak1의 측정값이 아니다. 진짜 Git 이미지가 선택되면 각 호출은 외부 실행을 수반하고, filter/submodule 등 간접 실행 graph는 별도 문제다. **외부 Git 허용 여부는 사용자 선택**이며 active1/512MiB/CPU1을 늘리거나 G1 child0을 묵시적으로 변경하지 않는다.

아래 표의 API 보장은 문서의 좁은 계약을 뜻한다. 조건부 추론은 필요한 전제가 참일 때만 성립한다. 실제 Windows/runtime 지원·race·권한·정리 완료는 미검증이다. P0 신규 확인 없음은 어떤 후보의 안전성 입증도 아니다.

## 2. S5 후보: 생성, writer 배제, identity는 별개의 문제

| 후보 | 근거/보장과 미검증 | 위험·복잡도·정책 충돌 | 설계 판단 |
|---|---|---|---|
| **S5-A 현 path 방식**: Test-Path→Directory.CreateDirectory→marker/evidence CreateNew | CreateNew는 기존 파일을 거부하지만 .NET directory 생성은 existing root도 반환 가능. 공개 runId marker는 그 순간의 내용 binding | **P1:** marker 없는 root 선점·parent 교체·동일 사용자 writer를 배제하지 못함. **P2:** 재검사 추가는 false negative와 비용만 늘릴 수 있음. 복잡도 낮음 | 현재 계약으로 배타 owner를 주장하는 것은 **NO-GO** |
| **S5-B trusted private parent+독점 lease** | 외부 신뢰 주체가 parent/namespace를 특정 run에 실제 독점 부여하고 수명 동안 교체·쓰기 권한을 통제한다면 race 범위를 좁힐 수 있음. 현재 코드/marker가 이 전제를 증명하지 않음 | **P1:** 같은 사용자 process도 쓸 수 있는 parent를 단지 private라고 부르면 실패. lease 제공자·object identity·종료/인계 책임이 추가됨. 복잡도 중간 | 작은 후보지만 **조건부 HOLD**. exclusive 새 root와 수명 증거를 함께 요구 |
| **S5-C 원자적 exclusive root+지속 object identity/handle binding** | 이미 존재한 이름과 새 생성의 확정 결과를 구별할 수 있는 API 계약이 필요. 생성 성공 뒤에도 parent/root identity와 후속 작업의 결합, writer 배제가 별도로 필요 | **P1:** 생성 UNKNOWN, 생성→handle 획득 사이 gap, rename/reparse/hardlink, handle 상속·close/creator death. **P2:** 플랫폼 종속·구현/검증 비용 높음 | 강한 위협 모델에 필요한 후보이나 **미구현/Windows 검증 전 HOLD**. 생성 API 하나로 해결 주장 금지 |

.NET `Directory.CreateDirectory`는 existing directory도 반환한다. Win32 `CreateDirectoryW`는 이미 존재한 이름에 `ERROR_ALREADY_EXISTS`를 반환한다. 이 차이는 exclusive 생성 결과를 검토할 근거이지, 그 다음 모든 operation이 같은 객체를 쓰거나 다른 writer가 배제됐다는 증거는 아니다. [Directory.CreateDirectory](https://learn.microsoft.com/en-us/dotnet/api/system.io.directory.createdirectory), [CreateDirectoryW](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createdirectoryw)

handle을 쓴다는 것만으로 경로의 모든 ancestor traversal이 보호되지 않는다. 파일 hardlink는 다른 이름으로 같은 파일을 참조하며 변경이 공유된다. reparse flag/경로 문자열/size·mtime·UUID는 각각 배타 owner proof와 다르다. [CreateFileW](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilew), [Hard Links and Junctions](https://learn.microsoft.com/en-us/windows/win32/fileio/hard-links-and-junctions)

### S5 시나리오별 처분 — 실행한 테스트가 아님

| 시나리오 | A / B / C에서 필요한 분리 | 최소 중단·보존 계약 |
|---|---|---|
| marker 없는 root 선점 | A는 두 CreateNew가 성공해도 생성 주체를 모름. B도 parent lease가 거짓/만료면 동일. C는 확정된 exclusive 생성 결과가 필요 | existing/UNKNOWN root는 채택하지 않음. marker를 써서 소유권을 새로 만들지 않음 |
| parent/root rename·reparse 교체 | A의 사전 확인 후 gap. B는 lease가 교체 권한을 실제 배제하는지 필요. C는 지속 객체 identity와 실제 operation 결합 필요 | 문자열이 같다는 이유로 계속하지 않음. identity 불명은 BLOCKED |
| 파일 hardlink·동일 계정 writer | 파일 CreateNew 성공 시점과 close 뒤 writer/추가 alias 수명은 다름. B의 ACL 가정과 C의 handle 권한 범위를 명시해야 함 | 관측된 byte가 맞아도 무제한 writer 배제라 말하지 않음. 위협 모델 미정이면 승인 보류 |
| 생성 UNKNOWN | 확정 생성·FALSE·UNKNOWN을 구분. object/handle 일부 값이나 nonce만으로 owner를 복구하지 않음 | 소유권 미확정으로 기록. 추측 경로 삭제·재Create·기존 root 재사용 금지 |
| marker/evidence 부분 쓰기·Flush/close 실패 | directory 소유권과 각 파일 수명은 별개. 부분 기록이 남을 수 있음 | 최초 오류/cleanup 불확실성 분리. 완결 receipt로 승격하지 않음 |
| lease 종료·collector→G2 인계·cleanup | parent lease 제공자와 파일 생성자·reader·최종 cleanup owner를 명시 | 남은 reader/writer/인계 책임이 확인될 때만 lease 반환. UNKNOWN reservation은 해제하지 않음 |

**S5 최소 권고 계약은 B를 중심으로 한 조건부 조합**이다: 신뢰 주체의 parent lease + 확정된 새 root 생성 + 파일/작업의 지속 identity 결합 + 마지막 사용/cleanup 책임. B 단독의 가정이나 C의 생성 호출 하나만 택하는 안이 아니다. 동일 사용자 공격적 writer까지 포함하면 어느 권한·객체 수명으로 배제할지 더 강한 C 근거가 필요하다. 이 범위를 줄이거나 위험을 수용하는 결정은 사용자가 해야 한다. ACL 변경/공격 실험·native 구현은 이번에 하지 않는다.

## 3. S6 후보: Git 의미론과 안전 executor는 다른 축

| 후보 | 장점/지원 근거 | P1/P2·새 위험·정책 충돌 | 조건부 판단 |
|---|---|---|---|
| **S6-A 현 PS `& git` 정상6회** | Git 자신에게 HEAD/clean/index 관측을 맡김. 코드가 이미 있음 | **P1:** 실행 이미지/alias/PATH/config 미고정, stdout materialize, 시간/RAM/process tree·외부 resource owner 부재. **P2:** pipeline/인코딩/PS 버전 실제 통합 미검증 | 현재 방식 그대로 실행하는 것은 **NO-GO** |
| **S6-B pin된 absolute image/hash+환경+신뢰 executor** | Git clean 의미론의 재구현을 피하면서 actor·image·인자·bounded I/O·수명 책임을 고정할 수 있는 설계 | **P1:** pin 뒤 image/loaded DLL 변경, config/attributes/filter/submodule child graph, Create UNKNOWN/cleanup, controller 자원. **P2:** stream encoding/decoder·raw/summary의 정확한 결합. 복잡도 중간~높음 | 외부 Git이 별도로 허용될 때 **설계 비교의 우선 후보**. executor가 이미 안전하다고 가정하지 않음 |
| **S6-C subprocess 없는 metadata 직접 parser** | 외부 Git 프로세스를 만들지 않는 설계가 가능. 자신이 읽는 byte를 계수하기 쉬움 | **P1:** 실제 Git clean과 다르게 CLEAN을 반환할 위험. refs/index/worktree/submodule/filter/config 의미를 지원해야 함. **P2:** index 버전·split/sparse·fsmonitor/flag·플랫폼 차이. 복잡도 높음 | child0 분기에서도 **자동 GO 아님**. full clean 대체로 현재 권고하지 않음. 미지원은 BLOCKED/UNKNOWN이어야 함 |

PowerShell에서 이름을 경로 없이 호출하면 alias/function 등이 관여한다. absolute image 선택은 이 모호함을 줄이지만 이미지/loaded dependency의 불변성 자체까지 증명하지 않는다. `--no-optional-locks`는 optional locking 작업을 억제할 뿐 process/RAM/시간·권한 sandbox가 아니다. [command precedence](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_command_precedence), [Git options](https://git-scm.com/docs/git#Documentation/git.txt---no-optional-locks)

Git clean에는 worktree/index 비교와 attributes/config에 따른 의미가 있다. filter는 외부 또는 장기 process를 쓸 수 있으며 hook 설정과 filter는 별개다. fsmonitor 한 설정을 끄거나 hooks만 막아 모든 외부 실행 경로가 사라졌다고 가정하지 않는다. status의 submodule 상태는 재귀 범위도 있을 수 있다. **이 checkout에서 특정 hook/filter/추가 child가 실행됐다는 관측은 없다.** [gitattributes](https://git-scm.com/docs/gitattributes), [git config](https://git-scm.com/docs/git-config), [git status](https://git-scm.com/docs/git-status)

C의 index parser는 단순 HEAD+파일 SHA 확인과 다르다. index의 버전/flags, split/shared index, sparse 항목 등을 이해해야 한다. parser가 일부 형식만 지원하면 미지원 상태를 명시해야 하며 그 부분 집합 결과를 기존 Git clean 계약으로 대체하려면 별도 정책 결정이 필요하다. [index 형식](https://git-scm.com/docs/gitformat-index)

### child0와 외부 Git 허용: 사용자에게 남기는 선택

| 미래 정책 분기 | A/B/C에 미치는 영향 | 이번 판단 |
|---|---|---|
| **외부 단계도 child0을 요구** | A/B는 사용 불가. C는 후보일 뿐 clean 의미 동등성·bounded parser가 미입증 | G2를 여는 대신 **HOLD 권고**. Git parser 신규 구현을 자동 착수하지 않음 |
| **독립 collector 단계의 Git process를 조건부 허용** | B를 우선 설계 검토. G1 child0의 범위를 바꾸는 것이 아니라 별도 actor/승인/자원 계약이 필요 | 실행 image·환경·process graph·I/O·cleanup과 합산 예산이 모두 입증돼야 함. 아직 **BLOCKED** |
| **정책 미결정** | 어느 후보도 실행 권한을 얻지 않음 | 현재 상태. 코드가 존재하거나 과거292가 PASS였다는 이유로 Git1 허용 안 함 |

어느 분기도 active1/512MiB/CPU1을 증액하거나 다른 phase에 숨은 child를 허용하지 않는다. 순차6회 호출이라는 사실은 실제 peak1 또는 모든 간접 child 종료의 증거가 아니다. B에서 쓸 executor는 **기존 신뢰 caller의 책임 역할 후보**이며 새 watchdog/anchor/helper/우회 native 경로가 아니다. 실제 그런 executor를 지금 갖고 있다고 선언하거나 구현하지 않았다.

G2 Python의 기계적 BLOCKED는 독립 PS collector까지 덮지 않는다. 별도 collector gate의 실행 승인·집행 책임을 먼저 정의해야 한다. image/config pin만 하고 기존 PS pipeline에 길이 검사를 나중에 붙이는 것은 B의 bounded executor가 아니다.

## 4. 합산 ledger·시계·증거 전달의 최소 계약

### 자원은 서로 다른 차원이다

| 차원 | 제안하는 책임과 계수 | 현재 code/미검증 |
|---|---|---|
| **전체 새 host logical16MiB** | 기존 caller의 단일 run ledger 역할이 preflight root+G2 root+raw/log/staged/tmp/final·metadata 예약을 합산. 모든 write 전에 reserve | 각 root의 현재 counter는 공유 ledger가 아님. 기존 ROOT_RESERVE를 외부 root 소유 예산으로 소급하지 않음 |
| **자신이 읽는 metadata16MiB** | 외부 Read-Bounded와 Python checkpoint의 file bytes/EOF probe를 phase 간 공유 계수하는 안을 권고. 실제 scope는 승인 전에 명시 | 현재는 각 actor counter. Git 내부 index/worktree read를 이 계수로 측정한 것은 아님. 전체 Git metadata I/O까지16MiB를 요구하면 현재 센서로 입증 불가 |
| **stdout/stderr** | 각 stream의 고정 byte cap·decoder 범위·저장 예약, 초과 시 실패/소유 process 정리·관측된 partial 명시 | 크기 cap의 값/인코딩·overflow 정책은 미선택. 전체 materialize 후 검사/조용한 truncation은 불가 |
| **controller/interpreter RAM** | raw bytes, UTF16 문자열, decoder/builder, 객체·복사본·loaded runtime 등을 별도 계획/관측 | raw 출력 byte를 RAM으로 환산하지 않음. controller는 G2 Job 밖이므로 helper commit 한도로 덮지 못함 |
| **Job commit/process/CPU** | 실제 연결된 소유 actor에 active≤1/commit≤512MiB/단일 affinity를 집행한다는 별도 근거 | collector/Git가 G2 Job 안에 있다고 가정 불가. Java heap≤128MiB는 미사용이며 PS/Python/Git cap을 대신하지 않음 |

ledger의 권고 식은 `F_present(t)+F_reserved_not_written(t)≤16MiB`다. `F_present`는 전용 root들 및 별도 로그의 현재 artifact byte 합계이고, 예약은 아직 쓰지 않은 최대 증가분이다. 예약이 실제 파일로 전환될 때 같은 quota를 사용해 이중 합산/이중 반환을 피한다. 복사본은 별도 byte로 세고, identity가 불확실한 hardlink/staged/final은 임의 dedup하지 않는다. 파일 logical byte와 물리 디스크 블록·OS cache·RAM commit은 다르다.

부분 write가 실패하면 이미 생긴 byte와 미확정 최대 예약을 보존한다. ownership/삭제/rename 결과 UNKNOWN에서는 예약을 환불해 다음 실행을 허용하지 않는다. cleanup actor도 같은 소유권·identity 증거를 확인해야 하며 추측 경로 정리는 금지다. 용량이 모자라면 **쓰기/실행 전 BLOCKED**이고 상한 증액·raw 누락·원장 압축/절단으로 성공을 만들지 않는다.

출력 cap에 도달해 전체를 못 받았다면 받은 prefix/byte count/hash만 명시적으로 보존할 수 있다. 이를 전체 stdout/hash라고 쓰거나 정상 evidence로 승인하지 않는다. incomplete/overflow 자체는 실패며 최초 원인·secondary·cleanup 미확정을 구별한다. 부분 자료 보존과 완전한 source 증거는 다른 상태다.

### 시간과 handoff는 별도 계약이다

- **30초 preflight freshness**는 현재 UTC snapshot의 유효기간이다. 첫 Git 호출은 beforeMs 전이며 시효가 runtime hang을 종료시키지 않는다.
- **G2 normal100+cleanup20=120초 cooperative**는 현재 Python started/monotonic 기준이다. 앞선 collector 시간·resource cleanup을 자동 포함하지 않는다. actor가 바뀌며120초가 새로 생기는 것으로 처리하지 않는다.
- 전체 단계에 같은120초 상한을 요구한다면 기존 caller가 공통 시작/남은 normal·cleanup budget을 소유하고 인계해야 한다. 이는 **설계 권고**이며 현 구현/확정 정책이 아니다. 외부 단계에 추가120초를 주는 안으로 바꾸지 않는다. 서로 다른 clock의 raw monotonic 값을 근거 없이 직접 비교하지 않는다.
- handshake≤5초와20초 cleanup reserve를 유지한다. source freshness 만료·clock 불명·budget 부족은 재수집/새 run으로 자동 회복하지 않는다. native hang/creator death/지속 OOM에서는 cooperative120초가 hard limit이 아니라는 기존 한계가 남는다.

`collector exit0 + 신규 evidence 원본 SHA + source/run/owner binding + 완결 raw/summary`는 **증거 handoff의 필요조건**일 뿐이다. exclusive owner, bounded executor, 임대/자원 한도 또는 G2 실행 권한을 대신하지 않는다. unsigned JSON과 caller가 준 SHA를 악의적 collector 전체에 대한 attestation으로 확대하지 않는다. already-loaded Python/DLL·TOCTOU는 별도 미검증이다.

## 5. 최소 권고 계약과 사용자 결정 gate

**무조건 권고는 현재 G2 NO-GO 유지다.** 조건부 다음 비교 대상으로는 S5-B를 중심으로 exclusive 새 root와 identity 수명을 결합한 계약, 그리고 **외부 Git 허용 시에만** S6-B를 권고한다. Git clean 의미를 재구현하는 C보다 기존 Git 의미를 유지하는 편이 계약 범위가 작다는 설계 판단이지 B가 이미 안전하다는 결론이 아니다.

| 사용자 결정/입증 gate | 필요한 답과 증거 | 불충족/UNKNOWN일 때 |
|---|---|---|
| U1 위협 모델 | 동일 사용자 writer·다른 agent·관리자/외부 actor를 어디까지 배제/포함하는가. parent 임대 주체와 수명은 무엇인가 | 안전 범위를 임의 축소하지 않고 S5 BLOCKED |
| U2 root 생성/identity | 이미 존재한 root와 새 생성의 확정 결과, 지속 객체/작업 결합, UNKNOWN 생성·부분 실패 cleanup 책임 | marker 인증/재검사로 대체하지 않음 |
| U3 외부 process 정책 | G1 child0는 G1 한정 관측임을 인정하면서 미래 collector의 외부 Git을 허용할지 명시 | 허용·전역 금지 어느 쪽도 추정하지 않고 S6 BLOCKED |
| U4 executor 신뢰·자원 | image/config/환경, 허용 command와 간접 process graph, creation/종료·bounded streams·RAM·합산 파일 ledger, clock 책임 | 새로운 helper/anchor/watchdog/Job 밖 우회로 해결하지 않음 |
| U5 플랫폼·실증 계획 | Windows/FS/PS/Git 버전별 재현 가능한 좁은 owner/executor 검증, 시도/중단/자원·정리 기준 | 이번 docs만으로 코드/실험 승인 안 함 |
| U6 기존 native P1 | UNKNOWN/creator death/hang/OOM/Attribute List backing·Job handle 회수 불명의 별도 처분 | S5/S6 설계가 이 문제를 해결했다고 주장하지 않음 |

정상/부분 실패/UNKNOWN을 계약으로 나누고 순수 검증할 수는 있지만, exclusive directory 생성·writer 배제·handle 결합·실제 process/Job 한도·native 반환/종료 완료는 Windows/runtime 검증 없이 입증할 수 없다. 오늘 후보 비교를 이유로 그 검증을 실행하거나 안전 사실을 가정하지 않는다. 어떤 다음 단계도 사용자 결정과 별도 명시 요청 전 자동 착수하지 않는다.

## 6. 정적 원장과 보존

새 [정적 원장](g2-s5-s6-options-8231b9645579-static.json)의 reviewId는 `S5_S6_OPTIONS_8231b9645579`다. 실행 runId가 아니며 상태는 **POLICY_UNDECIDED_G2_NO_GO**다. 원장 SHA256은 `67b8c67b9e0ee8d9b2ce26350f4adbc51327067e4730f8dd9ced34267ccd9346`다. 고정 source byte hash, 과거 원장/관련 문서 hash, 후보·정책 미결정·실행0 범위를 기록했다. 과거 원장 15개의 byte SHA256과 이전 S5/S6 보고서 SHA256이 기존 값과 일치함을 확인했다. 이는 테스트 실행이 아니다.

신규 suite/AST/unit/synthetic/OS/native 실행 **모두0회**다. source와 공식 문서 읽기, metadata 원장 작성, docs diff 공백/변경 범위 확인만 수행했다. 검토일은2026-12-10이며 새 테스트 PASS를 만들지 않는다. 이전 S5/S6 보고서·BLOCKED 원장·292 PASS·G1/PID2/두 FAIL 및 전체 raw/receipt/summary는 수정하지 않는다.

PR #205 Draft·미병합/G2 entrypoint·owner·native adapter BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. 기존 예산·기본 정책과 코드/TEST runner/제품 파일 변경0, 새 프로세스/fixture cleanup 대상0이다. ready/merge/issue close/실제 collector·G2·후속 작업 없이 보고 후 사용자 리뷰를 기다린다.
