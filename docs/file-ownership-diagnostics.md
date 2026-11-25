# 파일 소유권 읽기 전용 진단 (#133)

## 목적과 안전 경계

이 문서는 DB에 없는 파일을 삭제 대상으로 정하는 정책이 아니다. 현재 파일 목록과
별도로 수집한 소유권 기록을 대조해 **보존해야 하는 근거와 모르는 부분**을 표시한다.
진단기에는 자동 삭제, 격리 rename, 보관 기간, 프로세스 확인·종료, DB 연결·수정을 넣지 않는다.
기존 Job/Project 삭제 작업자 및 #93 결과 복구 절차를 호출하거나 재구현하지 않는다.

1차 도구는 운영 서버에 연결하지 않는 Python 표준 라이브러리 스크립트다. 저장 루트는
호출자가 명시하고, DB/Worker 기록의 최소 projection은 별도 JSON으로 입력한다.
DB와 파일 시스템의 원자적 스냅샷이나 현재 활성 상태를 확보하는 도구가 아니다.
기록에 없거나 근거가 충돌하면 UNKNOWN이며, 어떤 분류도 삭제·재제출·실행 권한을 뜻하지 않는다.
1차에서는 실제 시스템을 실행하지 않았다. 후속 승인 검증은 새 disposable PostgreSQL과
제품 메서드를 호출하는 전용 자식 JVM에 한정한다. 운영 DB·기존 파일·Worker/Blender는 사용하지 않는다.

## 파일 종류별 근거

기준 소스는 main `df68e9c`이며 아래 메서드의 저장 규칙을 사용한다.

| 파일 종류 | 기존 소유권 근거 | 이 도구의 판단과 한계 |
| --- | --- | --- |
| Project ZIP·해제본 | `ProjectStorage.storeProject`: `<UUID>/archive.zip`, `<UUID>/files`; `Project.archivePath` | Project 기록의 archive와 files 하위는 REFERENCED. UUID 디렉터리가 있다는 사실만으로 업로드 완료를 추정하지 않는다. |
| Project 업로드 중·실패 잔여 | 파일 보관 후 `ProjectService.uploadProject`가 별도 DB 트랜잭션으로 등록 | DB에 없는 ZIP/해제본은 UNKNOWN. 업로드 진행 관측이 명시적으로 제공됐으면 관측 시점의 보호 근거만 표시한다. |
| metadata 임시 공간 | `BlenderMetadataAnalyzer.analyze`: `metadata-*` 안 analyze.py/result.json/process.log | `project_analysis_use`는 Project/PID/phase를 기록하지만 workspace 경로는 없다. 사용 기록만으로 특정 디렉터리를 연결하지 않고 UNKNOWN. |
| 업로드 staging | `OutputStorage.stage`: `attempt-results/staging/upload-*.tmp` | Attempt 식별자가 없다. 활성 업로드와 crash 잔여를 이름·mtime으로 구별할 수 없으므로 UNKNOWN. |
| Attempt 전용 파일·로그 | `OutputStorage.relativePath/attemptCleanupPaths`; `TaskAttempt.id/status` | 해당 Attempt 기록이 있으면 ACTIVE_OR_RECOVERY_PENDING. 실제 활성 여부나 candidate 채택 가능 여부는 평가하지 않는다. 만료 이력도 보존 근거다. |
| 확정 원본 | `RenderOutput.storagePath` | 정확한 파일은 REFERENCED. 파일 크기·내용·해시·다운로드 가능 여부를 검증하지 않는다. |
| Worker 결과·저널 | `ResultJournal.directory/entries`, `SubmissionRecovery.recover/submit` | `result-recovery/<directoryName>`에 최소 저널 projection이 있으면 상태별 보존 근거. PENDING도 내용 검증이나 서버 채택 승인은 아니다. |
| 기존 삭제 목록 | `job_deletion_file`, `project_deletion_file`의 storage_kind/relative_path | CLEANUP_PENDING은 기존 재시도 목록에 있다는 뜻뿐이다. 도구가 삭제하거나 재시도하지 않는다. 일반 참조와 충돌하면 UNKNOWN. |
| 그 외·불완전 기록 | 위 규칙으로 연결할 근거 없음 | UNKNOWN. 별도 조사할 경로이며 처분 가능한 orphan으로 확정하지 않는다. |

Worker `RECEIVED_LOCAL`, `ACK_CONFIRMED`, `ABANDONED_BEFORE_LAUNCH`, `PREPARING`,
`RENDERING`, `PENDING`은 ACTIVE_OR_RECOVERY_PENDING으로, `STOPPED`,
`STOP_CONFIRMED`, `HELD_TARGET_REMOVED`는 RETAINED_JOURNAL로 구분한다.
기동 전 보관 기록과 실제 렌더 결과를 혼동하지 않으며 어느 기록도 이 도구가 삭제하지 않는다.

## 예외와 프로세스 종료는 다르다

| 경계 | 현재 예외 처리 | process crash에서 남을 수 있는 것 | 1차 검증 방법 |
| --- | --- | --- | --- |
| Project 파일 저장 후 DB 등록 전 | `ProjectService`가 요청 디렉터리 보상 정리를 시도 | DB에 없는 ZIP·해제본 | 임시 디렉터리에 해당 상태를 구성한다. 실제 종료를 재현한 것으로 기록하지 않는다. |
| staging 수신 중 | `OutputStorage.stage/discard`가 요청 임시파일 정리 | 소유 Attempt를 알 수 없는 staging | 부분 파일을 구성하고 UNKNOWN을 확인한다. |
| 분석 임시 공간 생성 후 | `Workspace.close`가 임시 공간을 정리 | 분석 script/log/result | 사용 기록만으로 workspace를 추정하지 않는지 확인한다. |
| Attempt 파일 설치 후 complete/adopt 실패 | 파일을 남겨 재시도·#93 심사 가능 | RenderOutput 없는 Attempt 파일 | 만료/실패 이력을 포함해 복구 보존 근거를 확인한다. |
| Job 삭제 DB 커밋 후 파일 정리 실패 | 영속 목록으로 재시도, 일부 삭제도 멱등 처리 | 승인된 정리 대기 파일 | 기존 목록을 입력해 분류만 한다. 기존 삭제 통합 테스트를 새로 구현하지 않는다. |
| Project 정리 중 | 종료 확인과 영속 정리 이후 최종 Project 행 제거 | DELETING과 목록·일부 파일 | 충돌·불완전 관측을 UNKNOWN으로 남긴다. |

Project 업로드의 커밋 결과 불확실성과 보상 삭제의 안전성은 미재현이다.
이번 도구는 실제 DB commit/rollback이나 JVM 종료를 주입하지 않으므로 데이터 유실 버그가
확인됐다고 주장하지 않는다. 전원 장애·저장 장치 장애·재시작 후 복구 E2E도 미검증이다.

## 입력과 실행

`scripts/diagnose_file_ownership.py --snapshot <JSON> --project-root <절대경로>`처럼
한 개 이상의 루트를 명시한다. 선택 인자는 `--output-root`, `--analysis-root`,
`--worker-root`다. Worker 루트는 workDirectory이며 result-recovery 자체가 아니다.
루트는 서로 겹칠 수 없고 루트/상위 경로의 symlink·Windows reparse point는 거부한다.
루트가 없거나 잘못된 스냅샷이면 기본 경로로 대체하지 않고 실패한다.

스냅샷 형식(version 1)은 아래 최소 필드만 받는다. 표에 없는 필드는 거부한다.
진단기는 DB export나 실제 ResultJournal 읽기를 하지 않는다. 후속 수집기는 아래의
전용 disposable DB/표식된 새 복제본만 지원한다. 비밀값이 든 저널 원문,
API 토큰, 복구 비밀값을 진단기에 입력하거나 Git에 커밋하지 않는다.

| 최상위 필드 | 내용 |
| --- | --- |
| `version` | 정수 1 |
| `capture_started_at`, `capture_finished_at` | timezone을 포함한 ISO 8601. 수집 구간이며 원자성을 보장하지 않는다. |
| `projects` | `{id, archive_path}`. archive_path는 저장소 기준 `<UUID>/archive.zip`. |
| `render_outputs` | `{id, attempt_id, storage_path}`. DB에 저장된 원본 상대 경로. |
| `task_attempts` | `{id, status}`. 현재/과거 이력을 구분해 빠뜨리지 않는다. |
| `job_deletion_file`, `project_deletion_file` | `{storage_kind, relative_path}`. 기존 목록의 projection. storage_kind는 PROJECT/OUTPUT. |
| `project_analysis_use` | `{id, project_id, phase}`. 경로를 유추하지 않는다는 한계를 함께 출력한다. |
| `worker_journals` | `{directory_name, attempt_id, worker_id, phase}`. 각각 기존 directoryName/task.attemptId/workerId/phase의 projection. |
| `observed_uses` | `{storage_kind, relative_path, path_kind, use_kind}`. 따로 관측된 경로만 입력. path_kind는 FILE/DIRECTORY, use_kind는 PROJECT_UPLOAD/UPLOAD/ANALYSIS. |

배열은 생략할 수 있으나 누락한 종류가 출력에 표시된다. 빈 배열도 수집의 완전성을
증명하지 않는다. `observed_uses`는 DB에 이미 존재하는 테이블이 아니며 수집자가
실제로 알고 있는 관측만 전달하는 입력이다. 관측 근거가 없으면 생략한다.

출력은 stdout JSON이며 절대 저장 루트나 입력 JSON 원문을 복사하지 않는다.
파일 본문·이미지 해시·submission.json 비밀값을 읽지 않는다. 존재하는 파일/디렉터리의
상대 경로·종류·크기와 입력된 참조 근거를 표시한다. 누락된 참조 파일의 존재 보장,
해시 검증, 복구 프로토콜 판정은 이번 도구의 책임이 아니다.

## 스캔 안전성과 자원 제한

- 스냅샷은 4MiB 이하만 읽고 각 항목의 경로·식별자·상태를 검증한다.
- 상대 경로의 절대 경로, `..`, `.`, 역슬래시, 드라이브/UNC 구문은 거부한다.
- 파일 본문은 열지 않고 메타데이터만 읽는다. 트리 안 symlink/reparse point는 따라가지 않고 UNKNOWN으로 표시한다.
- 기본 관찰 상한은 전체 10,000개 항목, 깊이 32다. 초과·접근 오류는 불완전 결과임을 표시한다. 제품 업로드 제한이 아니다.
- 스캔 전후 inode/크기/mtime과 경로의 링크 여부를 비교해 감지된 변경은 UNKNOWN으로 낮춘다.
- 이 비교는 DB 수집과 파일 관찰을 원자화하지 않으며 모든 동시 변경을 탐지하지도 않는다.
  루트는 운영자가 통제하고 작성자를 멈춘 오프라인 복제본/임시 fixture를 사용한다.
  적대적인 경로 교체에 대한 OS 수준 격리나 라이브 저장소의 일관성 보장을 제공하지 않는다.
- 결과에 `deletion_authorized: false`를 고정한다. UNKNOWN, CLEANUP_PENDING을 포함해 어느 결과도 삭제 입력으로 사용하지 않는다.

## 검증 범위

표준 unittest와 임시 디렉터리로 소유권 분류, 미추적 잔여, 비밀값 배제,
경로 탈출·링크·관찰 변경·입력 오류·스캔 상한을 검사한다. 테스트 fixture에서
정상 사용/복구 보관 파일의 오탐 여부를 확인하며 운영 전체에 대한 오탐 0건을 주장하지 않는다.
1차 당시 실제 DB export·프로세스 종료는 미검증이었다. 후속 승인의 제한적 검증은 아래에
별도로 기록한다. 전체 서버/Worker/Blender, #128 E2E 및 #134 대용량 측정은 수행하지 않는다.

### 1차 실행 결과 (2026-11-25)

- `python -B -m unittest discover -s scripts -p test_diagnose_file_ownership.py -q`:
  31건 중 29 PASS, 2 SKIP. Windows symlink 생성 권한이 없어 실제 링크 2건은 미검증이다.
  Windows reparse 판별은 대역으로 별도 검증했다. 정상 참조·복구 보관 fixture가 미참조로
  분류되는 오탐은 해당 구성 표본에서 없었다. UNKNOWN은 처분 가능 판정이 아니다.
- Python 파일 2개의 `compile(..., 'exec')` 구문 검사 통과. bytecode 파일은 쓰지 않았다.
- `gradlew --offline --no-daemon --max-workers=1 :server:classes :worker:classes :server:test`
  에 `--tests '*JobDeletionStorageTest' --tests '*ProjectStorageTest' --tests '*OutputValidatorTest'`
  를 지정했다. 컴파일 성공, 기존 34건 중 33 PASS/1 SKIP(Linux 전용 링크 검사).
  이 테스트는 자체 임시 디렉터리만 사용한다. PostgreSQL/Blender 통합 테스트는 실행하지 않았다.
- 도구 개발 중 Windows `DirEntry.stat`의 0 inode/dev와 `Path.lstat`의 실제 식별자를
  비교하면 정상 파일도 변경으로 오인하는 문제를 발견했다. 최초 관찰도 lstat로 통일하고
  대역 회귀 테스트를 추가했다. 운영 서버 결함을 발견했다는 의미는 아니다.
- Project/staging/분석 잔여는 임시 파일 상태를 구성해 분류만 검사했다.
  실제 프로세스 종료·재시작·DB commit 실패를 재현하지 않았고 운영 데이터 유실도 확인하지 않았다.

## 후속: 최소 projection 수집

`scripts/export_file_ownership.py --run-id <32자리 hex> --disposable-db`는
`rendergrid-issue133-<run>` 컨테이너의 ID, 실행 상태, issue/run/disposable 라벨과
tmpfs 외 마운트가 없음을 먼저 검사한다. 일반 DB URL·사용자 비밀번호·임의 컨테이너 이름은
받지 않는다. Docker 관리자가 표식을 위조하는 상황을 방어하는 보안 경계는 아니다.

확인한 컨테이너 ID로만 psql을 실행하고 `rendergrid_issue133_<run>` DB의 public 스키마를
`REPEATABLE READ READ ONLY` 한 트랜잭션으로 조회한다. 반환된 read_only=on도 확인한다.
Project/RenderOutput/TaskAttempt/두 정리 목록/분석 사용 기록의 위 projection만 SELECT하며
PID·비밀값·전체 행·DB 덤프는 출력하지 않는다. statement timeout 5초/lock timeout 1초,
목록별 1,000건·경로 4KiB·JSON 4MiB 상한을 넘거나 스키마가 빠지면 전체 export를 거부한다.
이는 제품 저장량 제한이 아니라 이 소형 진단 수집기의 범위다.

별도 `--worker-root <절대경로>`는 `.issue133-offline.json`에
`{"issue":133,"run_id":"<동일 run>","offline_copy":true}` 표식이 있는 새 복제본만 읽는다.
루트/부모/저널의 링크·reparse point, 큰 JSON(64KiB 초과), 디렉터리/Attempt 불일치를 거부하고
원문은 출력하지 않는다. 이 표식을 수집기가 자동으로 만들지는 않는다. 기존 운영 저널에
표식을 붙여 실행하지 않는다. 이번 실제 수집 입력은 전용으로 새로 만든 native-format fixture다.

수집 출력은 `{source, complete, snapshot, warnings/issues}` 봉투다. 진단기 입력은 그 안의
`snapshot`이며, 수집자는 `complete`와 경고도 함께 보존·검토해야 한다. 두 출력 봉투를
진단기의 원자적 스냅샷으로 해석하거나 누락된 행을 부재 증거로 쓰지 않는다.
DB 내부의 일관된 읽기도 Worker/파일 시스템 관찰까지 원자화하지 않는다. 실시간 업로드와
metadata workspace 식별 훅은 추가하지 않았으므로 연결 근거가 없으면 계속 UNKNOWN이다.

## 후속: 실제 경계 검증 결과 (2026-11-25)

근거는 [허용 정보 evidence JSON](verification/file-ownership-133-evidence.json)이다.
기존 컨테이너·볼륨·DB·원본 경로는 사용하지 않았다. 로컬 postgres:17-alpine 이미지를 재사용하고
새 UUID 컨테이너/DB, loopback 전용 포트, tmpfs 128MiB, DB 512MiB/0.5CPU, JVM -Xmx256m을
사용했다. 자식 JVM은 순차로 세 경계에서 각 한 번만 종료했다. 전체 20.171초, 새 파일 89,462B로
10분/16MiB 예산 이내였다. 전용 컨테이너 제거와 포트 해제를 확인했다.

| 검사 | 실제 실행한 것 | 결과와 해석 |
| --- | --- | --- |
| Project 저장 후 등록 전 | 실제 ProjectService/ProjectStorage를 호출하고 TransactionManager 진입 대역에서 자신이 만든 JVM 종료 | ZIP 196B·blend 51B 잔류, DB 미등록, UNKNOWN. HTTP 업로드/JPA 네트워크 장애 검증은 아니다. |
| 수신 중 staging | 실제 OutputStorage.stage의 InputStream 대역에서 1바이트 이후 자신의 JVM 종료 | 1바이트 staging 잔류, UNKNOWN. 네트워크 전송 중단과 같은 실행이라고 주장하지 않는다. |
| metadata 임시 공간 후 | 실제 Analyzer/ProjectAnalysisUseService, 전용 DB의 LAUNCHING 기록 직후 JDBC 호출 대역에서 JVM 종료 | analyze.py 36B와 PID 없는 사용 기록 1건 잔류, UNKNOWN. Blender는 기동하지 않았다. |
| DB·파일 projection | 전용 DB에 EXPIRED Attempt, RenderOutput, 기존 정리 목록을 seed하고 별도 소형 파일과 대조 | 각각 ACTIVE_OR_RECOVERY_PENDING/REFERENCED/CLEANUP_PENDING. 실제 candidate/adopt 가능성 검증은 아니다. |
| Worker 최소 projection | 새 PENDING 저널 모양의 fixture를 수집 | 비밀값·절대 경로 없이 보존 근거 표시. 실제 Worker 재시작/렌더 복구는 아니다. |
| 기존 삭제 재시도 | 새 전용 DB의 임의 스키마에서 기존 PostgreSQL 통합 테스트 3건만 재사용 | 모두 PASS. 파일 실패 후 재시작 재시도, cleanup 목록 commit 실패, 동시 반복 삭제를 확인했다. |
| commit 결과 불확실성 | 실제 DB commit이 성공한 직후 TransactionManager 대역이 예외를 던짐 | **모의 경계 FAIL**: DB Project 1행이 남지만 ProjectService 보상 삭제로 archive는 없어졌다. 표준 트랜잭션 매니저/JDBC가 네트워크 장애에서 같은 예외를 낸다는 증명은 아니다. |

위 FAIL은 새 버그 검토 과제로 제안하며 운영 구현을 수정하지 않았다. 실제 네트워크 commit
응답 유실·실제 JPA 매니저의 예외 종류·전원 장애는 NOT TESTED다. Project 보상 삭제의
범위를 어떻게 제한할지는 별도 결정·재현이 필요하다. 사용자 데이터 유실이 관찰된 것은 아니다.

PostgreSQL 회귀는 `JobDeletionIntegrationTest`의
`fileFailurePersistsCleanupAcrossRestartAndRetry`,
`cleanupDatabaseFailureKeepsListAndRetryAcceptsAlreadyDeletedFiles`,
`concurrentRepeatedDeletesAreSuccessful`만 선택했다. 기존 정리 작업자를 다시 만들지 않았다.

### 실행 도구와 최종 코드의 구분

실행 종료 직후·후속 수정 전에 수집한 네 소스의 SHA-256을 evidence에 보존했다. 실행 전
자동 기록값이라고 주장하지 않는다. 이후 재사용 하네스에서 Gradle 호출을 분리했다.
Gradle이 만드는 별도 JVM 계층까지 큰 종료 관리 프레임워크를 추가하지 않기 위해서다.
Worker 수집 경고 및 하네스의 실패 회수/불완전 projection 검사를 추가한 최종 코드는
단위·구문 검사만 했으며 실제 종료 실험을 다시 실행하지 않았다.
Java probe의 Function 타입을 import로 정리한 뒤 컴파일만 다시 확인했다.

최종 `scripts/verify_file_ownership_boundaries.py`는 사전에 준비한 test runtime classpath를
입력받아 DB와 직접 소유한 probe만 관리한다. 기존 Gradle 통합 회귀는 별도 명령이다.
운영 실행용 CLI가 아니며 실제 재실행은 전용 자원·예산을 다시 확인하고 승인받아야 한다.

최종 Python 단위 검사는 `python -B -m unittest discover -s scripts -p '*file_ownership*.py' -q`로
44건 중 42 PASS/2 SKIP이며, 소유 컨테이너 생성 타임아웃 회수·기존 이름 충돌·ID 불일치
대역도 포함한다. Python 6파일 구문 검사도 통과했다. 기존 링크 SKIP을 해소했다고 주장하지 않는다.

probe classpath 준비에는 제품 Gradle 설정을 바꾸지 않고 임시 init script를 사용했다.
`gradle.projectsEvaluated { rootProject.tasks.register('issue133Classpath') { doLast {
new File(System.getenv('ISSUE133_CLASSPATH_FILE')).text = rootProject.project(':server').sourceSets.test.runtimeClasspath.asPath
} } }`를 새 검증 디렉터리의 init script에 두고, `ISSUE133_CLASSPATH_FILE`을 새 로컬 산출물로
지정한 뒤 `gradlew --offline --no-daemon --max-workers=1 -I <init> :server:testClasses issue133Classpath`를
실행한다. 이 classpath 산출물과 자격증명 환경변수·원본 로그는 Git 증거에 넣지 않는다.
