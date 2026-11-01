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

이 작업은 애플리케이션 엔티티 스키마를 만들지 않는다. 테이블과 스키마 관리 방식은 #3 범위이며, 서버는 SQL 자동 초기화를 수행하지 않는다.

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

- Gradle 서버·Worker 빌드 및 테스트 5개 통과, Worker 실행 배포본 생성 성공.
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
