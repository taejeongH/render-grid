# I0 계약 준비와 I3 독립 실행 환경 실현 가능성 — I1/I2보다 먼저 검토

## 1. 결론과 이번 검토 경계

고정 검토 HEAD는 **`c1ac379b23134923b7e4c18252e7486c40b58977`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. PR #205 OPEN Draft, 소유 worktree clean, 같은 native 대화의 이번 turn만 진행 중임을 대조했다. 검토일은 2026-12-10이다. 새 보고서와 정적 원장만 추가하고 [이전 상세 설계](g2-s5-s6-operational-design-159.md)·후보 비교·과거 증거는 수정하지 않는다.

**권고: I0 정책 경계와 I3 신뢰 기반을 먼저 좁힌 뒤 I1/I2 모델 범위를 정한다.** 가장 좁은 후보는 **이미 별도로 검증·운영되는 supervisor가 실제 존재한다면**, 그 supervisor의 생성 전 containment·소유권·자원·회수 증거를 받아 적합성을 검토하는 것이다. 현재 존재/버전/보장 근거는 확인되지 않았다. 따라서 현시점에서는 독립 신뢰 기반이 없고 **I3 BLOCKED, G2 NO-GO**다. 새 supervisor/service/helper를 설치·실행하거나 만들었다고 신뢰 기반이 생긴 것으로 간주하지 않는다.

사용자는 안전 요구사항 유지와 독립 preflight의 외부 Git 조건부 허용 방향을 정했다. 실제 Git/Windows 실행, ACL·서비스 변경, 추가 process, RAM/시간/파일 예산 증액, 미해결 P1 수용은 승인하지 않았다. 이번에 I1/I2 코드·테스트도 구현하지 않는다. 신규 suite/AST/합성/OS/native 실험0이다. 문서 작성용 상태 조회·source byte 해시 확인·PR 반영은 실제 collector 검증과 구별한다.

근거 등급은 **A=공식 API의 좁은 계약**, **S=고정 source에서 확인**, **C=전제가 참일 때의 조건부 설계**, **U=runtime/배포/Windows 미검증**이다. A가 있어도 자체 wrapper 전체가 검증됐다는 뜻은 아니다. native UNKNOWN/creator death/hang/OOM/Attribute List backing·Job handle 미회수 P1은 별개로 유지한다. 과거292 PASS_SYNTHETIC_ONLY와 G1 PASS는 I3 신뢰 실행기의 실증이 아니다.

## 2. 현재 코드에서 분리해야 하는 책임

| 고정 source 지점 | 확인한 사실(S) | 이번 설계 판단 |
|---|---|---|
| [Read-Git](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/prepare_g2_source_preflight.ps1#L18) | PS 이름 해석으로 git 호출, 출력 materialization, 정상 호출 지점6곳 | pinned image/stream cap/독립 executor가 아직 없음 |
| [root 생성](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/prepare_g2_source_preflight.ps1#L125) | Test-Path→CreateDirectory→marker/evidence CreateNew | marker는 인증·root writer 배제 아님. I0의 공급자 검증부터 필요 |
| [source contract](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_source_contract.py#L66) | raw hash/schema/manifest/HEAD/clean/30초·double sweep | snapshot 일치와 runtime 신뢰·lease 권한은 다름 |
| [source_checkpoint](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_single_helper.py#L246), [setup_job](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_single_helper.py#L314) | G2 helper Job과 별도 source 읽기 counter. controller는 Job 밖 | helper의512MiB가 collector/controller를 포함한다는 주장 금지 |
| [native gate](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_job_list_native.py#L8), [execution_gate](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_lifecycle_contract.py#L4) | G2 BLOCKED가 명시됨 | 신뢰 executor의 native primitive로 재사용/우회 금지 |
| [RETAINED_OWNERS](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_single_helper.py#L229), [budget](https://github.com/taejeongH/render-grid/blob/c1ac379b23134923b7e4c18252e7486c40b58977/scripts/g2_safety_contract.py) | pin과 cooperative deadline의 순수 보완 | pin≠자원 회수,100+20초≠native hard deadline |

## 3. I0: OwnedParentLease의 신뢰 근거

### 3.1 발급자 후보와 같은 SID 문제

Windows 접근 검사는 token과 객체 security descriptor에 근거한다(A). **동일한 유효 SID·권한으로 접근하는 agent들을 이름/UUID만으로 구별하는 DACL은 없다.** 토큰·권한이 실제로 다르면 같은 사용자 계정이어도 결과가 다를 수 있지만, 그 차이를 검증해야 하며 있다고 가정하지 않는다. 소유자가 DACL을 변경할 권한, inherited/이미 열린 handle, impersonation·서비스 control 권한까지 확인해야 한다. [Access control model](https://learn.microsoft.com/en-us/windows/win32/secauthz/access-control-model)

| 발급자/경계 후보 | 보호 가능한 조건(C) | 같은 SID 비협조적 writer | 현재 판정 |
|---|---|---|---|
| 운영자가 미리 만든 private parent, 현재 사용자만 쓰기 | 다른 사용자에 대해 실제 DACL·ancestor·owner 권한이 적절하고 기존 writer 없음 | 같은 권한을 가진 agent도 쓰기 가능. 협조 lease는 강제 배제 아님 | 단독으로 S5 충족 불가/P1 |
| 협조적 agent 간 독점 lease/marker | 모든 참가자가 lease를 존중하고 비참가 writer가 없다는 명시적 운영 전제 | 비협조 writer에는 무효. 동등 SID의 공격을 막았다고 표시 불가 | 현재 위협 모델을 자동 축소하지 않음. 안전 완화 없이 채택 불가 |
| 별도 principal/service가 관리하는 parent, client는 제한된 요청만 | 실제 보안 경계·owner·handle·명령 권한을 제한한 검증된 broker가 존재 | client SID에 직접 write/WRITE_DAC/owner 제어권이 없을 때 조건부. 같은 supervisor principal 침해에는 별도 한계 | 좁은 검토 우선 후보지만 공급자 없음/U |
| restricted token/AppContainer 등 별도 권한 경계 | token·capability·DACL·desktop/process 접근 경계가 설계/검증돼야 함 | 제한된 process를 보호하는 것과 바깥의 동일 사용자 writer를 막는 것은 다른 방향 | OS 기능만으로 양방향 배제 가정 불가. 신규 native/security 경계라 현재 BLOCKED |
| 관리자/시스템까지 적대적 | 관리자·커널이 descriptor/image/handle/메모리 변경 가능 | 위 후보의 신뢰 기반 자체가 손상될 수 있음 | 현재 설계의 절대 방어 대상이라고 주장 불가. 위험 처분은 사용자 결정 |

restricted token은 특정 실행 주체의 권한을 제한하는 공식 기능이다(A). 이는 기존 비협조적 writer의 이미 열린 handle을 소급 폐기하거나 자동으로 private namespace를 제공한다는 계약이 아니다. 이를 새로 구현하려면 token/desktop/native 생성·배포라는 추가 신뢰 기반이 생긴다. 이번에 도입/실행하지 않는다. [Restricted Tokens](https://learn.microsoft.com/en-us/windows/win32/secauthz/restricted-tokens)

### 3.2 lease와 identity의 최소 준비 계약

I0에서 확정 가능한 요구사항은 **lease 공급자가 실제 권한을 통제해야 하고 marker는 그 대체물이 아니라는 것**이다. 공급자와 사용자 threat model이 확정되지 않아 구현 인터페이스가 동작 가능한 상태는 아니다.

- 발급자는 parent security/ancestor 변경 권한을 증명하고 run별 단일 writer·cleanup owner를 발급한다. `issuerId, leaseId, generation, parentBinding, allowedOps, expiry, revocationEpoch, receiverId`를 결합한다. 공개 JSON의 이 값만으로 권한을 획득하지 않는다.
- 새 root의 생성 성공/ALREADY_EXISTS/UNKNOWN을 구분하고 생성→handle binding gap 중 namespace가 보호됐는지 확인한다. atomic exclusive 생성은 writer 배제·지속 identity 보장과 별개다.
- parent/root rename·reparse/junction/mount 변경, ancestor 교체, 파일 hardlink alias, 열린 writer/reader handle을 구분한다. file ID/volume/hash/path만으로 영구 identity·권한을 증명하지 않는다. directory junction과 파일 hardlink를 혼동하지 않는다.
- owner는 renderer/worker가 아니라 preflight 자원 소유자다. receiver ACK 전 sender custody 유지, ACK 후에도 이미 열린 handle과 보관 파일 책임이 남는지 명시한다. cleanup은 마지막 consumer가 끝나고 동일 객체 소유권이 확인된 것만 수행한다.
- 생성·write·flush·handoff·cleanup UNKNOWN에서 root 재사용/경로 추측 삭제·새 retry 금지다. firstFailure는 write-once, secondary/cleanup 미확인은 별도다. lease 만료는 신규 사용 금지이지 삭제 권한이 아니다.
- controller가 죽으면 lease 문자열을 복구해 재사용하지 않는다. 신뢰 issuer의 별도 회수 판단과 새 승인 전까지 quarantine한다. issuer가 실제 존재하지 않으면 이 동작도 구현됐다고 주장하지 않는다.

**미결정:** 비협조적 동일 SID writer를 방어해야 하는 경우에는 principal/권한 분리가 검증된 공급자가 필요하다. 이를 제공하지 못하면 S5 BLOCKED다. 협조적 agent만 가정하는 안은 별도 정책 변경이므로 현재 권고에서 안전 요구사항을 낮추는 해결책으로 채택하지 않는다.

## 4. I0: 자원·읽기·지원 부분 집합

### 4.1 OS 집행 경계와 미결정 controller budget

| actor/항목 | 현재 한도/관측 범위 | 필요한 결정·증거 |
|---|---|---|
| G2 helper Job | active≤1, commit≤512MiB, single CPU affinity. 실제 child admission은 G2 BLOCKED | 이를 Git executor/owner/controller까지 확장했다고 해석 금지 |
| 향후 Git 실행 slot | 독립 preflight에서 외부 process peak≤1을 지킬 설계 필요 | Git6회는 순차6곳. 간접 child0, creation 전 containment, breakaway/손자 처리의 별도 증거 |
| PS/Python controller·supervisor | 현재 G2 Job 바깥.512MiB 집행 범위 밖 | controller commit/RSS cap·센서·OOM 보존·기존 supervisor host 자원 책임 미결정. 새 수치 임의 채택 금지 |
| PS runner를 child로 띄워 Git child 실행 | 동시에 PS+Git≥2 가능 | active1을 전체 외부 graph로 해석하는 현재 보수적 기준에서 탈락. 관리 process를 숫자에서 빼려면 별도 정책 결정 필요 |
| CPU | helper/각 승인 slot 단일 affinity. affinity1은 CPU시간1초/정해진 wall time 아님 | controller/supervisor CPU를 어떤 boundary가 제한하는지 미입증 |
| 시간·custody | run 전체 normal100초+cleanup20초, handshake≤5초 | 공통 start/deadline·clock provenance·잔여 시간 인계. phase마다120초 재발급 금지 |
| native/OS hung call | cooperative 검사로 복귀 후 중단 가능 |120초 hard termination·creator death 시 완전 회수 보증 없음. 외부 실행기도 별도 검증 필요 |

기존 Java heap128MiB는 Java0인 이 단계에서 controller/Git RAM cap이 아니다. 새로운 supervisor/서비스의 상시 overhead도 공짜가 아니다. 기존 설치 자원이라도 실제 host capacity·전체 process policy와 관계를 별도 승인해야 하며, 숨은 watchdog/anchor/helper를 추가해 해결하지 않는다.

### 4.2 metadata read16MiB 정책 분기

| 범위 후보 | 포함 항목 | 현재 관측/집행 가능성 | 결정 전 gate |
|---|---|---|---|
| M1 explicit byte API | PS/Python의 source/G1/image/evidence bytes와 EOF probe, checkpoint 재읽기 | 현재 actor별 counter를 공통 누적으로 합쳐야 함. 설계 가능하지만 미구현 | 전체 run≤16MiB, 초과/불명은 BLOCKED. Git 내부 I/O는 NO_SENSOR라고 별도 공개 |
| M2 Git metadata까지 | M1+index/refs/config/attributes/submodule 등 Git 내부 읽기 | 단순 stdout cap·Job accounting으로 byte read 한도 입증 불가 | 추가 센서/집행 근거 없으면 BLOCKED. 임의로 M1을 전역 측정이라 표현 금지 |
| M3 실행 전체 파일 I/O | M2+worktree/filter/DLL/runtime/OS loader·cache 관련 읽기 | 논리 read/물리 device I/O 의미도 달라짐. 현 도구로 hard16MiB 입증 못함 | 현재 실현 가능 근거 없음. 정책 범위 결정·독립 통제 없이 실행 불가 |

이 표는 M1로 범위를 줄이는 승인이 아니다. 사용자가 어떤 범위의 한도를 요구하는지 결정해야 한다. M1을 택하더라도 전체 무제한 Git read가 자동 승인되는 것은 아니며 host 안전·time/memory 및 지원 checkout 크기·실행 범위가 별도로 제한돼야 한다.

host logical≤16MiB는 생성 파일의 동시 footprint다. preflight/G2/raw/log/staged/tmp/final/marker/ledger를 하나의 예약 원장에 포함하고 write 전에 예약한다. UNKNOWN은 예약을 유지하고 실제 소유 cleanup 확인 후만 반환한다. stdout/stderr 버퍼·UTF-16/string 복사·interpreter memory는 RAM이고 파일 logical bytes와 다르다. Job commit은 소속 process만의 다른 센서다. 이전 상세 설계의 stream64KiB/각 stream/명령은 하위 cap **제안**이지 이번에 확정한 운영 기본값이 아니다.

### 4.3 fail-closed 지원 부분 집합 제안

지원 후보는 local NTFS/검증된 Windows x64 build·정확한 Python/PS/.NET/Git 버전·고정 byte encoding·고정 checkout/index/config 기능 부분 집합이다. 과거 Temurin/NTFS 결과는 Git collector 호환성을 증명하지 않는다. 현재 장비를 새로 probe하지 않았고 버전별 runtime validation0이다.

| 경계 | 좁은 후보 계약 | 거부/미지원 |
|---|---|---|
| Windows/FS | build/ABI/security·Job 지원·local volume identity가 승인 manifest와 일치 | SMB/WSL/네트워크FS/unknown reparse·보안 semantics, 버전 불명 |
| PS/.NET | 정확한 binary/runtime hash와 serialization/encoding 정책을 고정 | PS5.1/7의 기본 encoding·native output 취급을 동등하다고 가정 금지 |
| JSON/문자열 | raw UTF-8 byte hash, duplicate key·숫자/type·개행·공백 처리 exact schema | 깨진 UTF-8/부분 stdout/예상 밖 stderr/다른 codepage는 clean으로 승인 불가 |
| Git/index/worktree | 이미지·config·attributes·HEAD/index 동시대 snapshot, 지원 flags/형식 확인 | filter/fsmonitor 외부 실행·submodule/특수 index 기능이 필요한데 미지원이면 disable 후 CLEAN 금지 |
| checkout vs sandbox copy | 원본과 실제 G2 source가 같은 binding이어야 함 | copy의 clean을 host 원본의 clean으로 소급 인증 금지 |

PowerShell 기본 encoding은 버전·명령에 따라 다르므로 raw byte와 decoded status를 분리해야 한다(A). 실제 PS serializer/collector를 실행하지 않았으므로 cross-runtime 동등성은 U다. [PowerShell character encoding](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_character_encoding)

## 5. I3 후보 비교와 탈락 근거

### 5.1 공식 primitive와 검증된 executor는 다르다

Job Objects는 소속 process에 한도·accounting을 적용하며 마지막 handle 조건의 KILL_ON_JOB_CLOSE 계약이 있다(A). breakaway 설정과 다른 process 생성 방식에 따라 child graph가 달라질 수 있다. Job 생성 전에 알 수 없는 child가 생기지 않는지, 모든 handle·상속/복제·native 반환을 실제 wrapper가 어떻게 다루는지는 별도 검증 대상이다. [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)

| 후보 | 근거와 가능한 장점 | 선행 P1/정책 충돌 | 판단 |
|---|---|---|---|
| **T1 이미 검증된 별도 supervisor/service** | OS Job과 별도 principal·IPC·storage owner를 운영자가 제공하고 검증 자료가 있다면 caller보다 긴 수명·고정 정책 집행 가능(C) | 실제 제공자 없음. supervisor 자체 creation/custody/사망/OOM·host budget/인증된 IPC·handle 복제 위험 검증 필요. service라는 이름은 증거 아님 | **조건부 조사 우선**. 기존 배포·근거가 없으면 BLOCKED; 새 서비스 생성 승인 아님 |
| **T2 승인된 OS sandbox/containment** | OS isolation 경계로 host 변경 범위를 줄일 가능성(A/C) | VM/host runtime 프로세스·RAM/FS copy·시간 overhead, host mapping 신뢰, 원본 Git 의미 차이. 현재 한도/실행 graph 충족 근거 없음 | 현재 범위에서는 비우선/BLOCKED. 새 예산·runtime 허가 없이 실행 불가 |
| **T3 .NET Process+자체 Job wrapper** | 고정 image·redirected streams 구현은 상대적으로 익숙함 | Process.Start→Assign race, UNKNOWN 생성·parent death, P/Invoke Job 수명은 기존 G2와 같은 종류의 미검증 문제. .NET이 Job 생성 시 원자 연결·cleanup을 자동 보장하지 않음 | **신뢰 기반 대체안으로 탈락**. managed 문법이 native P1을 해결하지 않음 |
| **T4 작업 스케줄러** | OS 서비스가 task 수명·실행시간 설정 제공(A) | task 등록/보안·경로/로그 부작용, 즉시 exact active1/commit/graph·last handle 보장 아님. 스케줄러 process는 예산 밖으로 사라지지 않음 | 현재 좁은 ephemeral collector에 부적합. 시간 옵션만으로 hard120초 증명 불가 |
| **T5 Windows Sandbox** | 설정 기반 guest isolation·network/mapping 제어(A) | guest/runtime overhead와 default network, mapped writable host 경계, guest Git와 host 원본의 identity 차이.512MiB Job/16MiB 파일/120초에 적합성 미확인 | **현재 한도에서 채택 불가**. 설치·기동·새 resource budget 승인 없음 |
| **T6 Windows containers/process 또는 Hyper-V isolation** | namespace/resource control, Hyper-V는 별도 kernel 경계(A) | daemon/runtime/VM/image/layer footprint·버전 호환성·mount·host identity·수명 책임 추가. host supervisor의 cleanup도 필요 | 현재 작업에 과도한 선행 조건. 기존 Docker를 사용 가능 근거로 취급하지 않음 |
| **T7 subprocess 없는 Git metadata parser** | 외부 Git creation 위험 제거, pure bounded reader로 부분 집합 검증 가능(C) | refs/index/split/sparse/untracked/submodule/filter/config semantics 재구현, S5/ABA/metadata 한도는 남음 | 별도 범위 변경안. **Git clean 동등 대체로는 탈락/미입증**. 제한된 byte manifest 검사라 명명할 때만 후속 검토 |

서비스 보안은 SCM/service 접근 권한을 제어하는 계약이다(A). 서비스 계정·parent DACL·요청 검증·executor 보안 전체를 인증하지 않는다. 운영자가 검증한 기존 T1이 없다면 새 T1을 설계하고 감사하는 별도 장기 과제가 생긴다. 현재 G2용 작은 wrapper를 서비스로 옮기는 것만으로 해결했다고 주장하지 않는다. [Service security](https://learn.microsoft.com/en-us/windows/win32/services/service-security-and-access-rights)

### 5.2 creator·UNKNOWN·회수 보장 비교

| 경계 | 공식 계약으로 말할 수 있는 사실(A) | T1에도 남는 U / T3의 결함 | 필요한 입증 |
|---|---|---|---|
| creation 전에 한도 | Job에 소속된 process의 설정된 한도 집행 | 처음부터 membership인지, native 반환 전 중단·incomplete PI custody | 별도 검증된 creation path/지원 OS·실패 원장. G2 fake PASS 재사용 불가 |
| creator death | OS는 사라진 process의 handle을 정리하지만 Job 종료 조건은 마지막 handle 등에 의존 | supervisor가 살아남아 custody를 갖는지, 그 supervisor도 죽으면 누가 마지막 handle인지 | 상속·복제·비소유 holder0의 증거, child 종료/소유 process exit를 구별 |
| native hang | OS API 문서가 임의 hung call을120초 내 회수한다고 약속하지 않음 | wait·query·close가 돌아오지 않으면 cooperative 검사 불가 | hard guarantee가 필요한지 사용자 판단, 별도 지원 경계/남은 위험. 새 watchdog 금지 |
| persistent OOM | 자원 한도는 보장 범위 내 실패를 유발할 수 있음 | failure/receipt allocation·cleanup 기록이 실패해도 상태 확정 못함 | 사전 reservation과 오류 경로·미기록 시 nonzero/INCONCLUSIVE. 완전 회수 보증 아님 |
| 손자/간접 child | Job 규칙·breakaway 설정에 따른 소속 계약 | git filter/submodule/다른 생성 방식, wrapper 밖 child | allowlist·graph 한도 검증. 필요 child가 있으면 active1에 맞게 기능 거부 |
| last Job handle | KILL_ON_JOB_CLOSE 조건은 마지막 handle close와 연계 | 복제/상속·UNKNOWN reference·close 반환 미확정 | role별 custody/정확한 마지막 사용자·close receipt, job close≠exit 관측 |
| stdout/stderr | .NET redirect 제공, 잘못 drain하면 deadlock 가능 | async text event가 byte cap·전체 RAM·EOF·bounded shutdown을 자동 보장 안 함 | raw streaming caps·두 stream drain·failure partial provenance 검증 |
| 종료 확인 | .NET Kill은 비동기, root WaitForExit가 모든 자손 종료는 아님 | kill 호출만으로 graph0/cleanup 성공 처리 가능 | process/graph별 종료 증거와 unknown 처리. 원격/타 PID 추측 제어0 |

근거: [.NET Process.Kill](https://learn.microsoft.com/en-us/dotnet/api/system.diagnostics.process.kill), [RedirectStandardOutput](https://learn.microsoft.com/en-us/dotnet/api/system.diagnostics.processstartinfo.redirectstandardoutput). T1도 이 표의 U를 검증하지 못하면 선택할 수 없다. OS primitive의 문서 보장과 **특정 supervisor 배포물의 보증**을 분리한다.

Task Scheduler의 ExecutionTimeLimit는 task 실행시간 설정이다(A). process graph/commit/잔여 cleanup·native 회수에 대한 요청 전체 보장을 대신하지 않는다. Windows Sandbox는 기본 네트워크·guest 메모리 등 별도 설정/overhead를 가지며 mapping으로 host 자원이 노출된다. 컨테이너 process isolation은 host kernel을 공유하고 Hyper-V는 격리가 더 강하지만 resource/host mapping 조건은 별도다. 이 세 후보에 현 한도 적합성이 입증된 것은 없다. [Task execution limit](https://learn.microsoft.com/en-us/windows/win32/taskschd/tasksettings-executiontimelimit), [Sandbox configuration](https://learn.microsoft.com/en-us/windows/security/application-security/application-isolation/windows-sandbox/windows-sandbox-configure-using-wsb-file), [Container isolation](https://learn.microsoft.com/en-us/virtualization/windowscontainers/manage-containers/hyperv-container)

### 5.3 Git 실행 의미와 bounded executor acceptance

T1이 제공되더라도 다음을 모두 충족해야 collector 설계 후보가 된다. 하나라도 불명이면 admission BLOCKED다.

1. absolute Git image+SHA와 dependency/config/env 출처, 실제 loaded image·DLL과 disk hash의 차이를 기록한다. alias/PATH/shell lookup 금지, stdin은 닫힌 고정 입력(추가 protocol 없음), stdout/stderr는 bounded raw stream, argv는 이전 설계6곳 그대로다.
2. Git status의 clean 의미를 유지한다. 외부 filter/fsmonitor/submodule·특수 index 기능을 단순 disable해 clean이라고 승인하지 않는다. 첫 지원 부분 집합에 필요 없는 기능인지 검증하고 미지원은 거부한다. `--no-optional-locks`는 sandbox 아님. hook/filter/config·loaded DLL을 모두 같은 것으로 묶지 않는다.
3. 실행 전/후 HEAD·status, source manifest/G1 hash와 runId/source/owner lease/checkout·image binding을 같은 완결 evidence로 연결한다. source snapshot이 이후 execution까지 불변이라는 보장은 별도다.
4. git6회는 순차 slot 재사용이며 전체 외부 peak≤1. child/손자 허용 process graph가1을 넘으면 실행 불가다. PS를 외부 runner로 띄우면서 git도 child로 시작하는 기본 구성을 peak1이라고 표시하지 않는다. 기존 supervisor가 예산 외라는 사실도 무제한 사용 승인이 아니다.
5. 한도·시간 만료/stream cap 초과/creation UNKNOWN/cleanup 불명이면 후속 명령0·retry0, partial raw와 firstFailure 보존. 결과 hash는 전체/부분을 구별한다. bounded I/O가 native hang hard termination을 입증하지 않는다.
6. collector exit0·새 evidence SHA·owner/run/source binding과 receiver receipt는 handoff 필요조건이다. 별도 G2 승인·native 안전·17 JUnit 실행을 증명하지 않는다. 이미 import된 Python/DLL의 attestation·TOCTOU는 계속 U다.

근거: [Git options](https://git-scm.com/docs/git), [gitattributes](https://git-scm.com/docs/gitattributes), [git index format](https://git-scm.com/docs/gitformat-index). no-process parser는 복잡한 index/attributes 의미를 일부만 지원한다면 결과를 byte-manifest 부분 검사로 명명해야 하며 Git clean이라고 대체하지 않는다.

## 6. 선행 의존성 DAG와 진행/중단 기준

```mermaid
flowchart TD
    I0[사용자: 위협 모델·budget 범위·지원 부분 집합 결정] --> B[독립 신뢰 기반 후보 적합성 심사]
    T[기존 supervisor 공급자·배포물·공식 계약 및 별도 검증 자료] --> B
    B -->|존재·보장 부족| N[BLOCKED: 구현/실행 승인 아님]
    B -->|정적 적합성 확인| M[I1/I2 pure 모델의 좁은 범위 제안]
    M --> U[별도 구현 승인 및 pure 검증]
    U --> W[별도 승인된 제한 Windows owner/executor 검증]
    W --> H[Collector handoff 적합성]
    H --> G[G2 별도 gate: BLOCKED 유지]
    P[기존 G2 native UNKNOWN·creator death·hang·OOM·pin 회수 P1] -. T의 신뢰 근거로 재사용 금지 .-> T
```

이 DAG는 T가 존재한다고 가정해 구현을 시작하는 계획이 아니다. 지금 확인된 T가 없으므로 B에서 멈춘다. T가 G2 native를 복제한 미검증 wrapper라면 독립성 요건을 충족하지 못한다. T에 다른 source/runtime/custody 보장이 있다면 그 증거와 차이를 독립 검토해야 한다. 현재 PR205 합성 모델을 T의 검증 증거로 순환 사용하지 않는다.

**I1/I2 진행 가능 방향**은 명시적으로 좁힌 threat model·budget·지원 부분 집합과 T의 인터페이스 보증을 가진 경우에 한해, 그 계약의 pure 검증을 작성하는 것이다. 동작 가능한 executor가 없더라도 실패/unknown을 모델링할 수는 있지만, 이번 우선순위 요청에 따라 이론 모델 확장부터 시작하지 않는다. **Windows 실험/G2 실행 가능 판정은 별도**이며 pure 모델·설계 승인으로 부여되지 않는다.

## 7. I0 결정표와 acceptance 순서

| 우선순위 | 사용자/공급자가 정할 내용 | 최소 acceptance / 불충족 시 |
|---|---|---|
| 1 / P1 | 같은 SID 비협조 writer를 포함한 S5 보호 경계, 관리자/시스템 신뢰 전제 | 실제 principal·권한 차이/ancestor·이미 열린 handle 수명 근거가 없으면 S5 BLOCKED. 협조 marker로 대체 금지 |
| 2 / P1 | 기존 검증된 supervisor/containment 공급자 존재 여부, 추가 설치/운영 허용 여부 | 공급자 문서·버전/hash·지원 OS·failure provenance·custody 및 독립 검증 자료. 없으면 I3 BLOCKED |
| 3 / P1 | controller/supervisor의 RAM/CPU/process 범위와 실제 cap·센서 | helper Job 외 자원의 한도를 합의하고 host capacity·집행 증거 확인.512MiB를 무단 공통 cap/증액으로 사용 금지 |
| 4 / P1 | metadata16MiB의 M1/M2/M3 범위 | 요구 범위를 실제 센서/제어로 입증 못하면 실행 불가. M1 선택은 측정 범위 명시이며 미관측 Git 무제한 승인 아님 |
| 5 / P1 | 공통100+20초·clock handoff와 native hard timeout 불가 처분 | collector+G2 시간이 합산되고 remaining을 위조/재설정 못함. native hang 위험은 별도 승인 없이는 실행 금지 |
| 6 / P2→P1 | exact Windows/.NET/PS/Git/Python/FS/encoding·index/config 부분 집합 | unsupported/unknown을 CLEAN/PASS로 바꾸지 않음. 런타임 동등성은 별도 검증 |
| 7 / P1 | evidence custody/보관/cleanup과16MiB ledger 책임자 | issuer/receiver ACK·partial/UNKNOWN reservation·firstFailure/secondary 보존. crash 후 자동 root 재사용0 |

그 다음 작업은 **위 결정에 필요한 신뢰 공급자의 서면 보장과 예산 적합성 표를 확보하는 정적 검토**가 가장 작다. 이미 있는 공급자가 없으면, 현 조건에서 안전하게 실행 가능한 안을 얻지 못했다고 보고해야 한다. 새 supervisor를 구현·실행하거나 대형 sandbox로 옮기는 일을 자동 다음 단계로 삼지 않는다.

향후 별도 승인된 I1/I2의 acceptance에는 fake same-SID writer/lease revoke/root replace·ABA·UNKNOWN, controller death·OOM model, stream cap±1, single-slot graph, common clock100/120·freshness30초, metadata/file reservation, version/encoding mismatch·firstFailure 보존을 포함할 수 있다. 이 목록은 테스트 계획일 뿐 구현/실행0이며 case 수/PASS를 정하지 않았다. 실제 Windows에서는 공식 API를 사용한 **특정 배포물**이 이 조건을 지키는지 별도 증거가 있어야 한다.

P0 신규 결함을 입증한 것은 없다. P1은 source 소유권·executor/custody·한도/unknown 위험이다. P2는 serializer/정적 계약·지원 기능 불일치이며 잘못된 증거가 승인되는 결과가 있으면 P1로 상승한다. 지난 R1/R5 보완은 시간 검사·cached custody의 합성 검증이지 위 native 회수 문제의 해결이 아니다.

## 8. 새 정적 원장과 완료 범위

[정적 원장](g2-i0-i3-c1ac379b2313-static.json)의 reviewId는 `I0_I3_TRUST_C1AC379B2313`, status는 **I0_DECISIONS_REQUIRED_I3_TRUST_UNPROVEN**다. 실행 runId가 아니다. SHA256은 `3d2ab866151944a0f4aa6640dc33e9b0e6fa6348eeb3c18d69a704b55f0b5856`다. 기존 원장17개·이전 보고서3개·직접 검토 source8개의 byte hash 일치를 별도 기록한다. 이는 unit/AST/합성 테스트 실행이 아니다.

이번 변경은 새 보고서와 원장 두 파일뿐이다. 제품/Worker/SourceSession/View/Capability/opener/Path·SHA·ACK·fencing/Gradle deps/DB/API/config/TEST runner 변경0, 신규 테스트 구현·실행0이다. 실제 PS/Git collector/WinAPI/Job/helper/native/G1/G2/JVM/JUnit/Gradle/Blender/서버/Worker 실험0이다. 기존292/178/AST·G1/PID2/FAIL/모든 raw·receipt·summary는 보존했다. 문서 diff 공백·범위만 확인하며 새 PASS를 주장하지 않는다.

PR #205 Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. UNKNOWN native 반환·creator death·hang·persistent OOM·Attribute List backing/Job handle 미회수 P1은 미해결이다. I0 결정을 사용자 대신 확정하거나 실제 실행 승인·ready/merge/issue close/후속 자동 구현으로 연결하지 않고 리뷰를 기다린다.
