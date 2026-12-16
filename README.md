# RenderGrid

Blender 렌더링 작업을 프레임 단위로 분할하고, 여러 Worker에 배정해 실행 상태·장애 복구·결과 확정을 관리하는 분산 렌더링 시스템

> **개인 프로젝트 · 2026.10.29 ~ 진행 중**  
> 실제 VFX 업무에서 사용했던 분산 렌더링 도구의 도메인을 바탕으로, 백엔드의 작업 스케줄링·동시성 제어·장애 복구를 직접 설계하고 검증하기 위해 개발했습니다.

## 목차

1. [프로젝트 소개](#-1-프로젝트-소개)
2. [주요 기능](#-2-주요-기능)
3. [시스템 아키텍처](#-3-시스템-아키텍처)
4. [프로젝트 구조](#-4-프로젝트-구조)
5. [핵심 설계](#-5-핵심-설계)
6. [기술 스택](#-6-기술-스택)
7. [트러블 슈팅](#-7-트러블-슈팅)
8. [회고](#-8-회고)

## 🧭 1. 프로젝트 소개

### 프로젝트 기간

2026.10.29 ~ 진행 중

### 배경

- Blender의 프레임 렌더링은 실행 시간이 길고, 서로 다른 Worker가 작업을 분담하는 동안 장애·중복 실행·결과 제출 실패가 발생할 수 있습니다.
- 단순히 프레임을 나누는 것만으로는 재시작 이후 작업 복구나 늦게 도착한 결과의 정합성을 보장하기 어렵습니다.
- 이전 VFX 실무에서 Deadline과 같은 분산 렌더링 도구를 사용한 경험을 바탕으로, 익숙한 작업을 소재로 서버 중심의 분산 작업 관리 시스템을 구현했습니다. **기존 실무의 비효율을 해결하기 위한 사내 도구가 아닌 개인 포트폴리오 프로젝트입니다.**

### 목표

- 사용자가 Scene과 프레임 범위를 지정하면 서버가 렌더링 Job을 프레임별 Task로 분리합니다.
- 서버가 Worker의 작업 권한과 실행 시도 이력을 관리하고, 장애 상황에서 안전하게 재할당합니다.
- 결과 업로드와 실제 DB 확정을 분리해 응답 유실·중복 제출·취소 경합에도 정합성을 유지합니다.
- 서로 다른 작업 배정 정책을 실제 Blender 실행으로 비교하고, 실험 결과에 따라 기본 정책을 결정합니다.

## 🚀 2. 주요 기능

| 기능 | 설명 |
| --- | --- |
| 프로젝트 관리 | ZIP 업로드, `.blend` 파일·Scene 분석, 프로젝트 재사용·삭제 |
| Job 생성 | Scene별 프레임 범위 지정, 다중 Scene 일괄 Job 생성 및 원자적 처리 |
| 작업 배정 | 프레임별 Task 생성, Worker HTTP Pull, Worker당 단일 실행 슬롯 |
| 렌더 실행 | 독립 Java Worker에서 Blender Cycles CPU 렌더링 수행 |
| 장애 복구 | Heartbeat·Lease 기반 Worker 장애 감지, 미완료 Task 재할당, 실행 시도 이력 유지 |
| 작업 제어 | 작업 취소, 자동 재시도, 실패 프레임 수동 재실행, 부분 완료 결과 유지 |
| 결과 조회 | 프레임별 상태·Attempt 로그·Worker 현황 확인, PNG·EXR 결과 조회·다운로드 |
| 별도 검증 기능 | 중앙 Long Polling·Fastest 스케줄러와 S3 직접 전송·Multipart 복구는 TEST 경로에서 실험 |

## 🏗️ 3. 시스템 아키텍처

```mermaid
flowchart TB
    UI["Web Dashboard<br/>React · TypeScript"] -->|HTTP| API["Spring Boot Server<br/>API · Metadata · Scheduler"]
    API -->|State / Lock / Lease| DB[(PostgreSQL)]
    API -->|Project / RenderOutput| DISK[(File Storage · HTTP_DISK)]
    API -->|Analyze .blend| META["Blender Metadata Process"]
    W1["Worker A · Java + Blender"] -->|Pull / Heartbeat / Result| API
    W2["Worker B · Java + Blender"] -->|Pull / Heartbeat / Result| API
```

위 그림은 주요 책임을 단순화한 것으로, 결과 업로드는 서버가 검증·확정하는 HTTP 경로를 따른다. 자세한 구성은 [아키텍처 문서](docs/architecture.md)를 참고한다.

### 요청 흐름

1. 사용자가 프로젝트 ZIP을 업로드하고 `.blend` 파일의 비동기 분석을 요청한다.
2. 서버가 Scene 정보를 PostgreSQL에 저장하고, 선택한 프레임 범위를 Job과 Task로 생성한다.
3. Worker가 Heartbeat로 상태를 보고하고 HTTP Pull로 실행 가능한 Task를 요청한다.
4. 서버는 DB 잠금 아래 현재 Worker·Task 상태를 확인하고 Attempt 및 Lease를 발급한다.
5. Worker가 Blender로 렌더링하고 결과와 실행 상태를 서버에 보고한다.
6. 서버가 제출 자격·결과 파일·현재 실행 회차를 확인한 뒤 Task/Job 상태를 확정한다.

## 📁 4. 프로젝트 구조

```text
render-grid/
├── server/                 # Spring Boot API, Scheduler, Job/Task/Attempt, 결과 확정
├── worker/                 # 독립 Java Worker, Blender 실행, Heartbeat·저널·결과 제출
├── web/                    # React·TypeScript·Vite 대시보드
├── docs/                   # 아키텍처, 상태 모델, API 및 실험·검증 기록
│   └── verification/       # 실제 Blender·PostgreSQL·스토리지 검증 근거
├── docker/                 # 서버/Worker 이미지 관련 정의
├── compose.yaml            # 로컬 통합 개발 환경
├── settings.gradle.kts     # Java 멀티프로젝트 구성
└── README.md
```

| 영역 | 역할 |
| --- | --- |
| `server` | Task 선택·배정, 소유권 검증, Lease 복구, 상태 영속화, 결과 확정 |
| `worker` | Blender 실행, 결과 업로드, 실행 로그·저널, 재시작 시 로컬 복구 |
| `web` | 프로젝트 생성, Job/프레임/Worker 현황과 결과 조회 |
| `docs/verification` | 성능 비교, 장애·경합 실험과 실측 한계 기록 |

## 🧩 5. 핵심 설계

### 1. Job / Task / TaskAttempt 분리

- `Job`은 렌더링 요청, `Task`는 개별 프레임, `TaskAttempt`는 특정 Worker에서의 실행 시도입니다.
- Task가 장애로 다시 실행되더라도 이전 Attempt를 보존해 실행 이력과 중복 결과를 구분합니다.
- `ASSIGNED`와 `RUNNING`을 분리하고, 서버 DB가 현재 실행 권한과 최종 작업 상태의 기준이 됩니다.

### 2. Lease와 Heartbeat 기반 장애 복구

- Worker Heartbeat로 생존·슬롯·현재 Attempt를 확인하고, Lease가 만료되면 미완료 작업을 다시 배정합니다.
- 배정 시에는 Job→Worker 잠금 순서와 현재 Attempt의 소유권을 확인합니다.
- 재할당 이후 과거 Attempt의 늦은 응답이 현재 결과를 덮어쓰지 못하도록 합니다.
- 실제 장애 복구 관련 근거는 [통합 검증 기록](docs/verification/full-recovery-55.md)을 참고합니다.

### 3. Pull을 기본값으로 유지한 작업 배정

- 기본 모드 `PULL`에서는 Worker가 주기적으로 작업을 요청하고 서버가 FIFO Task를 배정합니다.
- 별도 TEST 모드에서 중앙 Long Polling과 `RECEIVE_ORDER`/`FASTEST` 정책을 구현해 비교했습니다.
- 실제 Blender를 활용한 **54회, 414 Job, 792프레임** 실험에서 CPU가 빠른 Worker를 우선하는 정책의 효과가 유휴·포화 조건에 따라 달라졌습니다.

| 실험 조건 | Fastest − 수신 순서 평균 Job Flow Time | 해석 |
| --- | ---: | --- |
| X-S3: 이종 Worker 여유, 시간차 유입 | **−3.82초** | 평균 개선 |
| X-S4: 이종 Worker 포화, 시간차 유입 | **+3.65초** | 평균 악화 |
| X-S5: 긴·짧은 Job 혼합 | **+0.99초** | 변동이 커 우열 단정 어려움 |

모든 조건에서 일관된 개선이 확인되지 않았고, 포화 상태에서 개별 Job의 지연 전이도 관찰했습니다. **운영 기본 모드는 PULL로 유지**하고 중앙 배정은 TEST 전용으로 두었습니다. 수치는 로컬 PC의 CPU 1/2/3 제한 실험 결과이며 전체 환경에 일반화하지 않습니다. [실측 보고서](docs/verification/114-delivery-main.md)

### 4. 결과 제출과 최종 확정 분리

- Worker가 렌더링을 끝내는 시점과 서버가 결과를 채택하는 시점은 다릅니다.
- 업로드 후 응답 유실, Worker 재시작, 이전 Attempt의 제출처럼 모호한 상황을 위해 저널·영속 전송 기록과 회복 절차를 분리했습니다.
- 정상 제출(NORMAL)과 과거 Attempt의 후보 결과(CANDIDATE)를 구분하고, 소유권·실행 회차·취소 여부·기존 결과를 확인한 후 채택합니다.
- 객체 스토리지 직접 전송과 Multipart는 별도 TEST 경로에서 구현·검증했습니다. **기본 저장 방식을 S3로 전환했다는 뜻은 아닙니다.**

## 🛠️ 6. 기술 스택

| 영역 | 사용 기술 | 선택 이유 |
| --- | --- | --- |
| Backend | Java 21, Spring Boot, Spring Data JPA | 도메인 상태와 트랜잭션 기반 작업 배정·확정 |
| Database | PostgreSQL, Flyway | 영속 상태의 기준, 행 잠금과 스키마 마이그레이션 |
| Worker | Java, HTTP REST | 서버 독립 프로세스, Poll·Heartbeat·결과 보고 |
| Rendering | Blender 5.2.3, Cycles CPU | 실제 프레임별 렌더링과 장애·성능 실험 |
| Frontend | React, TypeScript, Vite, Tailwind CSS | 프로젝트·Job·Worker 대시보드 |
| Environment | Docker, Docker Compose | Server·Worker·DB·Web 로컬 재현 |
| Experimental Storage | SeaweedFS(S3 호환), AWS SDK v2 | 직접 업로드·Multipart·버전 고정·무결성 검증 연구 |

## 🔧 7. 트러블 슈팅

### 1. 작업 배정 정책이 특정 조건에서 오히려 느려지는 문제

- **Problem** — 처리 능력이 높은 Worker를 우선하면 빨라질 것으로 예상했지만, Job 유입과 Worker 포화도에 따라 일부 작업의 대기가 늘어났습니다.
- **Action** — 서버·PostgreSQL·Worker·Blender를 실제 연결해 수신 순서와 Fastest 정책을 54회 비교했습니다. 평균 Job Flow Time뿐 아니라 개별 Job 지연·Makespan을 검토했습니다.
- **Result** — 여유 조건에서는 평균 3.82초 개선했지만 포화 조건에서는 3.65초 악화되는 반례를 확인했습니다. 성능 개선을 일반화하지 않고 PULL을 기본으로 유지했습니다.

### 2. Worker 장애와 중복 결과 제출의 정합성 문제

- **Problem** — Lease 만료 뒤 Task가 재할당되면 이전 Worker의 늦은 결과와 새 Worker의 결과가 경합할 수 있습니다.
- **Action** — Job/Task/Attempt를 분리하고 소유권·실행 회차·Lease 및 결과 채택 조건을 검사했습니다. NORMAL과 CANDIDATE 결과 경로, 영속 전송 상태와 Worker 복구 저널을 분리했습니다.
- **Result** — 이전 Attempt의 권한을 구별하고, 중복 채택과 응답 유실에 대비한 복구 구조를 만들었습니다. 실제 Worker·DB 경합 테스트와 개별 PR의 검증 범위는 [관련 이슈 #159](https://github.com/taejeongH/render-grid/issues/159)를 참고합니다.

### 3. PostgreSQL 취소·채택 경합 테스트의 동기화 오류

- **Problem** — 결과 채택과 취소가 경쟁하는 DB-3 통합 테스트에서 잠금 대기를 관측하지 못하고 실패했습니다.
- **Action** — 실제 서비스가 취소에서 `Job`, 채택에서 `Project→Job` 순서로 잠금을 획득하는 반면, 테스트가 첫 `Project` 잠금 이후 멈춘다는 점을 찾아냈습니다. 테스트의 동기화 위치만 실제 `Job` 경합 기준으로 수정했습니다.
- **Result** — 격리된 PostgreSQL 16에서 DB-1~DB-4 **4개 모두 PASS**했고, 기존 5초 제한과 잠금·결과 단언을 유지했습니다. **이 수정은 현재 로컬에서 검증됐으며 [PR #207](https://github.com/taejeongH/render-grid/pull/207)의 확인된 원격 버전에는 아직 반영되지 않았습니다.**

## 📝 8. 회고

### 잘한 점

- 작업 단위와 실행 시도를 분리해 재시도·취소·장애 복구를 하나의 상태 모델로 설명할 수 있게 했습니다.
- 스케줄링 정책을 도입하기 전에 실제 Blender 성능 실험을 진행했고, 예상과 다른 반례를 근거로 기본 정책 변경을 보류했습니다.
- 단위 테스트에 그치지 않고 독립 PostgreSQL 트랜잭션과 실제 Worker/Blender 실험으로 장애·경합 조건을 검증했습니다.

### 아쉬운 점

- 일부 안전 검증 절차가 일반적인 코드 변경·Git 작업에도 과도하게 적용돼 개발 속도를 늦췄습니다. 작업 위험도에 따라 검증 수준을 구분할 필요가 있었습니다.
- S3 직접 전송, Multipart 복구, Windows 프로세스 격리는 시험한 범위와 운영 적용까지 검증한 범위를 아직 명확히 구분해야 합니다.

### 다음 개선 방향

- PR #207의 로컬에서 검증한 DB-3 테스트 수정본을 원격에 반영하고, 변경된 SHA에서 통합 검증 상태를 다시 정리합니다.
- 실제 렌더링 화면과 구조도, 측정 조건·원본 기록을 연결해 재현 가능한 포트폴리오 근거를 보완합니다.
- Windows Job Object와 직접 스토리지 전송은 보호해야 할 실패 경계를 명확히 하고 미완료 항목으로 별도 관리합니다.

---

### 로컬 실행

Docker Desktop의 Linux 컨테이너 엔진과 Compose v2를 사용합니다. `.env.example`을 참고해 로컬 환경 변수와 비밀번호를 구성한 다음 실행합니다. **기존 `.env`와 데이터 볼륨을 덮어쓰지 마세요.**

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
# .env에 DB_PASSWORD, TEST_DB_PASSWORD, INTERNAL_API_TOKEN을 설정
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
```

- Web: `http://127.0.0.1:5173`
- Server health: `http://127.0.0.1:8080/actuator/health`
- 중지: `docker compose stop` (볼륨과 데이터 유지)

상세 API·상태 전이는 [API 명세](docs/api-spec.md), [상태 모델](docs/state-model.md), [아키텍처](docs/architecture.md)를 참고합니다.