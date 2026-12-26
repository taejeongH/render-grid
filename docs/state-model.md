# RenderGrid — Job / Task State Model

2차 장애 복구 정책은 [#50 사용자 확정 기록](https://github.com/taejeongH/render-grid/issues/50#issuecomment-6595234071)과 해당 기록이 승인한 [상세 검토안](https://github.com/taejeongH/render-grid/issues/50#issuecomment-6594003238)을 따른다. 이 문서의 2차 정책은 확정 설계이며 구현 완료를 뜻하지 않는다. 기능 구현과 검증은 #51~#53에서 수행한다.

## 1. Task 상태

Task는 Worker가 실행하는 최소 작업 단위이며, 초기에는 하나의 프레임을 하나의 Task로 관리한다.

| 상태          | 설명                                |
| ----------- | --------------------------------- |
| `PENDING`   | 실행 대기 중이거나 재시도를 기다리는 상태           |
| `RUNNING`   | Worker에 할당되어 실행 중인 상태             |
| `COMPLETED` | 렌더링 결과가 정상적으로 저장·확정된 상태           |
| `FAILED`    | 재시도가 소진되었거나 복구 불가능한 오류로 최종 실패한 상태 |
| `CANCELLED` | Job 취소에 따라 실행이 중단되거나 취소된 상태       |

### 상태 전이

```mermaid
stateDiagram-v2
    [*] --> PENDING

    PENDING --> RUNNING: 작업 할당
    RUNNING --> COMPLETED: 결과 확정
    RUNNING --> PENDING: 자동 재시도
    RUNNING --> FAILED: 최종 실패

    FAILED --> PENDING: 수동 재실행

    PENDING --> CANCELLED: Job 취소
    RUNNING --> CANCELLED: 실행 중단 확인 / 2차 취소 중 Lease 만료 복구
```

## 2. Job 상태

Job은 사용자가 요청한 전체 렌더링 작업이며, 여러 Task로 구성된다.

| 상태                    | 설명                                 |
| --------------------- | ---------------------------------- |
| `PENDING`             | 생성 후 실행을 기다리는 상태                   |
| `RUNNING`             | 하나 이상의 Task가 실행되었고 전체 작업이 진행 중인 상태 |
| `COMPLETED`           | 모든 Task가 성공한 상태                    |
| `PARTIALLY_COMPLETED` | 일부 Task가 성공하고 나머지는 최종 실패한 상태       |
| `FAILED`              | 모든 Task가 최종 실패한 상태                 |
| `CANCELLING`          | 취소 요청을 받아 실행 중인 작업을 종료하는 상태        |
| `CANCELLED`           | 취소 처리가 완료된 상태                      |

### 상태 전이

```mermaid
stateDiagram-v2
    [*] --> PENDING

    PENDING --> RUNNING: 첫 Task 할당

    RUNNING --> COMPLETED: 전체 성공
    RUNNING --> PARTIALLY_COMPLETED: 일부 성공 / 일부 실패
    RUNNING --> FAILED: 전체 실패

    PENDING --> CANCELLING: 취소 요청
    RUNNING --> CANCELLING: 취소 요청
    CANCELLING --> CANCELLED: 취소 처리 완료

    PARTIALLY_COMPLETED --> RUNNING: 실패 Task 재실행
    FAILED --> RUNNING: 실패 Task 재실행
```

Task가 모두 종료되었을 때 다음 규칙으로 Job 상태를 결정한다.

- 전체 성공 → `COMPLETED`
- 일부 성공, 일부 최종 실패 → `PARTIALLY_COMPLETED`
- 전체 최종 실패 → `FAILED`
- 취소 요청에 따른 종료 → `CANCELLED`

아직 `PENDING` 또는 `RUNNING` 상태인 Task가 있다면 Job을 성공·실패 종료 상태로 확정하지 않는다.

## 3. TaskAttempt 상태

TaskAttempt는 Task의 한 번의 실행 시도를 기록한다. Task의 최종 성공·실패 여부와 개별 Attempt의 종료 상태는 구분한다.

| 상태 | 설명 |
|---|---|
| `ASSIGNED` | Worker에 할당됐으나 실제 렌더링 시작은 아직 보고되지 않은 상태 |
| `RUNNING` | 실제 렌더링 시작이 보고된 상태 |
| `COMPLETED` | 해당 Attempt의 검증된 결과가 확정된 상태 |
| `FAILED` | 해당 실행 시도가 실패한 상태. Task의 자동 재시도 소진을 뜻하지 않는다. |
| `CANCELLED` | Worker가 실행 중단을 확인한 취소 상태 |
| `EXPIRED` | 2차 복구에서 Lease 만료로 실행 권한을 종료한 상태. 실제 프로세스 종료 확인을 뜻하지 않는다. |

Lease 만료는 `lease_expires_at <= 서버 now`로 판단한다. MVP는 만료된 권한을 거부하며, 2차 복구는 현재 활성(`ASSIGNED`·`RUNNING`) Attempt를 `EXPIRED`로 기록한다. `FAILED`는 실행 실패, `EXPIRED`는 권한 만료를 뜻한다. `finished_at`은 서버가 논리적 종료를 확정한 시각이며 EXPIRED의 실제 Blender 종료 시각으로 해석하지 않는다.

## 4. 실행 정책

### 작업 할당

- Worker는 HTTP Pull 방식으로 작업을 요청한다.
- Scheduler는 실행 가능한 Task를 선택하고 작업 소유권을 부여한다.
- 실행 가능한 `PENDING`·`RUNNING` Job의 ID 오름차순, 같은 Job에서는 `PENDING` Task의 프레임 오름차순으로 선택한다. 잠금 대기 후에는 Job·Task 상태를 다시 확인한다.
- 최초 Heartbeat에서 가용 슬롯 1을 보고한 Worker만 할당받는다. 서버에 현재 활성 Attempt가 남아 있으면 Lease 만료 여부와 관계없이 추가 할당하지 않는다. 할당과 동시에 서버의 가용 슬롯을 0으로 변경하며, 이후 Heartbeat가 슬롯 1을 보고해도 현재 활성 Attempt가 있으면 슬롯을 반환하지 않는다.
- 할당 시 TaskAttempt를 `ASSIGNED`로 생성하고 `Task.current_attempt_id`에 연결한다. 실제 렌더링 시작 시 Attempt를 `RUNNING`으로 전환하며, Task는 할당 시점부터 `RUNNING`이다.
- 하나의 Task에는 동시에 최대 하나의 유효한 실행 소유권만 존재한다.
- 소유권 검증은 `TaskAttempt.id`와 `Task.current_attempt_id`의 일치, Task·Attempt의 실행 가능 상태 및 Lease 유효성을 기준으로 한다. 만료되거나 소유권이 회수된 Attempt는 결과를 확정할 수 없다.
- 작업 할당과 상태 변경은 DB 트랜잭션으로 처리한다.
- 시작 보고는 현재 소유권과 Lease가 유효하고 Job이 `PENDING` 또는 `RUNNING`일 때만 수락한다. 유효한 `RUNNING` Attempt의 시작 재보고는 최초 시작 시각을 유지하며 성공 처리한다. 시작 보고로 Lease를 갱신하지 않는다.

### 실패 및 재시도

- 일시적인 오류는 최초 실행 이후 최대 3회 자동 재시도한다. (최대 4회 실행)
- Worker 장애와 렌더링 실패는 동일한 자동 재시도 횟수에 포함한다.
- 재시도 시 Task를 `PENDING` 상태로 전환한다.
- 자동 재시도 대기는 서버의 `Task.retry_available_at`에 영속화한다. 실패 수락 시 재시도 횟수를 증가시키고 1·2·3번째 재시도에 각각 10·20·40초와 해당 간격의 0~20% jitter를 더한다. 해당 시각 이상인 Task만 다음 claim에서 할당하며, 대기 중인 프레임이 다른 실행 가능한 Task를 막지 않는다. Worker는 대기 중 슬롯을 점유하지 않는다.
- 재시도 가능 시각은 할당 시 해제한다. 수동 재실행은 대기 없이 새 주기를 시작하며 기존 Job 시작 시각을 유지하고 종료 시각을 해제한다.
- Scene 없음, 미지원 출력 형식, 누락·외부 에셋, 유효하지 않은 프로젝트 ZIP·선택 파일 및 Blender 실행 파일 없음·실행 권한 없음은 영구 오류다. 다운로드 통신·기타 준비·일시적 프로세스 시작 실패, 일반 렌더 오류와 미등록 오류는 제한된 자동 재시도 대상으로 처리한다. 현재 식별 가능한 진단 코드로 분류하며 오류 문자열을 분석해 분류하지 않는다.
- 취소·소유권 상실에 따른 `EXECUTION_INTERRUPTED`는 실패 전이·자동 재시도 대상에서 제외한다. Lease 만료나 취소 중 실패 보고도 거부하며 장애 자동 복구와 취소 확인은 별도 기능이 담당한다.
- 실패 보고는 Job을 먼저 잠그고 현재 Worker·Attempt·Task 소유권과 유효한 Lease를 검증한 뒤 Attempt 실패, Task 재시도·최종 실패 및 Job 집계를 같은 트랜잭션에서 처리한다. 이미 저장한 실행 관측 정보와 원인이 다르면 거부한다.
- 현재 Attempt에 대해 같은 Worker가 보낸 동일 실패 보고는 Lease 만료·Job 종료 이후에도 성공 응답만 재현하며 재시도 횟수·예약 시각·종료 시각을 변경하지 않는다. 다른 내용, 소유권 교체 이후의 보고는 거부한다.
- 각 실행 시도는 별도로 기록한다.
- 재시도 횟수가 소진되거나 복구 불가능한 오류가 발생하면 `FAILED`로 확정한다.
- `PARTIALLY_COMPLETED` 또는 `FAILED` Job에서는 사용자가 실패한 Task만 수동으로 재실행할 수 있다.
- 수동 재실행 시 `execution_round`를 증가시키고 `retry_count`를 초기화하여 새 실행 주기를 기준으로 자동 재시도 횟수를 계산한다. 기존 Attempt 이력과 성공 결과물은 유지한다.

### Blender 메모리 부족 (#107)

- 격리된 Blender의 로컬 cgroup 한도 초과와 OOM 종료가 함께 확인되면 `MEMORY_LIMIT_EXCEEDED`로 보고한다. 취소와 일반 SIGKILL을 메모리 부족으로 추정하지 않는다.
- 유효한 현재 Attempt의 실패 수락 시 실패한 상한보다 1바이트 큰 값을 `minimum_render_budget_bytes`의 하한으로 저장한다. 이미 더 큰 하한이 있으면 유지한다. 정확한 필요 메모리 추정치가 아니다.
- 신선한 Heartbeat가 있고 OFFLINE이 아닌 등록 Worker 중 더 큰 Blender 예산의 Worker가 존재하면 기존 자동 재시도 횟수와 backoff를 사용한다. BUSY Worker도 이후 가용해질 수 있으므로 존재 여부에는 포함한다. 없으면 즉시 Task를 FAILED로 종료한다.
- 이후 Pull과 TEST 중앙 배정 모두 하한을 충족하는 Worker만 사용한다. 예산 미보고 Worker와 같거나 작은 예산은 제외한다. 실행 가능한 후보 사이의 FIFO와 Job → Worker Lock 순서, 배정 확정 시 재검사는 유지한다.
- 수동 재실행은 더 큰 예산의 생존 Worker가 준비됐는지 확인한 뒤 허용하며 기존 하한을 보존한다. 준비되지 않았으면 기존 `JOB_RETRY_NOT_ALLOWED`로 거부한다.
- OOM 관측 정보만 저장된 뒤 Lease가 만료된 경우에도 등록 예산과 일치하는 증거를 확인해 같은 하한과 재시도 가능 여부를 적용한다. 취소 중이면 기존 취소 전이가 우선한다. 서버가 증거를 전혀 받지 못한 경우의 한계는 [실행 문서](worker-memory-isolation.md#장애-경계와-남은-제한)를 따른다.

### 작업 취소

- 사용자가 취소를 요청하면 Job을 `CANCELLING`으로 전환한다.
- 새로운 Task 할당을 중단한다.
- `PENDING` Task는 `CANCELLED`로 변경한다.
- `RUNNING` Task는 Worker의 Heartbeat 응답으로 대상 Attempt의 취소 명령을 전달하고 Blender 프로세스의 중단을 확인한 뒤 `CANCELLED`로 변경한다.
- Worker는 Blender 프로세스의 중단을 확인한 후 전용 취소 확인 API로 보고한다. 중단 확인이 없으면 MVP에서는 Job을 `CANCELLING`으로 유지한다. 2차에서는 아래 장애 복구 정책으로 Lease 만료 후 논리적으로 종료한다.
- 취소 확인은 Lease가 만료되어도 요청 Worker와 대상 Attempt의 관계 및 취소 대상 여부를 검증해 수신한다. 이는 Lease 갱신이나 결과 확정 권한 복구가 아니다. 다른 Attempt로 소유권이 변경된 Task나 이미 확정된 결과를 변경하지 않는다.
- 동일한 취소 확인 보고의 재전송은 성공으로 처리하며 상태를 다시 변경하지 않는다.
- 모든 Task의 실행 또는 취소 처리가 끝나면 Job을 `CANCELLED`로 확정한다.
- 이미 완료된 Task와 결과물은 유지한다.

### Job 삭제

- `COMPLETED`·`PARTIALLY_COMPLETED`·`FAILED`·`CANCELLED` Job만 삭제할 수 있다. 대기·실행·취소 진행 중에는 먼저 취소를 완료해야 한다.
- 프로젝트 → Job 순서로 잠그고 종료 상태를 다시 확인한다. Job 생성도 저장 결과 검증과 저장 트랜잭션에서 프로젝트를 잠그므로 Project 삭제 접수와 새 참조 생성을 직렬화한다. 수동 재실행도 Project → Job 순서로 검사한다. Job만 잠그는 실행 상태 변경은 기존 순서를 유지한다.
- 관련 RenderOutput 삭제 → Task의 현재 Attempt 참조 해제 → 전체 Attempt 삭제 → Task 삭제 → Job 삭제를 한 DB 트랜잭션에서 수행한다. 같은 트랜잭션에서 파일 정리 목록을 영속화한다. 마지막 Job을 삭제해도 Project와 원본은 보존한다.
- #159/V16은 삭제 가능한 Job의 전송 이력이 있으면 같은 DB TX에서 원행 전체를 별도 영속 HELD 보존 목록으로 인계한 뒤 Attempt 그래프를 삭제한다. 인계 충돌/실패나 후속 DB 삭제 실패는 원행 제거까지 롤백한다. Project 일괄 삭제도 같은 경로를 사용한다. HELD 인계는 미확정 객체의 보관 책임 이전이지 객체 삭제 완료가 아니며, 기존 DISK 파일 정리와 분리한다. 구조와 필드는 [ERD](erd.md#삭제된-전송의-held-소유권-159--v16)를 따른다. S3 DELETE/GC/자동 만료나 물리 중단 확인 생략은 도입하지 않는다.
- DB 커밋 후 파일을 정리한다. DB 삭제 실패 시 파일을 삭제하지 않는다. 파일 정리나 정리 목록 제거의 커밋이 실패하면 목록을 보존하며, 이미 지운 파일은 없는 상태를 허용해 같은 DELETE로 재시도한다. DB에서 삭제한 Job은 파일 정리 대기 중에도 조회할 수 없다. Project는 별도 삭제 계약을 따른다.
- 동시에 들어온 파일 정리는 목록 행을 잠가 직렬화한다. 전체 정리 성공 후 목록을 제거한다. #65의 삭제 작업자가 이미 접수된 파일 목록을 재시도하며, 사용자 요청 없이 새 삭제를 만들지는 않는다. 반복 삭제의 HTTP 응답은 [API 명세](api-spec.md#job-관리)를 따른다.

### Project 업로드의 파일 보상 (#136)

- ZIP 검증·보관 이후 기존 TransactionTemplate으로 Project를 등록한다. ProjectService 업로드 메서드 자체에는 트랜잭션 프록시를 추가하지 않으며 Repository의 기존 JPA 트랜잭션 참여를 유지한다.
- 파일 보상 삭제는 등록 callback 안에서 실패하고 해당 트랜잭션의 afterCompletion이 STATUS_ROLLED_BACK을 보고한 경우에만 수행한다. 기존 정리 실패는 원인 예외의 suppressed에 보존한다.
- 등록 callback이 반환된 뒤에는 커밋 시도와 후처리에 진입할 수 있다. 이후 예외는 rollback 신호가 오더라도 파일 보상 삭제 근거로 삼지 않는다. DB 커밋 성공 뒤 afterCommit callback 예외나 응답 매핑 실패가 호출자에게 전달돼도 이미 참조된 파일을 보존한다.
- DB 트랜잭션 시작 불가, rollback 실패·미보고, STATUS_UNKNOWN 또는 외부 트랜잭션 참여로 완료가 아직 확인되지 않은 경우도 파일을 보존한다. 단순 DB 재조회로 참조가 없다고 추정해 지우지 않는다. DB에 등록되지 않은 파일이 남을 수 있으며 자동 삭제·신규 상태·정리 작업자는 추가하지 않는다.
- 업로드 검증·파일 저장 자체의 예외 정리와 기존 Project 삭제는 별도 계약을 유지한다. 보존한 파일의 소유권은 #133 진단으로 조사할 수 있지만 그 결과가 처분 승인은 아니다. 검증 범위는 [#136 보고서](verification/project-upload-compensation-136.md)를 따른다.

### Project 보관과 삭제 (#65)

- 기본 ACTIVE는 원본 보관 상태이며 Job이 없어도 유지한다. 삭제 요청 시 deletion_requested_at을 최초 한 번 기록하고 DELETING으로 표시한다.
- 삭제는 Project → Job ID 순서의 Lock 아래 관련 실행 가능한 Job을 취소하고 접수한다. 새 분석, Job 생성과 수동 재실행은 PROJECT_DELETING으로 거부한다. 같은 Project에 뒤늦게 Job이 남지 않도록 생성·재실행도 같은 Lock 순서를 사용한다.
- Worker 중단 확인 또는 기존 Lease 만료 복구에 따른 취소 확정을 기다린다. Lease 만료는 물리 프로세스 종료의 증명이 아니다. 기존의 미확인 stop_requested 실행은 삭제를 막으며, 권한을 잃은 Worker의 지연된 요청으로 데이터를 복원하지 않는다.
- 분석 원본 사용 기록이 남아 있으면 Project 파일을 삭제하지 않는다. 현재 서버의 분석을 중단하고 종료를 확인한 뒤 기록을 해제한다. 기동 의도와 PID 기록 사이에 서버가 중단되는 등 종료를 판단할 수 없는 기록은 자동으로 지우지 않는다. 이는 분석 요청 상태와 별개인 삭제 보호 기록이다.
- 종료 조건을 만족하면 관련 Job 그래프와 파일 정리 목록을 같은 트랜잭션에 반영하고 deletion_prepared를 기록한다. 파일을 정리하는 동안 Project는 DELETING으로 조회할 수 있고 blendFiles는 빈 목록이다.
- 커밋 후 파일을 삭제하며 이때 Project Lock을 유지하지 않는다. 오류 시 목록과 삭제 상태를 보존해 재시도한다. 모든 파일 정리 뒤 Project 행을 제거한다. 따라서 관련 Job은 먼저 조회되지 않을 수 있으며 Project는 파일 정리 완료 후 404가 된다.
- UI의 관련 Job 수는 확인 화면의 조회 시점 값이다. 화면에 전체 Job·원본·결과 삭제와 실행 중 작업 중단, 확인 이후 추가된 관련 Job도 대상이라는 점을 안내한다. 최종 삭제 대상은 접수 시 Project Lock 아래 확정한다.
- 삭제 작업자는 DB 요청을 재검사하므로 서버 재시작 후에도 접수된 삭제를 이어간다. TTL, 강제 종료 확인 생략, 임의의 미확정 기록 해제는 도입하지 않는다. 비동기 분석 접수와 저장 결과도 Project 삭제의 DB 정리 범위에 포함한다.

### Heartbeat 및 소유권 검증 (MVP)

- Heartbeat 10초와 Lease 60초를 유지하며 외부 설정으로 변경할 수 있다. [#27의 소규모 Pull 비교](verification/heartbeat-lease-27.md#기본값-결정)는 Lease를 더 줄일 근거가 부족하다는 유지 결정의 기록이며 최적값의 증명이 아니다. 실제 장애 빈도와 정상 실행의 갱신 공백 분포, 복구 시간 요구가 확보되거나 달라지면 재검토한다.
- Worker는 Heartbeat로 생존 상태와 가용 자원, 활성 Attempt를 보고하며, 서버는 같은 Heartbeat 처리에서 현재 소유권과 Lease가 유효한 활성 Attempt의 Lease를 갱신한다.
- 만료되거나 소유권이 회수된 Attempt는 Heartbeat를 보내더라도 Lease를 갱신하지 않는다.
- 이전 Worker가 뒤늦게 완료를 보고하더라도 유효하지 않은 실행 시도라면 거부한다.
- MVP에서는 만료된 소유권으로 결과를 확정할 수 없지만 해당 Task를 자동으로 복구하지는 않는다. 따라서 Worker 장애나 Lease 만료로 미완료 작업이 남을 수 있다.

### Worker 장애 복구 (2차)

#### 판정 기준과 Worker 복귀

- Worker 현황과 신규 할당 허용은 Heartbeat 신선도, Attempt 실행 권한은 Lease로 별도 판단한다. Worker가 `OFFLINE`이어도 아직 유효한 Lease를 강제 회수하지 않는다. 반대로 Heartbeat가 계속 도착해도 특정 Attempt의 Lease가 만료되면 해당 실행 권한은 없다.
- 서버의 주입 가능한 `Clock`·`Instant`를 사용하며 Worker 시각은 권한 판정에 사용하지 않는다. 후보 조회는 확정 판정이 아니며 잠금 획득 후 현재 시각·상태·현재 소유권을 다시 확인한다. `lease_expires_at == now`부터 만료다.
- 마지막 Heartbeat부터 무응답 임계값 이상 경과하면 `OFFLINE`으로 판정한다. 최초 Heartbeat가 없으면 `created_at`부터 계산하며 첫 Heartbeat 전에는 할당하지 않는다. 읽기 API는 상태를 전이하지 않는다. claim도 잠금 아래 신선도를 검사하여 오래된 슬롯 1 보고만으로 할당하지 않는다.
- 복구 자체는 Worker를 `IDLE` 또는 슬롯 1로 바꾸지 않는다. `OFFLINE` 복귀에는 유효한 새 Heartbeat가 필요하다. 미인정 활성 Attempt를 보고하는 동안 서버 유효 슬롯은 0이다. Worker가 거부된 이전 실행을 중단한 뒤 활성 실행 없음·슬롯 1을 새 Heartbeat로 보고해야 신규 할당할 수 있다. Heartbeat로 Worker가 복귀해도 만료된 Attempt 권한은 부활하지 않는다.
- 프로세스 재기동은 새 Worker ID를 발급하는 기존 등록 정책을 유지한다. 이름으로 등록을 병합하거나 이전 실행 권한을 이어받지 않으며 이전 등록·Attempt 이력을 보존한다.

#### 복구 전이표

복구 대상은 `RUNNING` Task에 연결된 **현재 활성 Attempt**이며 Lease 만료를 직접 조건으로 삼는다. 전이·재시도 예약·Job 집계는 같은 Job 단위 트랜잭션에서 확정한다.

| Job / 이벤트 조건 | Attempt | Task / 재시도 | Job 및 보존 정보 |
|---|---|---|---|
| `PENDING`·`RUNNING`, Lease 유효 (`now < lease_expires_at`) | 활성 상태 유지 | 변경 없음 | Worker OFFLINE·서버 재시작만으로 회수하지 않음 |
| `PENDING`·`RUNNING`, Lease 만료, 재시도 예산 남음 | `ASSIGNED`·`RUNNING` → `EXPIRED` | `RUNNING` → `PENDING`, 예산 1회 소비·Backoff 예약 | Task 변경 후 집계, 성공 결과 보존 |
| `PENDING`·`RUNNING`, Lease 만료, 재시도 예산 소진 | 활성 → `EXPIRED` | `RUNNING` → 최종 `FAILED`, 추가 예약 없음 | 전체 종료 시 기존 성공·실패 집계 규칙 적용 |
| `CANCELLING`, Lease 유효 | 활성 상태 유지 | `RUNNING` 유지, 취소 명령·중단 확인 대기 | 기존 취소 흐름 유지 |
| `CANCELLING`, Lease 만료 | 활성 → `EXPIRED` | `RUNNING` → `CANCELLED`, 재시도 예산 소비·재할당 없음 | 모든 Task 종료 시 `CANCELLED`, 성공 결과 보존 |
| 이미 종료된·교체된 Attempt의 반복 검사 | 변경 없음 | 예산·예약 변경 없음 | 최초 종료 시각·이력 유지 |
| 취소 복구 후 같은 Worker의 늦은 취소 확인 | `EXPIRED` 유지 | `CANCELLED` 유지 | 소속·취소 문맥·현재 참조 확인 후 멱등 성공, 최초 종료 시각 유지 |

- 장애는 렌더링 실패와 같은 최대 3회 자동 재시도 예산(최초 포함 최대 4회 실행)을 사용한다. 복구 전이를 확정하는 서버 시각부터 10·20·40초 + 해당 간격의 0~20% jitter를 계산해 `retry_available_at`에 저장한다. 이미 소비한 렌더 실패·장애 예산은 공유하며 반복 감지로 추가 소비하지 않는다.
- 정상 실패의 재시도 정책을 공유하되, 유효 Lease를 요구하는 Worker 실패 HTTP API를 복구 처리에서 호출하지 않는다. EXPIRED는 Worker가 제출하는 렌더 실패 원인이 아니다. 기존 실행 관측 정보·오류·로그를 덮어쓰지 않는다.
- `current_attempt_id`는 마지막 종료 Attempt를 유지한다. 활성 상태·Lease 검사를 함께 하므로 참조가 남아도 실행 권한은 없다. 다음 할당에서 새 Attempt로 교체하고 수동 재실행은 기존 참조 해제·`execution_round` 증가·`retry_count` 초기화 규칙을 유지한다. 새 Fencing Token 컬럼은 추가하지 않는다.
- 기본 재할당은 HTTP Pull claim을 사용하며 TEST 중앙 모드는 동일한 준비 Task와 실행 권한 규칙을 사용한다. 다른 가용 Worker가 없으면 대기하며 기존 성공 결과·Attempt 이력을 유지한다.
- 취소 복구의 Job `CANCELLED`는 서버가 실행 권한과 추가 할당을 종료했다는 뜻이다. 원격 프로세스의 실제 중단을 보장하지 않으며 Attempt `EXPIRED`와 중단 확인된 `CANCELLED`로 구분한다. 늦은 취소 확인은 삭제된 대상이나 현재 참조가 교체된 대상에 기존 오류 계약을 유지한다.

#### 기동·주기 검사와 경합

- 단일 Scheduler의 기동 후 검사와 주기 검사는 DB 기반의 같은 멱등 복구를 사용한다. API 수용을 막는 별도 기동 장벽은 두지 않는다. 재시작만으로 유효 Lease를 회수하지 않으며 기존 재시도 예약·실행 주기·성공 결과·이력을 보존한다.
- ID 기반 제한 조회로 후보를 순회하며 영구적인 메모리 커서·복구 목록에 의존하지 않는다. 모든 Job을 잠그는 큰 트랜잭션 대신 Job 단위로 커밋한다. 잠금·후보 순회·실패 재개 책임은 [아키텍처](architecture.md#7-2차-장애-복구-실행-설계)를 따른다.
- 상태 변경은 동일한 Job 잠금으로 직렬화한다. 네트워크 분리로 물리적인 중복 렌더가 생길 수 있으나 현재 유효한 Attempt만 결과를 확정한다. 업로드 후 DB에 미확정된 파일은 복구 시 임의로 결과로 승격하거나 자동 정리하지 않는다.

| 경합 / 선행 순서 | 후행 처리와 확정 결과 | 관련 불변식 |
|---|---|---|
| Heartbeat 갱신이 유효 Lease 안에서 먼저 확정 | 복구는 잠금 후 연장된 Lease를 확인하고 건너뜀 | INV-001·002 |
| 만료 경계 도달 또는 복구가 먼저 확정 | 늦은 Heartbeat는 Lease를 부활시키지 않음 | INV-001·002 |
| 완료 확정 → 복구 | 완료 Attempt·Task·검증 결과 보존, 복구 건너뜀 | INV-002·003·005·006 |
| 복구 → 이전 Attempt 업로드·완료·시작·실행/로그 보고·실패 보고 | 기존 소유권 오류로 거부, 새 실행·예산·결과 변경 없음 | INV-001·002·003·005 |
| 정상 실패 확정 → 복구 | 종료된 Attempt는 건너뛰어 예산·예약 중복 반영 방지 | INV-006·007 |
| 취소 요청 → 복구 | 유효 Lease 동안 중단 확인 대기, 만료 시 취소 전이, 재할당 없음 | INV-004·006·007 |
| 일반 복구 → 취소 요청 | 재시도 대기 `PENDING` Task를 취소, 성공 결과 유지 | INV-004·006·007 |
| 중단 확인 → 복구 / 취소 복구 → 늦은 중단 확인 | 먼저 기록한 `CANCELLED` / `EXPIRED`와 최초 종료 시각 유지 | INV-004·007 |
| claim → 복구 / 복구 → claim | 잠금 후 현재 활성 실행·슬롯 재검사 / 예약 시각 이후 준비된 Worker에 새 Attempt 할당 | INV-001·004·007 |
| 복구 일부 커밋 → 서버 재시작·검사 재실행 | 커밋된 전이는 건너뛰고 롤백·미처리 후보만 재평가 | INV-001·006·007 |

만료 직전·동일·직후, ASSIGNED/RUNNING, 반복·롤백 복구, 공유 예산 소진, 부분 완료·수동 재실행, 위 경합의 양쪽 선행 순서, Worker 복귀·재등록 및 복구 중 서버 재시작은 #51~#53에서 실제 PostgreSQL·프로세스 장애 테스트로 검증한다. 이 표는 설계 검토이며 테스트 통과 증거가 아니다.

### 결과물 확정

- 결과물은 Attempt별 임시 파일로 저장한 후 소유권과 파일을 검증하여 확정한다.
- 오래된 Attempt의 제출은 현재 결과물이나 Task 상태를 변경할 수 없다.
- 동일 Attempt의 중복 제출은 결과를 중복 확정하지 않으며, 확정 실패 시에도 검증된 결과물과 Task 완료 상태의 정합성을 유지해야 한다.
- 업로드가 끝난 파일은 Attempt별 경로에 원자적으로 이동해 보관하며 같은 경로를 덮어쓰지 않는다. 같은 바이트의 재전송은 성공, 다른 바이트는 충돌로 처리한다. 전송 중에는 Job 잠금을 유지하지 않으며 전송 전후에 소유권을 검사한다.
- 완료 처리에서는 Job을 먼저 잠그고 현재 소유권·Lease와 파일을 다시 검사한 뒤 RenderOutput 등록, Task·Attempt 완료 및 Job 집계를 같은 DB 트랜잭션으로 처리한다. 파일 검사와 집계 후에도 Lease가 유효해야 한다.
- 같은 Worker가 이미 완료한 현재 Attempt의 동일 형식 완료 요청을 다시 보내면 기존 결과를 반환한다. 이 경우 Lease 만료나 Job 종료는 기존 성공 응답의 반환을 막지 않으며 소유권을 되살리거나 상태·완료 시각을 변경하지 않는다. 다른 Worker나 다른 현재 Attempt의 요청은 거부한다.
- 파일 보관 후 DB 처리에 실패하면 파일을 비공개로 남겨 동일 요청의 재시도에 사용한다. RenderOutput에 등록되지 않은 파일은 결과 조회·다운로드 대상으로 사용하지 않는다. 강제 종료나 DB 실패로 남은 미참조 파일의 자동 정리는 제공하지 않는다.

### 결과 제출 복구와 이전 결과 채택 (#93)

정상 완료와 별도 후보 채택을 구분한다. 위의 현재 Attempt·상태·Lease 검사는 기존 완료 API에 그대로 적용한다. 만료 결과 채택은 [사용자 위임 결정](https://github.com/taejeongH/render-grid/issues/93#issuecomment-6673991822)에 따라 추가된 서버 심사 경로이다.

1. 성공 렌더 파일을 제출 저널에 게시한 뒤 전송한다. 전송 준비, 업로드, 완료 요청 및 제한 재시도 중에는 슬롯과 활성 Attempt Heartbeat를 유지한다. 전송 실패는 렌더 실패나 자동 렌더 재시도 예산 소비로 바꾸지 않는다.
2. 일시적 전송 오류와 HTTP 408/429/5xx만 재시도한다. 로컬 파일 오류, 응답 검증 실패, 인증 거부는 자동 재전송하지 않는다. 소유권·취소 거부는 정상 제출을 끝내고 별도 후보 심사 또는 보존으로 전환한다. 라운드 상한은 [실행 설정](../README.md#결과-제출-복구-설정-93)을 따른다.
3. 소진된 파일은 삭제하지 않는다. 실제 프로세스는 종료됐어도 보관 제출이 남으면 Worker의 슬롯 보고는 0이다. 소진 후에는 기존 Attempt의 Lease를 계속 연장하지 않는다. 기동, Heartbeat 실패 뒤 첫 성공, 처음 확인한 소유권 거부를 복구 계기로 삼는다. 같은 Heartbeat마다 새 라운드를 만들지 않는다.
4. 새 claim 전에 보관 결과의 작은 식별 정보를 심사받는다. 이 사전 심사는 채택 예약이 아니며 다른 Worker의 재할당보다 항상 앞서지 않는다. 현재 소유권이 여전히 유효하면 기존 완료 API로 제출한다. 그렇지 않으면 복구 자격과 입력을 검증한 후보 경로를 사용한다.
5. 서버는 원래 Attempt의 소속과 시작 기록, 별도 실제 중단 보고, 현재 실행 회차, 불변 프로젝트·Job 입력과 렌더 계약 식별값을 확인한다. 출력 크기, SHA-256 및 PNG/EXR 검증을 수행한다. 해시는 올바른 입력의 렌더라는 증명이 아니다. 신뢰된 내부 Worker가 입력을 준수한다는 기존 경계를 유지한다.
6. Job 잠금 아래 취소, 현재 실행 회차와 기존 확정 결과를 다시 검사한다. `PENDING`·`RUNNING`·`FAILED` Task의 같은 회차 결과를 채택할 수 있다. 이미 성공한 Task는 덮어쓰지 않는다. 수동 재실행으로 회차가 달라지면 이전 파일은 채택하지 않는다. 취소가 먼저 확정되면 후보를 채택하지 않는다.
7. 검증·안전한 파일 보관이 끝난 뒤 `RenderOutput` 등록과 Task 완료, Job 집계, 같은 Task·회차의 불필요한 실행 중단 요청을 함께 커밋한다. 채택 경로에 한해 실패·부분 완료 Job도 결과를 다시 집계한다. 정상 집계의 기존 허용 전이는 유지한다. `Task.current_attempt_id`는 마지막 실행 권한 참조이며 결과 생성 Attempt와 달라도 된다. 이전 Attempt의 Lease와 EXPIRED 이력을 되살리지 않는다.
8. 중단 요청 시 활성 실행은 EXPIRED로 논리 종료한다. 이미 EXPIRED인 실행도 중단 요청 대상으로 남길 수 있다. 최초 논리 종료 시각과 기존 진단은 보존한다. `stop_requested_at`·`stop_confirmed_at`과 실제 종료 보고인 `execution_stopped_at`을 분리한다. 실제 종료를 먼저 보고받은 경우 이후 중단 요청도 확인할 수 있다. Lease 만료나 논리 종료만으로 확인을 만들지 않는다.
9. Task가 COMPLETED여도 미확인 중단을 Heartbeat로 반복 전달한다. 서버는 미확인 실행이 있는 Worker를 슬롯 0으로 제한한다. Worker는 프로세스 종료 확인 뒤 멱등 확인을 보낸다. 새 Worker ID의 복구 자격은 이전 파일 제출과 실제 중단 확인에만 사용하며 실행 권한을 승계하지 않는다.
10. 완료 Job에도 미확인 중단이 있으면 삭제를 409로 보류한다. 확인 뒤 기존 삭제 흐름을 적용한다. 영구 미복귀 Worker의 강제 삭제·수동 정리 정책은 미확정이며 시간만으로 삭제하지 않는다.

원본 파일 정리는 서버의 인증된 채택 완료, 기존 결과 확정, 취소 또는 회차 변경 판정 뒤 해당 Worker 전용 복구 디렉터리에서만 수행한다. 입력 불일치·인증 실패·서버 장애는 정리 허가가 아니다. 보관 압력은 신규 claim을 중단시키며 미확정 파일을 삭제하지 않는다.

[추가 사용자 결정](https://github.com/taejeongH/render-grid/issues/93#issuecomment-6677016863)에 따라 실제 종료가 확인된 과거 기록은 진행 중 제출과 구분할 수 있다. 서버의 전용 종료 보고에서 원래 Task·Attempt가 모두 삭제됐다는 명시적 응답을 검증한 경우 `HELD_TARGET_REMOVED`로 보류한다. 보류 파일과 식별 정보는 그대로 남기며 보관 압력에 포함한다. 이 기록만으로 신규 claim을 막거나 계속 Lease를 연장하지 않는다. 실제 종료 미확인, 일반 404와 서버 장애는 보류 전환이나 슬롯 해제 근거가 아니다. 별도 처분 영수증 저장소와 자동 삭제는 추가하지 않는다. 영구 보류 기록의 수동 정리 정책은 미확정이다.

## 5. 핵심 불변식

| ID      | 불변식                                                   |
| ------- | ----------------------------------------------------- |
| INV-001 | 하나의 Task에는 최대 하나의 유효한 실행 소유권만 존재한다.                   |
| INV-002 | 정상 완료는 현재 유효한 실행 소유권을 요구한다. 이전 결과는 별도 서버 후보 심사를 통과해야 하며 기존 실행 권한을 복원하지 않는다. |
| INV-003 | `COMPLETED` Task에는 검증된 결과물이 존재해야 한다.                  |
| INV-004 | `CANCELLING` 또는 `CANCELLED` Job에는 새로운 Task를 할당하지 않는다. |
| INV-005 | 동일 실행 시도의 중복 완료 보고는 결과를 중복 확정하지 않는다.                  |
| INV-006 | 하나의 Task 실패가 다른 Task의 완료 결과를 무효화하지 않는다.               |
| INV-007 | Job의 최종 상태는 포함된 Task들의 상태 및 취소 여부와 일치해야 한다.           |

## 6. 추후 결정할 사항

- Heartbeat 주기와 Lease 유효기간의 운영 기준: #27에서 측정 후 재검토
- Worker 무응답·검사 주기·후보 배치의 운영 기준: 초기값과 재검토 책임은 [아키텍처](architecture.md#7-2차-장애-복구-실행-설계)를 따르며 #57에서 측정 후 결정
- 재시도 횟수·Backoff·jitter와 오류 분류의 운영 기준: 초기 최대 3회와 10·20·40초 + 0~20% jitter는 [후속 이슈 #32](https://github.com/taejeongH/render-grid/issues/32)에서 복구율·비용을 측정한 후 재검토


## 7. TEST 중앙 배정의 실행 권한 (#111·#112)

중앙 모드도 Task RUNNING과 Attempt ASSIGNED, 기존 Lease 및 current_attempt_id로 실행 권한을 관리한다. 수신 등록 자체는 실행 권한이 아니다. 최종 요청 검사 이전 소실은 배정을 롤백하며 검사 이후 소실은 같은 ASSIGNED/Lease로 재전달한다. RUNNING, 만료, 취소 또는 교체된 권한을 재기동용 입력으로 반환하지 않는다. 재전달은 Lease를 연장하거나 Attempt·렌더 재시도 횟수를 늘리지 않는다.

중앙 ASSIGNED 최초 received는 유효 Lease, 현재 Task 참조, Worker, 실행 회차, fingerprint와 Job PENDING/RUNNING을 검사한다. 비밀값 해시와 received_at은 함께 바인딩한다. 동일 비밀값의 반복 확인은 유효 ASSIGNED/RUNNING에서 204이며 최초 값을 유지한다. 다른 비밀값, 취소, 만료, 교체 및 종료는 409다. flush 뒤 Lease 재검사 실패도 전체 롤백한다. start는 중앙 Attempt의 received_at을 추가 검사하며 과거 PULL에는 소급하지 않는다. 서버를 PULL로 되돌려도 이 조건은 유지한다.

로컬 미기동 수신과 실제 기동 후 복구의 구분 및 내구 저장 절차는 [아키텍처](architecture.md#중앙-배정의-수신-확인과-로컬-복구-112)를 따른다. 서버 Task/Attempt 상태나 별도 Fencing Token은 추가하지 않는다. 기존 INV-001~007과 결과 후보 채택 계약은 유지한다.


## 선택 blend 비동기 분석 (#66)

분석은 Project 전체가 아닌 선택한 `.blend`별로 관리한다. 기본 전이는 `PENDING → ANALYZING → READY / FAILED`다. 일시적 실패의 재시도는 `ANALYZING → PENDING`이며 next_attempt_at 이전에는 실행하지 않는다. 정상 파일 내용은 업로드 이후 변경하지 않는다는 기존 계약을 따른다.

- 중복 접수는 대기·분석 중인 동일 요청을 반환한다. READY도 기본 접수로 재실행하지 않는다. FAILED는 수동 재시도 또는 명시적 재분석으로만 다시 접수하며, 대기·실행 중 refresh 요청도 중복 실행을 만들지 않는다.
- 마지막 성공 결과는 요청 상태와 별도로 유지한다. 재분석 대기·진행·실패 중에도 이전 성공 결과로 Job을 만들 수 있다. 신규 성공 결과만 이전 값을 교체한다. 첫 분석 결과가 없으면 Job 생성을 거부한다.
- 파일 읽기 불가 진단, 파일·스크립트 없음, 접근 권한 오류, 분석 제한시간 초과는 최종 실패한다. 그 밖의 인프라 실행 오류는 최초 실행 이후 최대 2회 추가 시도한다. Backoff는 1초를 시작으로 두 배 증가(상한 30초)하며 Full Jitter를 적용한다. 원인·suppressed 예외는 로그에 보존하고 사용자에게는 고정 오류 코드만 제공한다. 이 재시도 횟수는 Task 재시도 예산과 별개다.
- 접수 후 서버가 재시작돼도 PENDING은 남는다. ANALYZING은 연결된 원본 사용 기록의 종료가 확인된 뒤 남은 시도 횟수 안에서 재실행한다. 기동 전 PREPARING은 이전 소유 프로세스 종료 시 회수할 수 있다. PID와 시작 시각이 일치하는 살아 있는 Blender는 중단하고 종료 후 회수한다.
- PID 저장 전 기동 경계, 사라진 부모의 자식 여부 등 종료를 판단할 수 없는 사용 기록은 그대로 보존한다. 상태는 ANALYZING으로 남고 recoveryRequired로 확인 필요를 안내한다. 자동 강제 해제 기능은 없다. 단일 서버·동일 호스트 프로세스 소유권을 전제로 하며 호스트 교체 후 자동 복구를 보장하지 않는다.
- Project 삭제가 먼저 접수되면 새 분석을 거부한다. 대기 분석은 기동하지 않고 삭제 시 함께 제거한다. 실행 분석은 기존 사용 보호 기록의 중단·종료 확인 후 제거한다. 늦은 완료나 이전 use_id의 결과로 삭제된 Project나 새 요청을 복구하지 않는다.

동시 실행 수 1, DB 검사 1초, 재시도 예산과 Backoff는 실측 최적값이 아닌 초기 설정·정책이다. 대기 건수 상한을 임의로 두지 않으며 요청 전체를 메모리에 적재하지 않는다. 실제 분석 시간과 요청량을 확인한 뒤 #24에서 재검토한다.

종료 미확인 ANALYZING과 분석 행에 아직 연결되지 않은 원본 사용 기록도 실행 슬롯으로 계산한다. 로컬 제출 목록과 DB 실행은 합집합으로 계산해 중복 점유를 피한다. 따라서 기본 슬롯 1개가 종료 미확인 실행에 남아 있으면 다른 파일의 대기도 실행되지 않을 수 있다. 확인되지 않은 종료를 가정해 동시 실행 제한을 초과하지 않는다.


## Scene별 Job 일괄 생성 (#67)

하나의 Project와 선택한 blend에서 Scene 1~10개를 각각 독립 Job으로 생성한다. 프레임 입력은 Scene별이며 각 Job의 최대 10,000프레임과 번호 범위를 유지한다. 요청 전체 Task 합계도 10,000 이하이고 같은 요청 안의 Scene 이름 중복은 거부한다. 서로 다른 요청이 같은 Scene을 다시 생성하는 것은 허용한다.

입력 검증 후 Project Lock을 먼저 확보하고 마지막 성공 메타데이터를 한 번 읽어 전체 Scene을 검증한다. 모든 Job과 Task는 한 트랜잭션으로 저장한다. 뒤 Scene의 저장 실패나 최종 커밋 실패도 앞 Job을 포함해 전부 롤백한다. 기존 Project, 분석 결과와 이전 요청의 Job은 변경하지 않는다. Task/Attempt/Lease 상태 전이는 추가하지 않는다.

스케줄링 요청은 기존 트랜잭션 이벤트를 사용하며 전체 커밋 후 소비한다. 저장 도중 실패하면 이벤트 발행 지점에 도달하지 않고, 커밋 실패 시 AFTER_COMMIT 소비자는 실행되지 않는다. 생성 중 Worker Lock이나 기존 Job Lock을 추가하지 않는다. 삭제는 기존 Project → Job 순서를, 배정은 Job → Worker 순서를 유지한다.

생성이 먼저 커밋되면 Project 삭제가 생성한 Job 전부를 포함한다. 삭제 표시가 먼저 확정되면 생성 전체를 PROJECT_DELETING으로 거부한다. 메타데이터 성공 결과 교체도 같은 Project Lock으로 직렬화한다. 요청 당시 한 성공 스냅샷을 사용하며 화면 조회 시점의 특정 분석 실행을 고정하는 기능은 없다.

Batch 엔티티나 재전송 식별자는 저장하지 않는다. 응답 유실 뒤 사용자가 다시 전송하면 새 Job들이 만들어진다. 전체 롤백은 생성 트랜잭션에 대한 계약이며 생성 후 개별 렌더 실패로 다른 Job을 자동 취소하지 않는다. Scene 수·총 Task 수는 사용자 확정 초기 제한이고 처리 성능을 실측해 얻은 최적값은 아니다.

## 출력 접두사와 실행 권한 (#68)

출력 접두사는 Job 생성 시 검증·저장하는 표시 정보다. 일괄 생성의 접두사 오류도 기존 원자성 계약에 따라 전체 요청을 거부한다. 저장 키·Attempt 소유권·Lease·실행 회차·복구 fingerprint·Worker 저널은 접두사와 독립적이며, 동일한 이름을 사용하는 다른 Job이나 Attempt의 원본을 덮어쓰지 않는다. 기존 Job과 null 접두사의 다운로드 이름은 유지한다. 상태 전이나 접두사 수정 API는 추가하지 않는다.

## TEST S3 NORMAL 최종 확정 (#159)

VERIFIED 전송 자체는 완료가 아니다. 별도 NORMAL 확정은 현재 RUNNING Task/Attempt·유효 Lease·Worker·회차·fingerprint와 취소/삭제/중단 요청을 검사하고 Project→Job 잠금의 같은 TX에서 정확한 S3 출력, Task/Attempt 완료, Job 집계를 확정한다. 기존 완료의 최종 Lease 재검사와 커밋 후 스케줄링 요청을 유지한다. 외부 Storage I/O나 기존 실행 권한 복원은 없다.

완전히 같은 출력·전송 근거의 완료 재요청만 새 상태/시각/출력 없이 허용하며, 이때도 현재 참조와 완료 상태 및 회차·입력·Worker가 같아야 한다. 다른 version/transfer나 HELD 전송을 완료 응답으로 바꾸지 않는다. NORMAL은 다른 Attempt를 중단하는 후보 채택 규칙을 실행하지 않는다. CANDIDATE 확정은 이번 경로의 대상이 아니다. S3 읽기는 별도 TEST Reader 조건을 따르며 실제 GC·Worker 자동 연결은 미구현이고 운영 HTTP_DISK/PULL 및 TEST 비활성 기본값을 유지한다.

## TEST S3 CANDIDATE 채택 (#159)

별도 S3 채택은 기존 후보의 복구 secret·실제 중단 보고·회차/fingerprint·취소·기존 성공 우선 결정을 그대로 사용한다. Project→Job TX에서 CANDIDATE/VERIFIED PUT 또는 근거 재검사를 통과한 CANDIDATE/VERIFIED/MULTIPART/COMPLETED의 정확한 출력을 확정하고 기존 후보 전이 helper로 다른 동일 회차 Attempt 중단 요청·Task 채택·Job 집계를 함께 커밋한다. Multipart의 plan·manifest·receipt·정확한 version·COMPOSITE 결합과 whole SHA 출처는 [서버 채택 API](api-spec.md#s3-candidate-최종-채택-159)의 계약을 따른다. 이전 source Lease/current 참조는 복원하지 않는다. 만료와 중단 요청은 실제 프로세스 종료 확인이 아니며 stop_confirmed를 임의로 만들지 않는다. 기존 pending-stop 슬롯/삭제 보호를 유지한다.

동일 후보 성공 재요청은 exact S3 identity까지 같을 때만 ACCEPTED 무변경이다. 다른 source의 성공은 ALREADY_COMPLETED로 보존하고 취소/회차 변경은 기존 disposition을 반환한다. CANDIDATE와 NORMAL 전송 권한을 서로 바꾸지 않는다. 새 Task/Attempt 상태와 실제 S3 객체 처분 정책은 추가하지 않는다. Worker의 채택 복구는 아래 최종 확정 절을 따른다. 나머지 Worker/Blender 연결·reader/GC와 운영 활성화의 범위는 확대하지 않는다.

## Worker Multipart 영속 진행 (#159, TEST slice)

기존 submission.json과 별도인 목적별 `s3-multipart-NORMAL.json`/`s3-multipart-CANDIDATE.json`을 쓴다. 기존 ResultJournal의 임시 파일→force→atomic rename을 재사용하며 두 문서의 동시 commit은 보장하지 않는다. Windows JDK의 디렉터리 fsync 제한도 기존과 같다. 새 기록에는 secret/URL을 복사하지 않고 Task/Attempt/Worker/회차/fingerprint·whole SHA·고정 part/offset/size/SHA·ETag·transfer/uploadId/target fingerprint를 저장한다.

PREPARED를 먼저 저장하고 서버 Create를 요청한다. PREPARED가 재기동에서 발견되면 실제 요청 전이었더라도 Create 결과를 알 수 없으므로 HELD다. 새 Create를 자동 발급하지 않는다. AUTHORIZED 뒤 UPLOADING에서 part 성공마다 ETag를 원자적으로 추가한다. 성공 ETag와 고정 결합은 변경하지 않는다. 응답/저장 전에 중단된 part는 같은 세션·같은 checksum으로 덮어쓸 수 있을 때만 재허가 후 재전송한다. 서로 다른 세션/목적으로 자동 넘어가지 않는다.

모든 part가 성공하면 COMPLETE_STARTED를 먼저 저장한다. 이 단계에서 응답이 없거나 확정 근거가 없으면 HELD이며 자동 Complete/재Create/버전 추측은 없다. 정상 근거는 SERVER_VERIFIED로 기록하지만 그 상태 자체는 최종 Task/Output 완료가 아니다. 두 목적의 복구는 아래 최종 확정 절을 따른다. 삭제·취소의 명시적 처분은 기존 recovery 계약을 따르며 새로운 스토리지 정리 정책은 없다. 최초 전송 slice의 실제 WorkerApplication·OS restart 미검증은 [기록](verification/worker-multipart-159.md)을 따른다.

## 단일 PUT 검증 중 삭제된 전송 (#213)

서버는 HEAD 전에 전송 자격과 소유 Job 및 Project를 확인한다. 트랜잭션과 잠금을 해제한 뒤 요청한 versionId로 HEAD를 실행한다. 대기 중 Job 또는 Project 삭제가 전송을 HELD로 인계하면 재검증은 계속 거부한다.

재검증 롤백 후 별도 트랜잭션에서 성공한 HEAD의 버전이 요청과 같고 크기와 SHA-256이 허가 내용에 맞을 때만 [삭제 원본에 관측을 추가한다](erd.md#단일-put의-삭제-후-관측-213). 체크섬 타입은 FULL_OBJECT 또는 서버가 허가한 단일 PUT의 타입 미제공만 허용한다. 기존 검증 근거와 충돌하면 추가하지 않는다. 보존 실패는 원래 거부 예외에 suppressed로 남긴다.

관측은 전송 복원이나 VERIFIED 전이가 아니다. Task 완료와 Output 생성에 사용하지 않으며 S3 삭제나 GC를 실행하지 않는다.

## TEST 서버 Multipart 진행권 (#159 / V20, 통합 검증 미완료)

`ResultTransfer.state`와 별개인 서버 작업 진행권을 저장한다. ISSUED/CREATING을 먼저 커밋한 뒤 외부 Create가 성공하고 현재 자격 재검사도 성공하면 ISSUED/READY다. READY에서 COMPLETING을 먼저 예약하고 고정 manifest·저장소 COMPOSITE·응답 exact version·version HEAD가 모두 일치할 때만 VERIFIED/COMPLETED다. VERIFIED는 Task/Attempt/Job 완료가 아니다. NORMAL은 아래 최종 확정 계약을 추가로 통과해야 하며 서버 CANDIDATE Multipart 채택은 위의 별도 후보 채택 계약을 따른다. CANDIDATE도 전송 허가에 기존 UPLOAD 심사·secret·실제 중단·회차/fingerprint를 그대로 사용한다.

READY에서 ABORTING을 예약하고 미완료 세션 Abort 성공을 재검사한 뒤 HELD/ABORTED로 남긴다. 같은 Abort는 현재 자격도 여전히 유효할 때만 무변경 응답한다. 기발급 UploadPart URL 취소나 버전 삭제를 보장하지 않는다. 외부 결과/commit 불명·권한 철회는 HELD 보존을 우선하며 자동 재Create·자동 Complete 재진행·HELD 해제는 하지 않는다. 응답 없는 Create는 uploadId를 알 수 없으며 시간 경과만으로 정리하지 않는다.

각 외부 제어 호출은 DB TX 밖이며 전후 Project→Job TX가 현재 자격과 동일 binding을 검사한다. 삭제는 기존 영속 소유권 인계와 pending-stop 검사를 유지한다. 이미 인계된 snapshot에 뒤늦은 서버 관측을 덧붙일 때는 같은 transfer/bucket/key/당시 operation과 일치해야 한다. append 대상이 없거나 기존 관측이 다르면 새로운 소유권을 만들지 않고 보존 오류를 원 오류의 suppressed로 남긴다. 관측 append는 객체 삭제/전송 재승인이 아니다. 선택된 정상 MP API와 Abort·취소 후 삭제·late receipt 경계는 [실제 gate 기록](verification/s3-server-multipart-gates-159.md)을 따른다. Worker 생산자 연결·최종 Output·장애 행렬 전체를 검증한 것은 아니다.

## NORMAL Multipart 최종 확정과 ACK (#159 / V21)

NORMAL VERIFIED/MULTIPART/COMPLETED의 고정 plan·순서 manifest·Complete receipt·정확 version·COMPOSITE를 순수 검증한다. 기존 Project→Job TX와 현재 RUNNING/유효 Lease/Worker/회차/fingerprint 검사를 재사용해 Output·Task·Attempt·Job을 원자 확정한다. 저장소 네트워크 I/O는 없다. Worker whole SHA와 Storage COMPOSITE는 서로 다른 근거다.

Worker는 SERVER_VERIFIED→FINISH_STARTED를 먼저 영속 저장한다. 재진입 때 일반 candidate/check에 앞서 authenticated finalize를 호출한다. 서버는 이미 완료된 같은 현재 소유자의 정확한 Output/transfer/version/proof를 먼저 조회하여 변경 없이 응답한다. 다른 Output을 발견한 성공은 로컬 정리 근거가 아니다. 기존 Output이 없으면 현재 완료 자격을 다시 검사한다. 영구 충돌은 HELD, 통신 오류는 FINISH_STARTED 보존이며 성공 뒤에만 FINAL_ACKNOWLEDGED→기존 ACK 정리→claim 재개다. 이미 영속 ACK된 경우만 원격 재호출 없이 정리할 수 있다.

### CANDIDATE Multipart 채택과 복구 (#210)

CANDIDATE Multipart는 새 전송의 SERVER_VERIFIED를 저장하면 같은 제출 라운드에서 즉시 채택을 시도한다. 원본과 영수증을 검증하고 요청 전에 FINISH_STARTED를 저장한다. 이번 라운드에서 새로 검증한 후보의 채택이 요청 수 또는 시간 한도에 걸리거나 일시적 실패로 재시도를 소진하면 기존 설정의 채택 전용 라운드를 한 번만 추가한다. 매 시도 전에 처음 저장한 FINISH_STARTED 기록 전체와 원본을 다시 대조한다. 일반 후보 심사와 전송은 반복하지 않는다.

추가 라운드까지 소진하면 원본을 유지하고 새 claim을 차단한다. 이후에는 기존 복구 계기를 기다린다. 이미 검증된 영수증으로 시작한 복구에는 추가 라운드를 부여하지 않는다. NORMAL의 제출 한도는 그대로다.

통신 장애나 일시적 거부 시 FINISH_STARTED를 유지한다. 명시적 최종 처분은 FINAL_ACKNOWLEDGED로 저장한 뒤 정리한다. 이미 ACK가 있으면 원격 호출을 생략한다. OUTPUT_CONFLICT와 불명확한 처분은 HELD로 보존한다. 기존 HELD, COMPLETE_STARTED, 기록 손상 또는 원본 불일치 시 원본을 보존하고 claim과 대체 전송을 차단한다. 실제 OS 재시작·TCP drop·DB commit unknown은 이번 파일 fixture 검증 범위가 아니다. [근거와 제한](verification/s3-multipart-normal-finalizer-159.md).

후속 NORMAL status 복구는 COMPLETE_STARTED에 모든 part ETag가 있고 로컬 version/COMPOSITE가 없는 경우에만 적용한다. HELD를 먼저 보존한 뒤 현재 권한과 동일한 고정 binding의 서버 VERIFIED/COMPLETED 기록을1회 조회한다. 원본/현재 파일/plan/manifest/대상·transfer/uploadId와 proof가 모두 일치할 때만 전용 원자 저장으로 SERVER_VERIFIED를 기록한다. 일반 save의 HELD 금지는 유지하고 다른 stage/목적은 재개하지 않는다. 불명/거부/timeout은 HELD를 유지한다. 조회도 기존 Round 요청/시간 예산에 포함되며 새 Create/Complete/part PUT/fallback은 없다. 이후 기존 FINISH_STARTED/finalizer의 별도 권한 검사와 ACK 정리를 따른다. 새 DB 상태나 스키마는 추가하지 않는다. [실제 재시작과 한계](verification/worker-multipart-status-recovery-159.md).
