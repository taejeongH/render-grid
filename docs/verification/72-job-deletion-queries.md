# Job 삭제 조회와 Lock 재사용 검증 (#72)

## 변경 범위와 이유

단건 Job 삭제는 Project ID만 먼저 읽고 기존 Project → Job 순서로 Lock을 확보한다. Lock 전에 Job 전체 컬럼을 읽지 않으며, Job이 먼저 삭제됐다면 기존처럼 파일 정리 목록 처리로 이어간다.

Project 일괄 삭제는 모든 Job을 ID 순서로 먼저 Lock하고 전체 종료 상태와 미확인 중단을 검사한다. 이때 이미 확보한 Job 객체를 삭제 본문에 전달한다. 각 Job마다 같은 Project와 Job에 Lock을 다시 요청하던 SELECT만 제거했다. 삭제 직전 JDBC 상태·중단 재검사는 유지한다.

공통 삭제 본문을 일괄적으로 projectId projection으로 바꾸지 않았다. 실제 PostgreSQL에서 같은 트랜잭션에 이미 관리 중인 Job의 `findById`는 SQL 없이 반환되지만 `findProjectId`는 SELECT를 실행했다. 일괄 경로까지 projection을 사용하면 불필요한 조회가 늘 수 있다.

공개 API, 삭제 허용 상태와 오류 코드, Project 독립 보관, 생성·수동 재실행과의 Lock 순서 및 파일 정리 시점은 변경하지 않았다. PULL과 메모리 격리 NONE 기본값도 유지한다.

## 실제 SQL 비교

기준 코드는 main의 `6be04aa15144fc00f1fae437378541f5b1f7f299`다. 운영 소스 변경 전에 테스트 전용 JDBC 실행 기록으로 기준값을 수집하고 동일한 입력으로 변경 후 비교했다. 기록은 `PreparedStatement`의 실제 execute 호출만 수집하며 SQL 파라미터와 인증 정보는 기록하지 않는다. 테스트의 사후 검증 SELECT와 트랜잭션 제어 호출은 집계에서 제외한다.

| 입력 및 관측 | 변경 전 | 변경 후 | 해석 |
|---|---:|---:|---|
| Task·Attempt가 없는 종료 Job 1개의 단건 삭제 | 14회 | 14회 | 왕복 횟수는 동일하다. 첫 SELECT의 조회 컬럼만 Job 전체에서 project_id로 줄었다. |
| 같은 Project의 종료 Job 3개 DB 정리 | 44회 | 38회 | 반복 Project Lock 조회 3회와 Job Lock 조회 3회를 제거했다. |
| 일괄 경로의 Project Lock SELECT | 4회 | 1회 | 선행 Project Lock을 트랜잭션 종료까지 유지한다. |
| 일괄 경로의 Job Lock SELECT | 6회 | 3회 | 모든 Job의 선행 Lock을 그대로 유지한다. |
| 같은 트랜잭션에서 관리 중인 Job의 findById | 0회 | 0회 | JPA 1차 캐시에서 같은 객체를 반환했다. |
| 같은 상태에서 findProjectId projection | 1회 | 1회 | projection은 1차 캐시 조회로 대체되지 않았다. |

단건 집계는 DB 삭제와 이후 빈 파일 목록 정리를 포함한다. 일괄 집계는 선행 Project Lock부터 `prepareProjectDeletion` 반환까지이며 실제 Project 삭제의 원본 파일 정리 단계는 포함하지 않는다. 두 경로의 숫자를 서로 직접 비교하면 안 된다.

이 표는 작은 고정 fixture의 SQL 실행 수다. Task 수, Attempt 수와 파일 수에 따라 전체 실행 수는 달라진다. 응답 시간이나 처리량을 측정하지 않았으므로 SQL 감소를 같은 비율의 성능 개선으로 해석하지 않는다.

## Lock과 JPA 상태 검증

- 일괄 그래프 삭제 이전에 모든 Job Lock이 확보되는지 실제 SQL 순서로 검사했다. 이후 중복 Lock SELECT가 발생하지 않는지도 검사했다.
- 관리된 Job 객체는 FAILED지만 같은 트랜잭션의 DB 상태가 RUNNING인 상황을 만들었다. JDBC 재검사를 통해 삭제 준비가 거부됐다. JPA 객체의 상태로 최신 상태 검사를 대체하지 않았다.
- 뒤쪽 Job이 RUNNING인 경우 앞 Job도 삭제되지 않으며 파일 정리 목록도 생기지 않았다.
- 기존 PostgreSQL 회귀에서 단건 동시 삭제, 생성과 삭제, 수동 재실행과 삭제, Project 삭제 및 분석 사용 중 삭제를 검증했다.
- 기존 일괄 생성 회귀에서 Project 삭제와 생성의 직렬화 및 메타데이터 성공 결과 교체 경합을 검증했다.

## DB Cascade 검토

V1의 Job → Task → TaskAttempt와 RenderOutput FK에는 ON DELETE CASCADE가 없다. Task의 `(id, current_attempt_id)`는 TaskAttempt의 `(task_id, id)`를 참조하므로 순환 참조가 있다. RenderOutput도 Task와 해당 Task의 Attempt 양쪽을 참조한다.

현재 삭제는 RenderOutput 삭제 → Task의 current_attempt_id 해제 → 전체 Attempt 삭제 → Task 삭제 → Job 삭제의 5개 SQL을 사용한다. 이 전에 실패·취소 Attempt를 포함한 전체 이력에서 결과·로그·임시 파일 경로를 정리 목록에 보존한다.

DB Cascade 도입은 기술적으로 검토할 수 있지만, FK 변경만으로 파일 정리 목록 선기록이나 종료·중단 확인을 대신할 수 없다. 현재 병목이라는 근거도 확보하지 않았다. 이번에는 기존 명시적 SQL을 유지하고 migration이나 Cascade를 추가하지 않았다. JPA Cascade와 DB FK Cascade는 별개이며 현재 엔티티는 ID 참조를 사용한다.

V5/V12의 job_deletion_file과 project_deletion_file은 삭제된 그래프와 독립적인 재시도 목록이므로 Job/Project FK가 없다. 이 목록을 자동 연쇄 삭제하면 DB 커밋 후 파일 삭제 실패를 복구할 수 없다. 분석 원본 사용 기록의 Project FK와 마지막 성공 메타데이터도 현재 삭제 계약에 따라 보존·정리한다.

## 검증 결과

| 검증 | 결과 |
|---|---|
| 변경 전 SQL·캐시 기준값 테스트 | PostgreSQL 4개 통과 |
| 최종 SQL·캐시·상태·보존 테스트 | PostgreSQL 6개 통과 |
| 기존 JobDeletionIntegrationTest | 21개 통과 |
| 기존 ProjectLifecycleIntegrationTest | 13개 통과 |
| 기존 BatchJobIntegrationTest | 8개 통과 |
| 삭제 관련 단위 테스트 | 7개 통과, Windows 링크 권한 관련 기존 1개 생략 |

지휘자가 최종 변경을 별도로 검토하고 새 PostgreSQL Query 테스트 6개를 독립 재실행했다. 6개 모두 실패·오류·생략 없이 통과했으며 전후 원본 XML의 SQL 수치도 대조했다. 이는 위 테스트와 같은 사례의 재검증이므로 고유 테스트 수에 추가하지 않는다.

기준값 수집 후 추가한 두 테스트는 뒤쪽 활성 Job 때문에 전체 삭제를 보류하는 경우와 단건 삭제 후 저장된 성공 메타데이터·다른 Project의 Job을 보존하는 경우다. 전후 SQL 비교는 공통으로 존재하는 단건·3Job fixture를 사용했다.

파일 정리 실패 뒤 서버 재기동과 반복 DELETE, DB 삭제 실패 시 전체 그래프·정리 목록 롤백, 기존 Worker·공유 Project·다른 결과 파일 보존도 위 기존 회귀에 포함한다. 새 SQL 테스트는 실제 저장된 metadata_analysis.result_json의 보존을 별도로 검사한다. 테스트는 성공했지만 이번 작업에서 실제 Blender 렌더링이나 부하 실험을 수행한 것은 아니다.

검증 환경은 Windows와 Temurin 21, PostgreSQL 18.6이다. 전용 컨테이너 `rendergrid-issue-72-postgres`는 프로젝트 `rendergrid-issue-72`, 127.0.0.1:15472, CPU 1개, 메모리 512MiB와 tmpfs를 사용한다. 다른 작업의 Blender 예비 측정이 끝난 뒤 실행했다. 개인·개발 DB는 사용하지 않았다.

원본 로그와 JUnit XML, 전후 SQL은 Git 제외 경로 `data/issue72/`에 보존한다. 실행 명령은 `:server:test --tests '*JobDeletion*Test'`, `:server:integrationTest`의 위 4개 클래스 필터다. 전체 저장소 회귀나 성능 측정을 실행했다고 주장하지 않는다.

## 남은 한계

- 대량 Project 삭제의 트랜잭션 크기와 모든 Job Lock 유지 시간은 기존과 같다. 배치 분할이나 삭제 정책을 새로 도입하지 않았다.
- 파일 I/O와 상태 검사 SQL 비용은 그대로다. DB Cascade의 성능 우위는 측정하지 않았다.
- 종료 미확인 Worker·분석 프로세스와 영구 실패 파일의 강제 정리는 기존 미확정 정책을 유지한다.
