# RenderGrid — Job / Task State Model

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
    RUNNING --> CANCELLED: 실행 중단 확인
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
| `CANCELLED` | 해당 실행 시도의 취소 처리가 완료된 상태 |

Lease 만료는 `lease_expires_at`으로 판단하며 별도 Attempt 상태를 추가하지 않는다. 장애 복구용 추가 상태가 필요하면 2차 단계에서 결정한다.

## 4. 실행 정책

### 작업 할당

- Worker는 HTTP Pull 방식으로 작업을 요청한다.
- Scheduler는 실행 가능한 Task를 선택하고 작업 소유권을 부여한다.
- 실행 가능한 `PENDING`·`RUNNING` Job의 ID 오름차순, 같은 Job에서는 `PENDING` Task의 프레임 오름차순으로 선택한다. 잠금 대기 후에는 Job·Task 상태를 다시 확인한다.
- 최초 Heartbeat에서 가용 슬롯 1을 보고한 Worker만 할당받는다. 서버에 현재 활성 Attempt가 남아 있으면 Lease 만료 여부와 관계없이 추가 할당하지 않는다. 할당과 동시에 서버의 가용 슬롯을 0으로 변경하며, 이후 Heartbeat가 슬롯 1을 보고해도 현재 활성 Attempt가 있으면 슬롯을 반환하지 않는다.
- 할당 시 TaskAttempt를 `ASSIGNED`로 생성하고 `Task.current_attempt_id`에 연결한다. 실제 렌더링 시작 시 Attempt를 `RUNNING`으로 전환하며, Task는 할당 시점부터 `RUNNING`이다.
- 하나의 Task에는 동시에 최대 하나의 유효한 실행 소유권만 존재한다.
- 소유권 검증은 `TaskAttempt.id`와 `Task.current_attempt_id`의 일치 여부 및 Lease 유효성을 기준으로 한다. 만료되거나 소유권이 회수된 Attempt는 결과를 확정할 수 없다.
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

### 작업 취소

- 사용자가 취소를 요청하면 Job을 `CANCELLING`으로 전환한다.
- 새로운 Task 할당을 중단한다.
- `PENDING` Task는 `CANCELLED`로 변경한다.
- `RUNNING` Task는 Worker의 Heartbeat 응답으로 대상 Attempt의 취소 명령을 전달하고 Blender 프로세스의 중단을 확인한 뒤 `CANCELLED`로 변경한다.
- Worker는 Blender 프로세스의 중단을 확인한 후 전용 취소 확인 API로 보고한다. 중단 확인이 없으면 MVP에서는 Job을 `CANCELLING`으로 유지한다.
- 취소 확인은 Lease가 만료되어도 요청 Worker와 대상 Attempt의 관계 및 취소 대상 여부를 검증해 수신한다. 이는 Lease 갱신이나 결과 확정 권한 복구가 아니다. 다른 Attempt로 소유권이 변경된 Task나 이미 확정된 결과를 변경하지 않는다.
- 동일한 취소 확인 보고의 재전송은 성공으로 처리하며 상태를 다시 변경하지 않는다.
- 모든 Task의 실행 또는 취소 처리가 끝나면 Job을 `CANCELLED`로 확정한다.
- 이미 완료된 Task와 결과물은 유지한다.

### Job 삭제

- `COMPLETED`·`PARTIALLY_COMPLETED`·`FAILED`·`CANCELLED` Job만 삭제할 수 있다. 대기·실행·취소 진행 중에는 먼저 취소를 완료해야 한다.
- 프로젝트 → Job 순서로 잠그고 종료 상태를 다시 확인한다. Job 생성도 분석 이후 저장 트랜잭션에서 프로젝트를 잠그므로 마지막 참조 삭제와 새 참조 생성을 직렬화한다. Job만 잠그는 실행 상태 변경은 기존 순서를 유지한다.
- 관련 RenderOutput 삭제 → Task의 현재 Attempt 참조 해제 → 전체 Attempt 삭제 → Task 삭제 → Job 삭제를 한 DB 트랜잭션에서 수행한다. 같은 트랜잭션에서 파일 정리 목록을 영속화하고, 남은 참조 Job이 없을 때만 프로젝트도 삭제한다. 아직 Job을 만들지 않은 다른 업로드 프로젝트는 삭제하지 않는다.
- DB 커밋 후 파일을 정리한다. DB 삭제 실패 시 파일을 삭제하지 않는다. 파일 정리나 정리 목록 제거의 커밋이 실패하면 목록을 보존하며, 이미 지운 파일은 없는 상태를 허용해 같은 DELETE로 재시도한다. DB에서 삭제한 Job과 프로젝트는 파일 정리 대기 중에도 조회할 수 없다.
- 동시에 들어온 파일 정리는 목록 행을 잠가 직렬화한다. 전체 정리 성공 후 목록을 제거하며 자동 재시도·자동 정리 스케줄러는 제공하지 않는다. 반복 삭제의 HTTP 응답은 [API 명세](api-spec.md#job-관리)를 따른다.

### Heartbeat 및 소유권 검증 (MVP)

- Heartbeat 주기는 초기 10초, Lease 유효기간은 초기 60초이며 외부 설정으로 변경한다. 운영 기준은 [후속 이슈 #27](https://github.com/taejeongH/render-grid/issues/27)에서 실제 수신 간격·지연·실패율과 Lease 만료 및 서버 부하를 측정한 후 재검토한다.
- Worker는 Heartbeat로 생존 상태와 가용 자원, 활성 Attempt를 보고하며, 서버는 같은 Heartbeat 처리에서 현재 소유권과 Lease가 유효한 활성 Attempt의 Lease를 갱신한다.
- 만료되거나 소유권이 회수된 Attempt는 Heartbeat를 보내더라도 Lease를 갱신하지 않는다.
- 이전 Worker가 뒤늦게 완료를 보고하더라도 유효하지 않은 실행 시도라면 거부한다.
- MVP에서는 만료된 소유권으로 결과를 확정할 수 없지만 해당 Task를 자동으로 복구하지는 않는다. 따라서 Worker 장애나 Lease 만료로 미완료 작업이 남을 수 있다.

### Worker 장애 복구 (2차)

- Worker 장애와 Lease 만료에 따른 소유권 상실을 감지하고 미완료 Task를 재할당할 수 있도록 처리한다.
- Scheduler 재시작 이후에도 DB에 저장된 작업 상태를 기준으로 복구한다.

### 결과물 확정

- 결과물은 Attempt별 임시 파일로 저장한 후 소유권과 파일을 검증하여 확정한다.
- 오래된 Attempt의 제출은 현재 결과물이나 Task 상태를 변경할 수 없다.
- 동일 Attempt의 중복 제출은 결과를 중복 확정하지 않으며, 확정 실패 시에도 검증된 결과물과 Task 완료 상태의 정합성을 유지해야 한다.
- 업로드가 끝난 파일은 Attempt별 경로에 원자적으로 이동해 보관하며 같은 경로를 덮어쓰지 않는다. 같은 바이트의 재전송은 성공, 다른 바이트는 충돌로 처리한다. 전송 중에는 Job 잠금을 유지하지 않으며 전송 전후에 소유권을 검사한다.
- 완료 처리에서는 Job을 먼저 잠그고 현재 소유권·Lease와 파일을 다시 검사한 뒤 RenderOutput 등록, Task·Attempt 완료 및 Job 집계를 같은 DB 트랜잭션으로 처리한다. 파일 검사와 집계 후에도 Lease가 유효해야 한다.
- 같은 Worker가 이미 완료한 현재 Attempt의 동일 형식 완료 요청을 다시 보내면 기존 결과를 반환한다. 이 경우 Lease 만료나 Job 종료는 기존 성공 응답의 반환을 막지 않으며 소유권을 되살리거나 상태·완료 시각을 변경하지 않는다. 다른 Worker나 다른 현재 Attempt의 요청은 거부한다.
- 파일 보관 후 DB 처리에 실패하면 파일을 비공개로 남겨 동일 요청의 재시도에 사용한다. RenderOutput에 등록되지 않은 파일은 결과 조회·다운로드 대상으로 사용하지 않는다. 강제 종료나 DB 실패로 남은 미참조 파일의 자동 정리는 제공하지 않는다.

## 5. 핵심 불변식

| ID      | 불변식                                                   |
| ------- | ----------------------------------------------------- |
| INV-001 | 하나의 Task에는 최대 하나의 유효한 실행 소유권만 존재한다.                   |
| INV-002 | 현재 유효한 실행 소유권을 가진 실행 시도만 Task 결과를 확정할 수 있다.           |
| INV-003 | `COMPLETED` Task에는 검증된 결과물이 존재해야 한다.                  |
| INV-004 | `CANCELLING` 또는 `CANCELLED` Job에는 새로운 Task를 할당하지 않는다. |
| INV-005 | 동일 실행 시도의 중복 완료 보고는 결과를 중복 확정하지 않는다.                  |
| INV-006 | 하나의 Task 실패가 다른 Task의 완료 결과를 무효화하지 않는다.               |
| INV-007 | Job의 최종 상태는 포함된 Task들의 상태 및 취소 여부와 일치해야 한다.           |

## 6. 추후 결정할 사항

- Heartbeat 주기와 Lease 유효기간의 운영 기준: #27에서 측정 후 재검토
- 2차 장애 복구에서 취소 요청 이후 Worker 무응답 작업을 정리하는 방식 (MVP는 중단 확인 전 `CANCELLING` 유지)
- 재시도 횟수·Backoff·jitter와 오류 분류의 운영 기준: 초기 최대 3회와 10·20·40초 + 0~20% jitter는 [후속 이슈 #32](https://github.com/taejeongH/render-grid/issues/32)에서 복구율·비용을 측정한 후 재검토
