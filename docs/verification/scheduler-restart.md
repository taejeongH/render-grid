# Scheduler 재시작 복구 검증 (#53)

## 검증 구분

`WorkerDetectionIntegrationTest`는 실제 PostgreSQL과 Spring 컨텍스트를 사용한다. 컨텍스트 종료·재생성으로 순회 커서가 없어져도 DB 상태로 복구하는지 검증한다. 이 검증 자체는 OS 프로세스 장애의 증거가 아니다.

`scripts/verify_scheduler_restart.py`는 실행 JAR로 별도 Java 프로세스를 만든다. 서버 프로세스를 강제로 종료하고 같은 DB 스키마와 저장소로 새 프로세스를 실행한다. 기본 Java 명령이 중간 실행기일 수 있으므로 `java.home`에서 실제 JVM을 찾아 직접 실행·종료한다. 무작위 스키마와 임의 로컬 포트를 사용하며 이 도구가 생성한 프로세스만 종료한다. DB는 반드시 별도로 만든 테스트 전용 컨테이너를 지정한다. 기존 개발 DB나 다른 작업의 컨테이너를 재사용하지 않는다.

## 재현

Java, Python 3, Docker와 서버 JAR가 필요하다. Blender는 실행하지 않는다. 최소 프로젝트·Task는 전용 스키마에 SQL로 준비하고 할당·시작·실패·취소·업로드·완료는 HTTP API로 수행한다. Lease와 예약 시각은 SQL로 통제하여 긴 실제 대기와 구분한다.

1. `./gradlew.bat :server:bootJar`로 서버 JAR를 만든다.
2. 테스트 전용 PostgreSQL 컨테이너를 새로 만든다. 예를 들어 `docker run --detach --name rendergrid-restart-test --publish 127.0.0.1::5432 --env POSTGRES_DB=restart_test --env POSTGRES_USER=restart_test --env POSTGRES_PASSWORD=<테스트전용비밀번호> postgres:18.6`을 사용한다. `docker port rendergrid-restart-test`에서 임의 호스트 포트를 확인한다.
3. 다음 명령의 포트와 비밀번호를 전용 컨테이너 설정에 맞춰 실행한다.

```text
python scripts/verify_scheduler_restart.py --jar server/build/libs/server-0.1.0-SNAPSHOT.jar --db-container rendergrid-restart-test --db-url jdbc:postgresql://127.0.0.1:<포트>/restart_test --db-user restart_test --db-password <테스트전용비밀번호> --db-name restart_test --result-directory build/restart-evidence
```

4. `events.json`에서 외부 관측 시각, 프로세스 PID, DB 상태와 결과 해시를 확인한다. `server-1.log`부터 `server-4.log`에는 기동 및 기존 구조화 복구 로그가 남는다. 비밀번호는 증거 파일에 기록하지 않는다. 테스트 실패 시에도 마지막 프로세스는 종료하며 스키마와 저장 파일은 원인 분석을 위해 남긴다.
5. 증거를 보관한 뒤 자신이 생성한 전용 컨테이너만 종료·삭제한다. 도구는 컨테이너 삭제나 다른 저장소 정리를 수행하지 않는다.

PostgreSQL 제어 테스트는 `TEST_DB_URL`, `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`에 전용 DB를 지정하고 `./gradlew.bat :server:integrationTest --tests '*WorkerDetectionIntegrationTest'`로 실행한다. 기본 테스트는 `./gradlew.bat :server:test :worker:test`로 실행한다. 기존 HTTP 테스트의 기본 설정이 개발 서버의 8080과 충돌하면 이 테스트 프로세스에만 `SERVER_PORT=0`을 지정한다.

## 확인하는 흐름

| 상황 | 확인 내용 |
|---|---|
| ASSIGNED·RUNNING에서 서버 종료 | 만료된 현재 Attempt만 EXPIRED, 예산 1회 소비와 재시도 예약 |
| 유효한 Lease로 재접속 | 재시작만으로 회수하지 않으며 같은 Worker의 Heartbeat 갱신·완료 허용 |
| 재시도 대기에서 재시작 | 예약 시각·실행 주기·예산·이력 보존, 예약 전 claim 거부와 예약 후 새 Attempt 할당 |
| 취소 중 서버 종료 | 만료 시 EXPIRED 및 Task/Job 취소, 예산 미소비, 늦은 중단 확인 멱등 처리 |
| 결과 파일 보관 후 DB 미확정 | 파일은 유지하고 결과로 자동 승격하지 않음, 이전 Attempt의 늦은 요청 거부 |
| 일부 복구 커밋 후 프로세스 종료 | 첫 Job의 커밋 보존, 다음 Job의 미확정 트랜잭션 롤백 후 재기동 복구 |
| 기동 검사·주기 검사·API 경합 | 복구 중 다른 Job 조회 가능, 같은 Job의 API는 잠금 후 현재 상태 재검사, 예산 중복 소비 없음 |
| 이미 완료한 결과 | Task·Attempt 상태/시각과 원본 SHA-256 보존 |

기동 검사의 복구 자체는 검사 간격을 1시간으로 설정해 주기 검사와 구분한다. 부분 복구 중 강제 종료는 전용 스키마의 트리거로 두 번째 Job 트랜잭션을 지연시켜 재현한다. 끊어진 JDBC 연결이 DB에서 아직 종료되지 않았으면 이 실행의 고유 `ApplicationName`에 해당하는 연결만 종료하여 롤백한다. 이는 실제 DB 장애·네트워크 분리 실험을 대신하지 않는다.

## 2026-11-04 실행 결과

- 기본 테스트: 서버 198건 중 195건 통과, Windows에서 심볼릭 링크 생성이 불가능해 기존 링크 검사 3건은 건너뜀. Worker 15건 통과. 실행 명령은 `SERVER_PORT=0`을 적용한 `:server:test :worker:test`이다.
- 실제 PostgreSQL 제어 테스트: `WorkerDetectionIntegrationTest` 30건 통과. 이 중 기동 복구·반복 재기동의 ASSIGNED/RUNNING 2건과 부분 커밋 후 재기동 1건을 이번에 추가했다.
- 실제 프로세스: 20:21:10~20:22:30 KST에 Java 서버를 4회 기동하고 각 프로세스를 강제 종료했다. Windows, Java 24.0.1, PostgreSQL 18.6을 사용했다. 빌드의 Java toolchain 설정은 기존 21을 유지했다.
- [외부 관측 및 DB 스냅샷](evidence/scheduler-restart-53/events.json)에 환경, JAR SHA-256, PID, 상태와 예약 시각을 보관했다. [서버 복구 기록](evidence/scheduler-restart-53/recovery.json)은 원래 구조화 로그에서 식별자·시각·처리 결과·스레드·원본 로그 파일명을 추출한 것이다.
- `main` 스레드의 기동 복구가 두 번째 Job을 처리하는 동안 20:22:15에 다른 완료 Job의 조회가 성공했다. 해당 복구의 커밋은 20:22:24였다. 같은 Job의 늦은 시작은 그 후 409로 거부됐다. 주기 검사에서도 별도 만료 후보의 예산은 한 번만 소비됐다.
- 첫 Job 복구 커밋 뒤 두 번째 Job이 미확정인 상태에서 강제 종료했다. 재기동은 첫 Job의 예약·예산을 그대로 두고 두 번째 Job만 복구했다. 완료 결과의 SHA-256은 `b1ff9c8ea3a780bad09b346c423d2d0e46815926879b18e841d928376a946640`으로 보존됐다.

첫 검증 과정에서 기본 HTTP 테스트의 8080 충돌, DB 시각의 마이크로초 반올림 비교, Java 중간 실행기 종료 및 DB 대기 관찰 시점 문제를 확인했다. 테스트 포트 격리, 저장된 DB 시각 비교, 실제 JVM 직접 실행과 기동 검사 중 DB 대기 선확인으로 보완한 후 위 결과를 얻었다. 이전 실패 실행을 통과 증거로 사용하지 않는다.

## 검증 범위의 한계

이 검증은 단일 Scheduler 재시작의 정합성 검증이다. 실제 Blender와 독립 Worker 프로세스의 재접속은 실행하지 않으며 Worker HTTP 프로토콜을 테스트 클라이언트로 재현한다. Docker 컨테이너나 호스트 자체의 재기동, 다중 Scheduler, 처리량·지연 분포 측정은 포함하지 않는다. 초기 운영값 재검토는 #27·#32·#54·#57, 전체 통합 검증은 #55에서 수행한다.
