# RenderGrid

분산 렌더링 작업 관리 시스템. 설계는 [docs/architecture.md](docs/architecture.md), 개발 규칙은 [AGENTS.md](AGENTS.md)를 참고한다.

## 현재 구현 범위

서버·Worker·웹의 개발 환경과 기동 기반을 제공한다. 서버의 DB 연결 상태는 `/actuator/health`에서 확인할 수 있다. Worker는 설정을 읽고 독립 작업 공간을 확보한 뒤 대기한다. Worker 등록·Heartbeat·Task 할당·Blender 렌더링과 실제 대시보드는 후속 이슈에서 구현한다. 지금의 Worker 기동은 서버 연결 성공이나 렌더링 준비 완료를 뜻하지 않는다.

## 필요한 도구

- JDK 21: `JAVA_HOME`이 JDK 21을 가리키도록 설정한다.
- Node.js 22.12 이상인 22 LTS 또는 24 이상, npm.
- PostgreSQL: 로컬 실행 인스턴스와 `rendergrid` 데이터베이스 및 접속 계정을 준비한다.
- Blender: 렌더링 구현 단계에서 필요하다. 현재 기동 검증에서는 실행하지 않는다.

Gradle은 별도 설치하지 않고 저장소의 Wrapper를 사용한다. 시스템 패키지 설치·Docker·MQ를 전제로 하지 않는다.

고정 버전: Spring Boot 4.1.2, Gradle 9.8.2, React 19.3.1, Vite 8.3.5, TypeScript 7.0.2, Tailwind CSS 4.3.3. Java 의존성은 Spring Boot BOM으로 관리하며 웹의 전이 의존성은 `web/package-lock.json`에 기록한다.

## 빌드 및 테스트

저장소 루트에서 PowerShell로 실행한다.

```powershell
.\gradlew.bat build :worker:installDist
Push-Location web
npm ci
npm run build
Pop-Location
```

macOS/Linux에서는 `./gradlew build :worker:installDist`를 사용한다. Gradle 빌드는 서버 및 Worker의 설정·작업 디렉터리 테스트를 포함한다. PostgreSQL 연결 자체는 아래 기동 확인으로 별도 검증한다.

## PostgreSQL 준비

기존 PostgreSQL 인스턴스에 관리자로 접속하여 개발용 계정과 DB를 만든다. 다음은 `psql`에서 실행하는 예시다. 실제 비밀번호는 대화형으로 입력한다.

```sql
CREATE ROLE rendergrid LOGIN;
\password rendergrid
CREATE DATABASE rendergrid OWNER rendergrid;
```

이 작업은 애플리케이션 엔티티 스키마를 만들지 않는다. 서버 기동 시 Flyway가 `server/src/main/resources/db/migration`의 버전별 SQL을 적용한다. JPA는 `ddl-auto: validate`로 매핑을 검증하며 스키마를 생성하거나 변경하지 않는다. `schema.sql` 자동 초기화는 사용하지 않는다.

## 저장 계층과 DB 통합 테스트

Project, Job, Task, TaskAttempt, Worker, RenderOutput의 JPA 엔티티와 Spring Data 저장소는 `server/.../persistence`에 있다. 엔티티의 getter와 protected 기본 생성자는 Lombok으로 생성하고, 명시적 생성자와 상태 변경 메서드는 직접 유지한다. 관계는 Long ID로 매핑하고 DB FK로 검증하여 저장 순서와 삭제를 명시적으로 제어한다. 자동 cascade 저장·삭제나 도메인 상태 전이 서비스는 추가하지 않는다. Task의 `referenceAttempt`는 저장된 Attempt 참조만 연결하며 상태·Lease 갱신을 수행하지 않는다.

서버 기동 시 Flyway와 JPA 검증에 DB 연결이 필요하므로 DB가 없거나 스키마가 일치하지 않으면 기동에 실패한다. 마이그레이션은 빈 DB에서 시작한다. 기존 마이그레이션을 배포한 뒤에는 수정하지 않고 다음 버전 파일을 추가한다. Flyway의 clean은 비활성화한다. 모든 모델의 제약조건과 NULL 허용 범위는 [ERD](docs/erd.md)를 따른다.

단위 테스트와 빌드는 DB 없이 실행할 수 있다. 실제 PostgreSQL 검증은 별도 작업으로 실행한다.

```powershell
$env:TEST_DB_URL = 'jdbc:postgresql://localhost:5432/rendergrid_test'
$env:TEST_DB_USERNAME = 'rendergrid_test'
$env:TEST_DB_PASSWORD = Read-Host 'Test PostgreSQL password' -MaskInput
.\gradlew.bat :server:integrationTest
```

테스트 전용 DB와 스키마 생성 권한을 가진 계정을 준비한다. 통합 테스트는 `rg_test_`로 시작하는 임의 이름의 스키마를 생성하고 종료 시 해당 스키마만 삭제한다. 운영 DB를 지정하지 않는다. 필수 환경 변수가 없으면 작업이 실패하며 테스트를 조용히 생략하지 않는다.

통합 테스트는 6개 엔티티 저장·조회, 중복 프레임·Attempt 순번·결과물, 다른 Task의 Attempt 참조, 잘못된 FK·상태·실행 주기, 참조된 프로젝트 삭제 거부를 검사한다. Spring 애플리케이션 컨텍스트를 종료·재생성하여 커밋 데이터 보존과 마이그레이션 재실행도 확인한다. DB 프로세스 장애 복구나 미완료 작업 자동 복구 테스트는 아니다.

## 외부 설정

[.env.example](.env.example)은 설정 목록 참고용이며 Java 프로세스가 자동으로 읽지 않는다. 각 터미널의 환경 변수로 전달한다. 실제 `.env`, 비밀번호 및 실행 데이터는 Git에서 제외한다.

| 프로세스 | 변수 | 기본값 / 용도 |
|---|---|---|
| Server | `DB_URL` | `jdbc:postgresql://localhost:5432/rendergrid` |
| Server | `DB_USERNAME` | `rendergrid` |
| Server | `DB_PASSWORD` | 필수. 실제 비밀번호 |
| Server | `SERVER_BIND_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8080` |
| Server | `PROJECTS_DIRECTORY` | `./data/projects` |
| Server | `OUTPUTS_DIRECTORY` | `./data/outputs` |
| Server | `ANALYSIS_DIRECTORY` | `./data/analysis` |
| Worker | `WORKER_NAME` | 필수. 프로세스별 이름 |
| Worker | `WORKER_WORK_DIRECTORY` | 필수. 프로세스별 별도 디렉터리 |
| Worker | `SERVER_URL` | `http://localhost:8080` |
| Server / Worker | `BLENDER_EXECUTABLE` | `blender` (PATH 또는 외부 지정 경로) |
| Web 개발 서버 | `API_PROXY_TARGET` | `http://localhost:8080` |

상대 경로는 각 프로세스의 작업 디렉터리 기준이다. 아래 서버 JAR 및 Worker 명령은 모두 저장소 루트에서 실행한다. 같은 Worker 작업 디렉터리를 두 프로세스에서 동시에 사용하면 기동을 거부한다. 이 잠금은 프로세스 작업 공간 보호용이며 Task 소유권이나 실행 슬롯 정책을 대신하지 않는다.

## 로컬 실행

먼저 위 빌드를 완료하고 PostgreSQL을 실행한다. 각 명령 묶음은 별도 터미널에서 실행한다.

서버:

```powershell
$env:DB_PASSWORD = Read-Host 'Local PostgreSQL password' -MaskInput
java -jar server/build/libs/server-0.1.0-SNAPSHOT.jar
```

`-MaskInput`은 PowerShell 7용이다. 다른 셸에서는 셸의 비밀 입력 기능으로 `DB_PASSWORD`를 설정한다. DB 접속정보를 로그나 저장소에 남기지 않는다.

Worker 1:

```powershell
$env:WORKER_NAME = 'worker-1'
$env:WORKER_WORK_DIRECTORY = './data/worker-1'
.\worker\build\install\worker\bin\worker.bat
```

Worker 2:

```powershell
$env:WORKER_NAME = 'worker-2'
$env:WORKER_WORK_DIRECTORY = './data/worker-2'
.\worker\build\install\worker\bin\worker.bat
```

Worker 실행 배포 디렉터리는 `./gradlew :worker:installDist`로 생성한다. Windows에서는 `.\gradlew.bat :worker:installDist`를 사용한다. macOS/Linux 실행 파일은 `worker/build/install/worker/bin/worker`이다.

웹:

```powershell
Set-Location web
npm run dev
```

웹은 `http://127.0.0.1:5173`에서 열며 개발 서버가 `/api`와 `/actuator/health`를 서버로 프록시한다. 서버 주소 변경 시 `web/.env.example`을 `web/.env.local`로 복사해 `API_PROXY_TARGET`을 지정한다. 이 변수는 서버측 개발 프록시용으로, 브라우저에 비밀 정보를 전달하지 않는다. 프로덕션 웹 호스팅·프록시 구성은 이번 범위에 포함하지 않는다.

확인:

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health
Invoke-RestMethod http://127.0.0.1:5173/actuator/health
```

DB까지 연결되면 `status: UP`을 반환한다. PostgreSQL이 내려가거나 접속정보가 잘못되면 health 요청이 실패하거나 `DOWN`을 반환하므로 서버 로그와 DB 설정을 확인한다. Worker 두 터미널에 서로 다른 이름·작업 경로와 `Bootstrap mode` 로그가 출력되는지 확인한다. 각 터미널에서 Ctrl+C로 종료한다.

## 검증 기록

Windows에서 Temurin JDK 21.0.13, PostgreSQL 18.6, Node 22.19.0으로 확인했다.

- Gradle 서버·Worker 빌드 및 단위 테스트 5개 통과, Worker 실행 배포본 생성 성공.
- Flyway + JPA 저장 계층의 PostgreSQL 통합 테스트 18개 통과. 6개 엔티티 저장·조회 및 애플리케이션 컨텍스트 재기동 후 데이터 보존 확인.
- TypeScript 검사 및 Vite 프로덕션 빌드 통과.
- 실제 PostgreSQL 연결 상태 `UP`, 서버·독립 Worker 2개·웹 동시 기동 확인.
- 동일 Worker 작업 공간 중복 사용 거부 확인.
- Vite를 통한 서버 health 프록시 확인.
- DB 중단 시 health `503 / DOWN` 확인.

Blender 렌더링, Worker 등록·Heartbeat·작업 할당, 브라우저 UI 상호작용은 이번 기동 검증 대상이 아니다. 검증용 JDK·DB 바이너리와 데이터는 저장소에 포함하지 않는다.

## 공식 도구 문서

- [Spring Boot 지원 환경](https://docs.spring.io/spring-boot/system-requirements.html)
- [Vite 시작하기](https://vite.dev/guide/)
- [Tailwind CSS Vite 연동](https://tailwindcss.com/docs/installation/using-vite)
- [PostgreSQL Windows 배포](https://www.postgresql.org/download/windows/)
