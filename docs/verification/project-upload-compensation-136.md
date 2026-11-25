# Project 업로드 보상 삭제 경계 검증 (#136)

## 문제와 실제 호출 경계

기준 main은 `9b41ca4`다. #135의 기존 모의 커밋 반례와 파일 소유권 도구·증거는 수정하지 않았다.

1. `ProjectController.uploadProject` → `ProjectService.uploadProject`는 트랜잭션 프록시를 거치지 않는다. 실제 Spring 빈에서도 서비스가 비프록시임을 확인했다.
2. `ProjectStorage.storeProject`가 요청 UUID 디렉터리에 ZIP과 해제본을 보관한다.
3. 서비스의 명시적 TransactionTemplate이 트랜잭션을 시작하고 실제 JpaRepository 프록시의 saveAndFlush가 참여한다.
4. 표준 JpaTransactionManager는 DB 커밋 후 afterCommit, afterCompletion을 수행한다. afterCommit callback 예외는 호출자에게 전달될 수 있고 DB는 이미 커밋된 상태다.
5. 기존 서비스는 execute 호출과 응답 매핑 전체를 catch하여 예외가 나면 파일을 삭제했다. 따라서 단순히 예외가 있다는 사실만으로 DB rollback을 판단하면 안 된다.

설치된 Spring 7.0.10 source jar의 AbstractPlatformTransactionManager.processCommit과
TransactionTemplate을 확인했다. 표준 Spring 흐름에서 afterCommit 예외 전달과 COMMITTED
afterCompletion은 양립한다. 실제 PostgreSQL 검증은 매니저를 대역으로 바꾸지 않았다.
테스트 전용 Repository advice가 callback을 등록했으며, 이 callback이 원래 제품에 존재한다는 주장은 아니다.

## 대안과 선택

| 대안 | 장점 | 미선택 사유 또는 적용 |
| --- | --- | --- |
| A. 보상 범위를 등록 callback 실패와 rollback 확인으로 제한 | 기존 트랜잭션·저장 구조를 유지하고 DB가 참조할 수 있는 파일을 즉시 지우지 않음 | 채택. 응답 매핑도 DB try/catch 밖으로 이동 |
| B. 예외 후 DB를 조회해 부재면 삭제 | 일부 정상 상황에서 잔여물을 줄일 수 있음 | 조회 불가·동시 실행·불명확한 커밋에서 부재를 안전하게 증명하지 못함. 삭제 판단에 사용하지 않음 |
| C. 영속 업로드 상태/staging 소유권 도입 | 후속 조정과 crash 탐지를 정교하게 할 수 있음 | 신규 상태·스캐너·정리 정책으로 범위가 커짐. 이번 수정에 필요하지 않음 |

실제 제품 변경은 ProjectService의 보상 범위뿐이다. 등록 callback 내부 실패를 기록하고
afterCompletion에서 rollback을 확인한 경우만 기존 discardProject를 호출한다.
커밋 단계에 들어간 뒤 예외는 이후 rollback 신호만으로도 삭제하지 않는다.
DB 진입 실패나 synchronization 미제공, rollback 실패와 외부 트랜잭션 참여에서도
확정되지 않은 파일은 보존한다. 이 보수성 때문에 DB에 없는 파일이 남을 수 있다.
그 파일을 처리할 신규 상태·자동 삭제·별도 재조회/재조정 작업은 도입하지 않았다.

실패를 성공 응답으로 바꾸지 않는다. 원래 예외는 그대로 전달하고 기존 정리 오류의 cause/suppressed
계약을 유지한다. 외부에서 큰 트랜잭션으로 감싸면 rollback 완료가 메서드 반환 뒤일 수 있으므로
즉시 보상을 보장하지 않는다. HTTP 업로드 경로에는 그런 외부 트랜잭션이 없다.
Project/Job Lock 순서와 기존 삭제·분석·Job 정책은 변경하지 않았다.

## 수정 전 실패와 단위 검증

원본 소스에서 `preservesFilesWhenSpringAfterCommitCallbackThrows` 한 건을 먼저 실행했다.
Spring AbstractPlatformTransactionManager의 실제 callback 흐름을 사용하고 DB 자원만 대역으로
구현했다. 커밋 자원 대역은 성공했지만 archive 기대 1/실제 0으로 실패했다.
이는 수정 전 **단위 RED**이며 실제 PostgreSQL 네트워크 장애 재현은 아니다.

수정 후 관련 단위는 총 44종이 PASS다: ProjectUploadCompensationTest 11건,
ProjectApiTest 8건, ProjectStorageTest 25건. 처음 42건을 함께 실행한 뒤 원래 #135 경계와
완료 신호 미보고 2건을 추가하여 보상 단위 11건만 다시 실행했다. 불필요한 전체 반복은 하지 않았다.

| 단위 경계 | 최종 확인 |
| --- | --- |
| callback 등록 실패 + rollback 확정 | 요청 파일 정리, 원래 예외/cause 유지 |
| cleanup 실패 대역 | 원래 예외가 주 예외이고 정리 오류가 suppressed에 남음 |
| afterCommit 예외 / 응답 매핑 실패 | 커밋 자원 성공 뒤 원본 보존 |
| #135의 커밋 성공 후 예외 매니저 대역 | 원본 보존. 실제 JDBC 응답 유실과 구분 |
| 커밋 결과 불명 / 커밋 예외 후 rollback 신호 | 원본 보존 |
| rollback 실패·미보고 / DB 트랜잭션 시작 불가 | 원본 보존 |
| 반복 요청 | 서로 다른 원본 디렉터리 생성. 기존 비멱등 의미 유지 |
| ZIP 오류·크기·경로 검증, API 오류 응답 | 기존 검사와 HTTP 상태·오류 코드 유지 |

명령은 `gradlew --offline --no-daemon --max-workers=1 :server:test --tests '*ProjectUploadCompensationTest'
--tests '*ProjectApiTest' --tests '*ProjectStorageTest'`이며 추가 2건 이후에는 첫 클래스만 선택했다.

## 실제 PostgreSQL/Spring/JPA 검증

run `35239595c2514bedb5ac75b4d2a9fb3a`, 새 disposable PostgreSQL 17/UUID DB·임의 스키마와
자체 임시 Project 루트만 사용했다. localhost 미사용 포트, DB 512MiB/0.5CPU/tmpfs128MiB,
테스트 1 worker, 실행 상한 300초로 제한했다. 기존 DB·컨테이너·볼륨·원본 파일은 사용하지 않았다.
SpringBoot는 web NONE이며 Blender/Worker는 기동하지 않았다. 별도 프로세스 종료도 없었다.

`ProjectUploadCommitIntegrationTest` 5건은 **14.078초, 5 PASS/0 SKIP/0 실패**였다.
전용 컨테이너 제거를 확인했다. 테스트가 만든 Project 임시 파일은 소유 범위에서만 정리했다.

| 실제 테스트 | 관측과 검증 |
| --- | --- |
| 표준 JpaTransactionManager의 afterCommit callback 예외 | 원래 JpaRepository 프록시와 매니저 유지. 예외가 호출자에게 전달돼도 DB Project 1행·원본 ZIP 바이트 동등성·상세 조회가 유지됨 |
| 실제 CHECK 제약 실패 | DB 0행, 해당 요청 디렉터리 정리 |
| 성공 업로드의 metadata/Job 접근 | 분석 PENDING 접수, 명시적으로 구성한 성공 metadata로 Job/Task 2개 생성. 실제 Blender 분석은 아님 |
| 동시 재업로드 | 서로 다른 Project ID·ZIP 2개, 바이트 보존 |
| 동시 삭제 접수 | 정리 전 원본 유지, 기존 ProjectDeletionService.progress 이후 DB와 파일 제거 |

명령은 새 전용 DB 환경변수에서 `gradlew --offline --no-daemon --max-workers=1
:server:integrationTest --tests '*ProjectUploadCommitIntegrationTest'`다. 테스트는 DB 이름/주소를
검사해 기본 개발 DB에서 실행되지 않도록 한다. 허용 정보만 보존한
[evidence JSON](project-upload-compensation-136-evidence.json)에 RED/GREEN과 전용 실행 결과를 분리했다.

## 한계

- 실제 JDBC 네트워크 commit 응답 유실, 표준 매니저가 STATUS_UNKNOWN을 보고하는 물리 장애는 NOT TESTED다.
- 단위의 자원/매니저/cleanup 실패 대역을 실제 DB·파일 권한 장애라고 표시하지 않았다.
- afterCommit 통합 테스트는 표준 매니저의 실제 DB 커밋이지만 callback 실패는 테스트에서 명시적으로 등록했다.
- OS/전원 장애, Blender/Worker 복구, 기존 운영 파일과 #128/#132/#134 실험은 실행하지 않았다.
- 보존된 미등록 파일은 자동으로 정리되지 않는다. #133 진단은 조사 근거이며 처분 권한은 아니다.
- 새로운 장애 복구 상태, 자동 정리, DB 참조 삭제, 스케줄링·Lease·재시도 설정 변경은 없다.
