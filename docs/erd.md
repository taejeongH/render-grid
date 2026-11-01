# RenderGrid — Database ERD

## 1. ERD

```mermaid
erDiagram
    PROJECT ||--o{ JOB : has
    JOB ||--|{ TASK : contains
    TASK ||--o{ TASK_ATTEMPT : has
    WORKER ||--o{ TASK_ATTEMPT : executes
    TASK ||--o| RENDER_OUTPUT : produces
    TASK_ATTEMPT ||--o| RENDER_OUTPUT : generates

    PROJECT {
        BIGINT id PK "프로젝트 ID"
        VARCHAR name "프로젝트 이름"
        VARCHAR archive_path "원본 ZIP 저장 경로"
        TIMESTAMP created_at "등록 일시"
    }

    JOB {
        BIGINT id PK "Job ID"
        BIGINT project_id FK "프로젝트 ID"
        VARCHAR blend_file_path "선택한 blend 파일의 상대 경로"
        VARCHAR scene_name "렌더링 대상 Scene"
        INT start_frame "시작 프레임"
        INT end_frame "종료 프레임"
        VARCHAR status "Job 상태"
        TIMESTAMP created_at "생성 일시"
        TIMESTAMP started_at "시작 일시"
        TIMESTAMP finished_at "종료 일시"
    }

    TASK {
        BIGINT id PK "Task ID"
        BIGINT job_id FK "Job ID"
        INT frame_number "프레임 번호"
        VARCHAR status "Task 상태"
        INT execution_round "현재 실행 주기"
        INT retry_count "현재 주기의 재시도 횟수"
        BIGINT current_attempt_id FK "현재 실행 소유권을 검증할 Attempt ID"
        TIMESTAMP created_at "생성 일시"
        TIMESTAMP updated_at "수정 일시"
    }

    TASK_ATTEMPT {
        BIGINT id PK "Attempt ID"
        BIGINT task_id FK "Task ID"
        BIGINT worker_id FK "Worker ID"
        INT execution_round "실행 주기"
        INT attempt_number "누적 실행 순번"
        VARCHAR status "Attempt 상태"
        TIMESTAMP lease_expires_at "Heartbeat로 갱신하는 소유권 만료 시각"
        TIMESTAMP assigned_at "할당 시각"
        TIMESTAMP started_at "실행 시작 시각"
        TIMESTAMP finished_at "실행 종료 시각"
        VARCHAR failure_reason "실패 유형"
        TEXT error_message "오류 메시지"
    }

    WORKER {
        BIGINT id PK "Worker ID"
        VARCHAR name "Worker 이름"
        VARCHAR status "Worker 상태"
        INT cpu_cores "CPU 코어 수"
        BIGINT memory_bytes "메모리 용량"
        TIMESTAMP last_heartbeat_at "마지막 Heartbeat 시각"
        TIMESTAMP created_at "등록 일시"
    }

    RENDER_OUTPUT {
        BIGINT id PK "결과물 ID"
        BIGINT task_id FK "Task ID"
        BIGINT attempt_id FK "결과를 생성한 Attempt ID"
        VARCHAR storage_path "최종 파일 경로"
        VARCHAR file_format "파일 형식"
        BIGINT file_size "파일 크기"
        TIMESTAMP created_at "확정 일시"
    }
```

## 2. DB 제약조건

| 테이블 | 제약조건 |
|---|---|
| 전체 | `id BIGINT PRIMARY KEY` |
| `TASK` | `UNIQUE(job_id, frame_number)` |
| `TASK_ATTEMPT` | `UNIQUE(task_id, attempt_number)` |
| `RENDER_OUTPUT` | `UNIQUE(task_id)` |
| `TASK` | `execution_round >= 1`, `retry_count >= 0` |
| `TASK_ATTEMPT` | `execution_round >= 1`, `attempt_number >= 1` |

## 3. 참조 관계 및 주의사항

- `PROJECT`는 업로드한 ZIP 단위로 관리한다. 선택한 `.blend` 경로는 `JOB.blend_file_path`에 저장하므로 동일 프로젝트로 서로 다른 파일과 Scene의 Job을 생성할 수 있다.

- `TASK.current_attempt_id`는 `TASK_ATTEMPT.id`를 참조하며 NULL을 허용한다.
- `current_attempt_id`는 반드시 해당 Task에 속한 Attempt를 가리켜야 한다. 별도 Fencing Token 컬럼 없이 이 참조와 `TASK_ATTEMPT.id`로 현재 실행을 식별한다. 소유권 유효성 규칙은 [상태 모델](state-model.md)을 따른다.
- `RENDER_OUTPUT.attempt_id`는 반드시 동일 Task에 속한 Attempt를 가리켜야 한다. `RENDER_OUTPUT`은 검증·확정된 결과물만 기록하며 Attempt별 임시 파일은 포함하지 않는다.
- `TASK`와 `TASK_ATTEMPT` 사이에는 순환 참조가 있으므로 실제 FK 생성 및 저장 순서를 고려한다.
- 인덱스는 실제 조회 쿼리와 실행 계획을 확인하면서 추가한다.