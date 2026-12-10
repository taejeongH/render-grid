# RenderGrid

분산 렌더링 작업 관리 시스템. 설계는 [docs/architecture.md](docs/architecture.md), 개발 규칙은 [AGENTS.md](AGENTS.md)를 참고한다.

선택한 Blender 파일에서 Scene을 1~10개 선택하고 각 프레임 범위로 Job을 한 번에 생성할 수 있다. 전체 Task는 최대 10,000개이며 하나라도 생성에 실패하면 전체 요청을 롤백한다. 동일 입력을 다시 보내면 새 Job들이 생성되므로 응답 유실 시 작업 목록을 먼저 확인한다. [일괄 생성 API](docs/api-spec.md#여러-scene의-job-일괄-생성-67)

## 현재 구현 범위

서버·PostgreSQL·독립 Worker 2개·웹을 연결해 프로젝트 ZIP 업로드, 다중 Blender 파일·Scene 분석, 프레임별 Job 생성, Cycles CPU 렌더링과 PNG·EXR 결과 다운로드를 제공한다. Worker 등록·Heartbeat·소유권·단일 실행 슬롯, 실패 분류·자동 재시도·수동 재실행, 취소 확인 및 종료 Job 삭제를 구현했다. 웹은 Job·프레임·Worker 현황, Attempt 이력·로그, 원본·ZIP·PNG 미리보기를 제공하며 EXR 미리보기 캐시를 재사용한다. 계약과 정책은 [API 명세](docs/api-spec.md)와 [상태 모델](docs/state-model.md)을 따른다.

2차 범위의 Worker 장애 감지·자동 재할당·Scheduler 복구를 제공한다. 만료된 Attempt의 결과를 거부하고 미완료 Task를 정책에 따라 복구한다. 실제 Worker·Blender 장애 실험, 제어된 PostgreSQL 경합과의 구분 및 격리 환경 재현 절차는 [장애 복구 통합 검증 기록](docs/verification/full-recovery-55.md)에 정리했다. MVP 구현 시점의 종단 증거는 [MVP 통합 검증 기록](docs/verification/mvp-2026-11-03.md)을 따른다.

## 작업 배정 구조와 실측 결론

기본 `PULL`에서는 Worker가 주기적으로 claim을 보내고 서버가 FIFO 순서로 프레임을 배정한다. TEST용 중앙 Long Polling에서는 Worker가 수신을 기다리며, 서버가 Job 제출이나 Worker 가용 상태 변경 시 FIFO 프레임을 배정한다. Fastest는 **현재 수신 준비가 된 Worker 중 CPU 코어 수가 가장 많은 Worker**를 선택한다.

실제 서버, PostgreSQL, Worker와 Blender로 **54회, 414개 Job, 792프레임**을 실행했다. Worker 선택 효과는 수신 등록 순서를 사용하는 Long Polling(B)과 Fastest Long Polling(C)을 비교했다. 아래 차이는 C−B이며 음수는 개선이다.

| 조건 | 평균 Job Flow Time 차이 | 핵심 결과 |
|---|---:|---|
| X-S3: 이종 Worker 여유 상태, 시간차 유입 | −3.82초 | 6개 대응 블록 모두 평균 개선 |
| X-S4: 이종 Worker 포화 상태, 시간차 유입 | +3.65초 | 6개 블록 모두 평균 악화. 개별 Job이 최대 46.54초 늦어지는 지연 전이 관찰 |
| X-S5: 긴 Heavy와 짧은 Light 혼합 | +0.99초 | 반복 변동이 커 개선 또는 악화를 확정하기 어려움 |

S3에서는 Long Polling의 HTTP 요청이 줄었지만, S4/S5에서는 프레임당 SQL 실행 수가 늘었다. 실험은 로컬 PC에서 Worker 3대의 CPU 한도를 1/2/3으로 둔 세 조건에 한정한다. 동종 Worker, 일괄 유입, 더 큰 Worker 수와 원격 환경은 검증하지 않았다. 실제 수신 요청의 도착 순서와 렌더 시간 변동도 영향을 주므로 일반적인 우열로 확대하지 않는다.

모든 조건에서 안정적인 개선을 확인하지 못해 **운영 기본값은 PULL로 유지한다.** 단계별 시간, P95, Makespan, Worker 배정과 해석의 한계는 [상세 실험 보고서](docs/verification/114-delivery-main.md)를 따른다. 중앙 배정의 실행 계약은 [아키텍처](docs/architecture.md)를 참고한다.

## Project 보관과 재사용

Job을 삭제해도 원본 Project는 남는다. 상단 **프로젝트** 화면에서 기존 파일로 새 Job을 만들거나 Project 자체를 삭제할 수 있다. Project 삭제는 관련 Job과 결과도 함께 삭제하며 진행 중인 분석과 렌더링을 중단한다. 확인 화면에서 영향을 안내하고, 완료 전에는 **삭제 중**으로 표시한다. 파일 정리가 실패하면 서버가 저장된 목록을 재시도한다. [삭제 상태와 보호 규칙](docs/state-model.md#project-보관과-삭제-65)을 참고한다.

선택한 파일의 분석은 #66의 비동기 접수와 DB 결과 재사용을 사용한다. 삭제 DB 재검사 간격은 rendergrid.projects.deletion-delay(기본 1s)이며 최적값을 측정했다는 의미가 아니다. 이 주기와 별도로 파일 IO는 전용 실행기에서 처리한다. 테스트는 rendergrid.projects.deletion-enabled=false로 시점을 제어할 수 있다.

## Docker로 개발 환경 전체 실행

Docker Desktop의 Linux 컨테이너 엔진과 Compose v2를 사용한다. 호스트 Java·Node·Blender 설치는 필요 없다. 서버·Worker 이미지는 Temurin Java 21과 공식 Blender 5.2.3 Linux x64 배포(고정 SHA-256 검사), 웹은 공식 Node 24 Bookworm 이미지를 사용한다. 서버·Worker는 `linux/amd64` 기준이며 ARM 호스트의 에뮬레이션 성능·호환성은 검증하지 않았다. 기본 이미지 근거는 [Temurin 공식 이미지](https://hub.docker.com/_/eclipse-temurin), [Node 공식 이미지](https://hub.docker.com/_/node), [Blender 공식 배포 및 체크섬](https://download.blender.org/release/Blender5.2/)이다.

`.env`가 없을 때만 `.env.example`을 복사하고 `DB_PASSWORD`, `TEST_DB_PASSWORD`, `INTERNAL_API_TOKEN`을 설정한다. 기존 `.env`는 덮어쓰지 않는다. 기존 Compose DB를 사용했다면 같은 디렉터리·프로젝트 이름으로 실행해 기존 볼륨을 사용한다. 비밀번호 환경 변수는 빈 DB 최초 초기화에만 적용된다.

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
# 비밀번호와 토큰 설정 후 실행한다.
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
docker compose logs -f server worker-1 worker-2 web
```

웹은 `http://127.0.0.1:5173`, 서버 health는 `http://127.0.0.1:8080/actuator/health`이다. 공개 포트는 모두 호스트 `127.0.0.1`에만 바인딩한다. `WEB_PORT`, `SERVER_PORT`, `POSTGRES_PORT`로 호스트 포트를 변경할 수 있다. 컨테이너 안에서는 서버가 `0.0.0.0:8080`, Vite가 `0.0.0.0:5173`으로 수신한다. DB는 `postgres:5432`, Worker와 Vite 프록시는 `server:8080`을 사용하므로 로컬용 `DB_URL`, `SERVER_URL`, `SERVER_BIND_ADDRESS`, `BLENDER_EXECUTABLE`은 Compose에서 재정의한다. 호스트에 이미 서버·Worker를 실행했다면 전체 Compose 기동 전에 중지한다.

DB health가 성공한 뒤 서버를, 서버의 DB 연결 health가 성공한 뒤 웹·Worker를 시작한다. Worker health는 Java 프로세스 생존 검사이며 Blender 준비·Lease 유효성을 보장하지 않는다. `/api/v1/workers`에서 등록 ID·마지막 Heartbeat·활성 Task를 함께 확인한다. 자동 재시작 정책은 추가하지 않는다.

| 호스트 경로 설정 (기본값) | 컨테이너 경로 | 보관 내용 |
|---|---|---|
| `PROJECTS_DIRECTORY=./data/projects` | 서버 `/data/projects` | 프로젝트 ZIP·해제 파일 |
| `OUTPUTS_DIRECTORY=./data/outputs` | 서버 `/data/outputs` | 확정·미확정 결과, Attempt 로그, 미리보기 캐시 전체 |
| `ANALYSIS_DIRECTORY=./data/analysis` | 서버 `/data/analysis` | 분석·미리보기 임시 파일 |
| `WORKER_1_WORK_DIRECTORY=./data/worker-1` | Worker 1 `/data/work` | Worker 1 잠금·다운로드·렌더링·로그 |
| `WORKER_2_WORK_DIRECTORY=./data/worker-2` | Worker 2 `/data/work` | Worker 2 독립 작업 파일 |

상대 호스트 경로는 Compose 파일 디렉터리 기준이다. 기존 경로는 자동 이전하지 않으며 두 Worker 경로는 서로 달라야 한다. 로컬 단일 Worker의 `WORKER_WORK_DIRECTORY` 대신 Compose 전용 두 변수를 사용한다. DB 볼륨 `postgres-data`, `postgres-test-data`와 테스트 profile은 기존 이름을 유지한다. 웹 소스는 `./web:/app` bind mount, Linux 의존성은 `web-node-modules` 명명 볼륨에 격리하며 기동 시 `npm ci`로 lockfile과 동기화한다. Vite polling으로 Docker Desktop에서도 변경을 감지한다. 개발 컨테이너는 기본 root로 실행하므로 Linux 호스트에서 생성 파일의 소유권을 확인하고, 기존 저장 경로에 쓰기 권한이 있는 환경에서 사용한다.

```powershell
docker compose restart web                 # 특정 서비스 재시작
docker compose up -d --build server worker-1 worker-2  # Java 변경 반영 (빌드 중 단위 테스트 실행)
docker compose exec web npm test
docker compose exec web npm run build
docker compose stop                       # 정상 종료, 컨테이너·데이터 유지
docker compose start --wait                # 기존 컨테이너 재기동
docker compose down                       # 컨테이너·네트워크 제거, 데이터 유지
docker compose up -d --wait                # 보관 데이터로 컨테이너 재생성
```

`init: true`와 서버·Worker의 `stop_grace_period: 60s`로 Java 종료 처리와 Blender 프로세스 종료를 기다린다. 실행 중 Worker의 일반 중지는 Job 취소 API와 다르며, 미완료 Attempt 자동 복구를 수행하지 않는다. Job을 정상 취소하려면 API로 취소 요청 후 `CANCELLED`를 확인한다. `docker compose down --volumes`는 **DB와 node_modules 명명 볼륨까지 삭제**하므로 일반 중지에 사용하지 않는다. bind mount 데이터는 이 명령으로 삭제되지 않는다. 검증을 이유로 기존 볼륨을 삭제하지 않는다.

테스트 DB만 추가하려면 `docker compose --profile test up -d --wait postgres-test`를 사용한다. 로컬 Gradle 테스트는 아래 테스트 DB 설정을 사용한다. 전체 앱을 새 환경에서 검증하려면 별도 `--env-file`에 임의 인증값, 다른 포트 4개와 위 호스트 경로 5개를 지정하고 `docker compose --env-file <테스트설정> -p <고유프로젝트명> up -d --build --wait`로 실행한다. `-p`는 명명 볼륨을 분리하지만 bind 경로는 분리하지 않으므로 둘 다 변경해야 한다. 렌더링 API 검증은 아래 스크립트를 사용하며 업로드·Job을 새로 생성하므로 전용 환경에서 실행한다.

```powershell
# 기존 Worker 테스트 fixture를 서버 이미지의 Blender로 생성한다.
docker compose exec server mkdir -p /data/analysis/fixtures
docker compose cp worker/src/test/resources/render/create_fixture.py server:/tmp/create_fixture.py
docker compose exec server blender --background --factory-startup --python-exit-code 20 --python /tmp/create_fixture.py -- /data/analysis/fixtures
python scripts/verify_compose.py --base-url http://127.0.0.1:5173 --fixture-directory ./data/analysis/fixtures --result-directory ./data/compose-verification
# down 후 up으로 컨테이너를 재생성한 뒤 기존 데이터만 비교한다.
python scripts/verify_compose.py --base-url http://127.0.0.1:5173 --result-directory ./data/compose-verification --check-preserved
# 실제 브라우저 입력 흐름도 검증한다. 호스트 Node·Chromium은 이 선택 검증에만 필요하다.
$env:COMPOSE_WEB_URL='http://127.0.0.1:5173'
$env:COMPOSE_PROJECT_ZIP=(Resolve-Path ./data/compose-verification/project.zip).Path
Push-Location web
npm ci
npx playwright install chromium
npx playwright test --config playwright.compose.config.ts
Pop-Location
```

컨테이너에서 실제 Blender 테스트를 실행하려면 `docker build -f docker/Dockerfile --target verification -t rendergrid-verification .` 후 `docker run --rm -e BLENDER_EXECUTABLE=/opt/blender/blender rendergrid-verification :server:blenderTest :worker:blenderTest`를 사용한다. `:server:integrationTest`는 별도 테스트 DB에만 연결하며 `--network <프로젝트명>_default`, `TEST_DB_URL=jdbc:postgresql://postgres-test:5432/rendergrid_test`, 테스트 계정·비밀번호를 실행 환경으로 전달한다. 검증 이미지는 소스·JDK를 포함하지만 서버·Worker 실행 이미지에는 포함하지 않는다.

`.dockerignore`는 `.env`·Git·실행 데이터·빌드 산출물·호스트 의존성을 빌드 컨텍스트에서 제외한다. 인증값은 빌드 인자로 전달하지 않고 실행 환경에만 주입한다. `docker compose config`의 전체 출력과 `docker inspect`는 실행 환경의 비밀값을 포함할 수 있으므로 공유하지 않는다. 로컬에서 Java·Node·Blender를 직접 실행하는 방법은 아래와 같다.

## 필요한 도구 (로컬 실행)

- JDK 21: `JAVA_HOME`이 JDK 21을 가리키도록 설정한다.
- Node.js 22.12 이상인 22 LTS 또는 24 이상, npm.
- PostgreSQL: 로컬 실행 인스턴스와 `rendergrid` 데이터베이스 및 접속 계정을 준비한다.
- Blender: Scene Metadata 분석에 필요하다. `BLENDER_EXECUTABLE`에 PATH의 명령 또는 실행 파일 경로를 지정한다. 서버 기동 자체는 Blender를 실행하지 않는다.

Gradle은 별도 설치하지 않고 저장소의 Wrapper를 사용한다. PostgreSQL은 기존 인스턴스 또는 아래 Docker Compose 구성을 사용할 수 있다. MQ는 필요하지 않다.

고정 버전: Spring Boot 4.1.2, Gradle 9.8.2, React 19.3.1, Vite 8.3.5, TypeScript 7.0.2, Tailwind CSS 4.3.3. Java 의존성은 Spring Boot BOM으로 관리하며 웹의 전이 의존성은 `web/package-lock.json`에 기록한다.

## 빌드 및 테스트

저장소 루트에서 PowerShell로 실행한다.

```powershell
.\gradlew.bat build :worker:installDist
Push-Location web
npm ci
npm test
npm run build
Pop-Location
```

macOS/Linux에서는 `./gradlew build :worker:installDist`를 사용한다. Gradle 빌드는 서버 및 Worker의 설정·작업 디렉터리 테스트를 포함한다. PostgreSQL 연결 자체는 아래 기동 확인으로 별도 검증한다.

### 웹에서 Job 생성

`web/`에서 `npm run dev`로 실행하고 `/`에 접속한다. 프로젝트 ZIP을 업로드한 뒤 `.blend` 파일을 선택하고 **Scene 분석**을 누른다. Scene을 선택하면 기본 프레임 범위가 표시되며 수정 후 **Job 생성**을 요청할 수 있다. 파일 또는 Scene이 하나라면 자동 선택한다. 서버가 반환한 에셋 진단은 화면에 표시하며 생성 자체를 차단하지 않는다. 입력 제한과 API 오류 정책은 [API 명세](docs/api-spec.md)를 따른다.

생성 성공 시 `/jobs/{jobId}`로 이동해 상태·프레임·Attempt 이력·로그·작업 제어·결과를 확인한다. `/jobs`는 Job 목록과 Worker 현황을 표시한다. 별도 라우팅 라이브러리 없이 History API와 `popstate`를 사용한다. 배포 시 `/jobs/*` 직접 접근도 `index.html`로 전달하도록 호스팅 서버를 설정해야 한다.

`npm test`는 API 응답을 모의한 컴포넌트 테스트와 프레임 검증 테스트를 실행한다. 실제 서버·DB·Blender를 연결한 종단 검증은 포함하지 않는다. 업로드·분석·생성 요청 중에는 입력과 추가 제출을 잠근다. 네트워크 오류 후 자동으로 요청을 재전송하지 않으며, 업로드·생성 응답 유실 후 수동 재시도는 별도 프로젝트·Job을 만들 수 있음을 안내한다.

화면은 [공식 shadcn/ui Vite 설치 안내](https://ui.shadcn.com/docs/installation/vite)에 따라 CLI `4.23.0`의 Radix 기반 `nova` 프리셋으로 도입했다. `web/components.json`에 설정을, `web/src/components/ui/`에 공식 생성 컴포넌트와 MIT 고지를 보관한다. 버튼·입력·Native Select·카드·알림·라벨·스피너·배지만 사용하며 네이티브 파일·선택 입력의 키보드 동작을 유지한다. 색상·라운딩·폰트는 `web/src/style.css`의 CSS 변수와 Tailwind 테마에서 관리하고 간격은 Tailwind 기본 spacing과 Card의 `--card-spacing`을 사용한다. 이번 컴포넌트가 사용하지 않는 shadcn 공용 CSS 유틸리티와 CLI 패키지, 별도 애니메이션 패키지는 설치 의존성에 남기지 않는다. 컴포넌트를 추가할 때는 해당 컴포넌트에 필요한 CSS·의존성도 함께 확인한다.

브라우저 검증은 `web/`에서 아래처럼 실행한다. 프로덕션 빌드를 실제 Chromium으로 표시하고 데스크톱(1360×1000)·좁은 화면(390×844)의 입력 흐름, 키보드 포커스, 로딩·검증·API 오류와 생성 후 이동을 검사한다. API 응답은 테스트 안에서 모의하며 스크린샷은 Git에서 제외하는 `web/test-results/`에 저장한다. 테스트는 전용 로컬 preview 포트 5185를 사용하며 이미 사용 중이면 실패한다.

한글·영문 UI는 공식 `pretendard` npm 패키지의 가변 다이나믹 서브셋을 사용한다. 폰트는 Vite 빌드에 포함해 같은 출처에서 제공하며 외부 CDN이나 로컬 설치 폰트에 의존하지 않는다. 공통 sans·heading·mono 폰트 토큰을 Pretendard로 통일했다. 브라우저 테스트는 폰트 파일 로딩과 Chromium의 실제 글리프 사용 정보를 확인해 한글 제목과 영문 브랜드에 Pretendard 웹폰트가 적용되는지 검증한다.

```powershell
npx playwright install chromium
npm run build
npm run test:e2e
```

실제 Blender 분석 검증은 별도로 실행한다. `BLENDER_EXECUTABLE`을 설치 환경에 맞게 지정한 뒤 아래 작업을 수행한다. 테스트는 실제 다중 `.blend`·Scene과 에셋 샘플을 임시 디렉터리에 생성하며 DB는 사용하지 않는다. 실행 파일 설정이 없으면 실패하며 조용히 생략하지 않는다.

```powershell
.\scripts\Load-LocalEnv.ps1
.\gradlew.bat :server:blenderTest
```

## PostgreSQL 준비

### Docker Compose로 준비

Docker Desktop의 Linux 컨테이너 엔진을 실행한다. 저장소 루트에 `.env.example`을 `.env`로 복사하고 `DB_PASSWORD`와 `TEST_DB_PASSWORD`를 서로 다른 로컬 비밀번호로 변경한다. 이미 `.env`가 있으면 덮어쓰지 않고 누락된 키만 추가한다. `.env`는 Git에서 제외된다.

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
```

비밀번호를 수정한 뒤 다음 명령을 실행한다.

```powershell
docker compose --profile test up -d --wait postgres postgres-test
.\scripts\Load-LocalEnv.ps1
.\gradlew.bat :server:integrationTest
```

Compose는 PostgreSQL 18.6 개발 DB와 테스트 DB를 별도 컨테이너·계정·볼륨으로 생성한다. 개발 DB는 `127.0.0.1:5432/rendergrid`, 테스트 DB는 `127.0.0.1:5433/rendergrid_test`이며 외부 인터페이스에는 포트를 공개하지 않는다. 포트가 사용 중이면 `.env`의 `POSTGRES_PORT` 또는 `POSTGRES_TEST_PORT`와 해당 JDBC URL의 포트를 함께 변경한다. 개발 DB만 필요하면 `docker compose up -d --wait postgres`를 사용한다.

PowerShell의 `Load-LocalEnv.ps1`은 `.env`의 `KEY=VALUE`를 현재 프로세스 환경 변수로 전달한다. 값 안의 명령·변수 참조를 실행하거나 확장하지 않으며, 줄 전체 주석과 값을 감싼 따옴표를 지원한다. 값에는 실제 문자열을 넣고 인라인 주석은 사용하지 않는다. 새 터미널에서는 다시 실행해야 하며 다른 셸에서는 해당 셸의 환경 변수 기능으로 전달한다. Java·Gradle은 `.env`를 직접 읽지 않는다.

```powershell
docker compose --profile test stop
docker compose --profile test up -d --wait postgres postgres-test
```

중지·재시작해도 볼륨의 DB 데이터는 유지한다. PostgreSQL 이미지의 초기 DB·계정·비밀번호는 빈 볼륨에서 최초 기동할 때만 적용된다. 기존 볼륨의 인증 정보는 `.env`만 수정해서 변경되지 않으므로 DB에서 별도로 변경해야 한다.

### 기존 인스턴스로 준비

기존 PostgreSQL 인스턴스에 관리자로 접속하여 개발용 계정과 DB를 만든다. 다음은 `psql`에서 실행하는 예시다. 실제 비밀번호는 대화형으로 입력한다.

```sql
CREATE ROLE rendergrid LOGIN;
\password rendergrid
CREATE DATABASE rendergrid OWNER rendergrid;
```

이 작업은 애플리케이션 엔티티 스키마를 만들지 않는다. 서버 기동 시 Flyway가 `server/src/main/resources/db/migration`의 버전별 SQL을 적용한다. JPA는 `ddl-auto: validate`로 매핑을 검증하며 스키마를 생성하거나 변경하지 않는다. `schema.sql` 자동 초기화는 사용하지 않는다.

## 저장 계층과 DB 통합 테스트

Project, Job, Task, TaskAttempt, Worker, RenderOutput의 JPA 엔티티와 Spring Data 저장소는 도메인별 `entity`와 `repository` 패키지에 있다. 전체 패키지 배치는 [아키텍처](docs/architecture.md#6-소스-및-빌드-구성)를 따른다. 엔티티의 getter와 protected 기본 생성자는 Lombok으로 생성하고, 명시적 생성자와 상태 변경 메서드는 직접 유지한다. 관계는 Long ID로 매핑하고 DB FK로 검증하여 저장 순서와 삭제를 명시적으로 제어한다. 자동 cascade 저장·삭제는 사용하지 않는다. Job 집계와 트랜잭션·잠금 규약은 [아키텍처](docs/architecture.md#6-소스-및-빌드-구성)를 따른다. Task의 `referenceAttempt`는 저장된 Attempt 참조만 연결하며 상태·Lease 갱신을 수행하지 않는다.

서버 기동 시 Flyway와 JPA 검증에 DB 연결이 필요하므로 DB가 없거나 스키마가 일치하지 않으면 기동에 실패한다. 마이그레이션은 빈 DB에서 시작한다. 기존 마이그레이션을 배포한 뒤에는 수정하지 않고 다음 버전 파일을 추가한다. Flyway의 clean은 비활성화한다. 모든 모델의 제약조건과 NULL 허용 범위는 [ERD](docs/erd.md)를 따른다.

단위 테스트와 빌드는 DB 없이 실행할 수 있다. 실제 PostgreSQL 검증은 별도 작업으로 실행한다. `.env`의 `TEST_DB_URL`, `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`를 테스트 전용 DB에 맞춘다. 위 Compose 구성을 사용하면 테스트 DB는 이미 준비되어 있다. 기존 인스턴스를 사용하면 개발 DB와 별도로 테스트 계정과 DB를 만들고 해당 접속정보를 지정한다.

```powershell
.\scripts\Load-LocalEnv.ps1
.\gradlew.bat :server:integrationTest
```

테스트 전용 DB와 스키마 생성 권한을 가진 계정을 준비한다. 통합 테스트는 `rg_test_`로 시작하는 임의 이름의 스키마를 생성하고 종료 시 해당 스키마만 삭제한다. 운영 DB를 지정하지 않는다. 필수 환경 변수가 없으면 작업이 실패하며 테스트를 조용히 생략하지 않는다.

통합 테스트는 6개 엔티티 저장·조회, 중복 프레임·Attempt 순번·결과물, 다른 Task의 Attempt 참조, 잘못된 FK·상태·실행 주기, 참조된 프로젝트 삭제 거부를 검사한다. Spring 애플리케이션 컨텍스트를 종료·재생성하여 커밋 데이터 보존과 마이그레이션 재실행도 확인한다. DB 프로세스 장애 복구나 미완료 작업 자동 복구 테스트는 아니다.

프로젝트 업로드 통합 테스트는 업로드된 프로젝트를 여러 Job이 참조하고 애플리케이션 재기동 후에도 원본 ZIP과 `.blend` 목록을 다시 조회할 수 있는지 검사한다. Job 통합 테스트는 생성 실패의 원자적 롤백, 동일 요청의 별도 Job 생성, 페이지 정렬·전체 개수, 동시 Task 변경 시 Job 잠금과 상태 집계를 검증한다. 이 저장 계층 테스트만으로 실제 Blender·Worker 종단 흐름까지 검증하지는 않는다. 종단 검증은 [MVP 검증 기록](docs/verification/mvp-2026-11-03.md)을 참고한다.

## 외부 설정

[.env.example](.env.example)은 로컬 설정 양식이다. Docker Compose는 `.env`를 자동으로 읽고, Java·Gradle에는 `scripts/Load-LocalEnv.ps1` 또는 각 셸의 환경 변수 기능으로 전달한다. 실제 `.env`, 비밀번호 및 실행 데이터는 Git에서 제외한다.

| 프로세스 | 변수 | 기본값 / 용도 |
|---|---|---|
| Compose | `POSTGRES_PORT` / `POSTGRES_TEST_PORT` | `5432` / `5433`, 로컬 개발·테스트 DB 포트 |
| Server | `DB_URL` | `jdbc:postgresql://localhost:5432/rendergrid` |
| Server | `DB_USERNAME` | `rendergrid` |
| Server | `DB_PASSWORD` | 필수. 실제 비밀번호 |
| 통합 테스트 | `TEST_DB_URL` | `.env.example`: `jdbc:postgresql://localhost:5433/rendergrid_test` |
| 통합 테스트 | `TEST_DB_USERNAME` / `TEST_DB_PASSWORD` | 테스트 전용 계정 / 필수 비밀번호 |
| Server | `SERVER_BIND_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8080` |
| Server / Worker | `INTERNAL_API_TOKEN` | 필수. 서버와 Worker에 동일한 공용 Bearer 토큰. 공백 없는 임의 비밀값을 설정하며 저장소·로그에 남기지 않음 |
| Server | `WORKER_LEASE_DURATION` | `60s`, Lease 초기 유효기간 유지. [소규모 Pull 비교와 유지 근거](docs/verification/heartbeat-lease-27.md#기본값-결정). 최적값을 입증한 것은 아님 |
| Server | `WORKER_DETECTION_DELAY` | `5s`, 장애 검사 종료 후 다음 검사까지의 대기 시간 |
| Server | `WORKER_DETECTION_BATCH_SIZE` | `200`, 한 번의 검사에서 조회할 무응답 Worker와 만료 Attempt의 상한을 각각 설정. [초기값 선정 근거](docs/verification/recovery-backlog-57.md#초기값-선택) |
| Worker | `WORKER_CLAIM_INTERVAL_MILLIS` | `2000` (2초), 빈 claim 또는 오류 후 다음 요청까지 대기. 명시한 설정값이 우선한다. 실행 정리와 보고가 끝나면 대기를 깨워 슬롯 Heartbeat 성공 후 claim |
| Worker | `WORKER_HEARTBEAT_INTERVAL_SECONDS` | `10`, Heartbeat 요청 처리 후 다음 전송까지의 대기 시간(정수 초). 렌더링 실행과 별도 스레드 사용 |
| Server | `PROJECTS_DIRECTORY` | `./data/projects` |
| Server | `PROJECT_MAX_ARCHIVE_SIZE` | `5GB` (5 GiB), ZIP 크기 제한 |
| Server | `PROJECT_MAX_EXPANDED_SIZE` | `25GB` (25 GiB), 압축 해제 크기 합계 제한 |
| Server | `PROJECT_MAX_ENTRIES` | `10000`, 디렉터리를 포함한 ZIP 항목 수 제한 |
| Server | `OUTPUTS_DIRECTORY` | `./data/outputs` |
| Server | `ANALYSIS_DIRECTORY` | `./data/analysis` |
| Server | `METADATA_ANALYSIS_TIMEOUT` | `60s`, Blender 분석 제한 시간. 초기값이며 실제 데이터로 재검토할 [후속 이슈 #24](https://github.com/taejeongH/render-grid/issues/24)에서 추적 |
| Server | `METADATA_ANALYSIS_CONCURRENCY` | `1`, 동시 분석 수. 대기는 DB에 보관하며 건수 상한 없음. 초기값은 #24에서 재검토 |
| Server | `METADATA_ANALYSIS_SCRIPT_LOCATION` | `classpath:/metadata/analyze.py`, 분석 스크립트 경로와 파일명. 외부 파일은 `file:./scripts/custom-analysis.py` 또는 `file:` URI로 지정 |
| Worker | `WORKER_NAME` | 필수. 프로세스별 이름 |
| Worker | `WORKER_WORK_DIRECTORY` | 필수. 프로세스별 별도 디렉터리 |
| Worker | `SERVER_URL` | `http://localhost:8080` |
| Server / Worker | `BLENDER_EXECUTABLE` | `blender` (PATH 또는 외부 지정 경로) |
| Web 개발 서버 | `API_PROXY_TARGET` | `http://localhost:8080` |

분석은 사용자가 선택한 `.blend`만 백그라운드에서 수행하고 상태와 결과를 DB에 저장한다. 화면에서 접수·대기·실행·실패를 확인할 수 있으며, 이후 Job 생성은 저장된 성공 결과를 재사용한다. 재분석 실패에도 이전 성공 결과를 보존한다. [접수·재시도·서버 재시작 계약](docs/state-model.md#선택-blend-비동기-분석-66)을 참고한다.

Metadata 분석 스크립트는 `rendergrid.metadata.script-location`에 경로와 파일명을 포함해 지정한다. 외부 스크립트도 기본 스크립트와 같은 명령행 인자와 결과 JSON 규약을 따라야 한다. 서버는 원본 스크립트를 변경하지 않고 요청별 임시 공간으로 복사해 실행한다.

상대 경로는 각 프로세스의 작업 디렉터리 기준이다. 아래 서버 JAR 및 Worker 명령은 모두 저장소 루트에서 실행한다. 같은 Worker 작업 디렉터리를 두 프로세스에서 동시에 사용하면 기동을 거부한다. 이 잠금은 프로세스 작업 공간 보호용이며 Task 소유권이나 실행 슬롯 정책을 대신하지 않는다.

프로젝트 저장소에는 `<임의 UUID>/archive.zip`과 `<임의 UUID>/files/`를 함께 보관하며 DB에는 원본 ZIP의 저장소 기준 상대 경로를 기록한다. ZIP과 압축 해제 파일을 동시에 보관하므로 두 파일 집합과 서블릿 업로드 임시 파일을 저장할 디스크 여유가 필요하다. 업로드는 메모리 전체 적재 없이 디스크와 스트림을 사용한다. 정상 처리 중 발생한 실패는 파일을 정리하지만, 프로세스 강제 종료나 정리 도중 디스크 오류가 발생하면 DB에 등록되지 않은 디렉터리가 남을 수 있다. 정리 실패 원인은 서버 로그에 보존하며 강제 종료 잔여 파일의 자동 정리는 구현하지 않는다.

### 선택적 Blender 메모리 격리 (#107)

Linux cgroup v2를 준비한 Worker는 Blender만 메모리를 제한하고 OOM 증거를 보고할 수 있다. 더 큰 예산의 생존 Worker가 있으면 기존 예산 안에서 재시도하고, 없으면 FAILED로 종료한다. 기본값은 비활성화이며 Windows와 기존 Compose 권한을 유지한다. [설정 및 지원 한계](docs/worker-memory-isolation.md)를 먼저 확인한다.

## 로컬 실행

먼저 위 빌드를 완료하고 PostgreSQL을 실행한다. 각 명령 묶음은 별도 터미널에서 실행한다.

서버:

```powershell
$env:DB_PASSWORD = Read-Host 'Local PostgreSQL password' -MaskInput
$env:INTERNAL_API_TOKEN = Read-Host 'Shared Worker token' -MaskInput
java -jar server/build/libs/server-0.1.0-SNAPSHOT.jar
```

`-MaskInput`은 PowerShell 7용이다. 다른 셸에서는 셸의 비밀 입력 기능으로 `DB_PASSWORD`를 설정한다. DB 접속정보를 로그나 저장소에 남기지 않는다.

Worker 1:

```powershell
$env:WORKER_NAME = 'worker-1'
$env:INTERNAL_API_TOKEN = Read-Host 'Shared Worker token' -MaskInput
$env:WORKER_WORK_DIRECTORY = './data/worker-1'
.\worker\build\install\worker\bin\worker.bat
```

Worker 2:

```powershell
$env:WORKER_NAME = 'worker-2'
$env:INTERNAL_API_TOKEN = Read-Host 'Shared Worker token' -MaskInput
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

DB까지 연결되면 `status: UP`을 반환한다. PostgreSQL이 내려가거나 접속정보가 잘못되면 health 요청이 실패하거나 `DOWN`을 반환하므로 서버 로그와 DB 설정을 확인한다. Worker 두 터미널에 서로 다른 등록 ID가 출력되는지 확인하고 `GET /api/v1/workers`에서 이름·상태·마지막 Heartbeat 시각과 자원값을 조회한다. 각 터미널에서 Ctrl+C로 종료한다. 서버와 Worker의 토큰은 같아야 하며, 등록 실패 시 Worker는 종료한다. Heartbeat 통신 실패는 원인을 기록하고 다음 주기에 재시도한다.

Worker는 재시작마다 새 ID로 등록한다. 이전 등록은 보존한다.

기본 활성화된 장애 감지 서비스가 마지막 Heartbeat의 무응답 임계값을 검사해 OFFLINE으로 전환한다. 초기 임계값은 60초이며 검사 종료 후 기본 5초를 기다리는 주기 검사에서 최신 상태를 다시 확인한다. OFFLINE 판정만으로 유효한 Attempt Lease를 회수하지는 않는다. Lease 만료는 별도로 검사해 현재 활성 Attempt를 만료 처리하고 Task의 재시도·최종 실패 또는 취소를 확정한다. 이 복구만으로 Worker 슬롯을 가용 상태로 바꾸지는 않는다. 상세 계약은 [상태 모델](docs/state-model.md#worker-장애-복구-2차)을 따른다.

가용 상태와 활성 Task 응답 규약은 [API 명세](docs/api-spec.md#worker-현황-조회-web-api)를 따른다. 공용 토큰은 허용된 Worker 집단을 확인하며 개별 Worker의 신원을 보장하지 않는다. 독립 Worker는 기본 PULL 모드에서 반복 claim으로 할당을 받아 Blender 5.2의 Cycles CPU로 실행하고 실행 정보·로그를 보고한다. 작업 공간·출력 보존과 지원 범위는 [아키텍처](docs/architecture.md)를 따른다. `BLENDER_EXECUTABLE`은 PATH에서 찾을 실행 파일 이름 또는 실행 파일의 절대 경로로 설정한다.

성공한 렌더링은 결과 파일 업로드와 서버의 파일·작업 권한 검사를 거쳐 Task·Attempt 완료 및 Job 상태 갱신까지 처리한다. 파일을 받은 것만으로 완료하지 않으며 결과 전송의 응답·오류와 중복 요청 규약은 [API 명세](docs/api-spec.md#프로젝트-및-결과물-전송)를 따른다. 실행 실패는 오류 분류에 따라 재시도·최종 실패로 처리하며 취소는 실제 프로세스 중단 확인 후 확정한다. 웹에서 Attempt 이력·실행 로그를 조회할 수 있다. Worker 강제 종료 후에는 Lease 만료 검사까지 활성 Attempt가 남을 수 있다. 일시적인 결과 제출 오류는 파일과 로컬 저널을 보존하고 정책 범위에서 자동 재시도한다. 제출 복구는 Task의 재렌더링 재시도와 구분하며, 상한 소진 뒤의 보관과 재심사 조건은 아래 [결과 제출 복구 설정](#결과-제출-복구-설정-93)을 따른다. 자동 삭제하지 않는 보관 기록과 결과물이 남을 수 있으므로 Worker 작업 디렉터리와 서버 출력 저장소의 디스크 사용량을 관리해야 한다.

## 검증 기록

2차 장애 복구의 실제 Worker·Blender 통합 검증과 요구사항별 증거는 [#55 검증 기록](docs/verification/full-recovery-55.md)을 따른다. #16·#41·#45를 연결한 #17의 MVP 증거는 [2026-11-03 기록](docs/verification/mvp-2026-11-03.md)에 있다. 아래는 각 기능 구현 시점의 개별 검증 이력이며 현재 미구현 목록을 뜻하지 않는다.

전체 Compose 구성(#45)은 Docker Desktop Linux amd64에서 Temurin Java 21, Node 24, PostgreSQL 18.6, Blender 5.2.3 LTS로 검증했다. 기존 `.env`·DB 볼륨은 사용하지 않고 별도 프로젝트·bind 경로·포트를 사용했다. 서버 단위 171개·Worker 단위 15개, PostgreSQL 통합 69개, 실제 Blender 서버 7개·Worker 3개가 모두 통과했고, 웹 단위 22개와 TypeScript·Vite 빌드가 통과했다. 실제 Chromium에서 업로드·Scene 분석·Job 생성·2프레임 렌더링·다운로드를 확인했다. Vite 소스 변경 자동 반영도 브라우저에서 확인했다.

Vite 프록시를 통해 PNG·EXR·다중 레이어 EXR 각 2프레임의 완료·원본·PNG 미리보기·ZIP을 검증했다. 사용자 AOV 채널과 미리보기 전후 원본 바이트 보존, 컨테이너 재생성 후 프로젝트·Job·6개 결과 SHA-256 보존도 확인했다. Worker 원본 출력과 서버 저장 파일 8개도 바이트가 일치했다. 공백을 포함한 다른 디렉터리에서 별도 프로젝트로 다시 빌드·기동해 같은 API 검증을 통과했다. 느린 렌더링에서는 두 Worker의 독립 작업 경로·프로세스 각 1개·슬롯 0·Heartbeat·Lease 갱신을 확인했다. 렌더링 중 Worker 일반 중지 시 Java 종료 처리에서 Blender를 종료하고 중단 보고를 로컬에 남겼다. 다른 Worker의 Job 취소는 중단 확인으로 처리했다. 중지된 Worker의 미완료 Attempt 때문에 Job이 `CANCELLING`으로 남는 것은 기존 자동 복구 미지원 정책과 일치한다. #41 캐시·#16 대시보드 병합 후 통합, 다른 OS·ARM·대형 프로젝트 부하는 이번 검증 범위에 포함하지 않는다.

Windows에서 Temurin JDK 21.0.13, PostgreSQL 18.6, Node 22.19.0으로 확인했다.

- Gradle 서버·Worker 빌드 및 단위 테스트 5개 통과, Worker 실행 배포본 생성 성공.
- Flyway + JPA 저장 계층의 PostgreSQL 통합 테스트 18개 통과. 6개 엔티티 저장·조회 및 애플리케이션 컨텍스트 재기동 후 데이터 보존 확인.
- TypeScript 검사 및 Vite 프로덕션 빌드 통과.
- 실제 PostgreSQL 연결 상태 `UP`, 서버·독립 Worker 2개·웹 동시 기동 확인.
- 동일 Worker 작업 공간 중복 사용 거부 확인.
- Vite를 통한 서버 health 프록시 확인.
- DB 중단 시 health `503 / DOWN` 확인.

Blender 렌더링, Worker 등록·Heartbeat·작업 할당, 브라우저 UI 상호작용은 이번 기동 검증 대상이 아니다. 검증용 JDK·DB 바이너리와 데이터는 저장소에 포함하지 않는다.

프로젝트 업로드 구현은 별도로 Windows, Microsoft JDK 21.0.10에서 전체 Gradle 빌드와 서버 45개·Worker 3개 테스트를 통과했다. 실제 HTTP multipart 요청·연결 중단, ZIP 경로·링크·충돌·CRC·용량 검증, DB 실패 시 파일 정리, 원인별 프로젝트 오류 코드와 고정 메시지, 공통 오류 응답의 상태·헤더 및 내부 원인 비노출·정리 실패 로그 보존을 포함한다. 대용량 제한은 작은 테스트 제한값과 ZIP64 파일로 검사했으며 실제 5 GiB 파일 전송 부하 테스트는 하지 않았다.

Docker PostgreSQL 18.6을 준비한 뒤 `build :worker:installDist :server:integrationTest`를 실행해 DB 통합 테스트 19개도 통과했다. 업로드한 프로젝트의 실제 DB 저장, 여러 Job의 참조, 애플리케이션 재기동 후 원본 ZIP과 `.blend` 목록 보존을 확인했다. 실제 서버 JAR에서도 DB health `UP`, 두 `.blend` 파일 업로드·목록·상세·원본 ZIP 해시 일치, 경로 탈출 `422`와 파일 정리, 서버 재기동 후 재조회를 HTTP로 확인했다. 이 검증의 `.blend` 내용은 보관·전송용 합성 데이터이며 실제 Blender 렌더링 검증은 아니다.

테스트 컨테이너를 재생성한 뒤 명명 볼륨의 검증 데이터 보존을 확인했고 검증용 임의 스키마는 모두 정리했다. Compose 설정 문법과 `.env` 로더의 따옴표·등호 포함 값, 문자열 비실행 및 잘못된 줄 거부도 검사했다.

Scene Metadata 구현은 Windows, Microsoft JDK 21.0.10, Blender 5.2에서 `build :worker:installDist :server:blenderTest`를 실행해 서버 테스트 58개·Worker 테스트 3개와 실제 Blender 테스트 5개를 통과했다. 다중 `.blend`·Scene의 이름·프레임 범위, 한글·공백 경로, 누락·외부·패킹 에셋, 잘못된 Blender 파일, 동시·반복 조회, 원본 파일 해시 보존, 시간 초과 후 프로세스·임시 파일 정리와 외부 경로의 사용자 지정 분석 스크립트 실행을 확인했다. 리뷰 반영 후 Docker PostgreSQL 18.6에서 `:server:integrationTest`를 다시 실행해 통합 테스트 19개도 통과했다. 다른 OS·Blender 버전과 실제 대형 프로젝트의 분석 시간은 검증하지 않았다.

## 공식 도구 문서

- [Spring Boot 지원 환경](https://docs.spring.io/spring-boot/system-requirements.html)
- [Vite 시작하기](https://vite.dev/guide/)
- [Tailwind CSS Vite 연동](https://tailwindcss.com/docs/installation/using-vite)
- [PostgreSQL Windows 배포](https://www.postgresql.org/download/windows/)
- [PostgreSQL 공식 Docker 이미지](https://hub.docker.com/_/postgres)

Job 생성·조회 구현은 Windows, JDK 21, Docker PostgreSQL 18.6에서 `build :server:integrationTest --offline`를 실행해 서버 테스트 77개와 PostgreSQL 통합 테스트 22개를 통과했다. Worker 테스트 3개는 기존 결과가 최신으로 판정되어 재실행하지 않았다. 프레임 경계·상한, 정수 입력 형식, Scene·프로젝트 선택 오류, 실제 HTTP Pageable 연결, 생성 실패 롤백, 중복 생성 요청, 페이지 조회와 동시 Task 변경의 상태 집계를 검증했다. 실제 Blender 분석과 DB 저장을 함께 연결한 Job 생성의 전체 흐름은 이번 테스트에 포함하지 않았다.

Worker 등록·Heartbeat 구현은 Windows, JDK 21, Docker PostgreSQL 18.6에서 `build :worker:installDist :server:integrationTest --offline`와 종료 처리 보강 후 `:worker:test :worker:installDist --offline`를 실행해 서버 86개·Worker 8개·PostgreSQL 통합 24개 테스트를 통과했다. 유효·만료 경계·회수·다른 Worker의 Lease 검증, 취소와 동시 Heartbeat의 Job 잠금, 최초 Heartbeat 전 null 자원 조회, 정수 입력·단일 슬롯·인증 경로를 검증했다. 실행 작업을 차단한 테스트에서는 Heartbeat 지속·취소 및 소유권 거부 수신·실제 종료 전 슬롯 유지·통신 실패 후 재전송과 취소 실패 원인 보존을 확인했다. 테스트 DB의 임의 스키마에서 서버 JAR와 독립 Worker 두 프로세스를 기동해 별도 등록 ID·시스템 자원·기본 10초 Heartbeat 재갱신·현황 조회·미인증 401도 확인한 뒤 프로세스와 스키마를 정리했다. 실행 중 Heartbeat 테스트는 제어 가능한 실행 대역을 사용하며 실제 Blender 렌더링·프로세스 중단·취소 확인 API 연결은 #9·#12의 검증 대상이다.

Task 할당·시작 보고 구현은 Windows와 Docker PostgreSQL에서 `build :server:integrationTest --offline`를 실행해 서버 테스트 90개와 PostgreSQL 통합 테스트 32개를 통과했다. 최종 보강 후 `:server:integrationTest --offline`를 실행해 통합 테스트 33개를 통과했다. 두 Worker의 동일 Task 경합, 같은 Worker의 중복 claim, 서로 다른 프레임 동시 할당, 잠금 대기 중 취소, 슬롯 미보고·점유·만료 Attempt 차단, 실행 주기와 누적 Attempt 순번, 할당 롤백을 검증했다. 실제 HTTP 요청의 인증·입력·상태 코드와 시작 재보고·Lease 만료 경계도 확인했다. Worker 테스트는 Gradle의 최신 결과 판정으로 재실행하지 않았으며 실제 Blender 렌더링과 독립 Worker의 Pull 반복 실행은 이 검증에 포함하지 않았다.

Blender 실행·보고 구현은 Windows, Microsoft JDK 21.0.10, Blender 5.2.3 LTS, Docker PostgreSQL 18.6에서 `build :worker:installDist :worker:blenderTest :server:integrationTest --offline`를 실행해 서버 94개·Worker 11개·Blender 3개·PostgreSQL 35개 테스트를 통과했다. PNG·EXR·다중 레이어 EXR의 실제 CPU 렌더링, 원본 `.blend`와 카메라·해상도·샘플·출력 형식 유지, multipart EXR의 사용자 AOV 채널, 별도 Compositor 출력 억제, 누락·외부 에셋·영상 형식·실행 파일 오류와 렌더링 실패 보고를 확인했다. 실제 렌더링 중 취소 후 프로세스 종료·슬롯 반환, ZIP 경로·링크·충돌·CRC·크기 제한과 작업 공간 분리, 중복·충돌 보고 및 DB 재시작 후 보존도 검증했다.

테스트 전용 임의 DB 스키마에서 서버 JAR와 독립 Worker 두 프로세스를 기동해 프로젝트 업로드·Job 생성·두 프레임 렌더링·DB 실행 보고 2건·서버 로그 2개를 확인하고 프로세스와 스키마를 정리했다. 실행 보고가 Task 완료를 확정하지 않는 것도 확인했다. 다른 OS·Blender 버전, 실제 대형 프로젝트 및 네트워크 부하·대용량 로그 전송은 검증하지 않았다.

결과 업로드·완료 처리 구현은 Windows, JDK 21, Docker PostgreSQL 18.6, Blender 5.2.3 LTS에서 `build :worker:installDist :server:integrationTest :server:blenderTest :worker:blenderTest --offline`를 실행해 서버 단위·HTTP 테스트 100개, Worker 테스트 11개, PostgreSQL 통합 테스트 41개, 서버 Blender 테스트 6개와 Worker Blender 테스트 3개를 통과했다. Worker 단위 테스트 11개는 해당 전체 빌드에서 최신 결과로 판정됐으며 앞선 실행에서 통과했다. 마지막 파일 누락 방어와 다중 청크 검증 보강 후에는 관련 PostgreSQL·Blender 테스트를 다시 실행해 통과했다.

빈 파일·잘린 파일·PNG CRC 손상, EXR 청크 위치 오류, 중복·충돌 업로드와 완료 요청, Lease 만료·다른 Worker·소유권 교체·전송 중 취소, 커밋 실패 후 DB 롤백 및 파일 재사용, 서버 재시작 후 결과 보존을 검증했다. 실제 Blender가 생성한 PNG 및 9개 압축 방식의 단일·다중 레이어 EXR 총 19개 파일을 검사하고 원본 해시 보존을 확인했다. Worker 테스트는 HTTP 서버 대역으로 원본 전송·완료 요청과 실패·중단 시 미전송을 검증했다. 실제 서버·DB·독립 Worker를 모두 연결한 전체 흐름, 픽셀 전체 디코딩, 다른 OS·대용량 파일 전송은 이번 검증에 포함하지 않았다.

### 결과 제출 복구 설정 (#93)

아래는 설정 가능한 초기 정책이며 실측 최적값이 아니다. 단위 테스트와 실제 통합 실험의 구분은 [#93 검증 기록](docs/verification/result-recovery-93.md)을 참고한다.

| Worker 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `WORKER_SUBMISSION_MAX_ATTEMPTS` | `10` | 최초 요청을 포함한 한 복구 라운드의 전체 HTTP 요청 수 상한. 심사·중단 보고·업로드·완료를 합산 |
| `WORKER_SUBMISSION_MAX_SECONDS` | `300` | 한 라운드에서 추가 요청을 시작할 수 있는 경과 시간 상한. 진행 중 요청은 기존 HTTP 제한 시간 5초까지 끝날 수 있음 |
| `WORKER_SUBMISSION_INITIAL_DELAY_MILLIS` | `1000` | 일시 오류 후 최초 대기. 이후 2배 증가 |
| `WORKER_SUBMISSION_MAX_DELAY_MILLIS` | `30000` | jitter를 포함한 실제 대기 상한 |
| `WORKER_RESULT_PRESSURE_BYTES` | `10737418240` | 전용 복구 작업 영역의 보관 압력 기준 10GiB |
| `WORKER_S3_MULTIPART_TEST_ENABLED` | `false` | S3 직접 전송 TEST가 켜진 경우만 허용하는 실험 분기. NORMAL 최종 확정 지원, CANDIDATE는 검증 후 보존 대기 |
| `WORKER_S3_MULTIPART_THRESHOLD_BYTES` | 미지정 | Multipart TEST 활성 시 양수를 직접 지정. 새 파일이 이 크기 이상이면 Multipart, 기존 PUT 영수증은 PUT 유지 |
| `WORKER_S3_MULTIPART_PART_BYTES` | 미지정 | Multipart TEST 활성 시5MiB~5GiB를 직접 지정. 운영 기본 part 크기를 정한 것이 아님 |

대기는 1→2→4→8→16→30초를 기준으로 0~20% jitter를 더하고 실제 간격을 30초 이하로 자른다. 모든 수치 설정은 양수이며 기간은 최대 365일, 최초 대기는 최대 대기 이하여야 한다. HTTP 전송 실패 또는 408/429/5xx만 재시도한다. 인증 거부·로컬 파일 오류·손상된 응답은 반복하지 않는다. 렌더 자동 재시도 예산은 바꾸지 않는다.

결과와 복구 기록은 `WORKER_WORK_DIRECTORY/result-recovery`에 저장한다. 이 전용 영역에는 렌더 준비 파일도 포함된다. 미확정 원본을 날짜나 용량 때문에 자동 삭제하지 않는다. 보관 압력에 도달하거나 복구 상태를 확인하지 못하면 로그를 남기고 신규 claim을 보류한다. 이미 진행 중인 파일이 기준을 초과할 수 있으므로 10GiB의 엄격한 quota 보장은 아니다. 디스크 I/O 실패는 원인을 남기고 기존 파일을 지워 우회하지 않는다.

소진된 제출은 매 Heartbeat마다 새 라운드를 시작하지 않는다. 프로세스 기동, 통신 실패 후 첫 Heartbeat 성공 또는 처음 확인한 실행 권한 거부에서 보관 결과를 다시 심사한다. 복구 비밀값이 담긴 로컬 기록을 공개하거나 측정 artifact에 포함하지 않는다. 프로세스 생성 직후 식별 기록을 쓰기 전에 강제 종료돼 실제 종료를 확인할 수 없으면 신규 작업을 보류한다. 영구 미복귀 실행의 강제 정리 정책은 아직 없다.

실제 종료가 확인되고 서버가 지정한 과거 Task·Attempt의 삭제를 명시적으로 응답하면 `HELD_TARGET_REMOVED`로 별도 보관한다. 해당 기록은 진행 중 제출 슬롯을 점유하지 않지만 10GiB 압력에 계속 포함된다. 압력 기준에 도달하면 슬롯 0을 보고하고 신규 claim을 중단한다. 파일은 자동 삭제하지 않는다. 일반 404나 서버 전체 장애만으로 이 상태로 전환하지 않는다. [추가 확정 정책](docs/state-model.md#결과-제출-복구와-이전-결과-채택-93)을 따른다.


### TEST Long Polling과 중앙 배정 검증 (#110~#113)

기본 실행 모드는 계속 PULL이다. #112에서 WorkerApplication의 중앙 Long Polling 수신을 실제 Blender 렌더링에 연결했다. Worker는 복구 비밀값과 수신 기록을 로컬에 내구성 있게 저장하고, 서버의 멱등 수신 확인과 비밀값 바인딩에 성공한 뒤에만 렌더링을 시작한다. #113에서는 실제 서버·PostgreSQL·Worker·Blender를 연결한 장애 복구 검증을 완료했다. 검증 범위와 환경 제약은 [#113 상세 보고서](docs/verification/113-central-recovery.md)를 따른다.

서버의 별도 수신 경로는 기본 비활성이다. 검증 때만 서버 실행 인자 `--rendergrid.worker.test-long-poll-enabled=true --rendergrid.scheduler.assignment-mode=CENTRAL_LONG_POLL`을 함께 지정하고 Worker에도 `WORKER_ASSIGNMENT_MODE=CENTRAL_LONG_POLL`을 설정한다. 서버 대기 초기값은 30초이고 WorkerTaskReceiver의 응답 제한은 35초다. 프록시를 두면 응답 제한을 35초보다 여유 있게 설정한다. 기존 claim·일반 HTTP·Heartbeat 설정은 유지한다.

서버는 Worker당 DeferredResult 하나만 보관하고 DB 트랜잭션 밖에서 대기한다. 준비된 Task가 있으면 중앙 루프가 FIFO·Fastest로 배정하고 커밋 후 전달한다. 전달할 입력이 없으면 30초 후 204다. HTTP로 임의 배정을 게시하는 API는 없다. 전달에 실패하면 DB에 남은 동일한 유효 ASSIGNED Attempt를 재전달하며 새 Attempt를 만들거나 Lease를 연장하지 않는다. API 및 오류 계약은 [API 명세](docs/api-spec.md)를 따른다.

`WorkerTaskReceiver`는 WorkerApplication의 TEST 중앙 모드에서 사용하는 수신 클라이언트다. receive 대기 중에도 WorkerHeartbeat는 독립 실행한다. 204 후 다음 호출은 바로 가능하고 비정상 연결만 지수 Backoff/Jitter를 적용한다. 재연결 범위는 기본 500ms~30초이고 생성자에서 변경할 수 있다. 종료 시 close로 HTTP 대기와 Backoff를 중단한다. 이것은 측정으로 확정한 최적 재연결 간격이 아니다.

검증 명령: `.\gradlew.bat :server:test :worker:test`. 실제 HTTP 수신 테스트에는 30초 timeout 시험이 포함된다. PostgreSQL 회귀는 TEST_DB_URL/TEST_DB_USERNAME/TEST_DB_PASSWORD를 검증 DB에 지정하고 `:server:integrationTest`를 실행한다.


중앙 배정 설정은 서버 단위다. 기본 `rendergrid.scheduler.assignment-mode=PULL`에서 기존 Worker 실행을 유지한다. CENTRAL_LONG_POLL에서는 claim을 거부하고 명시적인 TEST 수신 요청만 배정 후보로 사용한다. PULL 모드의 Worker를 중앙 서버에 연결하면 claim이 409로 거부되므로 서버와 Worker 양쪽 모드를 일치시킨다. 모드는 기동 시 선택하며 런타임에 섞어 쓰지 않는다.

| 설정 | 초기값 | 역할 |
|---|---|---|
| rendergrid.scheduler.assignment-mode | PULL | 신규 배정 경로 선택 |
| rendergrid.scheduler.scan-interval | 1s | 누락 이벤트·재시도 준비 시각의 DB 보완 검사 |
| rendergrid.scheduler.assignment-batch-size | 64 | 단일 실행 상한. 남은 실행은 후속 작업으로 이어짐 |

마이그레이션 V9가 worker.idle_since를 추가한다. 기존 Worker는 다음 유효한 Heartbeat 후 중앙 후보가 된다. CPU 코어 수 미보고는 알려진 Worker보다 뒤이며 같은 코어는 오래 IDLE인 순서, 이후 ID 순서다. TEST 중앙 배정을 실제 렌더 운영 기본값으로 전환하지 않는다. #112의 수신 확인과 DB 기반 재전달을 포함해 #113에서 모드 전환·롤백을 검증했다. 같은 Attempt의 재수신은 기존 로컬 기록과 비밀값을 재사용하며 중복 실행을 막는다. 미기동 수신 기록과 실제 실행 기록의 재시작 복구 절차는 [아키텍처](docs/architecture.md)를 따른다.

### TEST S3 Worker 전송 (#159)

두 실제 Worker의 [S3 후보 경합 검증](docs/verification/worker-s3-candidate-race-159.md)은 최초 관측 gate 실패를 보존하고, 상태·저널·실제 PID gate 보완 뒤 두 시나리오를 통과했다. 이전 결과의 채택 후 대체 렌더의 제품 stop·종료 확인·슬롯 반환과, 대체 결과가 먼저 완료됐을 때 기존 성공 보존을 확인했다. 실제 동시 취소·삭제나 다른 후보 경쟁까지 보장하지 않는다.

후속 [Job 취소·삭제 검증](docs/verification/worker-s3-candidate-deletion-159.md)은 취소 우선/채택 우선 두 선후관계에서 late adopt 처분, pending-stop 삭제 거부, stopped/ack 응답 유실 뒤 서버 확인 기준, exact S3 소유권 HELD 인계를 확인했다. 무작위 동시 잠금 경합이나 GC·운영 활성화를 검증한 결과는 아니다.

[두 과거 S3 후보의 동시 adopt 검증](docs/verification/worker-s3-competing-candidates-159.md)은 최초 입력 로딩 실패를 보존한 뒤 짧은 소유 루트와 사전 경로 검사로 한 번 재검증했다. TEST 하네스로 유도한 실제 PostgreSQL Lock 경합에서 단일 Output·승자/패자 멱등성·exact version 바이트 보존과 대체 Worker의 실제 제품 중단을 확인했다. 무작위 운영 경합과 스토리지 권한·보존 gate 전체를 검증한 결과는 아니다.

서버와 Worker의 공통 PNG/EXR 검증기와 내구성 영수증을 사용한 TEST 단일 PUT 자동 경로를 추가했다. 기본값은 기존 HTTP이며 명시적 opt-in만 사용한다. 초기 실제 FAIL은 보존했다. 새 재현에서 테스트 입력의 외부 브러시 참조를 확인해 fixture만 수정했고, 실제 Worker/Blender PNG1프레임의 자동 PUT·검증·확정·다운로드 SHA 일치를 확인했다. 이후 NORMAL PNG의 다섯 종료/응답 유실 지점에서 실제 JVM 재시작을 확인했다. 네 경로는 완료했고 version 없는 경로는 HELD로 보존했다. CANDIDATE의 모든 경합·취소·전원 장애와 운영 활성화는 미검증이다. [실제 재시작의 범위와 한계](docs/verification/worker-s3-restart-159.md)를 따른다.

별도 [Worker Multipart 첫 단계](docs/verification/worker-multipart-159.md)는 고정 part와 성공 ETag를 보존한다. 후속 [NORMAL 최종 확정](docs/verification/s3-multipart-normal-finalizer-159.md)은 실제13MiB EXR 파일 fixture로 Output 생성과 Reader SHA, commit 후 HTTP503 대역 뒤 동일 Output 재조회·ACK 정리를 확인했다. WorkerApplication/Blender 실행이나 OS 재시작 검증은 아니다. **CANDIDATE Multipart 채택은 계속 미지원이며 원본과 기록을 보존하고 claim을 차단한다.** 일반 서비스 설정으로 사용하지 않는다. HTTP_DISK/PULL와 S3 TEST 비활성 기본값은 유지한다.

[최초 실제 WorkerApplication+Blender 검증](docs/verification/worker-multipart-e2e-159.md)의 projection 오류 FAIL은 보존했다. 별도 승인된 [후속 정상 검증](docs/verification/worker-multipart-e2e-followup-159.md)은 새 EXR 렌더→NORMAL Multipart→Output/Job 완료→Reader SHA→저널 정리와 다음 claim 재개를71.562초 PASS로 확인했다. FINAL_ACK 순간 파일과 HTTP204 수신의 직접 관측, 실제 재시작/장애 경합과 운영 활성화는 이 결과에 포함하지 않는다.

별도 [실제 NORMAL Multipart Worker 재시작 검증](docs/verification/worker-multipart-restart-159.md)은 최종 DB commit 응답을 TEST proxy로 보류한 뒤 자기 Worker를 강제종료·재기동하여 같은 Output/version 재사용, ACK 정리와 Reader SHA를63.781초 PASS로 확인했다. part/Complete 중단, CANDIDATE Multipart와 운영 활성화를 검증한 것은 아니다.

[part 성공 영속화 뒤 실제 재시작](docs/verification/worker-multipart-part-restart-159.md)은 part1 ETag 저장과 part2 Storage 전달 전 보류 경계에서 Worker를 재기동해, 같은 uploadId로 part1을 건너뛰고 Output/Reader/다음 claim까지54.609초 PASS를 확인했다. Complete 응답 불명은 기존 HELD 단위 근거만 있으며 실제 장애 검증은 후속이다.

별도 [Complete 응답 불명 실제 검증](docs/verification/worker-multipart-complete-unknown-159.md)은 서버 VERIFIED commit 뒤 응답을 받지 못한 Worker를 재기동하여, 로컬 HELD/원본 보존/claim 차단을54.437초 안전 PASS로 확인했다. Output0이며 자동 완료는 BLOCKED다. 서버 검증 성공과 Worker 정보 유실을 구분하고 자동 복구 기능은 추가하지 않았다.

후속 [NORMAL 상태 조회 복구](docs/verification/worker-multipart-status-recovery-159.md)는 현재 권한과 동일 plan/manifest/uploadId를 읽기 전용으로 대조한 경우에만 Complete 불명 기록을 재개한다. 실제 Worker 재시작에서56.187초 PASS로 Output/Reader/ACK/다음 claim을 확인했다. 일반 HELD·CANDIDATE를 해제하지 않으며 prefix endpoint와 운영 활성화는 지원 범위가 아니다.

[권한 상실 경계 검증](docs/verification/multipart-status-finalize-stale-159.md)은 status 전 기본 Lease 자연만료의409/HELD 보존을 확인했다. status 성공 뒤 실제 취소202는 관측했지만 finalizer 거부 이전의 하네스 조기 판정으로 전체 FAIL이며, 취소 뒤 finalizer의 실제 거부는 미검증이다.

별도 승인된 [B-only 후속 검증](docs/verification/multipart-status-finalize-stale-followup-159.md)은 status 응답을 보류 후 원문 전달하도록 TEST gate를 바로잡았다. 실제 취소202 뒤 finalizer409/TASK_OWNERSHIP_INVALID 전달과 FINISH_STARTED HELD/원본 보존/Output0을67.109초 안전 PASS로 확인했다. 이전 FAIL과 A 결과는 그대로 보존한다.

[자동 만료·재할당 후 과거 NORMAL 결과 검증](docs/verification/multipart-status-reassignment-159.md)은 기본 60초 Lease와 5초 스캐너로 A의 EXPIRED/재시도 예약을 관측했다. 새 Worker B의 Attempt로 재할당된 뒤 A의 status와 별도 finalize가409로 거부되고 원본은 HELD 보존됐다. B의 단일 S3 Output/Reader SHA가 유지되는151.031초 안전 PASS이며 CANDIDATE Multipart나 운영 활성화 검증은 아니다.

[수동 재실행 회차 변경 후 과거 NORMAL 결과 검증](docs/verification/multipart-execution-round-fencing-159.md)은 기본 재시도 소진 뒤 실제 retry API로 round1→2를 확인했다. 중간3회는 렌더 없는 HTTP Worker fixture이며 A/B는 실제 Worker와 Blender다. 과거 status/finalize409·HELD 보존과 새 회차 B의 단일 Output/Reader SHA를406.047초 안전 PASS로 확인했다.

[STATUS 성공 뒤 회차 변경 TOCTOU 검증](docs/verification/multipart-status-round-toctou-159.md)은 실제 PG/HTTP와 TEST 전용 시계를 사용했다. round1의200 응답을 완전히 수신한 뒤 실제 retry API로 round2를 만들자 별도 finalizer TX가 과거 결과를409로 거부했다. 모델 저장소 근거를 사용한36.562초 PASS이며 실제 Worker/S3/저널 복구 E2E는 아니다.

[S3 삭제 소유권/FK 감사](docs/verification/s3-deletion-ownership-audit-159.md)는 기존 V16/V19 인계가 이미 삭제 참조를 처리함을 확인하고, V20 MP 전체 근거와 V21 확정 Output proof를 실제 PG42개로 검증했다. 제품 변경 없이45.063초 PASS이며 HELD 보존은 S3 객체 삭제/GC 실행을 뜻하지 않는다.

[HELD S3 읽기 진단](docs/verification/held-s3-gc-readiness-159.md)은 오프라인 projection의 live 참조/불명확 상태/부족한 gate를 분류한다. 모든 결과는 canDelete=false이며 실제 객체 삭제·GC나 운영 권한 검증을 구현한 것은 아니다.

[결과 전송 최적화 현황 감사](docs/verification/transfer-optimization-status-audit-159.md)는 main의 구현과 기존 실측을 구분한다. NORMAL Multipart의 실제 완료·복구는 검증됐지만 같은 입력의 HTTP/단일 PUT/Multipart 성능 비교는 남아 있다. 기존 약13MiB 측정의 서버 본문 우회와 서버 CPU 개선 미입증을 함께 정리하고, 새 실행 없이 다음 최소 비교안을 제안한다.

후속 [동일 EXR3경로 비교](docs/verification/http-s3-multipart-three-arm-159.md)는 warmup3회와 ABC/BCA/CAB9회에서 모두 완료·Reader SHA를 확인했다.72.047초 PASS이며 API fixture 비교다. 약13MiB에서 upload 중앙값은 HTTP422.243/단일 PUT159.637/Multipart451.041ms였다. 서버 CPU 감소와 달리 client·Storage CPU 및 전체 client 구간은 증가했으므로 대용량·운영 성능 개선으로 확대하지 않는다.

[256MiB 사전 용량 gate](docs/verification/transfer-256mib-capacity-gate-159.md)는 기존 host128MiB 상한이 입력1개보다 작아 생성·전송 전 BLOCKED로 판정했다. 실제 생성·전송은0이며 복사/메모리/논리 재읽기 근거와 별도 승인이 필요한 자원 한도 대안을 정리했다.

[Multipart 저널 hash 비용 계측 준비](docs/verification/multipart-journal-hash-cost-159.md)는 save→load→verify의 재읽기를 조사했다. 작은 JFR 센서의 최초 실패와 한정 재검증 실패를 보존하고 중단했으며13MiB 실제 probe는0회다. 소스 유도 횟수와 미계측을 구분한 부분 Draft이고 제품 검증/cache/내구성 정책은 바꾸지 않았다.

별도 승인한 [JFR 센서 원인 분리와13MiB 후속 관측](docs/verification/multipart-journal-hash-cost-followup-159.md)은 통제 센서2회 뒤 로컬 probe1회를10.718초 PASS로 마쳤다. 실제 save11/verify19/write10과 whole-hash20F=273,711,420B를 관측했다. opens는NO_SENSOR이며 논리 read를 물리I/O나 S3 비용으로 해석하지 않는다. 제품 최적화는 하지 않았다.

[반복 SHA 감축 안전성 설계](docs/verification/repeated-sha-safety-design-159.md)는 현재 full 검증을 유지하고 순수 receipt 조회/행동 전 검증 분리의 TEST-only 동등성 검증을 다음 후보로 제안한다. 원본 불변성·metadata cache·동일 ACK shortcut을 보장으로 가정하지 않으며 이번에는 코드·테스트·실험을 실행하지 않았다.

[B 구조 조회 행동 동등성 검증](docs/verification/receipt-view-equivalence-159.md)은 자기3B fixture의5case를 한 번 실행했다. 테스트5PASS는 일시적 변조 복원에서 A/B 비동등 반례를 기대대로 검출한 결과다. 현재 안전 제거 S=0/A유지이며 조건부 모델 S1을 제품 절감으로 취급하지 않는다.13MiB 추가 probe와 제품 최적화는 하지 않았다.

[C안 handle·snapshot 실현 가능성 감사](docs/verification/immutable-source-feasibility-159.md)는 A 유지/B 비권고를 전제로 Windows 공유 제한 handle의 작은 TEST-only 검토를 다음 후보로 제안한다. 표준 FileLock·read-only 속성을 불변성으로 간주하지 않으며 제품 C 채택은 HOLD다. 이번에는 공식 문서와 소스만 대조했고 코드 변경·실험·새 테스트는 없다.

[C1 Windows read handle 검증](docs/verification/windows-read-handle-preflight-159.md)은 최초 Microsoft JDK 불일치 BLOCKED 원장을 보존한다. 별도 승인된 Temurin21.0.11+10/NTFS에서 소형 suite1회는 기대 결과10개/미검증1개를 기록했다. 기존 writer와 writer close 뒤 남은 mapping에서는 보호 open 자체가 거절됐으므로 mapping 쓰기 차단으로 일반화하지 않는다. 제품 C 채택은 HOLD이며 SHA 감축은 없다.

[동일 보호 handle 연결 모델](docs/verification/protected-source-chain-159.md)은 synthetic PNG70B에서 whole SHA/JDK 디코딩/범위 digest·재조립/독립 cursor·close 모델10case를1회 통과했다. 제품 parser/Multipart/HTTP 전송은 연결하지 않았고 EXR도 미검증이다. 기존 parser의 Path 재open과 공유 channel의 interrupt/consumer 수명 gate가 남아 C1 제품 도입과 SHA 감축은 HOLD다.

[제품 parser cursor 입력 seam](docs/verification/output-validator-cursor-159.md)은 기존 Path API를 유지하고 caller 소유 FileChannel 입력을 추가했다. 실제 PNG/EXR parser를 변경 전 Path·변경 후 Path·보호 channel로36입력 대조하고 cursor/수명3항목과 기존 테스트6메서드를 제한 JVM에서 확인했다. Gradle 전체 실행은 아니며 Worker 연결·interrupt/consumer 수명·SHA 감축은 여전히 미완료다.

[공유 channel 수명 TEST](docs/verification/shared-channel-lifetime-159.md)는 최초 사전검사 FAIL을 보존하고 별도 승인 후 실제 parser·bounded view 시험1회에서 기대 결과10개를 확인했다. 이미 interrupt된 thread의 read 진입이 공유 channel을 닫고 peer·완료 claim을 거부하는 것을 관측했다. native blocked read 경합은 미재현, 실제 HTTP publisher 취소는 미검증이다. 제품 변경·SHA 감축 없이 C1 통합 HOLD를 유지한다.

[실제 HTTP publisher와 보호 source 수명](docs/verification/http-protected-source-lifetime-159.md)은 소형 loopback HttpClient 요청4개를1회 실행했다. future·구독 취소 뒤500ms 동안 stream close가 관측되지 않았고 caller 정리 뒤 같은 Source/publisher의 명시적 재구독은200/SHA 일치였다. native blocked read·자동 retry·제품 Worker 연결은 미검증이며 C1 제품 통합과 SHA 감축은 HOLD다.

[단일 보호 Source owner 연결 TEST](docs/verification/protected-source-owner-159.md)는 최초 handshake FAIL을 보존한다. 별도 승인 후 producer gate로 범위를 한정한1회 실행에서 같은 channel의 실제 PNG/EXR parser·SHA·HTTP와 취소·명시적 재구독·INVALID·cooperative drain·새 generation6항목을 확인했다. 취소 요청의 서버 prefix는 NOT_OBSERVED, native block/timeout drain은 미검증이며 C1 통합·SHA 감축은 HOLD다.

[Worker Source session 연결 설계](docs/verification/worker-source-session-migration-159.md)는 현재 open·검증·영속화·권한 경계와 D1~D5 도입안을 정리한다. 실제 업로드 연결 전에 보호 mode의 영속 재진입과 ACK·discard 수명이 필요하며, native I/O 종료와 플랫폼 지원은 미해결 gate다. 이번은 문서만 작성했고 구현·새 테스트·실험은 없으며 A 전체 SHA와 C1 HOLD를 유지한다.

[D1 비활성 Source session 계약](docs/verification/inactive-source-session-d1-159.md)은 기존 caller를 연결하지 않는 worker 내부 타입3개를 추가했다. 보호 opener는 모든 플랫폼에서 UNSUPPORTED이며 일반 channel 수명·범위·오류 계약15항목만 제한 JVM에서 확인했다. 실제 보호 획득·native blocked I/O·Worker 통합은 미검증이고, 기존 full SHA와 C1 HOLD를 유지한다.

[D1 JUnit 등록과 플랫폼 계약 검토](docs/verification/source-session-junit-platform-review-159.md)는 기존 15개 계약 adapter와 admission 경계 2개를 JUnit 소스로 등록한다. Gradle의 build/test JVM 동시 실행이 승인된 Job active1 제한과 충돌하여 컴파일·discovery·실행은 미검증이다. 제품 코드·opener·검증 횟수는 그대로이며 D2는 시작하지 않았다.

이후 별도 승인된 단일 JVM Jupiter 경로는 javac 시작 직후 Job PID 목록 센서가2개를 보고하여1회 안전 중단됐다. 재시도는 없고 Jupiter 실행0회이므로17개 계약의 실제 검증은 여전히 미완료다. 새 FAIL 원장은 위 보고서에 별도로 보존했다.

[Job 진단의 순수 합성 검증](docs/verification/windows-job-model-synthetic-159.md)은 decoder29개와 상태/오류 보존19개를 Python으로1회 확인했다.48개 PASS_SYNTHETIC_ONLY이며 실제 WinAPI/Job/JVM이나 JUnit17개 성공을 의미하지 않는다. 과거 PID2 관측 원인은 미확정이고 C1 HOLD를 유지한다.

[실제 Windows Job 검증 계획](docs/verification/windows-job-live-verification-plan-159.md)은 자식 없는 소유 Job 기준선1회를 다음 승인 후보로 제안한다. 기존 runner의 자동 javac/JUnit 연결, 정리 deadline, 관측 비용·민감정보·수명 빈틈을 먼저 보완해야 한다. 이번에는 문서만 작성했고 실제 실행·새 테스트는0회다.

[G1 전용 TEST 도구](docs/verification/g1-empty-job-tool-159.md)는 기존 JVM runner와 분리된 자식0개 Job 기준선 경로를 구현했다. AST 경계13항목만 확인했고 실제 G1·WinAPI·Job 실행은0회다. native timeout 위험과 완료 receipt 조건을 별도로 리뷰·승인하기 전에는 실행하지 않는다.

[별도 승인된 G1 실제1회](docs/verification/g1-empty-job-run-159.md)는 두 빈 snapshot과 active1/512MiB/단일 affinity 재조회, 자기 Job close·receipt SHA를 확인해 PASS_JOB_BASELINE_ONLY였다. child/JVM/JUnit은0회이며 과거 PID2 원인은 미확정이다. G2나 다음 실행은 시작하지 않았다.

[G2 고정 비Java helper 도구](docs/verification/g2-single-helper-tool-159.md)는 별도 controller/helper와 handle 수명·marker protocol을 구현했다. 최종 AST17항목만 확인했고 실제 G2/helper/WinAPI 실행은0회다. native 생성 결과 불명·정리 위험을 리뷰하고 별도 승인하기 전 실제 실행은 HOLD다.

[G2 생성 소유권 P1 후속](docs/verification/g2-create-ownership-p1-159.md)은 Create→Assign 사이 고아 위험을 현재 방식으로 보장할 수 없어 실행을 BLOCKED로 잠갔다. 순수 오류 모델37개만 PASS_SYNTHETIC_ONLY이며 생성 시 Job 할당 대안은 아직 미구현·native 미검증이다. 실제 G2/helper 실행0회, C1 HOLD를 유지한다.

[G2 생성 시 Job 할당 TEST 구현](docs/verification/g2-job-list-creation-contract-159.md)은 JOB_LIST/STARTUPINFOEXW adapter와 공유 순수 절차를 추가했다. 별도 합성 suite37개만 통과했고 native adapter는 import/실행하지 않았다. caller handle 수명 통합과 native 보증이 없어 G2 BLOCKED를 유지한다.

[G2 controller 수명 통합](docs/verification/g2-controller-lifecycle-integration-159.md)은 factory lease와 Resume/handshake/정리/receipt를 공유 절차에 연결했다. 소스별 합성2회(초기61·최종63), 최종 AST20조건만 확인했고 실제 native 실행0회다. attribute 수명 불명이면 Job close도 보류하며 G2 BLOCKED와 C1 HOLD를 유지한다.

[G2 실행 전 안전성 리뷰](docs/verification/g2-pre-execution-safety-review-159.md)는 factory budget 누락과 UNKNOWN 자원·creator 사망 위험을 P1 blocker로 남겼다. snapshot 진단 실패의 최초 원인 보존만 수정하고 순수68개를 확인했다. native 실행0회이며 G2 BLOCKED/NO-GO를 유지한다.

[G2 R1/R5 보완](docs/verification/g2-budget-custody-followup-159.md)은 factory 전후 예산과 cleanup-only 구분, 초기 확정 불변 lease의 제한적 정리를 추가했다. 소스별 순수2회(최초176·최종178)/최종 AST24조건만 확인했으며 실제 native0회다. UNKNOWN·creator 사망·hang·OOM의 P1은 남아 G2 BLOCKED를 유지한다.

[G2 잔여 native P1 독립 리뷰](docs/verification/g2-native-residual-risk-review-159.md)는 Job List·마지막 Job handle·creator 종료의 공식 계약과 UNKNOWN 참조 보존을 구분했다. 이번에는 문서만 추가했고 신규 테스트·실제 native 실행은0회다. 열린 Job 보류와 pin은 회수 보증이 아니므로 G2 BLOCKED/NO-GO와 C1 HOLD를 유지하며 위험 수용을 사용자 대신 결정하지 않는다.

[G2 source 증거 P2 보완](docs/verification/g2-source-preflight-integrity-159.md)은 외부 clean Git snapshot과 로컬11개 byte manifest를 결합하는 TEST-only 계약을 추가했다. 단일 pure suite는41개 중40 PASS·1 FAIL로 중단했고 기존178 회귀는 NOT_RUN이다. AST 식별자 검사 false positive를 보존했으며 collector/native 실행0회, G2 BLOCKED를 유지한다.

[G2 Call 기반 AST 후속](docs/verification/g2-call-ast-followup-159.md)은 정상 `system` 변수를 허용하고 금지 호출·alias를 분석하도록 TEST 검사만 바꿨다. 새 단일 suite도 alias 분석 상한에서41개 중40 PASS·1 FAIL로 중단했다. 신규44 반례와 기존178 회귀는 NOT_RUN이며 native0회/G2 BLOCKED를 유지한다.

[G2 alias 출처 분리 회귀](docs/verification/g2-alias-domain-regression-159.md)는 위험 namespace/callable만 추적해 일반 `item.parent` 순회를 분리했다. 새 source의 단일 순수 suite272개(P2 39·구조2·기존 반례44·새 반례9·회귀178)가 PASS_SYNTHETIC_ONLY였고 AST24/24·import 부재 assertion 도달을 확인했다. 두 과거 FAIL은 불변이며 native0회/G2 BLOCKED를 유지한다.

[PS→Python 증거 경계 리뷰](docs/verification/g2-preflight-wire-review-159.md)는 marker CreateNew·사전 읽기 예약·build 정수 타입·Git 전 checkout guard를 TEST-only로 보완했다. 새20개 golden/fake와 기존272개가 단일 순수 suite292 PASS였으며 실제 PS/Git 수집·native는0회다. 디렉터리 배타 소유권/외부 실행·자원 및 native P1은 미해결이므로 G2 BLOCKED를 유지한다.

[S5/S6 소유권·외부 실행 책임 리뷰](docs/verification/g2-s5-s6-ownership-executor-review-159.md)는 root 배타 생성과 PS/Git 실행·출력·시각·합산16MiB의 미입증 경계를 정리했다. 이번에는 실행 코드/테스트 변경0·신규 검증 실행0이며 별도 정적 원장만 추가했다. Python G2의 BLOCKED가 독립 PS collector까지 차단하는 것은 아니므로 실제 수집/G2는 승인하지 않고 NO-GO를 유지한다.
