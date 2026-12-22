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

Web Dashboard는 `/`의 Job 생성과 기존 Project 선택, `/projects`의 Project 재사용·삭제, `/jobs`의 Job 목록·Worker 현황, `/jobs/{id}`의 상세·프레임·Attempt 이력·로그·성공 결과 화면을 제공한다. 조회는 5초 Polling을 사용한다. 숨겨진 탭은 요청을 중단하고 복귀 시 즉시 조회한다. 같은 조회의 요청 중복을 막고 경로 변경·화면 종료·요청 중단 후 도착한 응답은 버린다. 갱신 실패 시 같은 조회의 마지막 성공 데이터를 유지하고 오류와 재시도 버튼을 표시한다. 사용자 작업은 서버의 상태 검증을 최종 기준으로 하며 재실행·취소·삭제 전 화면에서 대상과 영향을 확인한다. API 응답 규약과 로그 조회 제한은 [API 명세](api-spec.md#attempt-이력-및-로그-조회)를 따른다.

## 3. 작업 처리 흐름

1. 사용자가 프로젝트 ZIP을 업로드한 뒤 선택한 `.blend`의 분석을 접수한다. 서버가 백그라운드에서 분석하고 DB에 저장하면 사용자는 Scene을 선택해 Job을 생성한다.
2. 서버는 Job을 프레임 단위 Task로 분할해 DB에 저장한다.
3. Worker가 서버 API를 통해 HTTP Pull 방식으로 Scheduler에 작업을 요청한다.
4. Scheduler가 실행 가능한 Task를 선택하고 작업 소유권을 부여한다.
5. Worker가 프로젝트 파일을 가져와 Blender로 렌더링한다.
6. Worker가 결과물을 서버에 제출하고 실행 결과를 보고한다.
7. 서버가 소유권과 결과물을 검증한 후 Task 상태를 확정한다.
8. 모든 Task의 상태를 바탕으로 Job 상태를 갱신한다.

### Worker의 claim 대기와 슬롯 보고

`TaskAssignmentService.claim`이 배정 트랜잭션을 시작하고 `TaskSelectionService`가 그 트랜잭션에 필수로 참여해 FIFO Task를 선택한다. 선택 서비스는 Job ID 순서로 Lock을 건 뒤 실행 상태와 준비된 프레임을 확인한다. 선택 중 획득한 Job Lock은 claim이 Worker Lock을 획득하고 Attempt 생성, 현재 참조 연결, 슬롯 점유, Job 집계를 커밋할 때까지 유지된다. 선택 서비스만 별도 트랜잭션으로 실행하지 않는다. HTTP 응답과 기존 Pull·복구 자격 발급 정책은 유지한다.

claim 대기는 `WORKER_CLAIM_INTERVAL_MILLIS`로 Heartbeat와 독립 설정한다. 명시한 값이 없으면 2000ms를 사용한다. [Worker 2·5·10개 비교와 결정 근거](verification/claim-scale-94.md#운영-기본값-결정)

실행 종료 알림은 대기 중에도 기억되므로 완료와 대기 시작이 경합해도 다음 주기 전체를 기다리지 않는다. claim은 메인 루프 하나에서 직렬 실행한다.

최초 claim 및 실행 반환 후 다음 claim 전에는 빈 슬롯 Heartbeat 성공을 확인한다. 주기 Heartbeat와 이 보고를 직렬화하여 이전 점유 보고가 새 유휴 보고를 덮어쓰지 않게 한다. 보고 실패 시 claim도 다음 주기까지 대기한다. 서버 API나 Job→Worker 잠금 순서는 변경하지 않는다. 서버가 현재 활성 Attempt와 신선도를 다시 검사하므로 로컬 종료만으로 서버 소유권이 해제되지는 않는다.

실행 반환은 준비, 렌더, 제출 및 프로세스 정리가 끝났다는 계약이다. #93의 제출 재시도 대기와 실제 중단 미확인 실행도 이 계약 안에서 슬롯을 유지해야 한다. #93 병합 시 `WorkerApplication`의 완료 알림과 `WorkerExecutionSlot`의 반환 경계를 함께 회귀 검증한다.

### TEST Long Polling과 중앙 배정 (#110~#112)

`rendergrid.worker.test-long-poll-enabled`는 기본 false다. 새 중앙 배정은 true인 검증 환경에서만 별도 `/internal/tasks/receive` 경로를 사용한다. 서버 기본 모드는 PULL이며 Worker도 `WORKER_ASSIGNMENT_MODE`를 생략하면 PULL이다. TEST 실행 시 서버를 CENTRAL_LONG_POLL로 설정하고 Worker도 같은 모드를 명시한다. #113 장애 복구 검증과 #114 성능 비교를 완료했지만 중앙 모드는 TEST 전용으로 유지한다. 모든 실험 조건에서 평균 성능과 개별 Job 지연을 함께 개선하지 못했으므로 운영 기본값은 PULL로 유지하기로 했다. 상세 근거와 적용 범위는 [#114 본 실험 보고서](verification/114-delivery-main.md)를 따른다.

#114 비교용 `rendergrid.scheduler.worker-selection=RECEIVE_ORDER`는 `test` 프로필과 TEST 중앙 수신 활성화가 모두 있을 때만 허용한다. 기본값 FASTEST는 유지한다. 순번 발급과 요청 등록은 같은 임계 구역에서 수행하고, 준비된 요청만 등록 순서로 선택한다. B/C는 후보 정렬 외 배정·전달·수신 확인·복구 계약을 공유한다. `RENDERGRID_TEST_PERFORMANCE=true`는 TEST 이벤트 기록을 켜며 서버에서는 `test` 프로필을 필수로 검사한다. 수신 순서 B는 Worker 선택 효과를 분리하는 비교용 모드다. 본 실험의 결과와 한계는 [#114 본 실험 보고서](verification/114-delivery-main.md)를 참조한다.

`TaskReceiveService`가 요청 세대를 먼저 등록하고 `TaskReceiveEligibilityService`의 짧은 읽기 트랜잭션으로 Worker 신선도, 슬롯, 활성 Attempt와 미확인 중단을 검사한다. 성공한 요청만 배정 후보가 되며 Worker당 하나의 `DeferredResult`와 요청 UUID를 보관한다. 30초 대기 중 DB 트랜잭션이나 요청 처리 스레드를 유지하지 않는다. 이 등록은 실제 실행 권한이 아니며 배정 전에 기존 Lock 아래 재검사가 필요하다.

TEST 중앙 배정은 DB 커밋 후 `deliver(workerId, requestId, response)`로 정확한 요청에 입력을 전달한다. 이 메서드는 Task를 선택하거나 Attempt를 생성하지 않는다. 등록 이전·timeout 이후·다른 요청 세대의 전달은 false다. 이후 receive는 `TaskDeliveryService.current`로 DB의 같은 유효 중앙 ASSIGNED를 먼저 조회해 재전달한다. 슬롯 0 또는 수신 확인 완료 상태여도 같은 Attempt를 반환하며 Lease와 재시도 횟수는 변경하지 않는다. 외부에서 임의 배정을 게시하는 API는 제공하지 않는다.

timeout은 204, 중복 대기는 409다. 준비 조회 전에 요청 세대를 등록하고 조회 성공 후에만 deliver를 허용한다. DELETE가 조회 중 요청을 종료해도 조회 재개 후 재등록하지 않는다. 취소·오류·timeout·전달·응답 완료는 자기 등록만 제거한다. 연결 단절은 서블릿이 즉시 감지하지 못할 수 있어 해당 UUID의 DELETE 해제와 timeout으로 보완한다. DELETE는 실제 종료 CANCELLED와 등록 없음 NOT_FOUND를 구분한다. 서버 종료 시 등록을 해제하고 응답을 종료한다. 미등록 UUID별 취소 캐시나 무기한 이력을 추가하지 않는다.

Worker는 직전 해제 UUID 하나를 기억한다. 이 요청이 뒤늦게 도착해 DUPLICATE가 발생했다면, 해당 UUID DELETE의 CANCELLED 확인에 성공한 경우에만 receive 호출당 한 번 재연결한다. NOT_FOUND와 다른 중복 원인 또는 두 번째 충돌은 호출자에게 반환한다. 모든 409를 재시도하거나 다른 요청을 강제로 교체하지 않는다. NOT_FOUND는 미래 POST 등록을 막았다는 보장이 아니다.

Worker의 `WorkerTaskReceiver`는 35초 응답 제한을 사용한다. `ReceivedTask`는 비밀값을 포함하지 않는다. 중앙 모드의 WorkerApplication은 입력을 ResultJournal에 먼저 저장하고 WorkerDeliveryExecution을 단일 실행 슬롯에 등록한다. 수신 확인 중에도 독립 Heartbeat가 활성 Attempt를 보고한다. 204 뒤에는 즉시 다음 receive를 호출한다. 일시 오류는 Exponential Backoff와 Full Jitter로 재시도하며 영구 오류와 복구되지 않은 중복은 호출자에게 반환한다. 이전 UUID 해제 전 새 수신 요청을 보내지 않으며 종료는 수신 대기를 깨운다.

검증용 재연결 초기 범위는 base 500ms, max 30초다. `WorkerTaskReceiver`의 생성자에서 두 값을 지정할 수 있다. 이 값은 실패 중 재접속 폭주를 제한하는 초기값이며 실측 최적값이 아니다. 유효한 Retry-After가 있으면 최소 대기 시간으로 존중한다. 다른 API의 기존 5초 제한과 claim 대기 설정은 바꾸지 않는다.

### 단일 중앙 배정 루프 (#111)

서버 단위 `rendergrid.scheduler.assignment-mode`는 기본 PULL이다. CENTRAL_LONG_POLL은 `rendergrid.worker.test-long-poll-enabled=true`를 함께 지정해야 기동된다. PULL에서는 claim만 새 배정을 만들고 신규 중앙 수신 대기는 거부한다. 기존 중앙 ASSIGNED 재조회, 수신 확인과 DELETE 정리는 롤백 뒤에도 허용한다. 중앙 모드에서는 claim을 거부하고 단일 실행기만 새 배정을 만든다. start와 결과 복구 권한은 현재 서버 모드가 아니라 Attempt의 delivery_mode에 따른다.

중앙 루프는 메모리상의 준비된 수신 요청이 없으면 배정 서비스의 트랜잭션 프록시에 진입하지 않는다. `TaskAssignmentService.assignNext`도 수신자 없음 여부를 먼저 확인해 직접 호출 시 Task 조회와 Job Lock을 생략한다. 이 사전 스냅샷은 후보 선택에 재사용하지 않는다. 수신자가 있으면 기존 FIFO 선택에서 Job Lock을 먼저 확보한다. 그 뒤 현재 준비된 수신 UUID를 모으고 DB에서 신선한 IDLE·슬롯 1 Worker를 CPU 코어 수 내림차순, idle_since 오름차순, ID 오름차순으로 조회한다. 미보고 코어는 보고 Worker 뒤다. Worker Lock을 건 뒤 슬롯, 활성 Attempt, 미확인 중단과 같은 요청 UUID의 준비 상태를 다시 확인한다. 후보 조회 이후 idle_since가 바뀌었다면 이전 정렬 순위를 사용하지 않고 건너뛴다. 재시도 가능 시각과 FIFO 순서는 기존 선택 서비스를 사용한다.

Worker의 idle_since는 최초 유효한 슬롯 1 보고에서 시작한다. 신선한 반복 보고와 수신 재연결로 갱신하지 않는다. 마지막 Heartbeat부터 무응답 임계값 이상 경과했다면 감지 서비스가 아직 IDLE을 OFFLINE으로 바꾸지 않았어도 다음 슬롯 1 보고에서 새 기간을 시작한다. 이 판정에는 Lease 기간이 아닌 설정된 Worker 무응답 임계값을 사용한다. 슬롯 점유·슬롯 0·OFFLINE이면 비우고 다음 가용 전이에서 다시 기록한다. V9 이전 Worker의 값은 다음 Heartbeat에서 초기화한다. API의 최근 자원값과 별개인 서버 시각이며 Lease 갱신을 대신하지 않는다.

Job 생성과 Job 집계에서 발행하는 SchedulingRequested는 커밋 후 처리한다. 실패·복구·수동 재시도는 기존 집계를 거치므로 같은 계기로 이어진다. Worker의 가용 전이도 커밋 후, 수신 준비 등록은 조회 트랜잭션 종료 후 즉시 같은 이벤트를 발행한다. 이벤트는 실행 알림이며 권한이나 작업의 원본이 아니다. 빈 수신자 사전 검사 중 새 요청이 들어와도 같은 requested 표식을 통해 후속 실행 기회를 보존한다. 실행 중 추가 이벤트는 requested 표식으로 남기며 실행 종료와 재등록 사이의 경합도 처리한다.

초기 1초 fixed-delay DB 보완 검사가 기동·누락 이벤트·재시도 가능 시각·일시 DB 오류 뒤 진행을 보장한다. 한 실행은 최대 64건을 각각 독립 트랜잭션으로 확정한다. 상한에 도달하면 실행기를 반환한 뒤 후속 실행 하나를 예약한다. 진전이 없으면 종료하고 오류를 즉시 반복하지 않는다. 주기와 상한은 외부 설정이 가능하다.

소유권·슬롯·집계는 기존 Job → Worker Lock 순서에서 함께 확정한다. 최종 수신 검사는 집계 뒤에 수행한다. 이 검사 이전 연결 소실은 해당 배정을 롤백한다. 최종 검사 이후 연결이 사라지면 기존 ASSIGNED/Lease를 보존하고 같은 권한을 재전달한다. 재조회와 received도 Job → Worker Lock으로 현재 참조, Job 상태와 Lease를 다시 검사한다. HTTP 쓰기 중 DB Lock은 유지하지 않는다.

### 중앙 배정의 수신 확인과 로컬 복구 (#112)

중앙 배정은 fingerprint만 저장한다. Worker가 안전한 32바이트 난수를 생성하여 입력과 함께 로컬에 저장한 뒤 received를 호출한다. 서버는 현재 Worker와 Attempt를 검사하고 비밀값 해시와 received_at을 함께 저장한다. 동일 값의 재확인은 최초 값과 시각을 유지하며 다른 값은 거부한다. 확인 응답을 받고 ACK_CONFIRMED를 저장한 뒤 기존 BlenderExecution으로 연결한다. start도 수신 확인을 검사한다. 확인 실패를 렌더 실패로 보고해 재시도 예산을 소비하지 않는다.

ResultJournal은 RECEIVED_LOCAL과 ACK_CONFIRMED를 추가한다. 중앙 준비 중에는 ACK_CONFIRMED를 유지하며 프로세스 생성 직전 기존 RENDERING 기동 의도를 기록한다. 재시작 시 기동 의도가 없는 기록은 ABANDONED_BEFORE_LAUNCH로 보존한다. 새 Worker ID로 과거 received/start를 호출하지 않으며 해당 기록만으로 새 슬롯을 막지 않는다. 실제 기동 기록은 기존 PID 확인과 결과 복구를 따른다. 기존 Pull PREPARING 해석은 변경하지 않는다.

중앙 미기동 기록을 재전달할 때 자격과 결과 경로는 유지하되 다운로드·해제·스크립트·로그는 실행 시도별 preparation 디렉터리에서 준비한다. 준비 실패 후 종료 저널 저장까지 실패해 ACK_CONFIRMED와 준비 파일이 남아도 파일 생성 충돌로 복구가 막히지 않게 한다. 정상적으로 STOPPED/STOP_CONFIRMED가 기록된 Attempt는 재전달로 다시 기동하지 않는다. 실패 보고가 서버에 반영되지 않았다면 기존 Lease 회수 이후 새 Attempt를 사용하는 계약을 유지한다.

저널은 임시 파일 쓰기, 파일 force, 원자적 교체를 사용한다. Linux에서는 Attempt 디렉터리와 부모 디렉터리도 fsync한다. Windows JDK는 디렉터리 fsync를 제공하지 않으므로 프로세스 장애 복구는 검증하되 갑작스러운 전원 손실에 대한 동일한 내구성은 보장하지 않는다. 저장 실패 시 확인 또는 기동을 진행하지 않는다. 실제 기동 기록이 있는 동일 Attempt는 재전달받아도 새 실행을 만들지 않는다. 단일 WorkerWorkspace와 실행 슬롯이 동일 프로세스의 중복 실행을 막는다.

POST 진입 전 DELETE는 미래 요청을 취소하지 못한다. 직전 UUID 재해제와 30초 만료가 남은 요청을 정리한다. 이 사이 배정이 커밋돼도 DB 재조회로 같은 Attempt를 회수하며 수신 확인 전에는 실행하지 않는다. 삭제 UUID 이력을 무제한 저장하지 않는다. 전환·롤백 시 새 배정을 중지하고 기존 실행과 미수신 배정을 정리하는 절차는 #113에서 통합 검증한다.

## 4. 핵심 설계 원칙

- **중앙 스케줄링:** Task 할당과 작업 상태의 최종 결정은 Scheduler가 담당한다.
- **Worker 발신 HTTP:** 기본 Pull과 TEST Long Polling 모두 Worker가 서버로 연결하고 Heartbeat를 보낸다. TEST 중앙 모드에서는 서버가 가용 Worker를 선택하고 열린 수신 요청으로 전달한다. Heartbeat는 생존 상태·가용 자원 보고와 활성 Attempt의 Lease 갱신을 함께 처리하며, 응답으로 취소 명령을 전달한다. Scheduler는 Worker에게 직접 HTTP 요청을 보내지 않는다. 향후 MQ 도입 가능성은 열어둔다.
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
| Frontend | React, TypeScript, Vite, Tailwind CSS, shadcn/ui (Radix 기반) |

## 6. 소스 및 빌드 구성

개발용 `compose.yaml`은 PostgreSQL, API·Scheduler 서버, Vite, 독립 Worker 2개를 실행한다. 서버·Worker는 `docker/Dockerfile`의 공통 Java 21·Blender 5.2.3 런타임을 사용하되 프로세스와 작업 공간은 공유하지 않는다. 웹 소스는 bind mount하고 Linux 의존성만 별도 볼륨에 둔다. DB의 기존 명명 볼륨과 test profile은 유지하며 서버 저장소 전체와 각 Worker 작업 공간은 호스트 bind mount로 보관한다. 컨테이너화는 상태 전이·소유권·복구 정책을 변경하지 않는다. 실제 경로 매핑·기동·종료·재빌드 명령은 [README](../README.md#docker로-개발-환경-전체-실행)를 따른다.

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
    ├── metadata
    ├── task
    ├── worker
    └── output
```

- `common.config`는 저장 디렉터리·업로드 설정과 저장소 초기화를 담당한다. `common.exception`에는 `BusinessException`, 오류 코드 공통 계약인 `ErrorCode`, 요청 형식·서버 장애용 `CommonErrorCode`, 공통 오류 응답과 `GlobalExceptionHandler`를 둔다.
- 각 도메인의 엔티티와 상태 열거형은 `entity`, Spring Data 저장소는 `repository`에 둔다. 구현된 계층만 생성하며 Job·Task·Worker·결과물의 후속 기능을 위한 빈 계층은 추가하지 않는다.
- 프로젝트의 파일 보관·검증은 `project.service`, 오류 코드 열거형 `ProjectErrorCode`는 `project.exception`에 둔다. TaskAttempt는 `task`, RenderOutput은 `output`에서 관리한다.
- Scene 조회 API와 Blender 분석 실행은 `metadata.controller`와 `metadata.service`에 둔다. `MetadataAnalysisService`가 Project와 선택 파일을 검증하고 접수·상태·결과를 DB에 저장한다. `MetadataAnalysisWorker`는 실행 슬롯만큼 DB 대기 요청을 읽어 실행한다. `BlenderMetadataAnalyzer`는 검증된 프로젝트 루트와 `.blend` 경로 및 사용 세션만 입력받으며 Project를 조회하지 않는다. Render Worker에는 분석 책임을 추가하지 않는다.
- Metadata 분석은 요청별로 `analysis-directory` 아래 임시 디렉터리를 만들고 `metadata.script-location`에 설정된 Python 스크립트를 복사해 별도 Blender 백그라운드 프로세스로 실행한다. 기본값은 서버에 포함된 스크립트이며 외부 파일을 지정할 수도 있다. 초기 설정을 사용하고 `.blend` 내 스크립트 자동 실행은 비활성화한다. JSON 결과 파일과 프로세스 로그를 분리하며, 완료·실패·시간 초과·대기 중단 시 프로세스 종료와 임시 파일 정리를 수행한다. 정리 실패는 원인 예외의 suppressed 정보로 보존한다. 프로세스 강제 종료로 남은 임시 파일의 자동 정리는 지원하지 않는다.
- 도메인별 테스트는 해당 `domain` 패키지, 설정 테스트는 `common.config`, 여러 도메인과 DB를 함께 검증하는 테스트는 `integration`에 둔다.

- Job API는 `job.controller`와 `job.service`에서 생성·조회한다. Project Lock 안에서 저장된 마지막 성공 Metadata 결과로 Scene을 검증하고 Job과 프레임별 Task를 함께 저장한다. Job 생성은 Blender를 실행하지 않는다. 목록은 Spring Data `Pageable`·`Page`를 사용하고 `common.dto.PageResponse`로 응답한다. `common.config.PaginationConfiguration`은 잘못된 페이지 입력을 거부한다.
- Job별 Task 목록 조회는 `task.controller.TaskController`와 `task.service.TaskService`가 담당한다. URL은 `/api/v1/jobs/{jobId}/tasks`이며 TaskService에서 Job 존재 확인과 Task 페이지 조회를 수행한다.
- Job 상태 집계는 `job.entity.TaskCounts`와 `Job.aggregateStatus`가 담당한다. `JobService.aggregateJobStatus`는 기존 트랜잭션 참여를 필수로 하며 Job을 비관적 쓰기 잠금으로 조회한 뒤 Task 변경을 flush하고 상태를 집계한다. Task 할당·완료·실패·취소·재실행 기능은 **Task 변경 전에 해당 Job을 먼저 잠그고**, 변경과 집계를 같은 트랜잭션에서 수행해야 한다.
- Job 목록·상세와 Task 목록은 읽기 전용 `REPEATABLE_READ` 트랜잭션을 사용한다. Job 목록은 해당 페이지의 Job ID들을 한 번의 그룹 집계 쿼리로 처리해 상태별 개수를 가져온다. 조회 요청은 상태 전이를 수행하지 않는다.

- Task API는 호출자를 기준으로 두 컨트롤러로 구성한다. `task.controller.TaskController`는 사용자 Task 목록·Attempt 이력·로그 조회와 재실행·취소 요청을 담당한다. `InternalTaskController`는 Worker claim·시작·실행 정보·로그 전송·실패·취소 확인을 담당하며 `/api/v1/internal` 아래에서 기존 인증 필터를 적용한다. 컨트롤러는 요청을 기존 서비스로 전달하고 업무 판단을 추가하지 않는다. URL·DTO·응답·오류와 소유권·멱등성·트랜잭션·잠금 정책은 유지한다.

- Task 할당과 시작 보고는 `task.controller.InternalTaskController`와 `task.service.TaskAssignmentService`가 담당한다. 할당은 후보 Job ID만 먼저 조회하고 오름차순으로 Job을 잠근 뒤 상태와 대기 Task를 다시 조회한다. Worker를 잠그고 보고된 슬롯과 현재 활성 Attempt를 확인한 뒤 Attempt 생성·Task 소유권 연결·슬롯 점유·Job 집계를 한 트랜잭션으로 처리한다. 시작 보고도 Job → Worker 순서로 잠근 뒤 Task·Attempt를 읽고 소유권과 Lease를 검사한다. 선택·슬롯·재보고 정책은 [상태 모델](state-model.md#작업-할당)을 따른다.

- Worker 등록·현황·Heartbeat는 `worker.controller`와 `worker.service`가 담당한다. Heartbeat는 요청의 활성 Attempt와 서버에 남은 현재 Worker Attempt의 대상 Job ID를 먼저 조회하고 Job ID 오름차순 → Worker 순서로 비관적 쓰기 잠금을 얻은 뒤 Task와 Attempt를 읽고 Lease를 갱신한다. 후속 할당·실행 상태 변경에서 Worker 잠금이 필요하면 같은 순서를 따르고 Task·Attempt 변경 전에 Job을 잠근다. Worker 현황은 읽기 전용 `REPEATABLE_READ` 트랜잭션에서 조회한다.
- `common.config.InternalApiAuthenticationFilter`는 `/api/v1/internal` 아래 요청을 공용 Bearer 토큰으로 검증한다. 인증 실패는 Controller 이전에 공통 오류 형식으로 반환한다. 공용 토큰은 허용된 Worker 집단을 구분하며 개별 Worker의 신원은 보장하지 않는다.
- 독립 Worker는 시작 시 등록하고 `WorkerHeartbeat` 전용 스케줄러로 생존·시스템 자원·활성 Attempt를 보고한다. HTTP 요청 제한 시간은 5초이며 Heartbeat 통신 실패는 원인을 기록한 후 다음 주기에 재시도한다. 등록 실패는 기동 실패로 처리한다. `WorkerExecutionSlot`은 별도 실행 스레드에서 하나의 작업만 수용하며 실행 종료 전에는 슬롯을 반환하지 않는다. 취소·소유권 거부 응답은 일치하는 활성 실행의 취소 콜백으로 전달한다. 취소 명령은 실행 큐에 중단 확인을 예약하고 실행 종료 후 전용 API로 보고한다. 실행 종료 직후 도착한 Heartbeat 응답은 마지막 실행을 대상으로 확인한다. 소유권 거부만으로는 취소 확인을 보내지 않는다.
- Worker는 슬롯이 비었을 때 Heartbeat와 같은 간격으로 claim을 요청한다. 준비·렌더링·보고는 실행 슬롯에서 수행해 Heartbeat를 차단하지 않는다. `BlenderExecution`은 프로젝트 ZIP을 내부 API에서 스트리밍하고 Attempt마다 임의 이름의 독립 디렉터리에 풀어 사용한다. 캐시를 공유하지 않으며 경로 탈출·링크·특수 파일·경로 충돌·크기·CRC를 검사한다. Worker의 초기 제한은 ZIP 5 GiB, 해제 파일 합계 25 GiB, 항목 10,000개이다.
- Blender 우선 지원·실제 검증 버전은 5.2이다. 번들 Python 스크립트를 별도 백그라운드 Blender로 실행하며 초기 설정을 사용하고 프로젝트 내 스크립트 자동 실행을 비활성화한다. 지정 Scene·프레임에 Cycles CPU를 적용하고 카메라·해상도·샘플·PNG/EXR 설정을 유지한다. 기본 Render Output에 포함된 AOV를 재인코딩하거나 제거하지 않는다. Blender 자체의 합성 최종 출력에 포함되지 않는 패스를 별도로 생성하지는 않는다. 출력 경로와 확장자 부여는 Worker가 관리하고 Compositor File Output은 억제한다. 영상과 GPU·추가 렌더러는 지원하지 않는다. ZIP 외부·누락 에셋을 가능한 범위에서 진단하되 패턴 전체·동적 경로·손상된 에셋까지 검증하지는 않는다. 신뢰하는 프로젝트만 사용하며 OS 수준의 파일 접근 격리를 제공하지 않는다.
- stdout/stderr는 Attempt의 `blender.log`로 합쳐 리다이렉트하고, 프로세스 종료 코드·경과 시간·오류를 `report.json`으로 보관해 내부 API에 보고한다. Blender의 구조화된 진단은 별도 `execution.json`, 기본 출력은 `output/result.png` 또는 `output/result.exr`이다. 중단 시 다운로드 스트림을 닫고 실제 프로세스 종료를 확인한 뒤 슬롯을 반환한다. 로컬 작업 파일은 성공·실패 후에도 보존하며 자동 정리하지 않는다.
- 서버는 Job 잠금 아래 현재 소유권을 확인해 실행 관측 정보와 로그를 저장한다. 로그는 출력 저장소의 `attempt-logs/<Attempt ID>.log`에 별도로 보관하며 결과물로 등록하지 않는다. 동일 보고·로그는 멱등 처리하고 다른 내용은 거부한다. 로그 파일 확정과 실행 정보 저장은 별도 요청이며 결과 완료·재시도 전이는 포함하지 않는다.
- 결과 업로드와 완료 처리는 `output.controller.OutputController`와 `output.service.OutputService`가 담당한다. `OutputStorage`는 전송 파일을 디스크에 기록·동기화한 후 같은 저장소의 `attempt-results/<Attempt ID>/result`에 원자적으로 이동한다. DB에는 저장소 기준 상대 경로를 기록하며 공개 여부는 RenderOutput 등록으로 결정한다. `OutputStorage.inspect`는 실제 파일의 형식·크기·상대 경로를 제공하고, `OutputService`는 미업로드·확정 원본 유실·요청 형식 충돌을 판단한다. 파일 검사는 저장소가 `OutputValidator`에 위임한다. `OutputValidator`는 원본을 수정하지 않고 PNG 청크와 EXR 헤더·전체 파트의 청크 범위를 검사한다. EXR 검사 기준은 [공식 파일 구조](https://openexr.com/en/latest/OpenEXRFileLayout.html)와 [압축 속성](https://openexr.com/en/latest/StandardAttributes.html)을 따른다. 검사 범위와 HTTP 응답은 [API 명세](api-spec.md#프로젝트-및-결과물-전송), 트랜잭션과 장애 대응 정책은 [상태 모델](state-model.md#결과물-확정)을 따른다.
- Worker는 성공한 PNG/EXR을 실행 정보·로그 보고 후 업로드하고 작업 완료를 요청한다. 실패·중단된 렌더링은 결과를 제출하지 않는다. 서버에서 완료 처리가 끝나고 Worker가 실행 슬롯을 반환한 뒤 다음 Heartbeat가 슬롯 1을 보고하면 추가 할당을 받을 수 있다. 결과 전송·완료 통신 오류는 원인과 로컬 파일을 보존하며 자동 재전송·재시작 후 전송 재개는 제공하지 않는다. Worker는 중단을 제외한 실행 실패를 관측 정보·로그 전송 시도 후 실패 API에 보고한다. 보고·전송 실패 원인은 보존하며 자동 통신 재전송은 제공하지 않는다. 취소 확인 통신 실패나 취소 대상이 아닌 중단·Lease 만료 실행은 장애 자동 복구 전까지 서버에서 활성 상태로 남을 수 있다.

- 실패 보고와 수동 재실행의 업무 처리는 `task.service.TaskFailureService`가 담당한다. Job 잠금 아래 실패 전이·재시도 예약·집계를 원자적으로 처리한다. 할당 시 DB의 재시도 가능 시각을 검사하며 Worker 실행 스레드에서 백오프를 기다리지 않는다. 정책과 중복 요청 처리는 [상태 모델](state-model.md#실패-및-재시도)을 따른다.

- 결과 조회·원본·ZIP 다운로드는 `output.controller.OutputQueryController`와 `output.service.OutputQueryService`가 담당한다. 조회는 읽기 전용 `REPEATABLE_READ`에서 Job 존재와 RenderOutput·Task 조인을 확인하며 상태를 변경하지 않는다. ZIP은 확정 목록의 원본만 스트리밍해 전체 아카이브를 메모리에 적재하지 않는다. `OutputQueryController`는 `OutputReadService`가 제공하는 읽기 `Resource`와 스트림을 사용하고 HTTP 헤더·ZIP 항목을 구성한다. 다운로드 리소스의 스트림은 응답 변환기가 열고 닫으며 PNG 미리보기·ZIP 입력 스트림은 컨트롤러가 닫는다.
- `OutputReadService`는 DISK를 기존 `OutputStorage`에 위임한다. TEST S3 읽기는 확정 locator와 원본 전송 target을 대조하고 TX 밖의 version-specific HEAD/GET 및 DB 재조회로 처리한다. 읽기 opt-in은 업로드 opt-in과 분리해 업로드 롤백 후 확정 결과를 보존한다. S3 EXR 미리보기에도 이 Reader를 사용한다. 오류/전송 경계는 [API 명세](api-spec.md#s3-확정-결과-reader-159)를 따른다.
- `output.service.OutputPreviewService`는 기존 `blender-executable`을 사용해 EXR 미리보기를 생성한다. DISK 원본은 변환별 `analysis-directory/preview-*`에서 번들 `output/preview.py`를 실행하고 캐시 확정·실패 후 정리한다. 원본을 읽고 별도 PNG에만 기록하며 RenderOutput 등록·Task 상태와 독립적이다. 변환 정책·HTTP 오류는 [API 명세](api-spec.md#결과물-관리)를 따른다. DISK 변환 중 서버 강제 종료로 남은 임시 사본의 자동 정리는 제공하지 않는다.
- `S3PreviewService`는 단일 서버에서 Project 프로세스 잠금 → Project DB 잠금 → Job DB 잠금 순서로 삭제와 게시를 조정한다. 네트워크 전송과 변환, PNG 검증 및 동기화는 잠금 밖에서 처리한다. 출력 저장소의 `s3-preview-staging/work-*`에서 변환한 PNG를 Attempt 하위 `previews/v1/s3`에 원자적으로 이동한다. 캐시 키에는 결과 ID와 저장 대상, bucket, key, versionId, 크기를 반영한다. 첫 요청에서 수정 시각으로 LRU 순서를 복원한다. 생성 전에 현재 서버가 정리에 실패한 작업을 전역 캐시 잠금 밖에서 재시도한다. 용량을 파악할 수 없는 동안에도 정상 캐시는 조회할 수 있다. 검증한 PNG 채널을 처음으로 되돌려 그대로 전송한다. 교체 후 예상 용량을 검사하며 게시가 끝나기 전에는 다른 요청에 감소분을 제공하지 않는다. 증가분만 예약하며 사용 중인 파일과 게시 예약은 제거하지 않는다. 정리에 실패한 예약량은 이후 회수 성공 시 반환한다. GET 획득부터 본문 종료까지 같은 제한 시간을 적용한다. 요청 시간이 초과돼도 종료가 확인될 때까지 슬롯을 유지한다. GET 획득 지연 시 인터럽트를 요청하며 회수가 5초 이상 걸리면 로그에 작업 이름과 종료 상태를 기록한다. Blender 강제 종료 확인에는 최대 5초를 부여한다. 관찰 사이에 생성되어 독립한 자식까지 완전히 추적하려면 운영 환경의 프로세스 그룹 관리가 필요하다.
- Blender 실행 전에 `starting` 상태를 기록한다. 실행 후에는 관찰한 PID와 시작 시각을 `blender.pids`에 원자적으로 교체한다. 재시작 시 이전 `work-*`는 원위치에 격리한다. PID와 시작 시각이 일치하는 살아 있는 작업은 슬롯도 점유한다. PID 재사용, 구버전, 빈 기록, 손상 또는 기록 누락은 소유권을 증명하지 못하므로 자동 삭제하거나 신호를 보내지 않는다. 다음 생성 때 파일 크기를 다시 합산하고 남은 예산으로 새 요청을 처리한다. 측정할 수 없는 경우에는 신규 생성을 보류한다.
- S3 본문 중단과 닫기가 모두 실패하면 GET과 중단 작업이 끝난 뒤 별도 스레드에서 닫기를 최대 3회 순차 재시도한다. 각 시도 전 100ms, 200ms, 300ms를 기다린다. 닫기가 성공해야 기존 정리 절차로 돌아간다. 호출이 멈추거나 모두 실패하면 작업 폴더와 슬롯 및 예약 용량을 유지한다. 로그의 작업 이름으로 종료 확인 기록을 찾는다. 확인되지 않으면 아래 격리 복구 절차에서 서버 JVM과 해당 연결 종료도 확인한다.
- 격리 복구 시 전용 출력 경로를 쓰는 모든 서버를 중지한다. 로그의 작업 이름과 실행 기록, 프로세스 시작 시각 및 열린 핸들을 대조하고 자식까지 종료됐는지 확인한다. 소유권과 종료가 확인된 해당 작업만 별도 보관 후 수동으로 정리한다. 확인되지 않은 작업은 그대로 둔다. marker만 삭제하지 않는다. 재시작 후 격리 로그와 여유 공간을 확인한다.
- `rendergrid.s3-read.preview`의 초기 검증 기본값은 `max-source-size=512MB`, `max-png-size=512MB`, `max-concurrent-generations=1`, `max-working-size=2GB`, `max-cache-size=2GB`, `download-timeout=120s`다. 크기는 이진 단위이며 입력 상한은 `1GB` 이상으로 조정할 수 있다. 입력 크기와 최대 PNG 크기의 합을 예약한다. Blender의 추가 쓰기까지 제한하려면 운영 파일시스템 할당량이 필요하다.
- `OutputPreviewCacheService`는 확정 RenderOutput ID별 서버 내 잠금으로 동시 생성을 모으며 요청이 끝난 잠금은 제거한다. 캐시는 `outputs-directory/attempt-results/<Attempt ID>/previews/v1/<RenderOutput ID>.png`에 보관한다. `v1`은 기존 표시용 변환 정책의 버전이며 결과·Attempt·정책이 다른 캐시를 재사용하지 않는다. 별도 DB 테이블·경로 설정·선제 생성·TTL·자동 정리 스케줄러는 두지 않는다. 조회 시 기존 PNG 청크·CRC 검증을 사용하고 물리적 I/O 실패는 캐시 누락으로 처리하지 않는다. Blender 실행 전과 캐시 확정·스트림 열기 시 Job을 잠그고 해당 Job·프레임의 확정 결과를 다시 검사한다. 긴 Blender 실행은 트랜잭션 밖에서 수행하며, 확정 시에만 캐시 디렉터리를 만들고 같은 디렉터리의 임시 파일을 검증·동기화·원자적 이동한다. 삭제가 먼저 커밋되면 캐시를 다시 만들지 않는다. 이미 열린 응답 스트림은 종료 시 닫으며 OS가 열린 파일 삭제를 거부하면 기존 삭제 재시도 정책을 따른다. 캐시 파일의 검사·열기·복사·동기화·원자적 게시·임시 파일 정리는 `OutputStorage`가 담당한다. 캐시 서비스에는 같은 확정 결과인지 확인하는 판단, 동시 생성 제어, 미리보기 문맥의 오류 변환과 트랜잭션 종료 실패 시 열린 스트림 정리를 남긴다. 중복 생성 제어는 단일 서버 MVP 범위이다.
- Job 취소와 중단 확인의 업무 처리는 `task.service.TaskCancellationService`가 담당한다. Job 잠금 아래 재시도 대기를 포함한 PENDING Task를 취소하고, 현재 Worker·Attempt의 중단 확인으로만 RUNNING Task와 활성 Attempt를 취소한다. 상태 변경과 Job 집계는 같은 트랜잭션에서 수행한다.

- 종료 Job 삭제는 `job.controller.JobDeletionController`와 `job.service.JobDeletionService`가 담당한다. `JobDeletionRepository`는 같은 데이터소스의 JDBC로 순환 FK 해제·명시적 삭제와 파일 정리 목록을 처리한다. `JobDeletionStorage`는 설정된 저장소 안의 대상만 삭제하며 부모 링크를 거부하고 트리 내부 링크를 따라가지 않는다. 트랜잭션·부분 실패 정책은 [상태 모델](state-model.md#job-삭제)을 따른다.
- 서버 출력 저장소의 물리 경로 규칙은 `OutputStorage`가 소유한다. 결과 원본·업로드 임시 경로, 버전별 미리보기 경로, 확정·임시 로그 경로와 Attempt별 정리 대상 계산을 함께 제공한다. 실행·조회 서비스는 로그 경로를 전달받으며 `JobDeletionStorage`는 같은 규칙으로 정리 대상을 얻는다. `JobDeletionService`는 이 목록과 기존 DB의 확정 결과 경로를 영속화한다. 기존 상대 경로와 정리 목록 형식은 유지하며 Project 저장소와 Worker 작업 공간의 규칙은 공유하지 않는다.
- 삭제 파일 범위는 해당 Job의 전체 Attempt별 `attempt-results/<ID>` 디렉터리(미확정 파일·미리보기 캐시 포함), 확정 결과 경로, `attempt-logs/<ID>.log`와 식별 가능한 `<ID>-*.tmp`, 해당 Job이 소유한 결과 경로이다. Project의 ZIP·해제 파일은 별도 Project 삭제에서만 정리한다. 소유 Job을 식별할 수 없는 공용 업로드 staging과 분석·미리보기 임시 디렉터리, 독립 Worker의 로컬 작업 공간은 이 API로 삭제하지 않는다.

### 예외 처리

- `BusinessException`은 `ErrorCode` 또는 `ErrorCode`와 원인 예외만 받는다. 프로젝트·Job·Task·Worker·Metadata·결과물 오류 코드는 각 도메인의 `ErrorCode` 구현체에서 관리한다. 예외 작성과 오류 코드 분류 규칙은 [개발 규칙](../AGENTS.md#예외-처리-규칙)을 따른다.
- HTTP 예외 응답은 `GlobalExceptionHandler`에서 [공통 형식](api-spec.md#4-오류-응답)으로 통일한다. multipart 파싱 등 Controller 선택 전 오류도 처리하며 프레임워크의 HTTP 상태와 응답 헤더를 보존한다.
- 파일 I/O·DB 등 인프라 장애는 비즈니스 예외로 변환하지 않는다. ZIP 파싱 오류와 물리적 파일 읽기 장애도 구분한다. 원래 예외와 cause, 정리 실패의 suppressed 정보를 보존하고 서버 로그에 기록하며 클라이언트에는 공통 서버 오류를 반환한다.
- 렌더링 실행 실패는 비즈니스 예외와 구분하며 [상태 모델](state-model.md)의 Attempt 실패·재시도 정책에 따라 처리한다. 아직 구현하지 않은 렌더링 예외 클래스는 추가하지 않는다.

## 7. 2차 장애 복구 실행 설계

아래는 [#50 확정 정책](state-model.md#worker-장애-복구-2차)의 실행 책임이며 구현 완료 상태가 아니다. #51은 장애·만료 감지와 Worker 상태/API/표시, #52는 소유권 회수·재시도·무응답 취소 복구, #53은 Scheduler 재시작 복구를 구현한다. 기존 API Server·Scheduler·Worker 책임과 HTTP Pull 구조를 유지한다. MQ·다중 Scheduler·Leader Election·3차 스케줄링은 포함하지 않는다.

- Scheduler는 기동 후와 주기에 같은 DB 기반 멱등 검사를 수행한다. 기동 검사 완료까지 모든 API를 차단하는 장벽은 두지 않는다. 일반 API와 복구는 같은 잠금·소유권 검사로 직렬화한다.
- 후보는 ID 기반 제한 조회로 순회하고 영구적인 메모리 커서나 복구 목록을 전제로 하지 않는다. 배치 경계·오류 후보 반복에도 누락·굶주림이 없도록 순회 기준과 재처리를 구현 테스트로 검증한다. 구체적인 쿼리·인덱스는 구현 및 실행 계획 확인 시 정한다.
- 후보 조회 후 변경 직전 Job을 잠그고 현재 시각·상태·소유권·Lease를 다시 검사한다. Job 단위의 짧은 트랜잭션에서 Attempt 종료·Task 변경·예약·Job 집계를 커밋한다. 여러 Job과 Worker 잠금이 필요하면 기존 **Job ID 오름차순 → Worker** 순서를 유지하며 Worker부터 잠근 뒤 Job을 얻지 않는다.
- 오류 발생 시 원인을 기록하고 실패 단위를 롤백한다. 다른 후보 진행과 다음 검사에서 재시도가 가능해야 하며 예외를 삼키지 않는다. 앞서 커밋한 후보는 다음 검사에서 상태를 재확인해 중복 전이하지 않는다.
- Worker 현황 조회는 저장된 OFFLINE 상태와 활성 실행 정보를 제공하며 상태를 변경하지 않는다. claim은 잠금 아래 Heartbeat 신선도와 현재 활성 Attempt·유효 슬롯을 다시 확인한다. 복귀·재등록·거부된 이전 실행의 슬롯 규칙은 상태 모델을 따른다.

### 설정 초기값과 측정 책임

다음 값은 설정 가능한 러프한 초기값이다. 최적값·성능 합격 기준·복구 시간 보장이 아니며 새 설정 키와 검증은 담당 구현에서 문서화한다.

| 항목 | 초기값 | 재검토 담당 |
|---|---|---|
| Heartbeat 주기 / Attempt Lease | 10초 / 60초 유지 | [#27](https://github.com/taejeongH/render-grid/issues/27) |
| Worker 무응답 임계값 | 60초 | [#57](https://github.com/taejeongH/render-grid/issues/57) |
| 검사 fixed-delay | 검사 종료 후 5초 | #57 |
| 한 번의 후보 처리량 상한 | 100개 | #57 |
| 자동 재시도 예산·Backoff·jitter | [기존 정책](state-model.md#실패-및-재시도) 유지 | [#32](https://github.com/taejeongH/render-grid/issues/32) |

순서는 #50 정책·기록 항목 정의 → #51~#53 단계별 구현·정합성/장애 테스트 → #55 통합 검증 → #27·#32·#54·#57 부하/성능 측정 및 설정 조정 → 조정 후 회귀 검증이다. 향후 미측정 조정값을 추가할 때도 초기값과 재검토 담당 이슈를 연결한다. #54는 공통 측정 도구·종합 보고, #57은 검사 설정 후보 비교·재설정 결정을 담당하며 같은 실험 증거를 재사용한다. 합격 기준·후보 범위·실험 규모·추가 관측 도구는 측정 설계 시 사용자와 결정한다.

### #51 감지와 #52 복구 구현 경계

`WorkerDetectionScheduler`는 `ApplicationReadyEvent`에서 최초로 `WorkerDetectionService.scan`을 호출한 뒤 fixed-delay로 같은 검사를 호출한다. 준비 이벤트 전의 주기 호출은 건너뛴다. API 서버가 열린 뒤 기동 검사를 수행하므로 복구 완료를 기다리는 API 수용 장벽은 없다. 기동 검사와 주기 검사가 겹치면 서비스의 동기화된 `scan`으로 순회 위치와 후보 처리를 직렬화하며 일반 API는 기존 Job 잠금으로 직렬화한다.

무응답 판정은 `rendergrid.worker.offline-threshold`(환경 변수 `WORKER_OFFLINE_THRESHOLD`, 기본 60초), 검사 종료 후 대기는 `detection-delay`(`WORKER_DETECTION_DELAY`, 기본 5초)를 사용한다. `detection-batch-size`(`WORKER_DETECTION_BATCH_SIZE`, 기본 200)는 한 번의 검사에서 무응답 Worker 조회와 만료 Attempt 조회에 각각 적용하는 상한이다. 기간은 1ms 이상 365일 이하, 배치 크기는 양수로 검증한다. `rendergrid.worker.detection-enabled=false`는 기동 검사와 주기 검사를 함께 끄며 서비스의 수동 검사는 유지한다. [배치 초기값 선정과 후속 검증](verification/recovery-backlog-57.md#초기값-선택)은 #57에서 추적한다.

Worker와 Attempt별로 한 검사당 최대 배치 크기만큼 ID 오름차순으로 조회한다. 순회 위치는 다음 호출을 위한 메모리 최적화이며 끝에 도달하면 0부터 다시 조회한다. 재기동해도 DB 상태만으로 재판정하므로 영구 커서가 필요 없다. 실패한 후보도 다음 순회에서 다시 검사하며, 후보별 새 트랜잭션으로 롤백과 다른 후보 진행을 분리한다. Worker 감지는 Worker만 잠그며 Job 잠금을 추가로 얻지 않는다. Attempt 감지는 Job을 먼저 잠근 후 현재 참조·상태·Lease를 재검사한다.

Worker 감지는 OFFLINE·슬롯 0만 기록한다. `WorkerDetectionService.detectAttempt`는 Job 잠금 후 만료를 재검증하고 EXPIRED 전이와 Task 재시도 예약 또는 취소 및 Job 집계를 후보별 새 트랜잭션에서 처리한다. 정상 실패와 복구는 `TaskRetryPolicy`로 예약 간격을 공유하며 예산 소비는 기존 `Task.fail`을 사용한다. 현재 Attempt 참조와 Worker 상태·슬롯, 실행 진단 및 결과 파일은 복구에서 변경하지 않는다. 재기동은 순회 위치를 0부터 시작하며 DB에 커밋된 예약·이력·성공 결과를 재생성하지 않는다. 후보 조회 실패는 Scheduler에서 원인과 함께 기록하고 다음 주기에 다시 검사한다. 재시작 검증 절차와 실제 프로세스 증거는 [검증 기록](verification/scheduler-restart.md)을 따른다.

SLF4J key-value 기록의 `event`는 `worker_detection`, `attempt_detection`, `detection_scan`이다. 감지 기록에는 서버 `observed_at`, `result`(`offline`, `recovered`, `skipped`, `error`)와 대상 식별자를 넣는다. Worker 기록은 `worker_id`·`last_heartbeat_at`, Attempt 기록은 `job_id`·`task_id`·`attempt_id`·`worker_id`·`lease_expires_at`을 포함하며 삭제된 대상의 값은 null이다. 후보 오류에는 조회 가능한 대상 ID와 원인 예외를 기록한다. Worker `offline`과 Attempt `recovered`는 커밋 성공 후 기록하며 반복 검사는 `skipped`로 기록한다. JSON 수집이 필요하면 Spring Boot의 `logging.structured.format.console=logstash`를 설정해 같은 key-value를 사용한다. #54는 이 계약을 재사용하며 실제 프로세스 중단이나 복구 완료를 감지 로그로 추정하지 않는다.

### 복구 관측 항목

구현 전에 준비할 최소 기록 정의는 다음과 같다. 기존 DB 실행 기록·Heartbeat와 구조화 로그를 우선 사용하며 새 관측 스택이나 측정 도구 전체 구현을 #50에서 추가하지 않는다.

| 기록 | 의미와 연결 기준 |
|---|---|
| 외부 장애 주입 시각 | 실험 도구가 관찰한 프로세스 종료·통신 단절·서버 재시작 시각. 서버 관측 시각과 구분하고 시계·환경·재현 명령을 함께 기록 |
| `last_heartbeat_at` / `lease_expires_at` | Worker의 마지막 수신과 Attempt 권한 만료 시각. Worker ID·Attempt ID로 연결하며 Lease 만료 자체와 서버의 감지 시점을 구분 |
| 검사 관측 시각·처리 결과 | 감지·건너뜀·복구 성공·오류 결과와 Job/Task/Attempt/Worker ID를 구조화 로그에 기록 |
| EXPIRED의 `finished_at` | 서버가 소유권 회수를 논리적으로 확정한 시각. 실제 프로세스 종료 시각과 구분 |
| `retry_available_at` / 새 Attempt의 `assigned_at` | 의도한 Backoff 대기와 실제 재할당 지연을 구분하고 같은 Task·실행 주기의 이전/새 Attempt를 연결 |
| 결과 완료 시각 | 새 Attempt와 Task의 완료 시각을 연결해 장애 주입부터 최종 결과 확정까지 추적 |
| 실제 프로세스 중단 확인 | Worker가 확인한 중단과 서버의 논리적 만료를 구분. 확인되지 않은 종료 시각을 추정해 기록하지 않음 |

#54에서는 위 시각으로 장애 주입→감지→회수→재할당→결과 완료 구간을 분리하고 정상 기준선과 장애 조건의 처리량·Job 완료시간·CPU/메모리 활용률을 비교한다. #57에서는 검사 소요시간·후보 적체·DB 쿼리/잠금 대기·일반 API 지연·OFFLINE 오판과 신규 할당 제한을 비교한다. 환경·작업 집합·설정값·반복 횟수·분포·표본 수·원시 결과·측정 한계를 기록하며 부족한 표본으로 p99나 최적 설정을 단정하지 않는다.

## 8. 결과 제출 복구 책임 (#93)

정책과 전이는 [상태 모델](state-model.md#결과-제출-복구와-이전-결과-채택-93), 추가 컬럼은 [ERD](erd.md), HTTP 계약은 [API 명세](api-spec.md#6-결과-후보-복구-api-93)를 따른다. 기존 로컬 저장소, HTTP Pull 및 Job 잠금 책임을 유지한다.

- Worker의 `ResultJournal`은 독점 작업 공간 안의 `result-recovery/<Attempt ID>-<임의값>`에 실행 입력, 복구 자격, 프로세스 식별 정보와 제출 상태를 보존한다. 임시 JSON을 동기화하고 원자적으로 교체한다. 성공 파일은 진단 전송보다 먼저 저널에 게시한다. 프로세스 생성 의도를 먼저 남겨 PID 기록 전 재시작을 안전하게 구분한다.
- `SubmissionRecovery`는 보관 결과의 크기와 해시를 먼저 확인한다. 정상 제출 또는 서버 후보 심사를 선택하며 재연결 세대별 복구를 수행한다. 하나의 라운드에서 심사·업로드·완료를 포함한 전체 HTTP 요청 수와 경과 시간을 제한한다. 요청이 이미 진행 중이면 HTTP 제한 시간까지 끝날 수 있으므로 시간 상한은 추가 요청을 시작하는 경계이다. 실제 제출 라운드와 종료 확인이 끝나기 전에는 다음 claim을 시작하지 않는다.
- 재시작 복구는 PID와 시작 시각으로 이전 Blender를 식별한다. 다른 프로세스로 재사용된 PID는 종료하지 않는다. 생성 의도만 있고 PID/시작 시각이 없으면 실제 중단을 추정하지 않고 신규 claim을 보류한다. 동일 프로세스의 종료를 확인한 뒤 렌더 성공 진단까지 남은 파일은 저널을 재구성할 수 있다. 신뢰된 Blender가 생성한 프로세스와 조회 가능한 자식의 종료를 확인하며, 독립적으로 분리된 외부 프로세스 전체를 운영체제 격리 기능처럼 추적하는 보장은 하지 않는다.
- `WorkerExecutionSlot`은 실행 실패가 반환돼도 실제 프로세스 종료가 미확인이라면 슬롯을 유지한다. 보관 제출이 남으면 활성 Blender가 없어도 슬롯은 0이다. `snapshot()`으로 활성 Attempt 목록과 슬롯 수를 같은 동기화 경계에서 읽는다. 중단 확인 전송 실패는 다음 명령에서 다시 시도할 수 있다.
- 서버의 `RecoveryCredential`은 최초 인증된 claim 응답에만 복구 비밀값을 반환한다. 해시와 입력 식별값을 Attempt에 저장한다. claim 응답이 유실되면 해당 Worker는 실행을 시작하지 않으며, 반복 claim은 기존 실행 때문에 빈 응답이 된다. 비밀값을 재발급하거나 공개 조회로 복구하지 않는다. 이 경우 기존 Lease 만료 복구를 기다린다.
- 입력 식별값은 불변 Project ID, blend 상대 경로, Scene, Task/프레임, 실행 회차 및 `cycles-cpu-v1` 계약을 정규 JSON으로 직렬화한 SHA-256이다. Project ID는 업로드된 불변 ZIP 및 에셋 집합을 가리킨다. 파일 내용이나 설정을 수정하는 기능을 추가하면 입력 버전 모델이 필요하다. 렌더 동작이나 계약을 변경하는 제품 배포에서는 계약 버전도 변경해야 한다. 출력 해시와 이 입력 식별값은 서로 대체하지 않는다.
- `ResultCandidateService`는 Job 잠금 아래 소속과 복구 자격을 검증한다. 사전 심사와 업로드 중에는 최종 채택을 예약하지 않는다. 스트리밍 수신·형식·크기·해시 검증을 잠금 밖에서 수행하고 보관 직전에 상태를 재검사한다. 최종 채택에서는 불변 보관 파일을 다시 검증한 뒤 결과, Task, Job 및 중단 요청을 같은 트랜잭션에서 확정한다. 파일 I/O 원인과 정리 실패는 보존한다.
- 후보 채택은 같은 Task·실행 회차의 다른 활성/만료 Attempt에도 중단 요청을 남긴다. `WorkerService`는 관련 Job을 먼저 잠그고 Worker를 잠근다. 완료 Task의 미확인 중단도 Heartbeat에 포함한다. `TaskCancellationService`는 기존 사용자 취소와 별도로 채택 후 중단 확인을 처리한다. 새 Worker ID는 원래 복구 자격을 가진 별도 API로 실제 종료만 보고할 수 있다.
- `JobDeletionService`는 Job 잠금 아래 미확인 중단을 확인하고 DB 삭제 및 파일 정리를 보류한다. 범용 명령 테이블, MQ, 무제한 Lease 갱신, 재할당 유예, 자동 강제 삭제는 추가하지 않는다.

#94의 주기 분리와 후속 claim 변경은 PR #96의 main 병합을 반영했다. 완료 알림 Semaphore를 유지하고 첫 보고부터 기동 복구가 끝날 때까지 슬롯 0을 보고한다. 복구 뒤에는 직렬화된 `reportBeforeClaim()`에서 최신 스냅샷을 인정받은 다음 claim한다. 슬롯은 기동 복구, 진행 중 제출, 보관 압력의 차단 상태를 구분한다. 명시적 최종 처분을 받은 중단 확인은 로컬 기록을 정리하며 진행 중 복구의 차단 상태를 해제하지 않는다.

`ResultCandidateService`의 과거 종료 재보고는 원래 Task ID와 Attempt ID가 모두 사라진 경우에만 별도 오류를 반환한다. 기존 대상의 잘못된 자격과 범용 404는 구분한다. `SubmissionRecovery`는 실제 종료를 확인한 경우에만 그 응답을 검증해 파일을 별도 보류한다. 보류 파일은 작업 공간에 남으며 재기동에서도 다시 전송하거나 자동 삭제하지 않는다. 보류만 남으면 신규 작업을 허용하지만 `retainedBytes()`의 압력 판단에는 계속 포함한다. 별도 처분 영수증 저장소는 추가하지 않는다.

#95의 수집기와 제품 변경을 한 성능 비교에서 섞지 않으며 제품 SHA와 수집 도구 SHA를 별도로 고정한다. 실제 검증 결과와 남은 한계는 [#93 검증 기록](verification/result-recovery-93.md)을 따른다.

## 9. Blender 메모리 격리 (#107)

Worker가 Linux cgroup v2의 전용 자식 그룹에서 Blender를 실행하고 커널 메모리 증거를 수집한다. Heartbeat와 실행 슬롯은 Java Worker가 기존처럼 독립 관리한다. 서버는 보고된 Blender 예산과 OOM 하한으로 배정 가능 여부를 검사하며 별도 스케줄링 우선순위는 추가하지 않는다. 기본 PULL 및 TEST 중앙 모드 조건은 유지한다. 설정, 실행 준비와 지원 한계는 [메모리 격리 문서](worker-memory-isolation.md)를 따른다.

## 10. Project 독립 보관과 삭제 (#65)

ProjectDeletionService는 삭제 접수·취소와 DB 정리를 담당한다. JobDeletionService의 기존 그래프 삭제 및 파일 목록을 재사용하고, 파일 삭제는 기존 경로 검증을 갖춘 JobDeletionStorage가 담당한다. DB에는 준비 완료 표시와 파일 목록을 남기며 Project는 파일 정리가 끝날 때까지 DELETING으로 보존한다. 파일 IO 중에는 Project Lock을 유지하지 않는다.

ProjectDeletionWorker는 기본 1초 간격으로 DB 요청을 확인하되 전용 단일 실행기에서 처리해 다른 주기 작업의 스레드를 점유하지 않는다. 오래된 Job 정리 목록도 재시도하며 64개씩 순회해 앞선 실패가 뒷목록을 영구적으로 막지 않는다. 새로운 삭제 요청이나 TTL은 생성하지 않는다.

ProjectAnalysisUseService는 분석이 원본 파일을 사용하는 동안의 보호 기록만 관리한다. Project Lock 아래 기록을 등록하고, 기동 의도와 PID·시작 시각을 보존해 삭제와 분석 기동의 경합을 처리한다. 현재 요청의 취소와 종료 후 기록 해제를 지원한다. 재시작 전 프로세스는 소유권을 확인할 수 있을 때만 중단하며 확인할 수 없는 실행은 삭제를 보류한다. 분석 접수와 결과는 #66의 MetadataAnalysisService가 별도로 관리한다. 실행 기록과 분석 행은 use_id로 연결한다. 분석 실행기는 종료 확인된 이전 실행만 복구하고, 출처가 불명확한 기록은 파일 사용 해제나 재실행을 허용하지 않는다.


## 11. 선택 파일의 비동기 분석 (#66)

대기 요청은 DB에 저장하며 메모리 큐나 HTTP 대기에 의존하지 않는다. 단일 서버의 전용 실행 풀이 동시 분석 수(기본 1)만큼만 제출한다. 기본 1초 DB 검사로 미실행 접수와 재시도를 재발견한다. 대기 개수 상한은 없다. 실행 중인 기록은 64개 단위 순환 검사하므로 복구 불명확한 앞 기록이 뒤의 검사 기회를 막지 않는다. 실제 분석은 트랜잭션 밖에서 수행한다.

분석 행에 연결되지 않은 원본 사용 기록도 UUID 순서의 64건 단위로 순환 검사한다. 마지막으로 검사한 UUID 다음부터 조회하고 끝에 도달하면 처음으로 돌아간다. 개별 복구 실패는 식별자와 원인 예외를 로그에 남긴 뒤 다음 기록을 검사한다. 목록 조회 자체가 실패해도 실행 중 분석 복구와 슬롯 확인은 시도하되, 슬롯 수를 조회하지 못하면 새 분석을 제출하지 않는다. 커서는 메모리에 하나만 유지하며 재시작 시 처음부터 검사한다. 기록 해제 조건과 동시 실행 수는 변경하지 않는다.

Project → 분석 행의 Lock 순서를 사용한다. 원본 사용 기록은 프로세스 실행 전에 커밋하고, 분석 행에 실행 세대를 연결한 뒤 Blender를 기동한다. 두 기록의 연결 전 JVM이 종료돼도 PREPARING 사용 기록을 회수할 수 있다. 결과 갱신은 use_id가 같은 세대만 허용하며 Project 삭제 중에는 결과 저장을 거부한다. 실행 수 제한은 단일 서버 내부 계약으로 다중 서버 실행기나 MQ를 도입하지 않는다.

재분석은 마지막 성공 결과를 유지하고 새 성공 결과만 원자적으로 교체한다. Blender 버전과 사용한 분석 스크립트 SHA-256을 함께 저장한다. 버전 변경으로 자동 폐기하거나 전체 재분석하지 않는다. 상태 전이와 오류·복구 정책은 [상태 모델](state-model.md#선택-blend-비동기-분석-66), 공개 계약은 [API 명세](api-spec.md#선택-파일-분석-접수와-조회-66)를 따른다.

종료 미확인 ANALYZING과 분석 행에 아직 연결되지 않은 원본 사용 기록도 실행 슬롯으로 계산한다. 로컬 제출 목록과 DB 실행은 합집합으로 계산해 중복 점유를 피한다. 따라서 기본 슬롯 1개가 종료 미확인 실행에 남아 있으면 다른 파일의 대기도 실행되지 않을 수 있다. 확인되지 않은 종료를 가정해 동시 실행 제한을 초과하지 않는다.


## 12. Scene별 Job 일괄 생성 (#67)

JobController는 기존 단일 생성 API와 별도 batch API를 제공한다. JobService는 공통 입력 검증·Job/Task 저장 로직을 사용하며 일괄 생성에서는 Project Lock과 하나의 외부 트랜잭션을 유지한다. 모든 Scene은 한 번 읽은 저장 분석 결과로 검증한다. 생성 후 스케줄링 이벤트의 AFTER_COMMIT 경로를 재사용하며 배정 정책은 변경하지 않는다.

웹은 선택한 Scene별 범위를 보관하고 총 Task를 계산한다. 선택은 최대 10개, 합계는 최대 10,000으로 서버와 동일하게 안내한다. 생성 결과는 입력 순서의 Scene–Job ID 목록으로 표시하고 명시적인 상세 이동을 제공한다. 요청 중 ref로 연속 클릭을 차단하고 성공 뒤에는 생성 버튼을 비활성화한다. 같은 선택으로 다시 생성할 때 사용자가 준비 버튼을 눌러야 하며, 응답 유실을 이유로 자동 재전송하지 않는다. 실패 시 선택과 범위를 보존한다.

#67 단계에서는 DB 스키마와 Job/Task/Attempt 모델을 유지한다. 영속 Batch, 멱등키, 스케줄링 그룹, DAG 및 출력 접두사는 추가하지 않는다. 제한과 재전송·삭제 계약은 [API 명세](api-spec.md#여러-scene의-job-일괄-생성-67), 생성 원자성은 [상태 모델](state-model.md#scene별-job-일괄-생성-67)을 따른다.

## 13. 다운로드 표시 이름 (#68)

Job의 출력 접두사는 서버의 다운로드 표시 정보다. 출력 조회 projection은 Job의 접두사를 결과와 함께 읽어 프레임별 추가 조회를 하지 않는다. `ConfirmedOutput.fileName()`을 개별 Content-Disposition과 ZIP 항목이 함께 사용한다. 미리보기의 확정 결과 재조회도 같은 projection을 사용한다. 원본 저장은 기존 `OutputStorage`의 Attempt별 키를 유지하며 Worker 렌더 입력과 결과 복구 fingerprint는 변경하지 않는다. 공개 형식은 [API 명세](api-spec.md#출력-접두사-68)에 정의한다.
