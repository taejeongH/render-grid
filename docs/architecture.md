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

- `common.config`는 저장 디렉터리·업로드 설정과 저장소 초기화를 담당한다. `common.exception`에는 `BusinessException`, 오류 코드 공통 계약인 `ErrorCode`, 요청 형식·서버 장애용 `CommonErrorCode`, 공통 오류 응답과 `GlobalExceptionHandler`를 둔다.
- 각 도메인의 엔티티와 상태 열거형은 `entity`, Spring Data 저장소는 `repository`에 둔다. 구현된 계층만 생성하며 Job·Task·Worker·결과물의 후속 기능을 위한 빈 계층은 추가하지 않는다.
- 프로젝트의 파일 보관·검증은 `project.service`, 오류 코드 열거형 `ProjectErrorCode`는 `project.exception`에 둔다. TaskAttempt는 `task`, RenderOutput은 `output`에서 관리한다.
- 도메인별 테스트는 해당 `domain` 패키지, 설정 테스트는 `common.config`, 여러 도메인과 DB를 함께 검증하는 테스트는 `integration`에 둔다.

### 예외 처리

- 예상 가능한 비즈니스 규칙 위반은 공통 `BusinessException` 하나로 표현한다. 오류 코드와 기본 메시지·HTTP 상태는 각 도메인의 `ErrorCode` 구현체에서 관리한다. 현재 프로젝트 코드만 구현하며 `JobErrorCode` 등은 해당 기능을 구현할 때 추가한다.
- 도메인별 예외 클래스는 별도 처리 요구사항이 생길 때 도입한다. 현재 프로젝트 전용 예외와 HTTP 오류 처리기는 두지 않는다.
- HTTP 예외 응답은 `GlobalExceptionHandler`에서 [공통 형식](api-spec.md#4-오류-응답)으로 통일한다. multipart 파싱 등 Controller 선택 전 오류도 처리하며 프레임워크의 HTTP 상태와 응답 헤더를 보존한다.
- 파일 I/O·DB 등 인프라 장애는 비즈니스 예외로 변환하지 않는다. ZIP 파싱 오류와 물리적 파일 읽기 장애도 구분한다. 원래 예외와 cause, 정리 실패의 suppressed 정보를 보존하고 서버 로그에 기록하며 클라이언트에는 공통 서버 오류를 반환한다.
- 렌더링 실행 실패는 비즈니스 예외와 구분하며 [상태 모델](state-model.md)의 Attempt 실패·재시도 정책에 따라 처리한다. 아직 구현하지 않은 렌더링 예외 클래스는 추가하지 않는다.
