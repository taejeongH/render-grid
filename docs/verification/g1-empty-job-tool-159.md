# PR #205 자식0개 G1 전용 도구 구현 — 실행 미승인

## 결과

독립 진입점 [g1_empty_job.py](../../scripts/g1_empty_job.py)를 추가했다. **이번 승인 범위는 코드·정적 확인뿐이며 G1/WinAPI/Job/JVM 실행은0회다.** 실제 동작 판정은 NOT_TESTED다. [앞선 실행 계획](windows-job-live-verification-plan-159.md)의 G1만 구현 대상으로 삼았고 G2/기존 javac→Jupiter를 연결하지 않았다.

시작 때 원격 main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, PR HEAD `035f4d423a75692cf904c99f8561d59ef2966bc9`와 clean 소유 worktree를 확인했다. chat 병렬 agent는 없었으며 다른 worktree/비소유 프로세스를 변경하지 않았다. 새 프로세스/Docker/Job inventory probe도 하지 않았다.

## 분리된 실행 경계

G1은 기존 `WindowsScope`, `windows_job_diagnostics`, `test_source_session_jupiter`를 import하지 않는다. 기존 helper의 초기3GiB 설정도 사용하지 않는다. 유일한 로컬 의존성은 기존 OS 비의존 `windows_job_model.decode_pid_list`다. 이 파일은 수정하지 않았다.

고정 kernel32 export9개는 다음뿐이다. 외부 입력으로 다른 export를 선택하지 않는다.

| 목적 | 허용 API |
|---|---|
| 자기 anonymous Job | CreateJobObjectW / SetInformationJobObject / QueryInformationJobObject / CloseHandle |
| controller에서 사용 가능한 CPU bit 선택 | GetCurrentProcess / GetProcessAffinityMask |
| 승인 환경·용량 사전확인 | GetVolumeInformationW / GlobalMemoryStatusEx / GetDiskFreeSpaceExW |

CreateProcess/Popen/spawn/프로세스 할당/OpenProcess/IsProcessInJob/상세 image·process time·exit 조회/legacy usage/서비스·네트워크 API는 제공하지 않는다. controller pseudo handle은 affinity 조회에만 쓰고 CloseHandle 대상으로 삼지 않는다. Job은 anonymous로 새로 만들며 이름으로 기존 Job을 열지 않는다.

`ctypes.WinDLL` binding은 G1Api 생성자 안에만 있고, main의 `--execute-g1` 및 `--accept-cooperative-timeout-risk`를 모두 확인한 뒤 execute가 호출한다. import 시에는 타입·함수를 정의할 뿐 Job을 만들지 않는다. 두 flag는 사용자 승인 자체를 대신하는 권한 체계가 아니다. 승인 없이 사용하면 안 된다. G1의 help/default 진입도 이번에 실행하지 않았다.

표준 Python/ctypes·import 환경은 신뢰 경계다. AST 검사는 고정 소스의 직접 호출·import 경계를 확인하며, 악성 Python startup hook/메모리 변조까지 포함한 모든 실행 경로 부재의 형식 증명은 아니다. 별도 승인 시 명시 Python 이미지 hash와 통제된 실행 환경을 먼저 대조해야 한다.

## 구현한 G1 순서

1. source commit/runId/Python hash 형식을 확인하고, 명시된 Windows build·Python3.12 이상·x64 ctypes ABI를 검증한다. 제공 source commit은 controller 선언이며 G1 안에서 git subprocess로 확인하지 않는다. 실제 도구 두 파일과 Python 실행 이미지의 SHA를 기록한다.
2. canonical parent 아래 새 `g1-empty-<UUID>` root를 mkdir(exist_ok=False)로 만든다. owner marker를 배타 생성한다. relative/symlink/junction/다른 root를 소유했다고 추측하지 않는다. 남의 root를 이동·삭제·덮어쓰지 않는다.
3. NTFS/가용 RAM1GiB 이상/가용 디스크128MiB 이상/사용 가능한 CPU mask를 확인하고 가장 낮은 허용 CPU bit 하나를 선택한다. 이 여유값은 부하 예산 증액이 아니다. controller는 **이 자기 Job 밖**이며 다른 상위 Job 소속 여부를 조사한 것은 아니다.
4. prepared.json 기록 후 anonymous Job 하나를 만든다. 아직 한도가 없는 짧은 단계에 자식 생성·할당 경로가 없다. **첫 Set은 active1/commit512MiB/단일 affinity/KILL_ON_JOB_CLOSE(0x2218)**이며 다른 초기3GiB 설정을 거치지 않는다. 실제 flags/한도/ReturnLength를 class9로 재조회한다.
5. snapshot A는 class9→1→3→1→9를 한 번씩 조회한다. ABI 길이·한도가 정확하고 Total/Active/Terminated count0 및 PID=[]인지 확인한다. 첫 불명/이상에서 중단해 B는 실행하지 않는다. raw PID를 발견해도 OpenProcess로 조사하지 않는다.
6. A만 정상인 경우 snapshot B를 같은 순서로1회 얻는다. 최대2개이며 정상0개가 나올 때까지 기다리는 polling은 없다. native 성공/실패와 ReturnLength, raw PID header/decoder 결과, 비원자적 phase·시각을 남긴다. 실패 응답의 buffer 값도 보존 가능한 범위에서 기록하되 유효 PID로 사용하지 않는다.
7. 결과와 무관하게 생성된 자기 Job handle의 CloseHandle을 **한 번** 시도한다. 실패는 closeFailure에 따로 보존하고 최종 FAIL로 판정한다. 첫 실패를 cleanup 오류로 바꾸지 않는다. 재생성·close 재시도·watchdog·다른 Job 우회는 없다.
8. close 결과가 나온 뒤 receipt를 한 번 기록한다. 정상 완료는 제한된 PASS_JOB_BASELINE_ONLY다. 실제 상한 집행·자식 수명·JVM 실행이나 과거 PID2 원인 해결을 입증하지 않는다.

native 호출마다 고정 이름·성공 여부·Win32 오류·시작/종료 시각만 기록한다. Job handle 주소, 파일 경로, 명령 인자, stack은 공개 JSON에 없다. class1/9 실패·길이 불일치와 class3 malformed/실패는 부분 snapshot/firstFailure에 구분한다. 판단에 쓸 수 없는 구조체 필드를 정상 증거로 간주하지 않는다.

## 자원과 기록 계약

| 항목 | 구현/한계 |
|---|---|
| Job | active≤1, peak commit≤512MiB, 단일 affinity. 자식0이므로 프로세스 상한 집행 실험은 아님 |
| Java/부하 | Java/JUnit/Gradle/Blender/Worker/서비스0. Java heap128MiB 한도는 바꾸지 않으며 G1에서 사용할 일이 없음 |
| 시간 | main 시작부터120초 cooperative budget. 새 작업/일반 API·snapshot 쓰기는100초에 중단,20초 reserve는 정리/receipt에 사용 |
| 정리 | deadline이 지나도 자기 handle close는1회 시도. 이 때문에 native 지연 시 실제 시간이120초를 넘을 수 있으며 초과를 PASS로 숨기지 않음 |
| host | logical 파일 길이+root stat+64KiB root/metadata reserve≤16MiB. 파일별2MiB. 기존 파일+staged+새 파일을 사전 합산하고 사후 읽기 대조. **물리 allocation/host 전체 사용량 센서는 아님** |
| payload | 파일 payload 읽기0. 도구/Python 이미지 hash는 별도 metadata 읽기이며 각 파일4MiB보다 크면 중단 |
| 비용 | 정상 경로의 명시 query11회(초기 class9+snapshot5×2), 최대2 snapshot/PID 상세0. file metadata/직렬화 비용과 Python startup은 별도이며 실측하지 않음 |
| controller | Job512MiB/CPU1은 controller RSS/CPU를 제한하지 않음. 새 감독 프로세스나 추가 child로 우회하지 않음 |

상한을 맞추려고 raw를 조용히 자르지 않는다. 공간/소유권/파일 상태가 불명확하면 nonzero로 중단하고 부족한 증거를 명시한다. root marker/leaf 경계 검사는 우발적인 공유 자원 손상을 막기 위한 것으로, 동시 공격자에 대한 완전한 FS TOCTOU 보증은 아니다. 승인 parent는 사전에 확인한 자기 로컬 경로여야 한다.

snapshot/prepared/receipt는 같은 root의 배타 staged 파일을 쓰고 readback→replace→readback한다. 기존 run 파일을 덮지 않고 실패 staged/partial 자료도 버리지 않는다. atomic publish는 power-loss fsync 내구성 보증이 아니다. 결과가 남아도 Worker receipt/ACK 계약과 무관하다.

**성공 증거는 receipt 단독이 아니다.** receipt의 `receiptAuthoritativeOnlyWithMatchingSuccessfulSummary=true` 계약에 따라 최종 stdout의 receiptFinalized=true·같은 raw SHA·PASS_JOB_BASELINE_ONLY·exit0·jobHandleClosed=true가 함께 맞아야 한다. rename 후 readback/시간/출력 실패 같은 늦은 오류가 있으면 파일이 남아도 그 성공을 신뢰하지 않는다. receipt 재쓰기나 probe 재시도는 하지 않는다. 이런 경우 stdout은 가능할 때 FAIL/receiptFinalized=false를 내고 프로세스는 nonzero다. 출력 채널 자체 실패도 nonzero로 끝나지만 그때 summary 보존은 보장되지 않는다. 실제 이 protocol의 동작은 미검증이다.

| 상황 | 판정/exit |
|---|---|
| 모든 빈 기준선/정리/receipt·summary 조건 충족 | PASS_JOB_BASELINE_ONLY / 0 |
| 명백한 nonempty baseline·한도/소유권 위반·예상 밖 오류·close/receipt 실패 | FAIL / 1 |
| native 조회·환경·ABI·반환 근거 불충분 | INCONCLUSIVE / 4. 실제 빈 기준선 성공으로 처리하지 않음 |
| 명시 실행/risk flag 미제공 또는 식별자 형식 오류 | BLOCKED / 4. Job/preflight WinAPI를 시작하지 않음 |

**동기 WinAPI hang에 hard timeout은 없다.** finally/CloseHandle 진입도 native 호출이 돌아와야 가능하다. kill-on-close는 실제 handle close를 해야 작동한다. 이 위험이 수용되지 않으면 실행은 BLOCKED다. 120초 강제 종료를 보장한다고 표현하거나 budget을 늘리는 구현은 하지 않았다.

## 이번 정적 검증의 실제 결과

clean 코드 commit **`5be6362130980c2abfd48cbb044c38f5e9d5255e`**에서 [check_g1_static.py](../../scripts/check_g1_static.py)를 Python -B로1회 실행했다. 이 검사기는 G1/model을 import하지 않고 소스를 읽어 AST만 만든다. 결과는 **STATIC_CHECKS_PASS,13/13**이며 [정적 원장](g1-empty-job-static-5be636213098-evidence.json)의 SHA256은 `038165c432bd0b43fe5803fe1147bb8c1c81acd87f67706dee5a33f3c854f5d0`다.

확인 항목은 AST 두 소스, API9개/signature 일치, 고정 dispatch 이름, 금지 프로세스 호출 부재, G1/model import allowlist, module-level 실행 없음, constant kernel32 binding, 명시 실행+risk guard, 기존3GiB helper 미사용/flags, fixed512MiB·16MiB, Set/Close call site각1개, pycache 억제다. 기본 source review도 최대2 snapshot/실패 뒤 B 생략/단일 cleanup을 확인했다.

**이13개는 runtime unit/WinAPI/G1 PASS가 아니다.** 실제 ctypes ABI 평가, native 반환, 권한, Job 생성/조회/close, 파일 예산·정리·receipt 실패 경로와 Python import의 실제 현상은 NOT_TESTED다. --help/default entry도 실행하지 않았다. 새 합성48 검증을 반복하지 않았고 javac/Jupiter17개는 계속 미검증이다. 과거 run75af3d FAIL 및 run2ea66a 합성48 원장의 SHA는 그대로 보존했다. 최종 문서/evidence commit은 위 코드 commit 뒤 docs-only다.

## 별도 승인 이후의 명령 템플릿 — 이번 실행 금지

실행 승인 전 controller가 remote/clean source/충돌/자원·로컬 parent·Python 이미지 hash를 읽기 전용으로 고정해야 한다. 아래 flags는 외부 사용자 승인을 대신하지 않는다. 예상 build/hash를 현재 값에 자동 맞추거나 source를 다른 revision으로 추측하지 않는다.

```powershell
# 리뷰 및 G1 실제 실행 별도 승인 후에만 사용. 모든 placeholder는 사전 고정값이다.
python -B scripts/g1_empty_job.py --execute-g1 --accept-cooperative-timeout-risk `
  --parent <canonical-owned-local-parent> --run-id <new-32hex-id> `
  --source-commit <clean-approved-40hex-commit> --expected-windows-build <approved-build> `
  --expected-python-sha256 <approved-python-image-sha256>
```

승인 대상은 G1 단1회뿐이어야 한다. 첫 실패/이상은 그대로 보존하고 자동 반복0, G2/javac/JUnit 연결0이다. 실제 G1 성공 후에도 별도 리뷰·승인 없이 다음 단계로 넘어가지 않는다.

변경은 신규 TEST 도구2개/정적 원장/문서·README뿐이다. 기존 runner/helper·제품 Worker/SourceSession/SourceView/SourceCapability/보호 opener/Path·SHA·ACK·fencing/Gradle deps/DB/API/config·모든 과거 raw는 변경하지 않았다. A full SHA/B 비권고/C1 HOLD/D2 미착수, #157/#159 OPEN 및 기존 Draft #205 리뷰 대기를 유지한다.
