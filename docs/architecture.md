# RenderGrid — System Architecture

## 1. 시스템 아키텍처

```mermaid
flowchart TB
    WEB["Web Dashboard"]

    subgraph SERVER["RenderGrid Server - Spring Boot"]
        direction TB
        API["API Server"]
        SCH["Scheduler"]
        META["Metadata Analysis Module"]
        API -->|분석 요청 / 결과| META
        API --> SCH
    end

    subgraph WORKERS["Independent Workers"]
        direction LR
        W1["Worker A"]
        W2["Worker B"]
    end

    subgraph PERSISTENCE["Persistence"]
        direction LR
        DB[("PostgreSQL")]
        FS["File Storage"]
    end

    ANALYZER["Blender Analysis Process"]
    META -->|프로세스 실행| ANALYZER

    WEB <-->|HTTP| API
    W1 -->|HTTP Pull / Heartbeat| API
    W2 -->|HTTP Pull / Heartbeat| API

    API --> DB
    API --> FS
    SCH --> DB

    style PERSISTENCE fill:none,stroke:none
```

MVP의 Metadata 분석은 서버 내부 모듈이 담당하며, 실제 `.blend` 분석은 별도 Blender 프로세스를 실행해 수행한다. Render Worker는 렌더링 실행을 담당하며 Metadata 분석에는 참여하지 않는다.

## 2. 컴포넌트별 역할

| 컴포넌트 | 역할 |
|---|---|
| Web Dashboard | 프로젝트 업로드, Job 등록, 진행 상태 조회, 결과 다운로드 |
| API Server | 사용자 요청 처리, Job 및 프로젝트 관리, 결과 제공 |
| Scheduler | Task 선택 및 할당, 작업 소유권 관리, 재시도 및 장애 복구 |
| Render Worker | 렌더링 작업 요청 및 실행, 결과 및 상태 보고 |
| Metadata Analysis Module | 서버 내부에서 분석 요청을 처리하고 별도 Blender 프로세스로 `.blend` 파일과 Scene 정보를 분석 |
| PostgreSQL | Job, Task, Worker, 실행 시도 및 작업 상태 저장 |
| File Storage | 프로젝트 ZIP, 렌더링 결과물 및 관련 파일 저장 |

## 3. 작업 처리 흐름

1. 사용자가 프로젝트 ZIP을 업로드하면 Metadata Analysis가 `.blend` 파일과 Scene 정보를 분석하고, 사용자는 분석 정보를 바탕으로 Job을 생성한다.
2. 서버는 Job을 프레임 단위 Task로 분할해 DB에 저장한다.
3. Worker가 서버 API를 통해 HTTP Pull 방식으로 Scheduler에 작업을 요청한다.
4. Scheduler가 실행 가능한 Task를 선택하고 작업 소유권을 부여한다.
5. Worker가 프로젝트 파일을 가져와 Blender로 렌더링한다.
6. Worker가 결과물을 서버에 제출하고 실행 결과를 보고한다.
7. 서버가 소유권과 결과물을 검증한 후 Task 상태를 확정한다.
8. 모든 Task의 상태를 바탕으로 Job 상태를 갱신한다.

## 4. 핵심 설계 원칙

- **중앙 스케줄링:** Task 할당과 작업 상태의 최종 결정은 Scheduler가 담당한다.
- **HTTP Pull:** Worker가 서버로 작업 요청과 Heartbeat를 보낸다. Heartbeat는 생존 상태·가용 자원 보고와 활성 Attempt의 Lease 갱신을 함께 처리하며, 응답으로 취소 명령을 전달한다. Scheduler는 Worker에게 직접 HTTP 요청을 보내지 않는다. 향후 MQ 도입 가능성은 열어둔다.
- **프로세스 독립성:** Server와 Worker는 독립적인 프로세스로 실행하며 공유 메모리에 의존하지 않는다.
- **상태 영속화:** PostgreSQL을 작업 상태의 Source of Truth로 사용한다.
- **파일 분리:** Worker별 독립 작업 공간을 사용하고, 최종 결과물은 중앙 저장소에서 관리한다.

## 5. 기술 스택

| 영역 | 기술 |
|---|---|
| Backend / Scheduler | Java 21, Spring Boot |
| Worker | Java 독립 프로세스 |
| Database | PostgreSQL |
| Persistence / Migration | Spring Data JPA / Flyway |
| Communication | HTTP REST API (Pull) |
| Rendering | Blender Cycles (CPU) |
| File Storage | Local File System |
| Frontend | React, TypeScript, Vite, Tailwind CSS |

## 6. 소스 및 빌드 구성

- 루트 Gradle Kotlin DSL 멀티프로젝트에 `server/`와 `worker/`를 둔다.
- `server/`는 API와 Scheduler를 포함하는 Spring Boot 서버이다.
- `worker/`는 웹 서버 없이 실행하는 독립 Java 애플리케이션이다.
- `web/`는 npm으로 빌드하는 별도 프런트엔드 프로젝트이다.

서버의 기준 패키지는 `io.rendergrid.server`이며 `ServerApplication`은 해당 패키지에 둔다. 설정과 공통 오류 응답은 `common`으로, 기능 구현은 `domain` 아래 도메인별로 배치한다.

```text
io.rendergrid.server
├── ServerApplication
├── common
│   ├── config
│   └── exception
└── domain
    ├── project
    │   ├── controller
    │   ├── service
    │   ├── repository
    │   ├── entity
    │   ├── dto
    │   └── exception
    ├── job
    ├── task
    ├── worker
    └── output
```

- `common.config`는 저장 디렉터리·업로드 설정과 저장소 초기화를 담당한다. `common.exception`에는 공통 오류 응답과 Controller 선택 전에 필요한 multipart 오류 처리를 둔다.
- 각 도메인의 엔티티와 상태 열거형은 `entity`, Spring Data 저장소는 `repository`에 둔다. 구현된 계층만 생성하며 Job·Task·Worker·결과물의 후속 기능을 위한 빈 계층은 추가하지 않는다.
- 프로젝트의 파일 보관·검증은 `project.service`, 프로젝트 전용 예외와 오류 처리는 `project.exception`에 둔다. TaskAttempt는 `task`, RenderOutput은 `output`에서 관리한다.
- 도메인별 테스트는 해당 `domain` 패키지, 설정 테스트는 `common.config`, 여러 도메인과 DB를 함께 검증하는 테스트는 `integration`에 둔다.
