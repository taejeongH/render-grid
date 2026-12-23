# PostgreSQL 통합 테스트 실행과 증거 분리

## 실행 단위

같은 작업 트리에서 Gradle 실행이 겹치지 않도록 한다. 실행기는 매번 새 실행 ID로 빈 디렉터리를 생성한다. 이미 있는 디렉터리라면 중단한다. 이 경로를 `TEST_RUN_ROOT`로 사용하고 `TEST_PUT_EVIDENCE`는 그 아래 `observed.json`으로 지정한다. 외부 Job ID와 로컬 실행 ID의 대응을 실행 기록에 남긴다.

| 전체 실행의 파일 | 작성 주체 |
| --- | --- |
| `observed.json` | ResultTransferPutIntegrationTest |
| `multipart-observed.json` | MultipartRoundToctouIntegrationTest |
| `deletion-observed.json` | JobDeletionIntegrationTest |

모든 파일은 최초 생성만 허용한다. 단독 실행기 `verify_multipart_round_toctou.py`는 `TEST_ROUND_TOCTOU_ONLY=true`를 지정하고 PUT 경로를 상속하지 않는다. 이 경우와 삭제 단독 검증은 기존처럼 각자의 새 실행 디렉터리에 `observed.json`을 쓴다. Reader EXR 검증은 기존 `deletion-observed.json`을 유지한다.

## 일반 통합 검증

일회용 PostgreSQL과 SeaweedFS를 준비한 후 `./gradlew :server:integrationTest`를 실행한다. 기존 일반 테스트의 `--tests` 필터는 유지된다. postgres 태그 중 `io.rendergrid.server.integration.CandidateMultipartAdoptionPostgresTest`만 아래 전용 태스크로 분리한다. 브릿지의 integration 실행은 일반 범위에 해당한다.

## RG159 전용 검증

일반 실행과 별개의 환경에서 `./gradlew :server:rg159PostgresTest`를 실행한다. 이 클래스나 메서드를 지정하는 경우에도 전용 태스크에 `--tests`를 붙인다. 전체 4개 시나리오에는 마지막 롤백 검증의 트리거 DDL 권한도 필요하다. 전용 태스크는 필터와 관계없이 아래 두 승인을 모두 요구한다.

1. 승인 담당자가 발급한 새 `RG159_PG_RUN_ID`와 그 실행에 대한 `RG159_PG_EXECUTION_APPROVAL`, 별도 `RG159_PG_DDL_APPROVAL`을 확인한다. 두 승인 중 하나라도 없으면 DB 연결 전에 BLOCKED로 중단한다. 실행 ID를 승인값으로 임의 복사하거나 지난 승인을 재사용하지 않는다.
2. `RG159_PG_PROFILE`은 `rg159-pg-adoption-test`를 사용한다. 담당자가 준비한 루프백 전용 PostgreSQL의 DB, 스키마, 비관리자 소유자는 모두 `rg159_test_<실행 ID>`여야 한다. `RG159_PG_DATABASE`, `RG159_PG_SCHEMA`, `RG159_PG_USER`, `RG159_PG_PORT`, `RG159_PG_PASSWORD`와 같은 대상의 `TEST_DB_URL`, `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`를 비공개로 주입한다. Spring 설정을 외부에서 주입하지 않는다.
3. `RG159_PG_ROOT`는 미리 만든 빈 `server/build/verification/rg159-pg-<실행 ID>`의 실제 절대 경로다. 기존 테스트가 연결 후 스키마 소유권과 전용 표식, V21 제약조건과 빈 업무 테이블을 검사한다. 검증 후 전용 데이터와 DDL 증거는 기존 계약에 따라 보존한다.

## 전체 판정과 집계

RG159 전체 통과는 같은 전용 실행에서 DB1부터 DB4까지 네 시나리오를 각각 실제로 실행해 모두 통과하고 XML의 실패, 오류, 건너뜀이 모두 0건일 때만 인정한다. 일부 시나리오만 선택한 필터 실행이나 `--test-dry-run` 결과는 전체 통과 근거로 인정하지 않는다.

같은 소스에서 두 태스크를 순차적으로 각자의 DB와 승인 범위에서 실행하고 각각의 XML과 실행 ID를 대조한다. 일반 실행 성공만으로 전체 통과를 선언하지 않는다. 승인이 없으면 RG159와 전체 판정은 BLOCKED다. 두 태스크 모두 `--test-dry-run`으로 DB 없이 발견 범위를 확인할 수 있다. 이때 생성된 skipped XML은 실검증 결과와 분리한다.

Gradle의 XML, HTML 및 바이너리 결과 디렉터리를 실행별로 분리하거나 다음 실행 전에 원본을 보관한다. 각 XML의 통과 수는 tests에서 failures, errors, skipped를 빼서 계산한다. 콘솔 집계는 별도 보관한다. Gradle 9.8.2에서 환경 조건으로 비활성화된 매개변수 테스트는 콘솔 집계에서 빠지고 XML에는 메서드 단위의 skipped로 남을 수 있다. 예를 들어 `TEST_READER_EXR`이 없을 때 `realReaderExrPinnedPreview(String)`이 이에 해당한다.
