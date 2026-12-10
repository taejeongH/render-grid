# S5/S6 운영 수준 계약과 단계별 구현 계획 — 미구현 설계

## 1. 범위, 결론과 근거 수준

검토 source는 **`8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. PR #205 OPEN Draft, 소유 worktree clean, 같은 native 대화의 이번 turn만 진행 중임을 시작 시 확인했다. 설계일은 2026-12-10이다. 이번에는 이 문서와 별도 정적 원장만 추가한다. 코드·runner·새 테스트 구현0, suite/AST/합성 검증 실행0, 실제 collector/PS/WinAPI/Job/G1/G2/helper/JVM/JUnit/Gradle/서비스 실험0이다. 문서 작성용 source/Git 상태 조회와 PR 갱신은 collector 검증 실행이 아니다.

**사용자가 정한 방향**은 안전 요구사항 유지와 독립 사전검사 단계의 외부 Git 조건부 허용이다. 실제 실행, 잔여 위험 수용, executor 배포 방식, 신뢰 parent 공급자, 신규 프로세스나 예산 증액은 승인되지 않았다. 아래 인터페이스·수치 배분·오류코드는 구현 제안이며 현재 호출 가능한 API나 확정 운영 정책이 아니다. 기존 [후보 비교](g2-s5-s6-contract-options-159.md), [S5/S6 정적 리뷰](g2-s5-s6-ownership-executor-review-159.md)와 원장은 그대로 둔다.

**판정: 설계 방향은 구체화할 수 있지만 S5/S6 P1과 G2 NO-GO는 유지한다.** parent의 독점 수명과 executor의 독립 신뢰 기반을 아직 확보하지 못했다. 문서에 정의된 책임자를 실제로 제공하지 못하면 구현 후에도 BLOCKED다. 새 watchdog/anchor/helper를 추가하거나 G2의 미검증 native 경로로 이 전제를 충족한 것으로 처리하지 않는다.

근거 수준은 세 가지다. **API 계약**은 공식 문서의 좁은 보장이다. **source 사실**은 고정 HEAD의 구현이며 실행 검증과 다르다. **설계/미검증**은 향후 구현 및 Windows 검증이 필요한 조건이다. 과거292 합성 PASS, G1 PASS_JOB_BASELINE_ONLY, PID2 FAIL을 이번 설계의 PASS로 대체하지 않는다.

## 2. 현재 경계와 변경해야 할 위치

아래 링크는 고정 source 기준이다. 미래 파일명은 계획에만 나타나며 이번에는 만들지 않는다.

| 경계 | 현재 source 사실 | 설계에서 필요한 차이 |
|---|---|---|
| [PS Read-Git](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/prepare_g2_source_preflight.ps1#L18) | 이름 `git` 호출, stdout pipeline을 문자열로 합침. optional locks/fsmonitor/untrackedCache 설정은 전체 실행 sandbox가 아님 | image/환경/argv를 고정하고 bounded byte stream·소유 process 결과로 전달 |
| [PS root 생성](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/prepare_g2_source_preflight.ps1#L125) | Test-Path→Directory.CreateDirectory→marker/evidence CreateNew | 이미 존재한 root 거부뿐 아니라 새 생성 확정, parent/root identity 수명과 writer 통제 증거 필요 |
| [source 계약](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/g2_source_contract.py#L66) | 정확 schema·raw hash·HEAD/clean·run/image/build·30초·manifest·double sweep 검사 | byte binding에 owner/executor/공유 budget 영수증을 추가하는 별도 버전 설계. 기존 JSON을 조용히 새 계약으로 해석하지 않음 |
| [G2 checkpoint](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/g2_single_helper.py#L246) | marker/path 검사와 별도 metadata read counter | owner lease·객체 결합과 run 전체 reservation 인계를 검사해야 함. marker만으로 권한 인정 금지 |
| [G2Artifacts](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/g2_single_helper.py#L93) | G2 root 위주 파일 크기 관측 | preflight/G2/raw/staged/tmp/final 및 실패 자료까지 단일 ledger |
| [native 후보](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/g2_job_list_native.py), [controller](https://github.com/taejeongH/render-grid/blob/8b1f6e1e60b5adb2953d8deb85db2cbd54fdf240/scripts/g2_controller_contract.py) | Job List 생성/소유권 모델과 mechanical BLOCKED, R1/R5 합성 보완 | 신뢰 executor의 검증 근거로 재사용 불가. 독립 P1 유지 |

## 3. S5: threat model과 신뢰 기반

### 3.1 보호 대상과 비보장 경계

보호 대상은 source 증거와 원장 파일의 정확한 bytes, 그 bytes를 쓰고 읽는 동일 root 객체, 정리 권한과 budget이다. UUID/경로/SHA/marker는 인증 주체가 아니다. 파일 내용이 일치해도 누가 directory를 소유하고 어느 process가 썼는지는 증명하지 않는다.

| 행위자/상황 | 요구 계약 | 현재 판정 |
|---|---|---|
| 정상 동일 사용자·다른 agent | checkout와 run namespace를 협조적으로 독점하고 lease 없이는 쓰지 않음. 중복 작업이면 시작 전 중단 | 협조적 분리만으로 적대적 동일 사용자 writer 배제 불가 |
| 비협조적 동일 사용자 writer | 이미 열린 writer·상위 경로 변경·marker 복제·hardlink를 포함해 방어하려면 별도 OS 보안 경계/강한 소유권 증거 필요 | 현재 공급자 없음. 동작을 threat model 밖이라고 임의 제외하지 않고 **S5 BLOCKED** |
| 다른 사용자/제3자 writer | 검증된 parent 보안 descriptor와 ancestor 변경 통제, 허용 principal/권한 및 상속 범위가 필요 | 실제 ACL 실험·수정 미승인. 문서만으로 보장 불가 |
| 관리자·커널·악성 보안 도구 | image/메모리/handle·시간까지 변경 가능. 이 설계의 marker/ACL/hash로 방어 불가 | 정상 시스템 신뢰 전제로 다루는 별도 위험 결정 필요. 사용자 대신 수용하지 않음 |
| junction/symlink/reparse·mount 변경 | 최종 파일뿐 아니라 ancestor와 handle 기반 객체 결합을 확인. 불명 FS는 거부 | 문자열 canonicalization·두 번 검사로 race 제거 불가 |
| 파일 hardlink·ABA | alias 파일 변경·이전 identity 재사용 가능. 새 파일 생성과 link/identity 검증 필요 | hardlink와 directory junction은 다름. directory hardlink 방어를 주장하지 않음. fileId 단독은 영구 identity 아님 |

**OwnedParentLease 발급자**는 기존 사용자/운영자가 지정한 신뢰된 자원 관리 주체라는 추상 역할이다. 신규 process/service/helper를 만들라는 뜻이 아니다. 발급자가 parent를 실제 통제하고 다른 writer를 배제할 근거가 없다면 lease 발급 자체가 거부돼야 한다. 동일 UID/SID로 실행되는 agent 간 파일 잠금만으로 적대적 writer를 통제했다고 표시하면 안 된다.

발급자는 parent 객체와 보안 경계, run별 namespace, 시작·만료·최종 회수 책임을 함께 보유한다. collector가 자기 자신에게 임의 lease를 발급하거나 marker를 lease로 승격하지 않는다. 소유권 transfer가 끝나기 전 발급자 책임이 사라지지 않는다. 만료는 신규 작업 거부이며 UNKNOWN root를 추측 삭제해도 된다는 뜻이 아니다.

### 3.2 API가 보장하는 것과 사용 조건

`CreateDirectoryW`는 새 directory 생성 성공과 `ERROR_ALREADY_EXISTS`를 구별한다. 그 다음 handle 획득까지의 gap, 이후 writer 배제나 ancestor identity 고정을 한 번에 보장하지 않는다. .NET Directory.CreateDirectory는 existing directory도 반환하므로 배타 생성의 대체 API가 아니다. [CreateDirectoryW 계약](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createdirectoryw), [Directory.CreateDirectory 계약](https://learn.microsoft.com/en-us/dotnet/api/system.io.directory.createdirectory)

directory handle은 CreateFileW의 적절한 directory flag로 열 수 있다. share mode와 reparse flag는 각각의 open 계약이지 ancestor 전체의 불변성 증명이 아니다. 생성→open gap을 닫으려면 **그 전부터 유효한 parent lease**가 namespace 변경을 막았다는 근거가 필요하다. 이를 제공 못하면 handle을 나중에 열어도 새 생성 객체라고 단정하지 않고 중단한다. [CreateFileW 계약](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilew)

ObjectBinding은 살아있는 handle, volume/file identity, lease generation, root role, 관측 시퀀스를 함께 사용한다. 식별자/hash를 공개 문자열로 남기는 것은 진단이며 bearer 권한이 아니다. Windows 공개 API만으로 모든 descendant 연산을 root handle 상대 방식으로 구현할 수 있는지 별도 검토가 필요하다. 경로 재open만 가능한 operation에서 ancestor/lease 불변 근거가 없다면 지원하지 않는다. native 확장이나 API를 임의 도입하지 않는다.

### 3.3 제안 인터페이스와 상태

아래는 language-neutral schema이며 구현 코드가 아니다. public 자료에는 private path·handle 값·SID·명령행을 내보내지 않고, 실제 참조는 소유 process의 비공개 registry에 둔다.

| 인터페이스 | 입력 | 성공 반환 및 필수 증거 | 실패 규칙 |
|---|---|---|---|
| `leaseParent(request)` | runId/sourceCommit, parent role, 신뢰 principal 정책 hash, checkout/ledger generation, deadline | leaseId/generation, issuer identity, parent binding, allowed operations, expiry, revocation epoch, writer exclusion의 근거 종류 | 공급자·권한·identity 불명 → `OWNER_TRUST_UNPROVEN`/BLOCKED |
| `createRoot(lease, role)` | 유효 lease, collector 또는 G2 root role, 사전 예약 | `CREATED_CONFIRMED`+ObjectBinding 또는 `ALREADY_EXISTS` 또는 `CREATE_UNKNOWN` | exists는 재사용 금지. UNKNOWN은 경로 검색·추측 삭제/재시도 금지 |
| `bindRoot(lease, creation)` | 같은 generation/parent 증거와 새 생성 결과 | 동일 객체·권한·ancestor 조건 확인, 살아있는 owner 참조 | gap 중 변경/조회 실패 → `ROOT_IDENTITY_UNPROVEN` |
| `writeReserved(binding, ticket, bytes)` | 상대 단일 파일명 allowlist, byte 상한, 작업 epoch | 생성 확정·실제 bytes·raw SHA·flush 결과·reserved→present 기록 | write/flush/rename UNKNOWN은 partial과 예약 보존; commit 아님 |
| `commitEvidence(binding, receipts)` | 모두 완결된 원장·파일 hash·firstFailure 없음 | 새 evidence와 commit receipt. 실제 저장/flush 범위 명시 | power-loss 내구성을 문서/flush 호출만으로 보장하지 않음 |
| `handoff(binding, receiver)` | receiver identity, generation, 남은 시간/ledger version | 양쪽 ACK와 단일 책임자 변경 기록 | receiver ACK 전 sender custody 유지; 중복/만료 인계 거부 |
| `cleanupOwned(binding)` | 확정된 소유 객체·닫힌 consumer·ledger ticket | close/delete 결과·미잔존 확인과 반환된 예약 | path만 일치하면 삭제 금지. UNKNOWN은 `CLEANUP_UNCONFIRMED` |

정상 전이는 **UNOWNED→LEASED→ROOT_CREATED→BOUND→EVIDENCE_COMMITTED→HANDED_OFF→CLEANED**다. ROOT_CREATED는 생성의 확정 결과이고 BOUND는 이후 작업이 같은 객체에 결합됐다는 별도 단계다. commit 이후 collector root가 즉시 삭제되면 receiver가 증거를 읽을 수 없으므로 HANDED_OFF는 root별 custody 이전 또는 sender의 read lease 유지 중 하나를 명시해야 한다. 선택 미완료면 인계 금지다.

실패는 어느 단계에서든 `FAILED` 또는 `UNKNOWN_RETAINED`로 전이한다. lease 철회/만료는 `REVOKED`이며 새로운 write/execute/handoff를 막는다. cleanup은 독립 하위 상태 `NOT_STARTED/IN_PROGRESS/CONFIRMED/UNKNOWN`다. 실패 자료의 안전한 보관이 끝났다는 이유로 정상 단계에 복귀하지 않는다. 정상 상태와 cleanup 완료를 따로 기록한다.

| 소유 자원 | 마지막 정상 사용자 | 인계/실패 책임 |
|---|---|---|
| parent lease·namespace | issuer와 현재 owner | receiver ACK 전 issuer/sender. lease expiry 후 신규 작업0, 회수 불명 보존 |
| collector root/evidence handle | collector→receiver read custody | 복제/상속된 handle 포함 책임 목록 필요. 마지막 close가 불명하면 cleanup 미확인 |
| G2 root | 향후 G2 owner | collector가 G2 root를 추측 생성/삭제하지 않음. 같은 run ledger에만 연결 |
| 예약과 partial 파일 | ticket holder | owner 사망 후 run을 자동 재사용하지 않음. 별도 복구 승인 전 quarantine/retain |

`firstFailure={phase,code,sequence,certainty}`는 write-once다. secondary 오류와 cleanup 오류는 bounded append-only 별도 필드다. 진단 저장 실패도 성공으로 삼키지 않는다. 파일 write가 불명인 상태에서 진단을 무한 반복하지 않는다. 새 run에는 새 lease/root가 필요하며 기존 UNKNOWN 원장을 재분류하지 않는다. 재시작은 기존 lease 문자열을 읽어 권한을 복원하는 행위가 아니고 발급자 재검증과 별도 승인 대상이다.

## 4. S6: 독립된 신뢰 Git 실행기

### 4.1 gate와 순환 의존성

독립 collector gate는 기본 **BLOCKED**다. 조건부 허용 설계는 gate 해제가 아니다. 향후 gate는 명시적 실행 승인, S5 lease 검증, 독립 executor 검증, source/image/환경·budget binding이 모두 참일 때 한 run에만 열 수 있어야 한다. `--approved` 같은 인자 하나나 collector exit0로 gate를 열지 않는다. G2 mechanical gate는 이와 별도로 계속 BLOCKED다.

```mermaid
flowchart TD
    U[사용자의 별도 제한 실행 승인] --> G[Collector admission gate]
    T[독립 검증된 owner 및 executor 신뢰 기반] --> G
    S[S5 lease 및 root identity 증거] --> G
    L[Run budget ledger와 고정 실행 정책] --> G
    G --> C[독립 collector: Git6회와 byte manifest]
    C --> E[완결 evidence와 소유권 handoff 검증]
    E --> X[G2 별도 gate: 현재 BLOCKED]
    P[미해결 G2 native P1] -. 신뢰 기반으로 사용 불가 .-> T
```

**현재는 T가 없다.** G2의 Job List 코드와 fake 합성 PASS를 T의 근거로 사용하고, 다시 collector의 PASS로 G2를 승인하는 구조는 순환이다. 이 문서는 새 executor가 안전하다고 선언해 순환을 숨기지 않는다. 최소 대안은 이미 독립적으로 검증·운영되는 신뢰 실행 환경이 있다면 그 보장/한도/사용 승인을 가져와 차이를 검토하는 것이다. 현재 존재 여부는 미확인이다. 없다면 T의 좁은 설계·검증부터 별도 작업으로 승인받아야 하며 G2 실행은 계속 금지된다. metadata 직접 parser는 process 위험을 줄일 수 있으나 Git clean 동등성·S5를 해결하지 않아 자동 대안이 아니다.

G1 child0는 G1_EMPTY_JOB_ONLY 실제 관측이다. 미래 collector에 Git을 조건부 허용하는 것은 G1을 변경하는 것이 아니다. collector는 G2 helper와 시간상 분리하고 **동시에 살아있는 소유 외부 process≤1**을 유지하는 안을 제안한다. Git6회는 순차 호출6곳이지 허용 child6/peak6이 아니다. wrapper PS가 외부 process로 추가되거나 Git이 helper를 spawn하면 active1을 위반할 수 있다. 따라서 기존 PS를 별도 child로 띄운 뒤 Git child를 띄우는 architecture는 현 예산에서 승인 후보가 아니다. controller는 집행 Job 밖이라는 한계를 숨기지 않고 별도 host memory 책임을 요구한다.

### 4.2 실행 정책과 argv

`ExecutorPolicy` 제안 필드는 policyVersion/hash, absolute git image binding+SHA, 허용 runtime/DLL inventory와 검색 경로 정책, environment allowlist, config/attributes 해석 범위, frozen checkout/index binding, 정확한 argv6개, stream caps, deadline·ledger·process 한도다. image를 hash한 뒤 실행 전 바뀔 수 있고 already-loaded DLL은 그 hash로 attested되지 않는다. 디스크 inventory와 실제 load 관측은 별도 증거다. 이를 입증하지 못하면 `EXECUTION_IMAGE_UNPROVEN`으로 BLOCKED한다.

허용 명령은 다음6곳으로 고정한다. 공통 옵션은 현재 `--no-optional-locks -c core.fsmonitor=false -c core.untrackedCache=false -C <bound checkout>`이며 추가 환경/설정 봉쇄는 아래 검토 후에만 정한다. shell 문자열 결합이 아니라 고정 argv 배열을 넘기는 설계다. literal checkout를 임의 경로로 바꿀 수 없어야 한다.

| 순서 | 현재 Git argv | 해석/검증 |
|---|---|---|
| 1 | `rev-parse --show-toplevel` | bound checkout와 같은 관측 root인지 확인. 최초 전체 clock 이후 호출하도록 계획 |
| 2 | `rev-parse --verify HEAD` | 정확한40자리 source와 일치 |
| 3 | `status --porcelain=v1 --untracked-files=all --ignore-submodules=none` | 전체 결과 empty일 때만 clean 관측. 초과/부분 stdout은 clean 아님 |
| 4 | `ls-files -v -- <고정 SOURCE_FILES의 scripts/ 경로11개>` | 정확한 순서/개수/`H ` 조건을 기존 의미로 검증. unknown flags 거부 |
| 5 | `rev-parse --verify HEAD` | byte manifest 후 source 동일 |
| 6 | `status --porcelain=v1 --untracked-files=all --ignore-submodules=none` | 관측 후 clean 동일. 두 관측 사이 ABA 제거 증명 아님 |

config는 system/global/local/worktree/include·환경 override의 출처와 bytes를 고정해야 한다. `GIT_CONFIG_NOSYSTEM`, 제한된 HOME/global config, `GIT_CONFIG_COUNT`, `GIT_DIR/WORK_TREE/INDEX_FILE/EXEC_PATH`, pager/credential/editor/trace/temp 관련 변수의 상속 금지·allowlist를 검토한다. OS/CRT 필수 환경까지 모두 제거하면 동작/보안이 달라질 수 있으므로 지원 환경 fixture가 필요하다. PowerShell alias/functions/PATH를 피하려면 explicit application image를 사용하는 executor 계약이 필요하며 `& git`만 절대 경로 문자열로 바꾸는 수정은 충분하지 않다.

repository config·attributes·index는 clean 의미의 입력이기도 하다. filters/fsmonitor/hook/submodule 관련 외부 실행을 금지하기 위해 설정을 무작정 무력화하면 원래 Git clean과 의미가 달라질 수 있다. 따라서 첫 지원 범위는 **고정 checkout에서 외부 실행을 요구하는 config/attribute/submodule/worktree 기능이 없음을 별도로 검증할 수 있는 부분 집합**으로 제한하는 안이다. 있는 경우 disable 후 CLEAN으로 바꾸지 않고 `GIT_SEMANTICS_UNSUPPORTED`/BLOCKED한다. hook/filter가 이번 명령에서 실제 실행됐다는 관측은 없으며, 특정 설정 하나로 모든 간접 child가 없어진다고 주장하지 않는다. 신규 config discovery 명령을6곳 밖에 몰래 추가하지 않는다. 필요하면 명령 manifest와 승인 범위를 새로 검토한다.

### 4.3 process와 stream 계약

| 제안 API | 입력/출력 | 불변식 |
|---|---|---|
| `admitCollector(policy, lease, budget, approval)` | 단일-use admission 또는 구체적 BLOCKED reason | 승인·검증된 executor가 없으면 native dispatch0 |
| `runGit(slot, argvId)` | stream raw receipts, exit observation, image/process identity, graph/limit·cleanup receipt | process 시작 전 limit 집행 근거, child/unknown member 발견 즉시 다음 명령 중단 |
| `finishCommand(receipt)` | COMPLETE 또는 FAILED/UNKNOWN | exit0만으로 충분하지 않음. stdout/stderr EOF·byte count/hash·owned graph 종료가 모두 필요 |
| `commitCollector(receipts)` | 완결 evidence+commit receipt |6개 결과·source/manifest/owner/budget 일치. 실패 명령 이후 나머지 NOT_RUN |

creation 전 제한 집행을 입증해야 하며 Create→사후 Assign fallback, Job 밖 child, 별도 watchdog/anchor/hidden retry는 금지다. Git child는 shell 없이 고정 image 하나다. 간접 child 시도는 active1 경계의 실패이며 자동으로 추가 slot을 주지 않는다. 생성/종료 UNKNOWN에서 PID를 다시 열거나 추측 terminate하지 않는다. child exit 관측과 Job close 성공은 다른 사실이고 둘의 provenance를 따로 기록한다. KILL_ON_JOB_CLOSE도 마지막 handle·Job membership·상속/복제 조건이 필요하다. 이는 G2의 미해결 native P1을 재사용해 보장하지 않는다.

stdout/stderr는 raw bytes로 streaming 수집하고 전체 PS pipeline materialization을 피한다. **제안 초기 하위 cap**은 stdout64KiB/명령, stderr64KiB/명령, 합산768KiB/6명령이다. 기존 전역16MiB를 늘리는 값이 아니라 그 안의 보수적 계획 배분이며 구현/실행 전 승인·적합성 검토가 필요하다. 넘으면 `OUTPUT_LIMIT` 실패이고 남은 결과를 SKIP한다. prefix/byte count/hash는 partial이라고만 기록한다. 조용한 truncation 후 성공·empty status로 간주 금지다.

두 stream을 독립적으로 drain할 수 있어야 한다. backpressure로 child가 막혀도 bounded buffer·5초 이하 제어 대기·전체 deadline 검사를 적용하고 무한 대기하지 않는다. drain을 native hang까지 강제 종료할 수 있다고 주장하지 않는다. decoder는 수집 완료 후 제한된 bytes에만 적용하며 expected encoding/line ending·invalid byte 거부 정책을 고정한다. Git 출력 전체 SHA는 원본 byte 기준이고 문자열 normalize hash와 구별한다. stderr가 nonempty일 때 경고를 자동 무시하지 않으며 첫 지원 계약은 `GIT_DIAGNOSTIC_UNCLASSIFIED`로 fail-closed하는 안이다.

Git process Job commit≤512MiB, CPU 단일 affinity, active≤1은 기존 예산이다. controller/PS/Python은 그 Job 밖일 수 있으므로 **512MiB가 controller RAM도 덮는다고 쓰지 않는다**. 별도 controller commit/RSS 허용값·센서·dispatch 전 여유·reserve가 아직 결정되지 않아 S6 admission은 BLOCKED다. 128MiB Java heap은 Java0인 collector의 RAM cap 대체물이 아니다. 신규 controller memory 예산을 문서에서 임의 승인하지 않는다.

## 5. 통합 ledger·시간·handoff 계약

### 5.1 단일 run budget

run-scoped BudgetOwner는 논리적 책임자이지 신규 process가 아니다. issuer가 ledger writer를 한 명만 지정하고 handoff에서는 version/sequence와 소비된 ticket을 함께 인계한다. 동시에 독립 JSON counter 둘을 수정하는 구조는 CAS나 원자성 증거 없이 허용하지 않는다. ledger 자체의 bytes와 failure reserve도 한도에 포함한다.

| 경계 | 고정 상한/제안 책임 | 다른 센서와 혼동 금지 |
|---|---|---|
| logical files | preflight root+G2 root+raw/log/staged/tmp/final+marker+ledger 동시 합계≤16MiB | physical blocks, OS cache, RAM 아님 |
| explicit metadata reads | 전체 phase의 read+EOF probe 누적≤16MiB | 현재 PS/Python counter는 분리돼 있음. Git 내부 index/worktree/DLL 읽기는 NO_SENSOR |
| stdout/stderr | 제안64KiB씩/명령, 전체768KiB를 file/RAM 한도 안에서 예약 | stream bytes cap이 process RAM 제한 아님 |
| external process | 동시에≤1, Job commit≤512MiB, CPU affinity1 | 총 생성 수6과 peak1 구별. controller는 Job 밖 |
| 시간 | run normal100초+cleanup20초=전체120초 cooperative, 제어 handshake≤5초 | native hang/creator death/OOM hard stop 보장 없음 |
| freshness | 첫 source 관측부터 최대30초, checkpoint마다 만료 확인 | 남은 run budget을 새로 시작시키지 않음 |

메타데이터16MiB를 **Git 내부 파일 읽기까지 포함한 절대 상한**으로 해석해야 한다면 현재 센서·executor 설계로 집행을 입증할 수 없다. 이 범위를 명확히 하고 동등한 센서/통제가 없으면 BLOCKED다. 임의로 내부 읽기를0으로 적거나 byte cap을 RAM/물리 I/O로 변환하지 않는다.

`presentBytes + reservedUnwrittenBytes ≤ 16MiB`가 모든 write 전후 불변식이다. `reserve(role,maxGrowth)`는 generation/ticketId/최대 증가분을 발급하고, write 완료 시 실제 파일 증가분으로 변환한다. tmp→final이 검증된 동일 객체 rename이면 중복 byte가 아닐 수 있지만 copy/identity 불명이면 양쪽 최대치 모두 예약한다. unknown hardlink를 용량 절약으로 dedup하지 않는다. truncate/지우기로 근거를 숨겨 성공시키지 않는다.

partial write 시 실제 확인된 bytes와 아직 불명인 최대 증가분을 함께 보수적으로 유지한다. cleanup이 identity와 실제 미잔존을 확인한 뒤에만 ticket을 반환한다. close 실패·delete UNKNOWN·controller 사망에서는 예약이 남는다. 같은 run에 다음 route를 자동 시작하지 않는다. 예산 부족이면 쓰기/dispatch 전에 중단하고 실패 원장 최소 크기는 최초 admission 때 예약한다. 그 최소 원장도 못 쓰면 `EVIDENCE_WRITE_FAILED`+nonzero, PASS 없음이다.

### 5.2 시간 인계

첫 lease/collector 작업 전 공통 run 시작을 잡고 normal deadline=시작+100, final cooperative deadline=시작+120으로 고정하는 안이다. 각 명령·root 생성·hash·handoff의 진입/반환 후 검사한다. normal 만료 후 신규 Git/Create/작업0, cleanup-only 동작은 남은 final budget에서 수행한다. phase마다120초를 새로 주지 않는다. 예를 들어 collector가 normal budget70초를 썼으면 G2에30초보다 많은 normal budget을 넘길 수 없다. cleanup20초를 정상 작업에 차용하지 않는다.

cross-process monotonic 값은 clock provenance/동일 boot·epoch 검증 없이 비교하지 않는다. handoff에는 발급자의 clockId, 시작/관측 시퀀스, 사용 시간, 남은 normal/final budget과 UTC freshness를 함께 기록하는 **제안**이다. receiver가 clock 연속성·elapsed를 검증 못하면 `CLOCK_HANDOFF_UNPROVEN`/BLOCKED한다. 단순 사용자 제공 remainingSeconds를 믿거나 now+remaining으로 전체 시간을 되살리지 않는다. wall-clock 역행/미래 timestamp는 거부한다.

30초 source freshness는 source 관측 시점부터다. 기존 collector의 첫 top-level Git 호출이 beforeMs 전이라는 점은 향후 공통 clock과 구분해 수정해야 한다. collector 종료/인계가30초를 넘으면 신규 evidence로 승인하지 않는다. 자동 재수집/명령 반복0. G2 각 source checkpoint에서 유효기간과 현재 bytes를 다시 확인하지만 double sweep도 ABA/검사 후 변경을 배제하지 못한다. native call이 반환하지 않으면120초 종료를 보장하지 못한다는 기존 P1은 별도다.

### 5.3 인계 schema 제안과 검증 순서

현재 schemaVersion1은 그대로 두고 미래 계약을 **명시적 새 버전 후보**로 정의한다. 아래 group은 필수 exact-key schema의 개념이며 이번에는 serializer/parser를 구현하지 않는다. optional field로 조용히 보안 검사를 생략하는 설계는 금지다.

| group | 제안 필드와 근거 |
|---|---|
| `binding` | schemaVersion/scope, runId, sourceCommit, checkoutToken, owner leaseId/generation/root role, collector policy digest. sourceCommit 인자는 주장이고 HEAD before/after는 별도 관측 |
| `source` | HEAD/status 전후, SOURCE_FILES11개의 byte length/SHA, 순서 고정 ASCII `name:length:sha\n` manifest digest, G1 receipt/summary 고정 SHA |
| `runtime` | Git/Python image 실제 byte SHA·고정 build/ABI, DLL/설정 inventory digest와 검증 수준. loaded DLL 미attested이면 false/unknown 명시 |
| `executor` | argv6개 식별자, 명령별 exit observation, stdout/stderr raw length/SHA/completeness, process graph·limit·종료·cleanup receipt. 개인 경로/명령행 원문은 private |
| `ownership` | parent/root binding evidence ref, lease/revocation epoch, custody sender/receiver/ACK sequence, 현재 read/write/cleanup 책임 |
| `budget` | ledger identity/version/digest, present/reserved/read count/stream bytes, clock provenance·normal/final remaining·freshness timestamps |
| `commit` | collector exit0, evidence raw byte SHA와 bytes, flush/close 결과, 완결 receipt SHA, firstFailure=null/secondary/cleanup 상태, executionAuthorized=false |

evidence가 자기 SHA를 자기 안에 넣는 순환은 금지다. inner source evidence raw→별도 commit receipt가 그 SHA를 참조→handoff envelope가 evidence/receipt의 SHA를 참조하는 DAG로 만든다. envelope까지 포함한 모든 파일을 ledger에 예약한다. receiver ACK는 envelope SHA와 generation을 참조하는 별도 기록이다. SHA와 unsigned JSON은 악의적 writer 인증을 대신하지 않으며, 신뢰 lease/전달 경로가 전제다.

수신 순서는 (a) collector gate/owner issuer·run과 ledger custody 확인 (b) 전용 evidence의 bounded read와 raw SHA (c) UTF-8 strict JSON·duplicate key·exact schema·bool/int 구분·범위 검증 (d) freshness/clock·HEAD clean·source/image/G1/manifest 결합 (e) 현재 bytes 재검증과 lease/identity 유지 (f) 모든 명령 완결·cleanup·잔여 budget (g) single-use handoff ACK다. expires/dirty/missing/forged/partial/cross-run/cross-checkout/replayed ACK·중복 commit은 거부한다. collector exit0와 새 SHA는 필요조건이지 실행 승인 아니다. G2 gate가 BLOCKED면 (g)가 끝나도 실행0이다.

소스 변경 이후 manifest를 다시 만들어 과거 실행에 소급 결합하지 않는다. 이미 import된 Python/loaded DLL·HEAD 검사 이후 변경·hash 후 실행 이미지 교체는 별도 미입증이다. checkout lease나 공급 체인 보장이 없으면 byte snapshot만으로 실행 코드와 같다고 확정하지 않는다.

## 6. 오류·반례·완료 판정

아래 오류코드는 미래 TEST-only 계약 후보이며 제품 ErrorCode/API 변경 계획이 아니다. 전부 exit nonzero 또는 BLOCKED이고 gate 해제에 쓰지 않는다.

| 등급/코드 후보 | counterexample와 실패 시점 | 보장 수준/처분 |
|---|---|---|
| P1 `OWNER_TRUST_UNPROVEN` | 같은 사용자 다른 agent가 marker 없는 root 선점 | 현 source에서 가능한 경합. parent lease 검증 전 실행 금지 |
| P1 `ROOT_CREATE_UNKNOWN` / `ROOT_IDENTITY_UNPROVEN` | mkdir native 성공 후 기록 전 중단, 생성→open 사이 교체, ABA | UNKNOWN을 exists/내 소유로 확정 금지, 예약 보존·추측 cleanup0 |
| P1 `OWNER_LEASE_REVOKED` | manifest 후 parent rename/reparse, 열린 writer로 evidence 변경 | 문자열/SHA/mtime만으로 배제 안 됨. Windows 증거 전 BLOCKED |
| P1 `EXECUTOR_TRUST_UNPROVEN` | pinned exe는 같지만 DLL/config/alias/간접 child가 바뀜 | image hash 단독 불충분. 독립 executor 선행 gate |
| P1 `PROCESS_CUSTODY_UNKNOWN` | 생성 반환 불명·creator death·Job 마지막 handle 불명 | native P1 별도 보존. PID reopen/추측 handle 제어0 |
| P1 `OUTPUT_LIMIT` / `RUN_RESOURCE_UNPROVEN` | status가64KiB를 넘음, stderr drain 정지, controller RAM 초과 | partial만 보존, clean 승인0/후속 명령0 |
| P1 `CLOCK_HANDOFF_UNPROVEN` / `NORMAL_BUDGET_EXPIRED` | collector 시간이 G2에서 리셋, clock 역행, 반환 후100초 경과 | 신규 작업0; 가능한 cleanup-only, hard stop 주장0 |
| P1 `CLEANUP_UNCONFIRMED` / `EVIDENCE_WRITE_FAILED` | flush/close/Delete 실패·OOM에서 기록 불가 | 최초 오류와 secondary 구분, PASS/원장완결 주장0 |
| P2 `SOURCE_BINDING_MISMATCH` / `HANDOFF_REPLAY` | stale sourceCommit·manifest 누락·다른 run/image/owner·중복 인계 | strict pure 검증 대상. 보안 결과가 수용되면 P1로 승격 |
| P2 `GIT_SEMANTICS_UNSUPPORTED` | filter/submodule/sparse/split/index flags를 미지원 parser가 clean이라고 반환 | 의미 변경으로 우회 금지, unknown/BLOCKED |

새 P0 결함을 이번에 입증한 것은 없다. 위 severity는 실행 전 위험 분류이며 fake PASS는 native 위험도를 낮추지 않는다. 실제 test fault injection은 이번에 전혀 수행하지 않았다.

collector의 좁은 완료 후보는 `SOURCE_HANDOFF_COMPLETE_ONLY`다. S5 lease·binding 전 기간, 모든6개 command·stream EOF·byte hash·exit0·소유 process 종료, 한도/ledger, evidence/receipt write·flush·close, receiver ACK가 모두 입증돼야 한다. 하나라도 UNKNOWN이면 FAIL/INCONCLUSIVE/BLOCKED다. source handoff 완료는 G2 실행·native 안전·JUnit17 성공·PID2 원인 해명이 아니다. host cleanup 성공과 evidence 보관 수명도 구별한다. 보관 파일은 logical bytes를 계속 점유하며 승인된 artifact custody로 넘기거나 같은 ledger 안에 유지한다.

## 7. 작은 구현·검증 작업 계획 — 이번에는 착수하지 않음

향후 작업도 기존 PR #205 범위와 사용자 승인을 먼저 확인한다. 아래는 새 PR 생성 지시가 아니고 의존 순서/검토 단위다. 전체를 한 번에 구현해 BLOCKED를 숨기지 않는다.

| 단계 | 변경 예정 파일/범위 | pure 검증·acceptance / rollback / 별도 gate |
|---|---|---|
| I0 계약 검토 | 이 문서 기반 owner threat model, 지원 환경/collector 승인 범위 확정 | 공급자·동일 사용자 writer·관리자 경계·metadata16MiB 범위·controller RAM·artifact 보관 책임을 결정. 미결정이면 다음 단계 BLOCKED |
| I1 순수 소유권/ledger 모델 | 제안 `g2_preflight_ownership_contract.py`, `g2_run_budget_contract.py`, 자기 pure tests | fake filesystem/clock/identity로 exists/UNKNOWN/ABA/lease revoke/partial reserve/cleanup/refund·error priority. 기존 marker보다 강한 계약인지 증명. native import0. 롤백은 미연결 모델 삭제만 |
| I2 순수 executor/handoff 계약 | 제안 `g2_collector_contract.py`, `g2_source_contract.py`의 명시적 버전 분기, pure tests | argv6개/stream overflow/invalid UTF-8/duplicate key/exit mismatch/replay·clock/manifest/image·경계 fake. 기존 evidence schema1 불변/자동 upgrade0, actual process0 |
| I3 독립 신뢰 기반의 실현 가능성 | 별도 reviewed platform boundary의 설계. 후보 PS collector/adapter 연결은 gate 뒤 | **독립 검증된 T 없으면 여기서 STOP.** G2 native fake 모델을 T로 사용 금지. 신규 watchdog/helper/정책 우회0. API/배포·지원/메모리·process 한도 근거 필요 |
| I4 별도 승인된 S5 Windows 좁은 검증 | 향후 test-only owner backend/runner와 새 원장 | 소유 small fixture에서 fresh/exists/UNKNOWN model 대비 실제 identity·rename/reparse/권한/cleanup의 관측 범위. 위험 FS/ACL 시험을 자동 허용하지 않음. 첫 예상 외 FAIL STOP/재실행0 |
| I5 별도 승인된 executor 검증 | 향후 PS collector 교체/명시 wrapper. source manifest 목록도 버전 관리 | 먼저 한 고정 benign Git 명령으로 image/argv/stream·graph/exit·cleanup·budget 확인,6회 전체는 추가 gate. G2 helper/Java/JUnit0. active1·512MiB·CPU1·100+20·16MiB 유지; 안전한 containment 없으면 실행하지 않음 |
| I6 별도 승인된 end-to-end handoff | collector→source_checkpoint 연결, G2 gate는 그대로 | fresh/expired/partial/cross-run/replay·합산 reservation·clock·실제 PS/Python 직렬화 일치·원장/cleanup. G2는 evidence 소비만으로 해제되지 않음 |
| I7 G2 승인 검토 | 코드 변경보다 독립 native P1 증거/잔여 위험 판단 | UNKNOWN/creator death/hang/OOM·Attribute backing/Job handle 위험과 실행 승인 별도. 이번 계획만으로 통과 불가. JUnit/D2는 별도이며 자동 연결0 |

pure acceptance matrix에는 성공 경로 외에 fake write/flush/close 실패, issuer/receiver 사망, partial evidence, root 교체·hardlink, invalid image/config, argv 삽입, 간접 child 요구, stdout/stderr cap±1, read cap±1,16MiB 예약±1,99.99/100/100.01/120초,30초 freshness 경계, native UNKNOWN을 포함한다. static checker는 금지 호출/차단 gate와 import 경계를 확인하되 그 결과를 runtime proof로 표시하지 않는다. 정확한 case 수는 구현 후 고정하며 이번에 임의 PASS 개수를 만들지 않는다.

실제 단계마다 실행 source clean SHA·tool/runtime byte hash·새 runId·승인 scope·Job membership/limit 관측·CPU/RAM/disk 여유·private 원장 hash를 사전 고정해야 한다. native hang은 cooperative deadline으로 강제 회수 못한다는 잔여 위험을 별도로 설명하고 해당 단계 사용자 승인을 받아야 한다. 첫 예상 밖 FAIL에서 STOP, partial/raw 보존, 재실행0, ownership 확정 자원만 cleanup한다. 공유 프로세스/기존 DB/워크트리/원장 보호, 임의 한도 증액 금지다.

PR #205는 S5/S6의 actual runtime 입증과 남은 P1 처분·명시적 리뷰가 끝나기 전까지 Draft/BLOCKED로 유지한다. 한 단계의 pure PASS나 source handoff 완료로 PR ready/merge를 자동 전환하지 않는다. D2 및 Worker 통합·SHA 감축은 이 계획의 완료 기준 밖이다.

## 8. 정적 원장과 이번 산출물

새 [정적 원장](g2-s5-s6-design-8b1f6e1e60b5-static.json)의 reviewId는 `S5_S6_OPERATIONAL_DESIGN_8B1F6E1E60B5`이며 실행 runId가 아니다. status는 **DESIGN_ONLY_EXECUTOR_TRUST_UNPROVEN**다. SHA256은 `92f2e09862ccec1702c9816536a943ef311dbb453b25e173bc182eb7aee284e5`다. 고정 source byte hash와 기존 원장·직전 설계 hash를 byte 비교하고 새 문서만 추가한다. 과거292와178/AST24 등은 재실행·재분류하지 않았다.

이번에 확정된 것은 사용자 의사(안전 유지/외부 Git 조건부 허용 방향)와 기존 차단·예산 유지다. 소유권/API·schema·하위 cap·단계 순서는 **설계 제안**이다. issuer/executor 신뢰 기반·지원 플랫폼/메모리·metadata sensor 범위는 **미결정/미검증**이다. 공식 API 계약만으로 creator death/native 반환 불명/회수 완료·실제 Windows FS 동작을 확정할 수 없다.

기존 G1/PID2/FAIL/모든 raw·receipt·summary 불변. 제품/Worker/SourceSession/View/Capability/opener/Path·SHA·ACK·fencing/Gradle deps/DB/API/config 변경0. A full SHA 유지, B 비권고, C1 HOLD, D2 미착수, #157/#159 OPEN, PR #205 Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED다. 이번 docs-only 변경 후 실제 실행/ready/merge/issue close/후속 자동 작업 없이 사용자 리뷰를 기다린다.

### 공식 계약 참고

- [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects): Job 소속 process의 한도/마지막 handle·종료 의미. controller까지 포함한다는 계약 아님.
- [UpdateProcThreadAttribute](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute): Job List/attribute 인자 계약. Python 중단/OOM에서 회수 완료 보증 아님.
- [Git options](https://git-scm.com/docs/git), [git-config](https://git-scm.com/docs/git-config), [git-status](https://git-scm.com/docs/git-status): optional locks, config/상태 의미. read-only 옵션을 process sandbox로 해석하지 않음.
- [PowerShell command precedence](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_command_precedence): 이름 해석과 explicit image의 구분. 실제 collector/PS runtime은 미실행.
