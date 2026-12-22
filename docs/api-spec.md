# RenderGrid — API Specification

이 문서의 기본 응답 설명은 현재 MVP 계약이다. [2차 장애 복구의 확정 API 변경](#5-2차-장애-복구-확정-api-변경-구현-예정)은 #50 사용자 결정에 따른 설계이며 #51~#53 구현 전까지 지원 완료를 뜻하지 않는다.

## 1. 공통 규칙

- Base URL: `/api/v1`
- 통신 프로토콜: HTTP/JSON
- 파일 업로드: `multipart/form-data`
- 파일 다운로드: Binary Stream
- 식별자: `Long` (`BIGINT`)
- 날짜 및 시간: ISO 8601 (UTC)
- Worker 내부 API는 `/internal` 경로로 분리한다.
- Worker는 HTTP Pull 방식으로 서버에 작업을 요청하며, Scheduler는 Worker에 직접 HTTP 요청을 보내지 않는다. 취소 명령은 Heartbeat 응답으로 전달한다. 향후 MQ 도입 가능성은 열어둔다.

## 2. Web API

### 프로젝트 관리

| Method | Endpoint | 설명 |
|---|---|---|
| POST | `/projects` | ZIP 프로젝트 업로드 |
| GET | `/projects` | 프로젝트 목록 |
| GET | `/projects/{projectId}` | 프로젝트 상세 정보 |
| POST | `/projects/{projectId}/analyses` | 선택 파일 분석 접수 또는 명시적 재분석 |
| GET | `/projects/{projectId}/analyses` | 분석 상태와 마지막 성공 결과 |
| GET | `/projects/{projectId}/scenes` | 저장된 Scene 목록 및 기본 프레임 범위 |

`POST /projects`

- Request: `multipart/form-data`
  - `file`: Blender 프로젝트 ZIP
- Response: `201 Created`
- `Location: /api/v1/projects/{id}`

```json
{
  "id": 1,
  "name": "sample.zip",
  "blendFiles": [
    "scene/main.blend",
    "scene/test.blend"
  ],
  "createdAt": "2026-11-01T12:00:00Z"
}
```

업로드 정책:

- ZIP 최대 5 GiB, 압축 해제 후 파일 크기 합계 최대 25 GiB, 디렉터리를 포함한 ZIP 항목 최대 10,000개이다. 운영 설정으로 변경할 수 있으며 설정 키는 [실행 안내](../README.md#외부-설정)를 따른다. multipart 요청 전체에는 ZIP 제한 외에 경계·헤더용 1 MiB를 허용한다.
- `file`은 255자 이하의 `.zip` 파일 이름이어야 하며, ZIP에 하나 이상의 `.blend` 파일이 있어야 한다. 업로드한 `.blend`의 실제 내용과 에셋 참조 분석은 Metadata 분석 단계에서 처리한다.
- ZIP 중앙 디렉터리와 항목 데이터의 크기·CRC를 확인한다. 실제 복사·압축 해제 바이트 수도 제한하며 ZIP64를 지원한다.
- ZIP 항목은 `/`로 구분한 상대 경로만 허용한다. 절대 경로, 상위·현재 경로 요소, 링크·특수 파일, 암호화·지원하지 않는 압축, 중복·대소문자 충돌 경로, 실행 환경에 따라 다르게 해석되는 이름(드라이브·대체 데이터 스트림·Windows 예약 이름 등)을 거부한다.
- 원본 ZIP과 압축 해제한 파일은 프로젝트별로 분리 보관하며 검증 후 DB에 등록한다. 전송 중단·검증 실패는 해당 요청의 파일을 정리한다. DB 등록 이후 보상 삭제는 [Project 업로드의 파일 보상](state-model.md#project-업로드의-파일-보상-136)을 따르며, 커밋 단계의 예외·결과 불명에서는 원본을 보존한다. 재개 업로드는 지원하지 않으며 처음부터 다시 전송한다. 성공 응답을 받지 못해도 Project가 등록됐을 수 있고 재전송은 별도 프로젝트를 생성할 수 있다.
- multipart 파싱 단계의 파일·요청 크기 초과는 `413 UPLOAD_LIMIT_EXCEEDED`, 프로젝트 검증 단계의 크기·압축 해제·항목 수 초과는 `413 PROJECT_LIMIT_EXCEEDED`를 반환한다. 유효하지 않은 프로젝트 입력은 원인에 따라 `422` 오류를 반환하며 코드는 [오류 응답](#4-오류-응답)을 따른다. 요청 형식 오류는 `400 INVALID_REQUEST`이다.
- ZIP 외부의 절대 경로 에셋 참조는 지원하지 않는다. ZIP 내부 상대 경로를 유지하며 실제 에셋 참조·누락 검출은 Metadata 분석과 연결한다.

`GET /projects`

업로드 응답과 같은 객체의 배열을 ID 내림차순으로 반환한다. 프로젝트가 없으면 빈 배열을 반환한다. 목록과 상세의 `blendFiles`는 보관된 프로젝트 내부 `.blend` 파일의 상대 경로를 정렬한 목록이며 별도 `.blend` 목록 API를 두지 않는다.

`GET /projects/{projectId}`

업로드 응답과 같은 객체를 반환한다. 프로젝트가 없으면 `404 PROJECT_NOT_FOUND`이다. 서버의 실제 저장 경로는 응답에 포함하지 않는다.

`GET /projects/{projectId}/scenes?blendFile=scene/main.blend`

선택한 `.blend` 파일의 전체 Scene 목록과 각 Scene의 기본 프레임 범위를 이름순으로 반환한다. `blendFile`은 필수이며 프로젝트 상세의 `blendFiles`에서 반환한 상대 경로와 정확히 일치해야 한다. Scene 이름 필터는 받지 않으며 사용자는 목록을 조회한 후 렌더링할 Scene을 선택한다. Metadata 분석의 컴포넌트 책임과 실행 구조는 [아키텍처](architecture.md)를 따른다.

```json
{
  "scenes": [
    {
      "name": "Scene",
      "startFrame": 1,
      "endFrame": 120
    }
  ],
  "diagnostics": [
    {
      "code": "ASSET_MISSING",
      "path": "//textures/missing.png",
      "message": "참조하는 에셋 파일을 ZIP 내부에서 찾을 수 없습니다."
    }
  ]
}
```

에셋 진단:

- 누락 에셋과 ZIP 외부 참조가 있어도 Scene 분석 결과는 `200 OK`로 반환한다. 진단이 없으면 `diagnostics`는 빈 배열이다. 이는 렌더링 성공이나 모든 에셋의 유효성을 보장하지 않는다.
- `ASSET_MISSING`: 프로젝트 내부 참조 파일이 없음. `path`는 `.blend`에 기록된 상대 참조이며 구분자는 `/`로 통일한다. Blender의 `//`는 해당 `.blend` 파일이 있는 디렉터리를 기준으로 한다.
- `ASSET_EXTERNAL`: 절대 경로 참조 또는 ZIP 외부로 벗어나는 참조. `path`에는 파일 이름만 제공하고 실제 절대 경로는 노출하지 않는다.
- `ASSET_CHECK_UNSUPPORTED`: UDIM·프레임 패턴 등 전체 파일의 존재 여부를 확인하지 못한 참조. 패턴 일부 파일의 존재만으로 전체 에셋이 유효하다고 판단하지 않는다.
- Blender가 열거한 외부 파일 참조를 검사하며 패킹된 에셋은 검사 대상에서 제외한다. 스크립트가 동적으로 구성하는 경로, 시퀀스의 모든 프레임, 에셋 내용의 손상 여부는 검증하지 않는다. 진단은 파일 단위이며 개별 Scene과의 연결은 제공하지 않는다.

이 GET은 분석을 실행하지 않는다. 마지막 성공 결과가 있으면 200으로 반환하고, 아직 성공 결과가 없으면 `409 METADATA_NOT_READY`다. 분석 접수와 실패 상태는 아래 API로 조회한다. 기본 분석 제한 시간 60초와 동시 분석 수 1 등의 초기값은 [#24](https://github.com/taejeongH/render-grid/issues/24)에서 재검토한다.

프로젝트가 없으면 `404 PROJECT_NOT_FOUND`, 삭제 중이면 `409 PROJECT_DELETING`, 선택 파일이 유효하지 않으면 `422 PROJECT_BLEND_SELECTION_INVALID`이다. 접수 이후의 Blender 오류는 상태 응답의 errorCode/errorMessage로 제공하고 내부 경로·스택·로그는 노출하지 않는다. 접수나 조회 자체의 파일 I/O 장애는 기존 `500 INTERNAL_SERVER_ERROR`다. 없는 Scene 이름의 검증은 이 목록 조회 API의 입력에 해당하지 않으며 Job 생성 시 `JOB_SCENE_NOT_FOUND`로 거부한다.

### 선택 파일 분석 접수와 조회 (#66)

`POST /projects/{projectId}/analyses?blendFile=<상대 경로>&refresh=false`

DB에 접수 후 `202 Accepted`와 아래 상태 객체를 반환한다. 사용자가 선택한 파일만 접수하며 업로드 시 모든 파일을 자동 분석하지 않는다. 동일 파일의 PENDING/ANALYZING은 기존 요청을 반환한다. READY도 기본 요청으로 재실행하지 않으며 FAILED는 실패 상태를 반환한다. `refresh=true`를 명시해야 종료된 요청의 재분석·수동 재시도를 접수한다. 실행 중 refresh도 중복 실행하지 않는다. 응답 유실 후 같은 접수를 반복해도 대기·실행 중 요청은 합쳐진다.

`GET /projects/{projectId}/analyses?blendFile=<상대 경로>`

```json
{
  "id": 1,
  "status": "PENDING",
  "attempts": 0,
  "errorCode": null,
  "errorMessage": null,
  "recoveryRequired": false,
  "result": null,
  "resultVersion": null,
  "requestedAt": "2026-11-23T00:00:00Z",
  "completedAt": null
}
```

- 조회는 200이며 아직 접수한 적이 없으면 `409 METADATA_NOT_READY`다. 조회 자체는 접수나 재시도를 수행하지 않는다.
- status는 PENDING/ANALYZING/READY/FAILED다. attempts는 현재 접수의 실제 시작 횟수다. 일시적 오류의 자동 재시도는 PENDING과 next_attempt_at(DB 내부)로 관리한다.
- result는 마지막 성공의 scenes/diagnostics와 blenderVersion/analyzerVersion(분석 스크립트 SHA-256)이다. resultVersion은 두 버전을 연결한 출처이며 버전 변경만으로 결과를 폐기하지 않는다. completedAt도 마지막 성공 시각을 유지한다.
- 재분석 대기·실행·실패 중에도 result가 있으면 기존 결과로 Job 생성이 가능하다. 최초 성공 결과가 없으면 Job 생성도 `409 METADATA_NOT_READY`다. Job 생성은 Blender를 실행하지 않는다.
- 실패 진단은 `METADATA_INVALID_BLEND`, `METADATA_ANALYSIS_TIMEOUT` 또는 `METADATA_ANALYSIS_FAILED`와 고정된 한국어 메시지로 제공한다. 누락 에셋 진단은 분석 성공 결과 안에 그대로 저장한다.
- recoveryRequired는 현재 실행기가 담당하지 않는 ANALYZING 기록에 대한 복구 확인 필요 표시다. DB 재검사 사이에 일시적으로 보일 수 있으며, 종료 확인이 불가능한 실행은 이 상태로 남긴다. 강제 해제 API는 없다.
- 대기 건수 상한은 없고 기본 동시 실행 수만 1이다. 재시도·재시작·삭제와의 계약은 [상태 모델](state-model.md#선택-blend-비동기-분석-66)을 따른다.

기존 동기 GET 분석 호출자는 POST 접수 → GET 상태/결과 조회 → POST Job 순서로 전환해야 한다. 기존 입력 소속·경로 검증과 프레임 범위 검증은 유지한다.

### 여러 Scene의 Job 일괄 생성 (#67)

`POST /jobs/batch`는 하나의 Project에서 선택한 `.blend` 하나의 Scene 1~10개를 요청 순서대로 생성한다. 기존 `POST /jobs`의 단일 생성 입력·응답은 유지한다.

```json
{
  "projectId": 1,
  "blendFile": "main.blend",
  "scenes": [
    {"sceneName": "Scene A", "startFrame": 1, "endFrame": 120},
    {"sceneName": "Scene B", "startFrame": 1001, "endFrame": 1020}
  ]
}
```

성공은 `201 Created`이며 응답의 jobs는 입력 순서다. 별도 묶음 리소스를 저장하지 않으므로 Location은 반환하지 않는다.

```json
{
  "jobs": [
    {"sceneName": "Scene A", "jobId": 10, "status": "PENDING", "totalTasks": 120},
    {"sceneName": "Scene B", "jobId": 11, "status": "PENDING", "totalTasks": 20}
  ],
  "totalTasks": 140
}
```

- Scene마다 정수 startFrame/endFrame을 입력한다. 기존 번호 범위 -1,048,574~1,048,574와 Job별 최대 10,000프레임은 동일하다. 기본 Scene 범위 밖도 허용한다.
- 요청 전체 Task 합계는 10,000 이하이며 Scene 이름의 정확한 중복은 거부한다. 빈 요청과 11개 이상은 `422 JOB_BATCH_SCENE_LIMIT_EXCEEDED`, 중복은 `422 JOB_BATCH_DUPLICATE_SCENE`, 합계 초과는 `422 JOB_BATCH_TASK_LIMIT_EXCEEDED`다.
- 잘못된 JSON 타입·필수값은 기존 `400 INVALID_REQUEST`, 개별 범위 오류는 `422 JOB_FRAME_RANGE_INVALID`, 저장된 결과에 없는 Scene은 `422 JOB_SCENE_NOT_FOUND`다. 하나라도 실패하면 이번 요청의 모든 Job·Task를 롤백한다. DB 장애는 기존 500 고정 오류 응답이며 부분 성공 목록을 반환하지 않는다.
- Project Lock 아래 저장된 성공 결과를 한 번 조회해 모든 Scene을 같은 스냅샷으로 검증한다. 재분석 중·실패 후에도 이전 성공 결과를 사용할 수 있다. 성공 결과가 없으면 `409 METADATA_NOT_READY`이며 Blender를 재실행하지 않는다.
- 동일 요청을 다시 전송하면 새로운 Job 목록을 생성한다. 멱등키나 영속 Batch는 없다. 커밋 후 응답 유실이면 이미 생성됐을 수 있으므로 웹은 자동 재전송하지 않고 작업 목록 확인을 안내한다.
- Project가 먼저 DELETING으로 확정되면 전체 요청을 거부한다. 생성이 먼저 커밋되면 이후 Project 삭제는 새 Job도 포함한다. 기존 생성·삭제의 Lock 계약을 유지한다.

### 출력 접두사 (#68)

단일 Job 생성은 `outputPrefix`, 일괄 생성은 각 `scenes[i].outputPrefix`를 선택 입력으로 받는다. 누락·null·빈 문자열은 접두사 없이 기존 이름을 유지한다. 문자열 이외의 타입은 `400 INVALID_REQUEST`이며, 공백만 있는 값도 유효한 접두사가 아니다. 자동 trim·문자 치환·Scene 이름 대체는 하지 않는다.

접두사는 ASCII 영문·숫자·밑줄·하이픈 1~64자다. 대소문자를 무시한 `CON`, `PRN`, `AUX`, `NUL`, `COM1`~`COM9`, `LPT1`~`LPT9`는 거부한다. 값 위반은 `422 JOB_OUTPUT_PREFIX_INVALID`다. 일괄 요청의 뒤 Scene이 잘못되어도 전체 Job 생성을 거부하며 기존 Task 합계·Scene 수·Lock 계약은 유지한다.

접두사가 있으면 `{prefix}.{frame}.{ext}`를 개별 다운로드와 ZIP 항목에 동일하게 적용한다. 숫자는 최소 4자리이며 음수 부호는 앞에 따로 둔다. 예: `EJD_001.0001.exr`, `EJD_001.-0001.exr`, `EJD_001.1048574.exr`. 접두사가 없으면 `frame-1.exr`, `frame--1.exr` 등 기존 이름을 그대로 사용한다. 확장자는 검증된 PNG/EXR 형식에서 정하며 원본 바이트를 바꾸지 않는다. ZIP 자체 이름은 `job-{jobId}.zip`이다.

Job 상세·목록의 `outputPrefix`는 저장된 접두사 또는 null이다. 서로 다른 Job에서 같은 접두사를 사용할 수 있다. 내부 파일은 Attempt별로 독립적이지만 다운로드를 같은 폴더에 모으면 이름이 겹칠 수 있으므로 웹에서 안내한다. 접두사는 Worker 실행·저널·Lease·결과 복구 식별값이나 내부 저장 키에 포함하지 않는다.

### Job 관리

| Method | Endpoint | 설명 |
|---|---|---|
| POST | `/jobs` | 렌더링 Job 생성 |
| GET | `/jobs` | Job 목록 |
| GET | `/jobs/{jobId}` | Job 상세 및 진행률 |
| GET | `/jobs/{jobId}/tasks` | 프레임별 Task 상태 조회 |
| POST | `/jobs/{jobId}/cancel` | Job 취소 요청 |
| POST | `/jobs/{jobId}/retry` | 최종 실패 Task 재실행 |
| DELETE | `/jobs/{jobId}` | 종료된 Job 및 결과물 삭제 |

`POST /jobs/{jobId}/cancel`

- Request: 없음. Response: `202 Accepted`, 빈 본문.
- `PENDING`·`RUNNING` Job의 취소를 시작한다. `CANCELLING`·`CANCELLED` 반복 요청도 `202`이며 최초 종료 시각은 유지한다.
- `COMPLETED`·`PARTIALLY_COMPLETED`·`FAILED`에는 `409 JOB_CANCEL_NOT_ALLOWED`를 반환한다. 없는 Job은 `404 JOB_NOT_FOUND`, 양수가 아닌 ID는 `400 INVALID_REQUEST`이다.
- 실행 중 Attempt의 중단 확인이 없으면 `CANCELLING`을 유지한다. 대기 Task·재시도 예약 취소와 성공 결과 보존은 [상태 모델](state-model.md#작업-취소)을 따른다.

`DELETE /jobs/{jobId}`

- Request: 없음. 성공 응답은 `204 No Content`, 빈 본문이다. 이미 삭제됐거나 존재하지 않는 양수 ID도 동일하게 `204`를 반환한다.
- `COMPLETED`·`PARTIALLY_COMPLETED`·`FAILED`·`CANCELLED`만 삭제한다. `PENDING`·`RUNNING`·`CANCELLING`은 `409 JOB_DELETE_NOT_ALLOWED`, 양수가 아닌 ID 또는 잘못된 ID 형식은 `400 INVALID_REQUEST`이다.
- DB 삭제와 파일 정리 목록 저장을 먼저 커밋하고 파일을 정리한다. 파일 정리 실패는 `500 INTERNAL_SERVER_ERROR`이며 같은 DELETE 요청으로 남은 정리를 재시도한다. 이때 Job은 이미 목록·상세·결과 조회에서 사라졌을 수 있다. DB 삭제 실패 시에는 삭제를 롤백하며 파일을 보존한다. 서버 장애는 내부 경로를 노출하지 않는 공통 오류 응답으로 반환한다.
- 다른 Job이 참조하는 프로젝트와 Job 미생성 업로드는 보존한다. 파일 범위는 [아키텍처](architecture.md#6-소스-및-빌드-구성), 잠금·부분 실패·재시도 정책은 [상태 모델](state-model.md#job-삭제)을 따른다.

`POST /jobs`

```json
{
  "projectId": 1,
  "blendFile": "scene/main.blend",
  "sceneName": "Scene",
  "startFrame": 1,
  "endFrame": 120
}
```

Response: `201 Created`

`Location: /api/v1/jobs/{jobId}`

```json
{
  "jobId": 10,
  "status": "PENDING",
  "totalTasks": 120
}
```

Job 생성 정책:

- 모든 필드는 필수이다. `projectId`는 양의 정수, `blendFile`과 `sceneName`은 비어 있지 않은 문자열, 프레임은 정수이다. 누락·잘못된 요청 형식은 `400 INVALID_REQUEST`이다.
- 프로젝트와 선택한 `.blend` 경로 검증은 프로젝트 API와 같다. Project Lock 안에서 저장된 마지막 성공 분석 결과로 Scene 존재를 검증한다. Blender를 재실행하지 않는다. Scene 이름은 정확히 일치해야 하며, 없으면 `422 JOB_SCENE_NOT_FOUND`이다. 성공 분석 결과가 없으면 `409 METADATA_NOT_READY`다. 에셋 진단은 생성 자체를 차단하지 않는다.
- 프레임은 -1,048,574~1,048,574 범위이고 시작은 종료 이하여야 한다. 양 끝을 포함해 최대 10,000프레임까지 요청할 수 있다. Scene 기본 프레임 범위 밖의 값도 허용하며, 위반 시 `422 JOB_FRAME_RANGE_INVALID`이다.
- Job과 프레임당 하나의 Task를 같은 DB 트랜잭션에서 생성한다. 초기 Job·Task 상태는 `PENDING`, Task의 실행 주기는 1, 재시도 횟수는 0, 현재 Attempt는 없다.
- 동일 생성 요청을 재전송하면 별도 Job을 생성한다. 요청 중복 제거는 제공하지 않는다.

`GET /jobs?page=0&size=20`

Job 목록과 Task 목록은 Spring Data `Pageable`로 조회하고 아래 공통 형식으로 반환한다. `page`는 0부터 시작하며 기본값 0, `size`는 기본값 20이고 1~100만 허용한다. 음수·숫자가 아닌 값·범위 초과·빈 값·동일 매개변수 중복은 `400 INVALID_REQUEST`이다. Job은 ID 내림차순, Task는 프레임 오름차순으로 고정하며 `sort`로 변경하지 않는다. 결과가 없거나 마지막 페이지를 넘으면 `items`는 빈 배열이다.

```json
{
  "items": [],
  "page": 0,
  "size": 20,
  "totalElements": 0,
  "totalPages": 0
}
```

Job 목록의 각 항목은 아래 상세 응답과 같은 형식이다. 존재하지 않는 Job의 상세·Task 목록은 `404 JOB_NOT_FOUND`이다.

`GET /jobs/{jobId}`

```json
{
  "id": 10,
  "projectId": 1,
  "blendFile": "scene/main.blend",
  "sceneName": "Scene",
  "startFrame": 1,
  "endFrame": 120,
  "status": "RUNNING",
  "createdAt": "2026-11-02T00:00:00Z",
  "startedAt": "2026-11-02T00:00:01Z",
  "finishedAt": null,
  "totalTasks": 120,
  "completedTasks": 45,
  "failedTasks": 2,
  "runningTasks": 2,
  "pendingTasks": 71,
  "cancelledTasks": 0,
  "progressPercent": 37.5
}
```

상태별 개수는 전체 Task를 대상으로 집계한다. 진행률은 `completedTasks / totalTasks × 100`이며 실패·취소 프레임을 성공으로 계산하지 않는다. 시작·종료 전 시각은 `null`이다. 목록·상세 조회는 저장된 Job 상태와 Task 집계를 같은 DB 스냅샷에서 읽고 상태를 변경하지 않는다.

`GET /jobs/{jobId}/tasks?page=0&size=20`

공통 페이지 응답의 `items`는 다음 객체를 포함한다. Attempt 이력·오류·로그는 이 목록에 포함하지 않는다.

```json
{
  "id": 100,
  "frameNumber": 1,
  "status": "PENDING",
  "executionRound": 1,
  "retryCount": 0
}
```

`POST /jobs/{jobId}/retry`

- Request: 없음
- Response: `202 Accepted`
- `FAILED`·`PARTIALLY_COMPLETED` Job의 최종 실패 Task만 처리한다. 다른 상태나 실패 Task 없음은 `409 JOB_RETRY_NOT_ALLOWED`, 없는 Job은 `404 JOB_NOT_FOUND`이다. 같은 요청의 동시·중복 전송도 상태를 다시 검사하며 이미 재실행 중이면 `409`이다. 성공한 Task·결과물과 기존 Attempt 이력은 보존한다.
- 서버가 재실행 가능한 실패 Task를 대상으로 처리한다. `execution_round` 기반 실행 주기 및 재시도 정책은 [상태 모델](state-model.md)을 따른다.

### Attempt 이력 및 로그 조회

| Method | Endpoint | 설명 |
|---|---|---|
| GET | `/jobs/{jobId}/tasks/{taskId}/attempts` | Task의 전체 실행 주기에 걸친 Attempt 이력 |
| GET | `/jobs/{jobId}/tasks/{taskId}/attempts/{attemptId}/log` | 저장된 실행 로그의 최근 최대 64 KiB |

이력은 위의 공통 페이지 형식과 `page`·`size` 검증을 사용한다. 누적 `attemptNumber` 내림차순으로 정렬하며 `sort`는 무시한다. 각 항목은 `id`, `workerId`, `executionRound`, `attemptNumber`, `status`, `assignedAt`, `startedAt`, `finishedAt`, `executionDurationMillis`, `processExitCode`, `failureReason`, `errorMessage`를 포함한다. 실행 보고나 시각·오류 정보가 없으면 해당 필드는 `null`이다. 이력 없음은 빈 페이지이며 수동 재실행 전 이력도 보존한다.

로그 응답은 `200 OK`, JSON `{ "text": "Blender 실행 로그", "truncated": false }`이다. 사용자 경로를 받지 않고 서버가 관리하는 Attempt ID의 로그 파일만 읽는다. 원본 파일을 변경하지 않으며 파일 끝에서 최대 65,536바이트를 UTF-8 텍스트로 읽는다. 시작 지점에 잘린 UTF-8 연속 바이트는 제외한다. 앞부분을 생략하면 `truncated`는 `true`이다. 빈 파일은 빈 `text`와 `false`를 반환한다. Worker가 아직 로그를 전송하지 않았으면 `404 ATTEMPT_LOG_NOT_FOUND`이며 실행 중 로그 스트리밍은 제공하지 않는다.

두 API 모두 Job·Task 소속을 검증하며 로그 API는 Attempt의 Task 소속도 검증한다. 없는 Job은 `404 JOB_NOT_FOUND`, 해당 Job의 Task가 아니면 `404 TASK_NOT_FOUND`, 해당 Task의 Attempt가 아니면 `404 ATTEMPT_NOT_FOUND`이다. 양수가 아닌 ID·잘못된 ID 형식은 `400 INVALID_REQUEST`이다. 파일 I/O·DB 장애는 `500 INTERNAL_SERVER_ERROR`로 처리한다. 실제 저장 경로는 응답에 포함하지 않으며 Worker가 보고한 오류·로그는 텍스트로 표시한다.

### 결과물 관리

| Method | Endpoint | 설명 |
|---|---|---|
| GET | `/jobs/{jobId}/outputs` | 검증·확정된 결과물 목록 |
| GET | `/jobs/{jobId}/outputs/{frame}/preview` | 프레임 미리보기 |
| GET | `/jobs/{jobId}/outputs/{frame}/download` | 개별 프레임 다운로드 |
| GET | `/jobs/{jobId}/outputs/download` | 전체 결과 ZIP 다운로드 |

`GET /jobs/{jobId}/outputs`는 `RenderOutput`에 등록된 결과만 프레임 오름차순 배열로 반환한다. Job 상태와 무관하게 현재 확정된 결과를 제공하므로 부분 완료·취소·실행 중인 Job의 성공 프레임도 조회할 수 있다. 결과가 없으면 빈 배열이다. 내부 파일 경로와 미확정 Attempt 파일·실행 로그는 공개하지 않는다.

```json
[
  {
    "id": 1,
    "frameNumber": 1,
    "fileFormat": "EXR",
    "fileSize": 1024,
    "createdAt": "2026-11-02T00:00:00Z"
  }
]
```

- 개별 다운로드는 `200 OK`, PNG는 `image/png`, EXR은 `image/x-exr`이며 첨부 파일 이름은 위 [출력 접두사](#출력-접두사-68) 규칙을 따른다. 원본 바이트·EXR AOV를 변환하지 않는다. 음수 프레임도 지원한다.
- ZIP은 요청 시점의 확정 결과 목록을 프레임순으로 스트리밍하며 원본 파일을 위 이름으로 포함한다. 실패·미확정 파일은 제외하고 확정 결과가 없으면 유효한 빈 ZIP을 반환한다. 응답은 `application/zip`, 첨부 이름은 `job-{jobId}.zip`이다. 시작 전에 모든 대상 파일을 확인하며 전송 중 파일 I/O 장애나 연결 종료 시 ZIP이 불완전할 수 있으므로 다시 다운로드해야 한다.
- PNG 미리보기는 원본 PNG를 그대로 반환한다. EXR 미리보기는 서버에 설정된 Blender로 별도 PNG를 생성한다. Combined/RGB 표시용으로 Standard 뷰·sRGB·노출 0·감마 1·8비트 RGBA·원본 해상도를 사용하며 AOV 선택 UI는 제공하지 않는다. 원래 Scene의 색상 설정을 재현하지 않는다.
- 미리보기 응답은 `image/png`, `Cache-Control: no-store`이다. EXR은 최초 조회 시 생성해 서버 디스크에 보관하고 이후 조회와 서버 재시작 후 재사용한다. HTTP 캐시는 허용하지 않는다. 캐시 누락·PNG 형식 손상 시 재생성하고, 변환 실패·시간 초과는 기존 `OUTPUT_PREVIEW_UNAVAILABLE`(503), 물리적 저장소 장애는 공통 서버 오류(500)로 반환한다. 변환 제한 시간은 60초이며 시간 초과 시 프로세스 종료를 확인한다. 변환 임시 파일은 성공·실패 후 정리하고 전송 완료·연결 중단 후에도 정상 캐시는 보관한다. 미리보기 실패는 확정 결과·원본 다운로드에 영향을 주지 않는다.
- 없는 Job은 `404 JOB_NOT_FOUND`, 해당 Job에 확정되지 않은 프레임은 `404 OUTPUT_NOT_FOUND`이다. 양수가 아닌 Job ID·잘못된 정수 형식은 `400 INVALID_REQUEST`이다. EXR 변환 실패·시간 초과는 `503 OUTPUT_PREVIEW_UNAVAILABLE`, 실행 파일 접근·파일 I/O·DB 장애는 `500 INTERNAL_SERVER_ERROR`이다. 내부 경로나 Blender 로그는 응답에 노출하지 않는다.

## 3. Worker Internal API

모든 `/api/v1/internal` 요청은 `Authorization: Bearer <INTERNAL_API_TOKEN>` 헤더가 필요하다. 등록 API도 포함하며 누락·불일치는 `401 INTERNAL_API_UNAUTHORIZED`와 `WWW-Authenticate: Bearer`를 반환한다. 토큰은 서버와 Worker에 같은 환경 변수로 주입하며 응답·로그에 기록하지 않는다. 공용 토큰은 개별 Worker의 신원을 보장하지 않으므로 신뢰하는 Worker 환경에서 사용한다. 원격 통신에서는 HTTPS를 사용한다. Web API의 사용자 인증은 이 토큰의 대상이 아니다.

### Worker 등록 및 상태

| Method | Endpoint | 설명 |
|---|---|---|
| POST | `/internal/workers/register` | Worker 등록 |
| POST | `/internal/workers/{workerId}/heartbeat` | 생존·가용 자원 보고, 활성 Attempt Lease 갱신 및 취소 명령 수신 |
| POST | `/internal/tasks/claim` | 실행 가능한 Task 요청 |

`POST /internal/workers/register`

응답은 `201 Created`, `Location: /api/v1/workers/{workerId}`이다. 이름은 필수이며 공백만 있는 이름·제어 문자·255자 초과는 허용하지 않는다. `cpuCores`, `memoryBytes`는 생략 또는 null이 가능하며 제공 시 양의 정수여야 한다. 숫자 문자열·소수는 정수로 변환하지 않는다. 잘못된 입력은 `400 INVALID_REQUEST`이다. 등록마다 새 ID를 생성하며 같은 이름도 허용한다. 재시작하면 새 ID로 등록하고 기존 등록은 보존한다. 등록 응답 유실 시 자동 재전송하지 않으며 기존 등록을 이름으로 재사용하지 않는다.

```json
{
  "name": "worker-01",
  "cpuCores": 6,
  "memoryBytes": 68719476736
}
```

Response:

```json
{
  "workerId": 1
}
```

`POST /internal/workers/{workerId}/heartbeat`

```json
{
  "availableSlots": 0,
  "cpuUsagePercent": 35.2,
  "memoryAvailableBytes": 42000000000,
  "activeAttemptIds": [101]
}
```

Response: `200 OK`

```json
{
  "renewedLeases": [
    {
      "attemptId": 101,
      "leaseExpiresAt": "2026-10-31T12:00:00Z"
    }
  ],
  "rejectedAttemptIds": [],
  "cancelAttemptIds": [101]
}
```

- `activeAttemptIds`는 Worker가 보유한 활성 Attempt 목록이다. 서버는 요청 Worker에 할당되어 있고 현재 소유권과 Lease가 유효한 Attempt만 갱신한다.
- `renewedLeases`는 갱신된 Attempt와 만료 시각을 반환한다. 만료되거나 소유권이 회수된 Attempt는 갱신하지 않으며, 갱신이 거부된 ID는 `rejectedAttemptIds`에 포함한다. Worker의 생존 보고만으로 소유권이 복구되지는 않는다.
- `cancelAttemptIds`는 해당 Worker가 중단해야 할 Attempt 목록이다. 실행 종료 후 완료·실패 보고가 취소와 경합해 거부된 경우를 위해, 요청의 활성 ID 목록이 비어 있어도 서버에 남은 해당 Worker의 현재 취소 대상이 포함될 수 있다. Worker는 응답을 받아 대상 렌더링을 중단한다. Lease 갱신 여부와 취소 명령은 별개이며, 갱신된 Attempt에도 취소 명령이 전달될 수 있다.
- 각 목록에 해당 항목이 없으면 빈 배열을 반환한다. 주기와 Lease 정책은 [상태 모델](state-model.md#heartbeat-및-소유권-검증-mvp)을 따른다.
- `availableSlots`는 필수 정수 0 또는 1, `activeAttemptIds`는 필수 배열이며 양의 정수 ID를 최대 하나 받는다. 활성 ID를 보고하면서 가용 슬롯 1을 보고할 수 없다. CPU 사용률은 0~100의 유한한 수, 가용 메모리는 0 이상의 정수이며 두 자원값은 미수집 시 생략·null이 가능하다. 잘못된 입력은 `400 INVALID_REQUEST`, 없는 Worker는 `404 WORKER_NOT_FOUND`이다.
- 요청 Worker와 현재 Task 소유권이 일치하고 Task가 `RUNNING`, Attempt가 `ASSIGNED` 또는 `RUNNING`이며 서버 현재 시각이 Lease 만료 시각보다 앞설 때만 갱신한다. 만료 시각과 같은 시각도 갱신을 거부한다. 새 만료 시각은 서버 현재 시각 + 설정 유효기간이며 이미 더 긴 Lease를 줄이지 않는다.
- 존재하지 않는 ID, 다른 Worker의 ID, 종료·회수·만료된 Attempt는 `rejectedAttemptIds`에 포함한다. `CANCELLING` Job의 현재 활성 Attempt는 Lease 만료 후에도 `cancelAttemptIds`에 포함하되 소유권을 복구하지 않는다. 해당 응답만으로 Task나 Attempt의 종료 상태를 변경하지 않는다.

### Worker 현황 조회 (Web API)

| Method | Endpoint | 설명 |
|---|---|---|
| GET | `/workers` | Worker 전체 목록, ID 내림차순 |
| GET | `/workers/{workerId}` | Worker 상세, 없으면 `404 WORKER_NOT_FOUND` |

목록은 상세와 같은 객체의 배열이며 빈 목록은 `[]`이다. 조회는 상태를 변경하지 않는다.

```json
{
  "id": 1,
  "name": "worker-01",
  "status": "BUSY",
  "cpuCores": 6,
  "memoryBytes": 68719476736,
  "availableSlots": 0,
  "cpuUsagePercent": 35.2,
  "memoryAvailableBytes": 42000000000,
  "lastHeartbeatAt": "2026-11-02T00:00:00Z",
  "createdAt": "2026-11-02T00:00:00Z",
  "activeTasks": [
    {"jobId": 10, "taskId": 100, "attemptId": 101, "frameNumber": 10, "leaseExpiresAt": "2026-11-02T00:01:00Z"}
  ]
}
```

- `IDLE`은 슬롯이 비어 있음, `BUSY`는 실행·준비·정리 등으로 슬롯을 사용할 수 없음을 뜻한다. 등록 직후는 `IDLE`이며 Heartbeat 미수집값은 null이다. CPU·메모리는 프로세스별 예약량이 아닌 시스템 자원 보고값이며 자원 기반 배치에는 사용하지 않는다.
- 서버에 현재 활성 Attempt가 남아 있으면 Worker가 이를 보고하지 않아도 가용 슬롯을 0으로 제공하며, 저장된 `OFFLINE`이 아닌 경우 상태를 `BUSY`로 제공한다. `activeTasks`는 현재 소유권에 연결되고 Task가 `RUNNING`, Attempt가 `ASSIGNED`·`RUNNING`인 항목이다. Lease 만료 항목도 포함하므로 목록에 있다는 사실이 결과 확정 권한을 뜻하지 않는다.
- 주기 검사가 무응답 Worker를 `OFFLINE`으로 기록한다. 활성 Attempt가 있어도 OFFLINE 표시를 유지하고 유효 슬롯은 0이다. 마지막 자원값과 `lastHeartbeatAt`은 보존한다. 조회는 상태를 전이하지 않는다. 새 Heartbeat로 복귀하며 만료 Attempt의 Lease는 부활하지 않는다. 판정 기준은 [상태 모델](state-model.md#worker-장애-복구-2차)을 따른다.

### Task 할당

`POST /internal/tasks/claim`

Request:

```json
{
  "workerId": 1
}
```

할당 성공: `200 OK`

```json
{
  "taskId": 100,
  "attemptId": 101,
  "leaseExpiresAt": "2026-10-31T12:00:00Z",
  "projectId": 1,
  "blendFile": "scene/main.blend",
  "sceneName": "Scene",
  "frameNumber": 10,
  "renderEngine": "CYCLES",
  "device": "CPU"
}
```

할당 시 Attempt는 `ASSIGNED`이며, 실제 렌더링 시작은 `/start`로 보고한다. 할당 가능한 작업이 없으면 `204 No Content`를 반환한다.

- `workerId`는 필수 양의 정수이며 문자열·소수·범위 초과는 `400 INVALID_REQUEST`, 없는 Worker는 `404 WORKER_NOT_FOUND`이다.
- Worker 슬롯이 준비되지 않았거나 서버에 현재 활성 Attempt가 남아 있어도 `204 No Content`와 빈 본문을 반환한다. 성공 시 단일 슬롯을 점유한다. Task 선택 순서와 슬롯 준비 조건은 [상태 모델](state-model.md#작업-할당)을 따른다.
- 할당 응답이 유실된 뒤 claim을 재전송해도 활성 Attempt가 남은 Worker에게 추가 Task를 할당하지 않는다. 기존 할당 응답을 재구성해 반환하지는 않는다. MVP의 미완료 작업 복구 제한은 [상태 모델](state-model.md#heartbeat-및-소유권-검증-mvp)을 따른다.

### 실행 상태 보고

| Method | Endpoint | 설명 |
|---|---|---|
| POST | `/internal/attempts/{attemptId}/start` | 렌더링 실행 시작 보고 |
| POST | `/internal/attempts/{attemptId}/execution` | 실행 관측 정보 보고 |
| PUT | `/internal/attempts/{attemptId}/log` | Attempt 원본 실행 로그 보관 |
| POST | `/internal/attempts/{attemptId}/complete` | 결과 확정 요청 |
| POST | `/internal/attempts/{attemptId}/fail` | 실행 실패 보고 |
| POST | `/internal/attempts/{attemptId}/cancelled` | Blender 중단 확인 보고 |

모든 실행 시도 API 요청에는 다음 헤더를 포함한다.

```http
X-Worker-Id: 1
```

서버는 요청 Worker와 Attempt의 연결, `TaskAttempt.id`와 `Task.current_attempt_id`의 일치 여부 및 Lease 유효성을 검증한다. 별도 Fencing Token은 사용하지 않는다. 오래된 Attempt는 결과나 Task 상태를 변경할 수 없으며, 유효하지 않은 소유권으로 변경을 요청하면 `409 Conflict`를 반환한다. Lease 갱신과 취소 명령 수신은 Heartbeat에서만 처리한다. 단, `/cancelled`는 아래의 취소 확인 검증 규칙을 적용하며 Lease 만료만을 이유로 거부하지 않는다.

`POST /internal/attempts/{attemptId}/start`

- Request: 없음
- Response: `204 No Content`
- 유효한 Attempt의 실제 렌더링 시작을 보고하여 `ASSIGNED`에서 `RUNNING`으로 전환한다.
- `attemptId`와 `X-Worker-Id`는 양의 정수여야 한다. 헤더 누락·잘못된 형식은 `400 INVALID_REQUEST`이다.
- 요청 Worker 불일치, 없는 Attempt, 현재 Attempt 참조 불일치, 종료된 Task·Attempt, Lease 만료 및 실행 불가능한 Job 상태는 `409 TASK_OWNERSHIP_INVALID`이다. 만료 시각과 같은 서버 시각도 거부한다.
- 유효한 `RUNNING` Attempt의 재전송은 `204`이며 최초 시작 시각과 Lease는 유지한다. 취소 중인 Job에서는 시작 보고를 거부하며 Heartbeat의 취소 명령을 따른다.

`POST /internal/attempts/{attemptId}/execution`

```json
{
  "durationMillis": 12345,
  "exitCode": 0,
  "failureReason": null,
  "errorMessage": null
}
```

- Response: `204 No Content`. 프로젝트 준비 시작부터 프로세스 종료까지의 경과 시간을 밀리초로 보고한다. `durationMillis`는 필수 0 이상 정수이고 `exitCode`는 정수 또는 null이다. 프로세스를 시작하지 못하면 종료 코드는 null이다. 정수 문자열·소수·범위 초과는 거부한다.
- 정상 실행은 종료 코드 0, 오류 필드 null이다. 실패 시 `failureReason`은 1~255자의 문자열, `errorMessage`는 null 또는 최대 16,384자의 문자열이다. 잘못된 형식은 `400 INVALID_REQUEST`이다. 전체 원본 오류와 스택은 로그 파일로 전송한다.
- Worker가 사용하는 진단 코드는 `PROJECT_PREPARATION_FAILED`, `BLENDER_START_FAILED`, `RENDER_ERROR`, `SCENE_NOT_FOUND`, `OUTPUT_FORMAT_UNSUPPORTED`, `ASSET_MISSING`, `ASSET_EXTERNAL`, `EXECUTION_INTERRUPTED`, `PROJECT_INVALID`, `BLENDER_EXECUTABLE_INVALID`이다. 실패 코드별 재시도 분류와 간격은 [상태 모델](state-model.md#실패-및-재시도)을 따른다.
- 현재 소유권·유효한 Lease·실행 가능한 Job 상태를 검사한다. 위반 시 `409 TASK_OWNERSHIP_INVALID`이며 상태나 기존 보고를 변경하지 않는다. 동일한 보고 재전송은 최초 수신 시각을 유지하고 성공하며, 내용이 달라지면 `409 TASK_EXECUTION_REPORT_CONFLICT`이다.
- 이 API는 실행 관측 정보만 저장한다. 결과물 검증·완료 확정(#10), 실패·재시도 전이(#11), 취소 확인(#12)을 대신하지 않으며 Task·Attempt 상태와 Lease를 변경하지 않는다. 보고가 저장됐다는 사실은 렌더 결과가 검증됐다는 의미가 아니다.

`PUT /internal/attempts/{attemptId}/log`

- `Content-Type: application/octet-stream`, Body: stdout/stderr를 합친 원본 로그 파일. Response: `204 No Content`.
- 실행 보고와 같은 소유권 조건을 검사하고, 업로드 종료 시 Lease를 다시 확인한다. 서버의 Attempt별 파일로 보관하며 기존 파일을 덮어쓰지 않는다. 같은 바이트의 재전송은 성공, 다른 내용은 `409 TASK_EXECUTION_REPORT_CONFLICT`이다.
- 전송 중단·저장 실패 시 해당 요청의 임시 파일을 정리하고 원인 예외 및 정리 실패를 보존한다. 프로세스 강제 종료 후 남은 임시 파일의 자동 정리는 제공하지 않는다. Web 로그 조회는 [Attempt 이력 및 로그 조회](#attempt-이력-및-로그-조회)를 따른다.
- 실행 보고와 로그 저장은 독립 요청이다. 한 요청이 실패해도 다른 요청을 시도하며, Worker는 로컬 보고·로그·결과를 보존하고 전송 실패를 기록한다. 자동 전송 재시도·재시작 후 재전송은 현재 제공하지 않는다.

`POST /internal/attempts/{attemptId}/fail`

```json
{
  "failureReason": "RENDER_ERROR",
  "errorMessage": "Blender process exited with code 1"
}
```

Response: `204 No Content`

- `failureReason`은 필수 1~255자 문자열, `errorMessage`는 null 또는 최대 16,384자 문자열이다. 숫자 등 잘못된 타입·양수가 아닌 ID·잘못된 Worker 헤더는 `400 INVALID_REQUEST`이다.
- 현재 Worker·Task 소유권과 Lease가 유효하고 Job이 `RUNNING`이며 Attempt가 `ASSIGNED` 또는 `RUNNING`일 때 수락한다. 위반 및 `EXECUTION_INTERRUPTED`는 `409 TASK_OWNERSHIP_INVALID`이다.
- 동일한 현재 Attempt·Worker·실패 내용의 재전송은 Lease 만료·Job 종료 이후에도 성공하며 상태·재시도 예산·시각을 변경하지 않는다. 수동 재실행이나 새 할당으로 현재 Attempt가 변경되면 거부한다.
- 기존 실행 관측 정보 또는 수락한 실패 내용과 다르면 `409 TASK_EXECUTION_REPORT_CONFLICT`이다. 실행 관측 정보·로그 저장은 별도 API이며 실패 전이 성공을 위한 필수 조건은 아니다.
- 자동 재시도 대기·상한·영구 오류·수동 재실행 정책은 [상태 모델](state-model.md#실패-및-재시도)을 따른다. 이 API는 Lease를 갱신하거나 Worker 슬롯을 직접 반환하지 않는다. 프로세스 종료 후 Worker의 후속 Heartbeat로 슬롯을 보고한다.

`POST /internal/attempts/{attemptId}/cancelled`

- Request: 없음. Worker는 대상 Blender 프로세스가 중단된 것을 확인한 뒤 보고한다.
- Response: `204 No Content`. 이미 수락한 동일 Worker·Attempt의 취소 확인을 재전송해도 같은 성공 응답을 반환한다. 취소 복구로 Task가 `CANCELLED`, Attempt가 `EXPIRED`인 경우에도 같은 Worker·현재 참조·취소 문맥을 검증하여 성공하고 최초 상태와 종료 시각을 보존한다.
- 요청 Worker가 해당 Attempt에 할당된 Worker인지, 해당 Attempt가 취소 대상인지 검증한다. Lease 만료 후에도 취소 확인을 수신할 수 있다.
- 취소 대상이 아니거나 요청 Worker가 일치하지 않는 상태 충돌은 `409 TASK_OWNERSHIP_INVALID`로 반환한다. 양수가 아닌 ID·잘못된 Worker 헤더는 `400 INVALID_REQUEST`이다.
- 취소 확인으로 Lease나 결과 확정 권한을 복구하지 않는다. 현재 소유권이 다른 Attempt로 변경된 Task 및 이미 확정된 결과는 변경하지 않는다. 상태 전이는 [상태 모델](state-model.md)의 취소 정책을 따른다.

### 프로젝트 및 결과물 전송

| Method | Endpoint | 설명 |
|---|---|---|
| GET | `/internal/projects/{projectId}/archive` | 프로젝트 ZIP 다운로드 |
| PUT | `/internal/attempts/{attemptId}/output` | 임시 렌더 결과 업로드 |
| POST | `/internal/attempts/{attemptId}/complete` | 업로드한 결과 검증 및 확정 |

`GET /internal/projects/{projectId}/archive`

- Response: `200 OK`, `Content-Type: application/zip`, 첨부 파일 다운로드.
- 업로드 시 보관한 원본 ZIP을 그대로 스트리밍한다. 반복 다운로드로 원본을 소비하거나 변경하지 않으므로 여러 Job과 수동 재실행에서 재사용할 수 있다. 프로젝트가 없으면 `404 PROJECT_NOT_FOUND`이다.

`PUT /internal/attempts/{attemptId}/output`

- Content-Type: `application/octet-stream`
- Request Body: EXR 또는 PNG 바이너리
- Response: `201 Created`
- Header: `X-Worker-Id: <양의 정수 Worker ID>`
- 현재 Worker의 실행 중인 Attempt만 제출할 수 있다. 파일을 검사한 뒤 Attempt별 비공개 영역에 저장한다. 업로드 성공만으로 Task가 완료되거나 다운로드 대상이 되지는 않는다.
- 같은 바이트의 재전송도 `201 Created`이며 다른 파일은 `409 OUTPUT_CONFLICT`이다. 이미 완료된 현재 Attempt의 동일 파일 재전송도 허용한다.

`POST /internal/attempts/{attemptId}/complete`

Header: `X-Worker-Id: <양의 정수 Worker ID>`

```json
{
  "fileFormat": "EXR"
}
```

Response: `200 OK`

```json
{
  "taskId": 100,
  "status": "COMPLETED"
}
```

`fileFormat`은 필수이며 대문자 `PNG` 또는 `EXR`만 허용한다. 잘못된 요청 형식·ID·헤더는 `400 INVALID_REQUEST`이다. 파일 형식이 업로드한 내용과 다르면 `409 OUTPUT_CONFLICT`, 업로드한 파일이 없으면 `422 OUTPUT_NOT_UPLOADED`, 빈 파일·잘린 파일·기본 구조 손상은 `422 OUTPUT_INVALID`이다. 같은 Worker가 이미 완료한 현재 Attempt의 같은 형식으로 재요청하면 기존 `200 OK` 응답을 반환한다.

파일 검사는 PNG의 서명·IHDR·IDAT·IEND·청크 크기·CRC, EXR의 서명·버전·채널·압축 방식·이미지 범위·청크 위치와 크기를 대상으로 한다. EXR은 Blender 기본 Render Output의 스캔라인 단일·다중 파트 형식을 검사하며 모든 파트의 청크 범위를 확인한다. 픽셀 전체 디코딩이나 렌더링 내용의 정확성 검사는 하지 않는다. EXR 타일·Deep 데이터는 지원하지 않는다. 원본 바이트와 AOV를 변환하지 않는다.

최초 완료 처리의 소유권·Lease 조건, 중복 처리와 파일·DB 장애 대응은 [상태 모델](state-model.md#결과물-확정)을 따른다. 완료 전에 만료·회수된 Attempt 또는 취소 중인 Job의 제출은 `409 TASK_OWNERSHIP_INVALID`이다. 파일 I/O·DB 장애는 `500 INTERNAL_SERVER_ERROR`이며 파일을 보관한 상태에서 DB 처리가 실패했다면 같은 요청을 다시 보낼 수 있다. 재요청도 당시의 작업 권한 검사를 통과해야 한다.

## 4. 오류 응답

공통 오류 형식:

```json
{
  "code": "TASK_OWNERSHIP_INVALID",
  "message": "현재 실행 소유권이 유효하지 않습니다."
}
```

| HTTP Status | 사용 상황 |
|---|---|
| 400 | 잘못된 요청 데이터 |
| 401 | 내부 API 인증 정보 누락 또는 불일치 |
| 404 | 존재하지 않는 리소스 |
| 405 | 지원하지 않는 HTTP 메서드 |
| 409 | 상태 충돌, 유효하지 않은 실행 소유권 |
| 413 | 업로드 용량 제한 초과 |
| 415 | 지원하지 않는 Content-Type |
| 422 | 유효하지 않은 프로젝트 파일 또는 렌더링 입력 |
| 500 | 서버 내부 오류 |
| 503 | 일시적인 서비스 이용 불가 |

공통 요청·HTTP 형식 오류는 `INVALID_REQUEST`, multipart 업로드 제한 초과는 `UPLOAD_LIMIT_EXCEEDED`, 처리하지 못한 서버 장애는 `INTERNAL_SERVER_ERROR` 코드를 사용한다. 도메인 검증·조회 실패는 해당 도메인 코드를 사용한다. 파일 I/O·DB 장애는 `500 INTERNAL_SERVER_ERROR`로 반환하며 원본 예외 메시지·스택과 내부 경로는 HTTP 응답에 포함하지 않고 서버 로그에 보존한다. 비즈니스 오류 응답의 `message`는 오류 코드에 정의된 고정 메시지이다.

프로젝트 오류 코드:

| 코드 | HTTP Status | 실패 원인 |
|---|---|---|
| `PROJECT_FILENAME_REQUIRED` | 422 | 업로드 파일 이름이 제공되지 않음 |
| `PROJECT_INVALID_FILENAME` | 422 | 빈 이름, 255자 초과, 제어 문자 또는 `.zip`이 아닌 확장자 |
| `PROJECT_INVALID_ARCHIVE` | 422 | 빈 업로드, 잘못된 ZIP 형식, 손상된 압축 데이터 또는 크기·CRC 불일치 |
| `PROJECT_UNSUPPORTED_ARCHIVE_ENTRY` | 422 | 링크·특수 파일·암호화·지원하지 않는 압축 항목 |
| `PROJECT_INVALID_ARCHIVE_PATH` | 422 | 절대·상위 경로, 허용되지 않는 파일 이름 등 유효하지 않은 ZIP 내부 경로 |
| `PROJECT_ARCHIVE_PATH_CONFLICT` | 422 | 중복·대소문자 충돌·파일과 디렉터리 간 경로 충돌 |
| `PROJECT_BLEND_FILE_NOT_FOUND` | 422 | 정상 ZIP 내부에 `.blend` 파일이 없음 |
| `PROJECT_LIMIT_EXCEEDED` | 413 | 프로젝트 업로드·압축 해제 크기 또는 ZIP 항목 수 제한 초과 |
| `PROJECT_NOT_FOUND` | 404 | 해당 ID의 프로젝트가 없음 |
| `PROJECT_BLEND_SELECTION_INVALID` | 422 | 프로젝트 내부 `.blend` 상대 경로와 일치하지 않는 선택 |

Metadata 오류 코드:

| 코드 | HTTP Status | 실패 원인 |
|---|---|---|
| `METADATA_NOT_READY` | 409 | 선택 파일에 사용할 수 있는 성공 분석 결과 없음 |
| `METADATA_ANALYSIS_FAILED` | 500 | 분석 인프라 실패의 고정 진단 코드 |
| `METADATA_INVALID_BLEND` | 422 | Blender가 선택한 파일을 열 수 없음 |
| `METADATA_ANALYSIS_TIMEOUT` | 503 | 설정된 분석 제한 시간 초과 |

Job 오류 코드:

| 코드 | HTTP Status | 실패 원인 |
|---|---|---|
| `JOB_CANCEL_NOT_ALLOWED` | 409 | 대기·실행 중이 아닌 종료 Job에 새 취소 요청 |
| `JOB_DELETE_NOT_ALLOWED` | 409 | 대기·실행·취소 진행 중인 Job 삭제 요청 |
| `JOB_NOT_FOUND` | 404 | 해당 ID의 Job이 없음 |
| `JOB_SCENE_NOT_FOUND` | 422 | 선택한 `.blend` 파일에 Scene 이름이 없음 |
| `JOB_BATCH_SCENE_LIMIT_EXCEEDED` | 422 | Scene 선택 수가 1~10개 범위를 벗어남 |
| `JOB_BATCH_DUPLICATE_SCENE` | 422 | 동일 요청의 Scene 이름이 중복됨 |
| `JOB_BATCH_TASK_LIMIT_EXCEEDED` | 422 | 요청 전체 Task 합계가 10,000을 초과함 |
| `JOB_OUTPUT_PREFIX_INVALID` | 422 | 출력 접두사의 문자·길이·예약명 제한 위반 |
| `JOB_FRAME_RANGE_INVALID` | 422 | 지원 프레임 범위, 시작·종료 순서 또는 최대 프레임 수 위반 |

Worker 오류 코드는 `404 WORKER_NOT_FOUND`(해당 Worker 없음)이다. 공통 인증 오류 코드는 `401 INTERNAL_API_UNAUTHORIZED`이며 메시지는 “내부 API 인증 정보가 유효하지 않습니다.”이다.

Task 시작·실행·로그 보고의 소유권 오류 코드는 `409 TASK_OWNERSHIP_INVALID`이며 메시지는 “현재 실행 소유권이 유효하지 않습니다.”이다. 소유권·Lease·실행 가능 상태를 만족하지 않는 보고는 Task와 Attempt를 변경하지 않는다. 기존 실행 보고·로그와 다른 내용의 재전송은 `409 TASK_EXECUTION_REPORT_CONFLICT`, “이미 저장된 실행 보고 또는 로그와 내용이 다릅니다.”이다.

Attempt 조회 오류 코드는 `404 TASK_NOT_FOUND`(해당 Job의 Task 없음), `404 ATTEMPT_NOT_FOUND`(해당 Task의 Attempt 없음), `404 ATTEMPT_LOG_NOT_FOUND`(아직 저장된 실행 로그 없음)이다.

결과물 오류 코드:

| 코드 | HTTP Status | 실패 원인 |
|---|---|---|
| `OUTPUT_NOT_UPLOADED` | 422 | 완료 처리할 업로드 파일이 없음 |
| `OUTPUT_INVALID` | 422 | 빈 파일 또는 PNG·EXR 기본 형식 검사 실패 |
| `OUTPUT_CONFLICT` | 409 | 기존 제출 파일과 바이트가 다르거나 완료 요청의 형식이 다름 |
| `OUTPUT_NOT_FOUND` | 404 | 해당 Job·프레임에 확정된 결과물이 없음 |
| `OUTPUT_PREVIEW_UNAVAILABLE` | 503 | EXR 미리보기 생성 한도 초과, 다운로드 기한 초과 또는 변환 실패 |

결과 업로드·완료 처리도 현재 실행 권한이 없으면 `409 TASK_OWNERSHIP_INVALID`를 반환한다. 이미 완료한 현재 Attempt의 같은 요청 재전송은 상태 변경 없이 성공 응답을 반환한다.

## 5. 2차 장애 복구 API 및 표시

정책과 전이표의 기준은 [상태 모델](state-model.md#worker-장애-복구-2차)이다. 기존 엔드포인트·응답 구조를 유지하면서 다음 상태·검증을 반영한다. 내부 복구가 Worker 실패 API를 호출하거나 새 복구 HTTP API를 추가하지 않는다.

| API / 표시 | 확정 변경 |
|---|---|
| Worker 목록·상세의 `status` | `OFFLINE` 추가. Worker 무응답을 뜻하며 활성 Attempt의 유효 Lease까지 회수됐다는 의미가 아님. 읽기 요청은 상태 전이하지 않음 |
| Worker 현황의 활성 실행·자원 | OFFLINE을 활성 Attempt 존재만으로 BUSY로 덮어 표시하지 않음. 마지막 자원값·`lastHeartbeatAt`과 실행 권한을 구분하며 OFFLINE에 신규 할당하지 않음 |
| Attempt 이력의 `status` / `finishedAt` | `EXPIRED` 추가. 서버가 실행 권한을 논리적으로 종료한 시각이며 Blender 중단 확인과 구분. UI에서도 중단 확인된 `CANCELLED`와 구분 |
| Job 취소·상세의 `CANCELLED` | 무응답 취소도 Lease 만료 복구 후 종료 가능. 실제 원격 프로세스 종료 보장으로 표시하지 않으며 성공 프레임·결과물은 유지 |
| Heartbeat 응답 | 기존 `renewedLeases`·`rejectedAttemptIds`·`cancelAttemptIds` 사용. 새 Heartbeat로 OFFLINE에서 복귀할 수 있어도 만료 Attempt 권한은 부활하지 않음. 미인정 활성 실행을 보고하는 동안 서버 유효 슬롯은 0 |
| claim | 잠금 아래 Heartbeat 신선도·현재 활성 Attempt·슬롯을 재검사. 이전 실행 중단 후 활성 실행 없음·슬롯 1의 새 Heartbeat 전에는 신규 할당하지 않음. 할당 불가 응답은 기존 `204 No Content` 유지 |
| Worker 재등록 | 같은 이름이어도 새 Worker ID 발급. 이전 등록·Attempt 이력 보존, 이전 실행 권한 승계 없음 |

- 만료되거나 복구된 이전 Attempt의 시작·실행 보고·로그·실패·업로드·완료 요청은 기존 `409 TASK_OWNERSHIP_INVALID` 계약을 유지한다. `EXPIRED`는 서버의 종료 상태이며 Worker가 제출하는 렌더링 실패 원인으로 추가하지 않는다. 이미 확정한 성공·실패 요청의 기존 멱등 응답 규칙도 유지한다.
- `/internal/attempts/{attemptId}/cancelled`는 취소 복구 후에도 같은 Worker·Task 소속·현재 Attempt 참조와 취소 문맥(Job `CANCELLING`·`CANCELLED`, Task `CANCELLED`)이 맞으면 `204`를 반환한다. `EXPIRED`와 최초 `finishedAt`을 덮어쓰지 않는다. 삭제된 Job/Attempt 또는 교체된 현재 참조 등 검증 실패에는 기존 `409 TASK_OWNERSHIP_INVALID`를 유지한다.
- 상태를 소비하는 API·대시보드와 DB 제약은 담당 구현에서 함께 갱신·검증한다. 새로운 오류 코드·Worker 인증 방식·관측 스택은 이번 정책에 추가하지 않는다.

## 6. 추가 설계 사항

- 신뢰하는 Worker 환경을 넘어서는 개별 Worker 인증 및 자격 증명 수명주기
- Heartbeat 주기와 Lease 유효기간 운영 기준: #27에서 측정 후 재검토
- 복구 검사 설정·측정 책임과 순서는 [아키텍처](architecture.md#설정-초기값과-측정-책임)를 따르며 합격 기준·실험 규모는 측정 설계 시 사용자와 결정

## 6. 결과 후보 복구 API (#93)

기존 `/output`과 `/complete`의 Worker·현재 Attempt·상태·Lease 검사는 유지한다. 아래 경로도 공통 내부 Bearer 인증을 요구한다. 추가 `X-Recovery-Secret` 헤더는 최초 claim에서 받은 43자 복구 비밀값이다. 이전 Worker ID로 실행 권한을 복원하는 API가 아니다.

claim 응답에 `recoverySecret`, `inputFingerprint`, `executionRound`가 추가된다. 비밀값은 인증된 최초 할당 응답에만 포함하고 공개 조회·로그·예외·측정 자료에는 넣지 않는다. 서버는 해시만 저장하며 재발급하지 않는다. 응답 유실 후 중복 claim은 기존 활성 실행 때문에 204이고 해당 실행은 기존 Lease 만료 복구를 따른다. 이전 제품으로 생성한 Attempt에는 이 자격을 소급 발급하지 않는다.

| Method | Endpoint | 요청 / 성공 응답 |
|---|---|---|
| POST | `/internal/attempts/{attemptId}/candidate/stopped` | 본문 없음. 실제 프로세스 종료를 확인한 뒤 전송. 204, 최초 서버 수신 시각 유지 |
| POST | `/internal/attempts/{attemptId}/candidate/check` | 아래 JSON. 200 `{"status":"NORMAL"}` 등 |
| PUT | `/internal/attempts/{attemptId}/candidate/output` | `application/octet-stream`, 아래 메타데이터 헤더. 201. 비공개 파일 보관이며 채택 완료가 아님 |
| POST | `/internal/attempts/{attemptId}/candidate/adopt` | 아래 JSON. 파일 재검증 후 200 확정 판정 |

심사·채택 JSON 예시:

```json
{
  "inputFingerprint": "<64자리 소문자 SHA-256>",
  "executionRound": 1,
  "fileFormat": "PNG",
  "fileSize": 1234,
  "sha256": "<64자리 소문자 SHA-256>"
}
```

파일 형식은 PNG/EXR, 크기는 양수이다. PUT은 같은 값을 `X-Input-Fingerprint`, `X-Execution-Round`, `X-Output-Format`, `X-Output-Size`, `X-Output-Sha256` 헤더로 전달한다. 서버는 크기·해시·형식을 모두 대조한다. 기존 파일과 같은 바이트는 업로드 재시도 성공이고 다른 바이트는 409 `OUTPUT_CONFLICT`이다. 부분 업로드는 최종 경로에 게시하지 않는다.

판정의 의미:

- `NORMAL`: 아직 현재 실행 권한이 유효하므로 기존 정상 업로드/완료 경로를 사용한다. 기존 API가 경합으로 거부하면 다시 후보 심사를 받는다.
- `UPLOAD`: 후보 업로드 후 채택 요청이 필요하다. 예약이나 완료 보장은 아니다.
- `ACCEPTED`: 같은 원본 결과가 이미 확정됐거나 이번에 채택됐다. 중복 채택은 최초 상태와 시각을 유지한다.
- `ALREADY_COMPLETED`: 다른 결과가 먼저 확정됐다. 기존 결과를 덮어쓰지 않는다.
- `CANCELLED`: 사용자 취소가 먼저 확정됐다.
- `ROUND_CHANGED`: 수동 재실행 등으로 실행 회차가 달라졌다.

마지막 네 판정만 로컬 원본 정리 근거가 된다. 심사 후 상태가 바뀐 업로드는 409 `OUTPUT_CONFLICT`를 반환할 수 있으므로 다시 심사한다. 입력 식별값 불일치는 409 `RESULT_INPUT_MISMATCH`이며 파일을 보존한다. 잘못된 복구 자격·없는 대상·실제 시작 및 중단 보고 없는 후보는 409 `TASK_OWNERSHIP_INVALID`이다. 공통 인증 실패는 기존 401, 잘못된 본문·헤더·ID는 기존 400, 파일 형식 오류는 기존 422, 인프라 장애는 기존 500이다. 인증 실패와 대상 누락을 정리 허가로 해석하지 않는다.

`/candidate/stopped`는 실제 종료 보고이며 중단 요청이 먼저 없어도 기록한다. 나중에 중단 요청이 생겨도 이 증거를 사용할 수 있다. 현재 실행 권한이나 Lease를 갱신하지 않는다. 채택으로 불필요해진 실행은 Task가 COMPLETED여도 Heartbeat의 기존 `cancelAttemptIds`에 반복 포함된다. 기존 `/cancelled`는 해당 Worker의 채택 후 중단 요청도 멱등 확인한다.

`/cancelled`의 성공 상태와 본문은 기존 204·빈 본문을 유지한다. `X-Result-Disposition` 응답 헤더로 사용자 취소는 `CANCELLED`, 이전 결과 채택으로 불필요해진 실행은 `ALREADY_COMPLETED`를 반환한다. Worker는 이 명시적 최종 처분을 받은 경우에만 해당 전용 로컬 기록을 정리한다. 헤더가 없는 이전 서버의 성공 응답을 임의의 파일 삭제 허가로 해석하지 않는다. 실제 프로세스 종료 미확인 상태에서는 이 확인 요청을 보내지 않는다.

`/candidate/stopped`에는 원래 할당의 Task ID를 선택 헤더 `X-Recovery-Task-Id`로 전달할 수 있다. 내부 인증을 통과하고, 지정 Attempt와 Task가 모두 삭제된 경우에만 404 `RESULT_RECOVERY_TARGET_REMOVED`를 반환한다. Task가 남았거나 식별자가 불일치하거나 복구 자격이 잘못된 기존 대상은 409 계약을 유지한다. 이 응답은 삭제된 비밀값을 검증했다는 뜻이 아니며 실행 권한이나 파일 삭제 허가도 아니다. 과거 대상을 더 이상 확인할 수 없다는 명시적 응답이다.

Worker는 로컬 실행 단계와 PID·시작 시각으로 실제 종료를 먼저 확인한 뒤, 위 전용 종료 보고의 Task/Attempt 식별 및 정확한 오류 코드·상태를 검증해야 별도 보류로 전환한다. 보류 기록은 파일을 보존하고 용량 압력에 포함하지만 그 기록만으로 새 claim을 막지는 않는다. 일반 404, 인증 실패, timeout·연결 실패·5xx, 실제 종료 미확인은 이 처분이 아니다. 응답 유실은 동일 종료 보고로 멱등 확인하며 대상 삭제 전에는 최초 종료 보고 시각을 유지한다.

Attempt 조회에 `stopRequestedAt`, `stopConfirmedAt`, `stopReason`, `executionStoppedAt`이 추가된다. 복구 비밀값과 해시는 공개하지 않는다. 완료 Job도 실제 중단 미확인이 남으면 DELETE는 409 `JOB_EXECUTION_STOP_PENDING`과 한국어 사유를 반환한다. 확인 후에는 기존 삭제 계약을 따른다.


## 7. TEST Long Polling과 중앙 배정 (#110~#112)

서버 기본 배정 모드는 PULL이고 TEST 신규 수신 기본값은 비활성이다. 검증 서버에서 `rendergrid.scheduler.assignment-mode=CENTRAL_LONG_POLL`과 `rendergrid.worker.test-long-poll-enabled=true`를 함께 지정한다. Worker는 `WORKER_ASSIGNMENT_MODE=CENTRAL_LONG_POLL`을 명시해야 하며 생략 시 기존 Pull이다. 중앙 모드는 claim을 409로 거부하고 기존 FIFO 순서의 Task를 현재 수신 준비된 Fastest Worker에게 배정한다. 실제 실행 연결은 TEST 전용이며 #113 검증 전 운영 기본값으로 사용하지 않는다.

### 수신 대기

`POST /api/v1/internal/tasks/receive`

- 공통 내부 Bearer 인증과 양수 `X-Worker-Id` 헤더가 필요하다.
- 본문: `{"requestId":"12345678-1234-1234-1234-123456789abc"}`. 표준 UUID 문자열을 사용한다. 숫자·축약 UUID·누락은 400이다.
- 요청 세대를 먼저 등록한 뒤 DB의 현재 유효 중앙 ASSIGNED를 조회한다. 있으면 슬롯 0 또는 수신 확인 완료 상태에도 같은 입력을 즉시 재전달한다. 없으면 Worker 존재, Heartbeat 신선도, 슬롯 1, 활성 Attempt와 미확인 중단 없음 여부를 검사하고 성공한 요청만 신규 배정 후보가 된다.
- Worker당 대기 요청 하나만 허용한다. 같은 requestId도 이미 열려 있다면 409다. 기존 요청을 교체하지 않는다.
- 서버 대기는 초기 30초이며 `rendergrid.worker.receive-timeout`으로 1ms~5분 범위에서 검증용 변경이 가능하다. Worker 클라이언트는 해당 요청에 35초 응답 제한을 사용한다. 서버 대기를 변경하면 클라이언트 제한보다 충분히 짧게 유지해야 한다.
- 정상 대기 만료: 204, 본문 없음. Worker는 실패 Backoff 없이 다음 receive를 호출할 수 있다.
- 내부 TEST 전달 성공: 200. `taskId`, `attemptId`, `leaseExpiresAt`, `projectId`, `blendFile`, `sceneName`, `frameNumber`, `renderEngine`, `device`, `inputFingerprint`, `executionRound`를 반환하며 **recoverySecret은 포함하지 않는다**.
- 중앙 스케줄러가 배정 커밋 후 서버 내부 `TaskReceiveService.deliver(workerId, requestId, response)`로 전달한다. 기존 직접 TEST 호출도 가능하다. 외부 작업 게시 API는 없다. 등록 전·종료 후·다른 세대 전달은 false이며 큐잉·재전달 성공을 뜻하지 않는다. 이 메서드는 DB 배정을 만들거나 소유권을 검증하지 않으며 호출자는 검증된 TEST 데이터만 전달한다.
- 이 응답은 기존 AssignedTask에 바로 넣어 렌더를 시작할 수 없다. WorkerTaskReceiver는 별도 ReceivedTask를 반환한다. 기존 claim의 복구 비밀값 발급 계약은 바뀌지 않는다.
- RUNNING, 만료, 취소, 교체된 현재 실행 또는 기존 PULL 활성 실행은 `409 TASK_OWNERSHIP_INVALID`다. 재전달은 Attempt와 Lease를 새로 만들지 않는다. PULL 롤백 및 TEST 신규 수신 비활성 후에도 기존 중앙 ASSIGNED 재조회는 허용한다. 유효 기존 배정이 없으면 원래 모드·활성화 검사를 적용한다.

### 수신 확인

`POST /api/v1/internal/attempts/{attemptId}/received`

- 내부 Bearer 인증, 양수 `X-Worker-Id`, 43자 Base64URL `X-Recovery-Secret`이 필요하다. 비밀값은 Worker가 안전한 32바이트 난수로 한 번 생성하고 로컬에 먼저 저장한다.
- 본문: `{"inputFingerprint":"64자리 소문자 SHA-256 hex", "executionRound":1}`. 실제 요청의 fingerprint는 receive의 값이어야 한다. 회차는 양의 정수이며 문자열·소수는 허용하지 않는다.
- 최초 확인은 유효한 현재 중앙 ASSIGNED에서만 가능하다. Job → Worker Lock 아래 Job 상태, 소유권, Lease, fingerprint와 회차를 검사한 뒤 해시와 received_at을 함께 저장한다. 성공은 본문 없는 204다.
- 같은 자격의 반복 확인은 유효 ASSIGNED/RUNNING에서 204이며 최초 바인딩과 시각을 유지한다. 다른 자격·잘못된 입력/회차·만료·취소·교체·종료는 409 TASK_OWNERSHIP_INVALID다. 형식 오류는 400 INVALID_REQUEST다. 확인은 Lease를 연장하지 않는다.
- Worker는 확인 응답과 로컬 ACK_CONFIRMED 저장 전에는 준비·렌더를 시작하지 않는다. 응답이 유실되면 같은 자격으로 다시 확인한다. `/start`는 중앙 Attempt의 수신 확인과 기존 소유권을 다시 검사하며 미확인은 409다.
- PULL 롤백 뒤에도 기존 중앙 배정의 확인과 결과 복구는 유지한다. 기존 PULL Attempt에는 수신 확인을 요구하거나 허용하지 않는다. 비밀값 원문·해시는 응답과 로그에 노출하지 않는다.

### 수신 대기 해제

`DELETE /api/v1/internal/tasks/receive/{requestId}`

공통 Bearer 인증과 `X-Worker-Id`, 표준 UUID가 필요하다. 해당 Worker의 정확한 요청 세대만 종료하고 204를 반환한다. `X-Receive-Disposition: CANCELLED`는 이번 호출이 일치한 요청을 종료했다는 뜻이다. 일치한 등록이 없거나 이미 다른 종료 처리가 이겼다면 `NOT_FOUND`다. 이전·이미 종료된 UUID 또는 다른 Worker의 요청은 현재 등록을 제거하지 않는다. 배정 취소·Attempt 종료·파일 정리 권한은 아니다.

POST는 준비 상태 조회 전에 자기 세대를 등록한다. 조회 중 DELETE가 CANCELLED를 확정하면 그 POST는 조회 재개 후에도 다시 등록되지 않는다. 준비 조회 성공 전에는 deliver를 허용하지 않으며 조회 실패도 자기 등록만 제거한다. timeout과 deliver는 같은 등록을 한 번만 제거하고 응답을 확정한다. 이전 완료 콜백은 새 세대에 영향을 주지 않는다.

NOT_FOUND는 아직 서버 수신 메서드에 진입하지 않은 POST까지 취소했다고 보장하지 않는다. 서버는 미등록 UUID의 취소 이력을 무기한 보관하지 않는다. Worker는 직전 해제 UUID 하나를 기억한다. 이후 DUPLICATE일 때 그 UUID를 다시 DELETE하여 CANCELLED를 실제 확인한 경우에만 receive 호출당 한 번 재연결한다. NOT_FOUND, 다른 원인의 409, 재차 DUPLICATE는 자동 반복하지 않고 호출자에게 반환한다. 다른 요청 UUID는 강제 종료하지 않는다.

연결 종료는 즉시 관측되지 않을 수 있다. 클라이언트는 이전 UUID 해제를 시도하고 오류 콜백 또는 서버 대기 만료가 정리를 보완한다. 응답 쓰기 성공은 영속 수신 확인이 아니다. 클라이언트 종료는 활성 HTTP 요청과 Backoff를 중단하고 대기 UUID 해제를 시도한다. 해제 실패는 로그에 남기며 서버 timeout을 기다린다.

### 응답과 재연결

| 상태/코드 | 의미 및 클라이언트 처리 |
|---|---|
| 400 INVALID_REQUEST | 본문·헤더 형식 오류. 자동 반복하지 않음 |
| 401 INTERNAL_API_UNAUTHORIZED | 기존 인증 실패. 자동 반복하지 않음 |
| 404 WORKER_NOT_FOUND | 등록 Worker가 없음. 기존 등록/복구 절차에서 처리 |
| 409 TASK_RECEIVE_DISABLED | TEST 경로 비활성. 기본 Pull을 자동 전환하지 않음 |
| 409 TASK_ASSIGNMENT_MODE_MISMATCH | 현재 서버 모드에서 신규 claim 또는 receive 등록 불가 |
| 409 TASK_RECEIVE_DUPLICATE | 이미 열린 요청. 로컬 연결 상태를 정리하며 무한 반복하지 않음 |
| 409 TASK_RECEIVE_NOT_READY | 슬롯·신선도·활성 실행·미확인 중단 때문에 신규 대기 불가 |
| 503 TASK_RECEIVE_CLOSED | 서버 종료 중 신규 등록 거부 |

WorkerTaskReceiver는 연결 오류·408·429·5xx에 Exponential Backoff와 Full Jitter를 적용한다. 기본 base 500ms, max 30초이며 생성자 인자로 조정할 수 있는 검증용 초기값이다. 숫자 초 또는 HTTP 날짜 Retry-After를 최소 대기 시간으로 적용한다. 200/204 후 새 호출은 실패 횟수 0에서 시작한다. 이전 요청 해제가 실패하면 그 UUID를 보존하고 해제 전 새 receive를 발행하지 않는다.

수신 대기와 재접속은 독립 Heartbeat를 차단하지 않는다. 중앙 모드에서는 로컬 수신 저장 후 실행 슬롯에서 확인을 진행해 활성 Attempt를 보고하며 기존 Lease 갱신·취소를 사용한다. 서버·Worker 기본값과 렌더 재시도 예산은 변경하지 않는다.


중앙 모드의 기본 배정 선택은 CPU 코어 수 내림차순, 같은 코어의 idle_since 오름차순, Worker ID 오름차순이며 미보고 코어는 마지막이다. 미래 복귀·렌더 시간 예측이나 의도적인 배정 대기는 없다. 최종 요청 검사 후 연결이 끊겨 남은 DB 배정은 같은 Attempt로 재전달한다. 로컬 미기동 기록과 실제 기동 기록의 복구 절차는 아키텍처 문서를 따른다. #114의 TEST 요청 순서 비교는 같은 API와 수신 확인 계약을 사용하며 Worker 선택 정렬만 바꾼다.

### TEST 시계 확인

`GET /__test/performance/clock`은 `test` 프로필에서만 서버의 현재 UTC를 `{"at":"...Z"}`로 반환한다. 배정이나 DB 상태를 변경하지 않는 예비 계측용 경로이며 운영 API가 아니다. 구간 측정과 시계 오차의 해석은 [#114 예비 검증](verification/114-delivery-pilot.md)을 참조한다.

### Blender 메모리 관측 (#107)

- Worker 등록 요청과 Worker 조회 응답에 선택적 `renderMemoryLimitBytes`가 추가된다. 등록 값은 1 이상이고 Long 최댓값보다 작은 정수다. 생략/null은 격리 예산 미보고이며 물리 `memoryBytes`나 실시간 `memoryAvailableBytes`로 대체하지 않는다.
- Task 조회에 `minimumRenderBudgetBytes`가 추가된다. 메모리 부족 이후 허용할 예산의 하한이며 기존 Task는 null이다.
- `/internal/attempts/{attemptId}/execution`, `/internal/attempts/{attemptId}/fail` 요청 및 Attempt 조회 응답에 선택적 `memoryUsage`가 추가된다. 기존 요청은 생략/null을 허용한다.

```json
{"memoryUsage":{"limitBytes":402653184,"peakBytes":402653184,"oomCount":1,"oomKillCount":1}}
```

네 필드 모두 정수로 제공해야 한다. `limitBytes`는 양수이며 Long 최댓값 미만이다. 나머지는 0 이상이며 peak가 한도를 약간 넘는 커널 관측값도 허용한다. `MEMORY_LIMIT_EXCEEDED`는 로컬 oom과 oom_kill이 모두 양수인 증거가 필수다. 잘못된 조합은 `400 INVALID_REQUEST`다. 실패 수락 시 등록한 Worker의 상한과 일치하지 않으면 `409 TASK_OWNERSHIP_INVALID`다. 중복 보고에서는 네 관측값도 동일해야 하며 다르면 `409 TASK_EXECUTION_REPORT_CONFLICT`다. 실행 보고만으로 Task 상태나 Lease를 변경하지 않는다. OOM 실패 및 재실행 규칙은 [상태 모델](state-model.md#blender-메모리-부족-107)을 따른다.

### Project 독립 보관과 삭제 (#65)

Project 업로드·목록·상세 응답의 기존 필드는 유지하며 status(ACTIVE 또는 DELETING), jobCount, activeAnalyses가 추가된다. activeAnalyses는 종료가 아직 확인되지 않은 분석의 원본 사용 기록 수다. DELETING의 blendFiles는 빈 목록이며 이미 정리된 경로를 다시 조회하지 않는다. 새 Job 화면은 /?projectId=<ID>로 기존 Project를 선택할 수 있다.

DELETE /projects/{projectId}는 관련 Job과 결과를 포함하는 삭제를 접수한다. 양수 ID가 아니면 400 INVALID_REQUEST다. 존재하면 202 Accepted, 이미 삭제됐다면 204 No Content다. DELETING 상태의 재요청도 202이며 별도 요청을 중복 생성하지 않는다. GET /projects/{projectId}는 파일 정리 완료까지 DELETING을 반환하고, 완료 후에는 404 PROJECT_NOT_FOUND다. 오류 응답이나 통신 단절을 이유로 새 Project 또는 Job을 자동 생성하지 않는다.

삭제 중에는 신규 분석·Job 생성·수동 재실행 및 원본 재사용을 409 PROJECT_DELETING으로 거부한다. 분석 접수는 비동기이며 삭제 중의 상태 조회·신규 접수와 결과 사용도 같은 오류로 거부한다. 개별 Job DELETE는 기존 종료 상태·HTTP 계약을 유지하되 원본 Project를 삭제하지 않는다. 정리 및 취소 규칙은 [상태 모델](state-model.md#project-보관과-삭제-65)을 따른다.


## TEST 단일 PUT 전송 허가 (#159 단계2 첫 구간)

기존 HTTP_DISK 업로드/완료 및 PULL은 그대로다. `s3-direct-test` profile과 `rendergrid.s3-put.test-enabled=true`를 모두 지정한 전용 TEST에서만 새 허가를 사용할 수 있다. 기본값은 비활성이며 S3 client/credential/network를 요구하지 않는다. 허가 API는 Multipart·결과 확정·Worker 전송/저널·reader/cleanup을 수행하지 않는다. 별도 검증 API의 범위와 현재 저장소 지원 제한은 아래를 따른다.

| 메서드·경로 | 의미 |
|---|---|
| POST `/api/v1/internal/attempts/{attemptId}/result-transfers` | 단일 PUT 전송을 생성하거나 동일 활성 전송을 재사용해 새 URL 발급 |
| POST `/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/put-url` | 동일 입력·저장소·활성 권한을 다시 검사해 해당 전송의 URL 재발급 |

공통 Bearer 인증을 유지한다. NORMAL에는 기존 `X-Worker-Id`, CANDIDATE에는 기존 `X-Recovery-Secret`이 필요하다. 이 인증은 기존 관리 Worker 신뢰 계약이며 새로운 Worker별 암호 자격을 추가한 것이 아니다.

본문은 `purpose`(NORMAL/CANDIDATE), `inputFingerprint`, `executionRound`, `fileFormat`(PNG/EXR), `fileSize`(양수), `sha256`(64자리 소문자 hex)다. 기존 후보 메타데이터 검증을 재사용한다. bucket/key/endpoint/URL 등 추가 필드는400으로 거부한다. key와 transfer UUID는 서버가 생성하고 bucket/endpoint는 서버 TEST 설정만 사용한다.

성공200 응답은 `transferId`, `mode=PUT`, `uploadUrl`, `requiredHeaders`, `expiresAt`이며 `Cache-Control: no-store`다. URL/서버 credential을 로그나 영속 응답 기록에 남기지 않는다. Worker는 서명된 checksum·Content-Type·Content-Length를 정확히 맞춰야 하며 Host/길이는 HTTP client의 실제 전송 값과 일치해야 한다. 응답은 외부 S3 쓰기 권한이므로 URL을 가진 주체는 만료까지 같은 허가를 사용할 수 있다. DELETE/관리/Complete URL은 발급하지 않는다.

NORMAL은 기존 활성 업로드 판정을 재사용하되 이미 완료된 Attempt의 새 S3 허가는 거부한다. CANDIDATE는 기존 check가 **UPLOAD일 때만** 허용한다. NORMAL/ACCEPTED/ALREADY_COMPLETED/CANCELLED/ROUND_CHANGED를 UPLOAD로 확대하지 않으며 기존 Lease·회차·fingerprint·복구 secret·실제 중단 조건을 완화하지 않는다. 기존 HTTP의 완료 중복 허용은 변경하지 않는다.

Project→Job Lock으로 첫 자격을 검사하고 TX 종료 뒤 S3 GetBucketVersioning으로 ENABLED를 확인한다. 두번째 짧은 TX에서 자격 재검사→동일 전송/입력 결합→로컬 presign→영속 저장→마지막 자격 검사 후 커밋하고 응답한다. 외부 저장소 I/O는 Job Lock TX 밖이다. versioning 상태를 확인하지 못하면 발급하지 않는다. DB 커밋 이후 응답 실패는 기존 전송을 보존해 동일 요청이 재사용할 수 있게 한다. 실제 JDBC 커밋 결과 불명확을 일반 성공으로 해석하지 않는다.

같은 Attempt·purpose·PUT에 하나의 ISSUED 전송이 있으면 회차/fingerprint/size/format/whole SHA와 저장소 대상 fingerprint를 모두 대조한다. 다른 입력·여러 기록·다른 storage/ID·HELD/VERIFIED는409 OUTPUT_CONFLICT이며 기존 근거를 바꾸지 않는다. 기존 허가 이력이 없는 과거 기초 기록을 임의 재발급하지 않는다. 취소/삭제/Lease 만료 후에는 재발급할 수 없다. **이미 발급한 URL을 취소 즉시 회수하는 기능은 없다.** late writer/불명확은 기존 HELD 소유권 보존을 따르며 URL 만료만으로 GC하지 않는다.

TEST 활성 설정은 endpoint/region/bucket/server access-key/secret-key와 `url-ttl`, `max-file-size`를 명시해야 한다. 수명은 SDK 기술 범위1초~7일 안이어야 하고 상한 크기는 양수다. 제품 운영 기본 TTL/part 크기/보관 정책을 정한 것이 아니다. 작은 검증에서만30초/1024바이트를 사용한다. 운영 S3 전환 승인이나 권한·버전 삭제 안전성 완료를 뜻하지 않는다.

새 오류는503 RESULT_TRANSFER_DISABLED(이중 TEST 조건 미충족),503 RESULT_TRANSFER_UNAVAILABLE(versioning/저장소 준비 확인 불가)다. 기존400 INVALID_REQUEST·413 UPLOAD_LIMIT_EXCEEDED·409 TASK_OWNERSHIP_INVALID/RESULT_INPUT_MISMATCH/OUTPUT_CONFLICT·PROJECT_DELETING 및 공통 내부 오류 계약을 유지한다. 응답 expiresAt은 이번 URL의 실제 수명이고, 영속 upload_authorized_until은 과거 발급 URL까지 포함한 최대 만료 상한이다. 짧은 재발급으로 이 상한을 줄이지 않는다. 최종 결과 검증·pin·Task 완료는 이 API의 책임이 아니며 저장소에 파일이 존재해도 RenderOutput을 만들지 않는다.

### 별도 단일 PUT 검증 API (TEST 전용 Draft)

POST `/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/verify`는 공통 Bearer 인증과 위 NORMAL/CANDIDATE 자격을 그대로 사용한다. 본문은 `{"versionId":"업로드 응답의 정확한 버전"}`만 허용한다. null·빈 값·문자열 `null`·추가 필드는400이다. bucket/key/endpoint 및 purpose는 입력받지 않고 영속 전송에서 읽는다. URL 재발급과 동일한 이중 TEST 조건이 필요하다.

Project→Job Lock 아래 첫 자격 검사 후 TX를 종료한다. 서버가 명시한 versionId로 ChecksumMode ENABLED HEAD를 TX 밖에서 호출한다. 두번째 짧은 TX에서 동일 권한·결합·상태를 다시 읽고 검증한다. 최신 버전 HEAD나 GET으로 대체하지 않는다. 응답 버전·크기·canonical Base64 SHA256이 모두 일치해야 한다. 타입이 `FULL_OBJECT`면 `STORAGE_CHECKSUM` 근거를 기록한다. 타입이 실제 null인 경우에만 서버의 단일 PUT 허가 이력(PUT mode, Multipart ID 없음, 대상 fingerprint/만료 이력, 기존 size/format/whole SHA 결합)을 확인해 `AUTHORIZED_SINGLE_PUT` 근거로 기록한다. 반환되지 않은 타입은 null 그대로 저장하며 FULL_OBJECT로 바꾸지 않는다. 빈 타입·문자열 null·알 수 없는 타입·COMPOSITE·허가 이력 없는 null은 거부한다. ETag·사용자 metadata는 대체 근거가 아니다. 이 상태는 전송 검증 기록일 뿐 Task 완료나 RenderOutput 생성이 아니다.

성공200/no-store 응답은 `transferId`, `state`, `versionId`, `reason`이다. 증거 누락/불일치는 ISSUED만 HELD로 보존하고 `HEAD_EVIDENCE_INVALID`를 반환한다. HEAD404·timeout 등은 최종 권한 재검사 후 HELD를 먼저 커밋하고503 RESULT_TRANSFER_UNAVAILABLE를 반환한다. 무자격/취소/만료/삭제 요청은 기존 오류로 거부하며 그 요청 때문에 행을 HELD로 바꾸지 않는다. HELD는 자동 재검증하지 않는다(`ALREADY_HELD`). 기존 VERIFIED는 정확히 같은 증거만 멱등 처리하고 다른 버전/증거는409로 거부한다. 저장소 장애도 VERIFIED 근거를 지우지 않는다.

SeaweedFS4.55 단일 PUT HEAD의 checksumType null을 위 허가 이력과 실제 저장소 검증 근거로 한정해 처리한다. 일반적인 타입 누락 허용이나 Multipart 지원이 아니다. 최초 HELD 실패 증거와 이후 호환성 검증은 [검증 보고서](verification/s3-put-verification-159.md)에서 구분한다.

### 서버 Multipart 제어 API (TEST 전용, 실제 통합 검증 미완료)

기존 `s3-direct-test` profile과 `rendergrid.s3-put.test-enabled=true`가 모두 필요하다. 기본값은 변경하지 않는다. 공통 Bearer와 기존 NORMAL Worker ID / CANDIDATE recovery secret을 사용한다. 새 장기 Worker 자격은 발급하지 않는다. 아래 제어 API는 전송 VERIFIED 기록까지 담당한다. NORMAL의 Worker 저널 및 최종 확정과 서버 CANDIDATE Multipart 채택은 뒤의 별도 절을 따른다. Worker의 채택 복구 조건은 아래 절을 따른다. 최초 실행의 Heartbeat 누락 실패는 [기존 기록](verification/s3-server-multipart-159.md)에 보존했다. 별도 승인된 [재검증](verification/s3-server-multipart-followup-159.md)에서 실제 NORMAL Create/3파트/Complete/exact HEAD/DB VERIFIED와 중복 무변경은 통과했다. 이 run은 취소·삭제 fixture에서 중단됐지만, 별도 승인된 [남은 gate](verification/s3-server-multipart-gates-159.md)에서 미완료 Abort·취소 확인 후 DELETE204·late receipt CAS를 실제 검증했다. 전체 장애 행렬이나 Worker 연결·운영 활성화를 뜻하지 않는다.

| 메서드와 경로 | 요청과 책임 |
|---|---|
| POST `/api/v1/internal/attempts/{attemptId}/result-transfers/multipart` | `metadata`는 기존 PUT 메타데이터. `parts`는 순서대로 `partNumber`, `size`, `sha256`를 전달한다. 서버가 transfer UUID/key 및 CreateMultipartUpload의 uploadId를 관리한다. |
| POST `.../multipart/{transferId}/part-urls` | 없거나 빈 본문. 현재 권한과 고정 계획을 다시 검사하고 checksum/길이/uploadId/partNumber에 결합된 UploadPart URL만 재발급한다. |
| POST `.../multipart/{transferId}/complete` | `parts`의 번호·크기·SHA·ETag ordered manifest. 서버만 ListParts/Complete/정확한 응답 version HEAD를 호출한다. |
| POST `.../multipart/{transferId}/abort` | 없거나 빈 본문. 진행권을 먼저 예약하고 서버가 미완료 uploadId에 AbortMultipartUpload한다. 확정 객체/버전 DELETE가 아니다. |

파트는1부터 연속, 최대10,000개이며 각 크기는1바이트~5GiB다. 마지막을 제외한 파트는 AWS 기술 제약인5MiB 이상이며 합계는 metadata.fileSize와 같아야 한다. 기존 `max-file-size`를 별도로 적용한다. 새로운 운영 part 크기나 보존 TTL을 정한 것이 아니다. arbitrary bucket/key/endpoint/uploadId 및 추가 입력 필드는400이다. 기존 URL TTL과 최대 만료 기록을 재사용한다. `200/no-store` 응답은 `transferId/state/operation/versionId/checksumType/checksumValue/parts`이며 각 part는 번호/크기/SHA/URL/requiredHeaders/expiresAt을 가진다. Complete/Abort 응답에는 URL이 없다. URL은 로그·DB에 저장하지 않는다.

Project→Job 잠금 안에서 기존 자격을 검사하고 CREATING/COMPLETING/ABORTING 진행권을 커밋한 뒤 외부 SDK를 호출한다. 응답 후 새 TX에서 동일 binding과 권한을 재검사한다. 이미 진행 중인 요청은409이며 Create 자동 재호출을 하지 않는다. 저장소 제어 SDK의 자동 재시도도 끈다. READY인 동일 계획은 동일 transfer/uploadId의 URL만 재발급한다. 완료된 동일 manifest 재요청은 현재 권한도 유효할 때만 영속 상태를 바꾸지 않는다. 취소·삭제·Lease 만료 후 권한을 되살리지 않는다.

ListParts는 bucket/key/uploadId와 파트 번호/크기/ETag를 대조하며 체크섬이 있으면 반드시 대조한다. 체크섬 null만으로 승인하지 않는다. 고정 plan의 서명된 part SHA, Complete 요청의 ordered part SHA 및 예상 COMPOSITE, Complete 응답의 명시 COMPOSITE와 정확한 versionId, 그 버전 HEAD의 동일 COMPOSITE·크기·version이 모두 필요하다. missing/404/timeout/불명은 HELD 또는 보존 실패가 딸린 오류이며 latest HEAD/GET으로 추측하지 않는다. whole SHA는 관리 Worker의 별도 주장이다. COMPOSITE로부터 whole SHA를 도출하지 않는다. 신규 서비스의 정상 연쇄는 실제 SeaweedFS4.55와 PG에서1건 통과했고 ListParts의 part checksum은 세 개 모두 null이었다. 부정 요청·저장소 실패 행렬은 대역 테스트와 구분한다.

외부 호출 뒤 권한 철회·DB 확정 실패는 HELD 보존을 시도하며 오류의 cause/suppressed를 유지한다. DB 자체 불능이면 보존 커밋도 보장할 수 없으므로 기존 진행권이 남을 수 있다. HELD/미완료 진행권은 자동 재개·GC하지 않는다. 도메인이 이미 삭제됐다면 기존 HELD snapshot의 동일 transfer/bucket/key/operation 안에 후속 관측만 append한다. 다른 관측으로 덮어쓰지 않는다. 객체 처분 권한은 추가하지 않는다. 오류는 기존400/413/409와503 `RESULT_TRANSFER_DISABLED`/`RESULT_TRANSFER_UNAVAILABLE`를 재사용한다. 서버 CANDIDATE Multipart adopt는 아래 후보 최종 채택 계약을 따른다. NORMAL finalize는 아래 별도 근거 검사를 통과해야 한다.

### S3 출력 위치 선행 기반 (#159 / V19)

V19 선행 단계 자체는 최종 확정 API를 추가하지 않았다. PUT 허가/검증 API는 계속 ResultTransfer만 기록하며 Task/Attempt/Job과 RenderOutput을 완료하지 않는다. 이후 별도 NORMAL 최종 확정 경로는 아래와 같이 연결한다.

S3 행이 있는 경우 기존 결과 목록 응답의 공개 필드는 그대로 유지한다. 선행 V19 단계의 일괄 읽기 거부는 아래 S3 Reader로 확장했다. bucket/key/version을 로컬 경로로 해석하거나 latest 버전을 추측하지 않는다. 기존 DISK 바이트/파일명/ZIP/preview 계약은 유지한다.

Job/Project 도메인 삭제는 기존 종료 상태와 실제 중단 확인을 유지한다. S3 locator·검증 근거·출력 소유자는 영속 HELD snapshot으로 인계하며 객체 삭제 완료를 뜻하지 않는다. S3 key를 디스크 삭제 목록에 넣지 않는다. 실제 S3 DELETE/GC와 Worker 자동 연결은 미구현이다. Reader와 CANDIDATE 채택 범위는 아래 별도 절을 따른다. 운영 기본 HTTP_DISK/PULL 및 S3 TEST 비활성 기본값은 그대로다. 선행 단계 범위는 [stage1 검증](verification/s3-output-foundation-159.md)을 따른다.

### S3 NORMAL 최종 확정 (#159)

POST `/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/finalize`는 공통 Bearer 인증과 `X-Worker-Id`가 필요하다. 본문은 없거나 `{}`만 허용한다. Worker가 version/size/sha/bucket/key를 지정할 수 없으며 추가 입력은400이다. 기존 S3 이중 TEST 조건이 필요하고 비활성은503 RESULT_TRANSFER_DISABLED다.

서버는 Project→Job 잠금 후 영속 전송과 현재 실행을 읽는다. NORMAL·VERIFIED·단일 PUT 허가, 설정 bucket/대상 fingerprint, 현재 Task/Attempt·Worker·실행 회차·입력 fingerprint, 중단 요청 없음과 Job/Project 비취소·비삭제를 검사한다. 기존 검증된 exact locator/size/format/whole SHA/proof/raw checksum을 사용하며 HEAD/GET/presign 등 외부 I/O를 추가하지 않는다. CANDIDATE/ISSUED/HELD/다른 결합은409다.

새 결과는 RUNNING Task와 현재 RUNNING Attempt·유효 Lease에서만 확정한다. RenderOutput 저장, 기존 Task.complete/Attempt.complete, Job 집계는 같은 TX이며 집계 후에도 Lease를 다시 검사한다. 실패하면 모두 롤백하고 기존 VERIFIED 전송/객체는 보존한다. 기존 Job 집계의 커밋 후 스케줄링 이벤트 경계를 재사용한다. 다른 Attempt 중단이나 후보 채택을 NORMAL에 추가하지 않는다.

성공200/no-store 응답은 기존 `{taskId,status:"COMPLETED"}`다. 완료된 동일 현재 Attempt는 Lease가 만료돼도 기존 출력의 transfer/locator/size/format/whole SHA/proof/raw checksum과 완료 상태가 모두 일치할 때만 같은 응답을 돌려준다. 이 경로는 새 출력·집계·시각 갱신을 하지 않는다. 다른 transfer/version, HELD 전송, 다른 회차·Worker, 취소/삭제 상태는 거부한다. 권한 오류는 기존409 TASK_OWNERSHIP_INVALID/RESULT_INPUT_MISMATCH/PROJECT_DELETING, 결합 오류는409 OUTPUT_CONFLICT를 사용한다.

이 API는 TEST 수동 호출 가능한 서버 기능이며 Worker TEST 단일 PUT 연결은 별도 opt-in이며 작은 NORMAL PNG 실제 E2E만 검증했다. 실제 재시작/CANDIDATE 복구 및 Multipart는 미검증이다. CANDIDATE는 아래 별도 채택 경로를 사용한다. S3 읽기는 아래 Reader의 별도 TEST 조건을 따르며 영속 삭제 인계는 그대로다. DISK-only audit/exporter를 S3 데이터에 그대로 적용하지 않아야 한다. 실제/대역/미검증 범위는 [NORMAL 검증 보고서](verification/s3-normal-finalizer-159.md)를 따른다.

### S3 CANDIDATE 최종 채택 (#159)

POST `/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/adopt`는 공통 Bearer와 기존 `X-Recovery-Secret`이 필요하다. Worker ID 헤더만으로 대체할 수 없다. 결과 필드는 본문으로 받지 않으며 추가 key/version/sha 등은400으로 거부한다. 기존 이중 TEST 조건이 필요하다.

Project→Job TX에서 서버에 기록된 CANDIDATE/VERIFIED 소유권·설정 대상·exact locator와 whole SHA/proof를 확인한다. PUT는 기존 단일 PUT 검증 근거를 사용한다. MULTIPART는 COMPLETED 상태와 고정 plan, ordered manifest, Complete receipt, 정확한 versionId, metadata 결합 및 SHA256/COMPOSITE 근거를 다시 검사한다. Output의 whole SHA는 관리 Worker의 주장이며 `verification_proof=TRUSTED_WORKER_MULTIPART`로 출처를 표시한다. 저장소 COMPOSITE에서 whole SHA를 도출하지 않는다. 이후 기존 ResultCandidateService의 secret, started/stopped, 회차/fingerprint, 취소 및 이미 성공한 결과 우선 판정을 재사용한다. 새 HEAD/GET/presign은 하지 않는다. 잘못된 자격/근거는 기존409 오류다. Project 삭제 중에는409 PROJECT_DELETING이며 임의로 복구하지 않는다.

Worker는 S3 TEST와 Multipart가 모두 활성화된 경우에만 검증된 CANDIDATE를 복구한다. 일반 후보 심사 전에 같은 전송의 /adopt를 빈 본문으로 호출한다. 응답 유실 시 같은 요청만 반복한다. 아래 네 가지 최종 처분만 정리 근거로 인정한다.

새 채택은 S3 RenderOutput 등록, 같은 회차의 다른 Attempt 중단 요청, 필요 시 source의 실행 권한 만료, Task.adoptResult와 Job 집계를 같은 TX에서 확정한다. 이전 Lease나 current Attempt 참조를 source로 되돌리지 않는다. 대체 실행의 stop_requested와 실제 stop_confirmed는 별개다. 실제 중단 보고 전에는 기존 슬롯/삭제 보호가 유지된다. DB 저장 실패는 출력·중단 요청·집계를 함께 롤백한다.

응답200/no-store의 `status`는 기존 후보 계약인 ACCEPTED/ALREADY_COMPLETED/CANCELLED/ROUND_CHANGED다. 동일 source의 ACCEPTED 재요청은 transfer/exact locator/format/size/whole SHA/proof/raw checksum까지 같아야 하며 시각과 근거를 갱신하지 않는다. 같은 source라도 다른 버전/transfer는409 OUTPUT_CONFLICT다. 다른 Attempt의 성공이 먼저면 ALREADY_COMPLETED이며 기존 출력을 덮지 않는다. HELD/ISSUED/NORMAL 전송은 이 경로에서 채택하지 않는다. 자세한 실제/fixture 검증과 제한은 [CANDIDATE 보고서](verification/s3-candidate-finalizer-159.md)를 따른다.

### Worker TEST 단일 PUT 자동 연결 (#159)

`WORKER_S3_DIRECT_TEST_ENABLED=true`일 때만 기존 stopped/check 뒤 NORMAL 또는 UPLOAD에 대응하는 S3 단일 PUT 경로를 사용한다. 기본 false이며 서버의 기존 이중 TEST 조건도 별도로 필요하다. Worker는 공통 PNG/EXR 구조 검사와 저장한 whole SHA 검증을 수행하고 서버 메타 API에만 내부 Bearer/목적별 Worker ID 또는 복구 secret을 보낸다. 외부 PUT에는 내부 인증이나 S3 장기 credential을 보내지 않는다. 서버가 반환한 checksum/Content-Type/Content-Length를 대조하고 본문은 파일 스트리밍이다.

허가 영수증→PUT_STARTED→PUT 응답의 정확한 version 영수증→verify 응답→finalize/adopt 순서다. PUT_STARTED인데 version이 없거나 서버가 HELD를 반환하면 원본/기록을 보존하고 기존 recovery 실패의 claim 차단을 사용한다. 임의 latest HEAD, 응답 없는 PUT의 자동 재전송, HELD 자동 해제는 없다. verify/finalize 응답 유실은 저장한 정확한 version과 기존 인증 처분으로 재개한다. 기존 HTTP 코드와 달리 S3 영수증이 있는 결과를 opt-out만으로 HTTP 업로드로 바꾸지 않는다.

최초 실제 FAIL은 보존했다. 이후 새 재현에서 fixture의 외부 에셋 참조를 확인해 테스트 입력만 수정했고 작은 NORMAL PNG1프레임의 실제 자동 제출/다운로드를 검증했다. 실제 재시작/CANDIDATE 복구나 운영 활성화 근거로 확대하지 않는다. 원래 FAIL과 새 실제/대역/미검증은 [후속 보고서](verification/s3-worker-single-put-159-diagnosis.md)를 따른다. Multipart/GC/버전 삭제/권한 공격은 수행하지 않는다.

### Worker Multipart TEST 전송과 NORMAL 최종 확정 (#159)

NORMAL Complete 응답 불명의 제한된 복구는 POST `.../result-transfers/multipart/{transferId}/status`를 사용한다. Bearer와 기존 Attempt 소유 `X-Worker-Id`가 필요하며 GET query 대신 본문에 `uploadId`, `workerUploadTargetFingerprint`, `plan`(기존 metadata/ordered parts), `manifest`(ordered part/size/SHA/ETag)를 보낸다. 응답200/no-store는 `binding`과 `verification`(기존 Multipart 응답, parts는 빈 배열)이다. 서버 저장소 대상 해시와 Worker 업로드 URL 대상 해시는 다른 값이며 각각 검사한다. 이번 status는 root endpoint만 지원하고 path prefix는409로 보류한다. 기존 업로드의 endpoint 지원 범위를 바꾸지 않는다.

이는 조회 의미의 POST다. 기존 Project→Job 잠금/현재 NORMAL RUNNING·Worker·유효 Lease·회차/fingerprint·취소/삭제/중단 권한을 재사용하고 VERIFIED/COMPLETED와 영속 plan/manifest/receipt/exact version/COMPOSITE가 일치할 때만 반환한다. DB 행 변경, S3 HEAD/GET/presign, 새 업로드나 Complete는 없다. 상태/결합/권한 거부는 기존409 등의 오류, 비활성은503 계약을 따른다. Worker는 해당 COMPLETE_STARTED 경계만1회 조회하며 오류·404·timeout·불명은 원본/HELD를 유지한다. 다음 finalizer는 별도 TX에서 권한을 다시 검사한다. [실제/대역/미검증 및 제한](verification/worker-multipart-status-recovery-159.md)을 따른다.

Worker의 별도 Multipart TEST flag와 필수 threshold/part 크기는 [README](../README.md)의 제출 설정을 따른다. 기존 S3 직접 전송 TEST도 함께 필요하다. 새 파일만 threshold로 선택하며, 기존 단일 PUT 영수증이 있으면 그 PUT을 계속한다. Multipart 영수증이 있는 파일은 threshold 변경으로 PUT에 돌아가지 않으며 opt-out 시에도 HTTP fallback하지 않는다. 두 방식의 기록이 동시에 있으면 자동 선택하지 않고 보존한다.

새 서버 API/DB 변경 없이 앞의 Multipart create/part-urls/complete를 호출한다. Worker가 형식과 whole SHA를 검사한 뒤 연속 offset/size/part SHA를 계산한다. 서버가 반환한 각 URL의 transferId, uploadId/partNumber, 같은 target, 크기/part SHA, 필수 서명 헤더와 만료를 대조한다. URL은 메모리에만 두고 로컬 기록에는 target의 fingerprint만 남긴다. 외부 PUT에 내부 Bearer/recovery secret/장기 S3 credential을 넣지 않는다. part body는 고정 파일 범위를 스트리밍하며 전체 파일이나 part 크기의 배열을 만들지 않는다. 응답 part SHA가 있으면 대조하고 ETag는 별도 식별값으로 기록한다.

한 라운드의 기존 요청 수/시간 예산은 stopped/check와 Create·URL 재발급·각 part PUT·Complete를 모두 포함한다. 기존5초 HTTP timeout과 정책 초기값은 바꾸지 않는다. 객체 재생성 대역에서 성공 ETag가 없는 part는 현재 권한으로 URL을 재발급받고 **같은 uploadId/part/size/SHA**만 다시 쓴다. 이미 성공한 ETag가 있는 part는 건너뛴다. 원본/계획이 달라지면 진행하지 않는다. 목적이 바뀐 기존 Multipart를 새 transfer로 자동 전환하지 않는다.

Complete 전에 별도 기록을 영속화한다. 응답 불명·필수 version/type/checksum 누락은 HELD로 보존하며 latest HEAD/GET·새 Create/Complete를 추측 호출하지 않는다. 정상 Complete의 VERIFIED/COMPLETED·exact version·명시 COMPOSITE가 예상값과 같으면 로컬 SERVER_VERIFIED로 기록한다. CANDIDATE는 검증 직후 위의 채택 계약에 따라 같은 전송의 `/adopt`를 호출한다. 채택 요청의 예산과 재시도 조건은 [상태 모델](state-model.md#candidate-multipart-채택과-복구-210)을 따른다.

NORMAL은 FINISH_STARTED를 원자 저장한 뒤 기존 `/result-transfers/{transferId}/finalize`를 호출한다. 서버는 NORMAL에 한해 영속 plan/manifest/Complete receipt와 검증 근거를 다시 검사하고 기존 Project→Job TX에서 확정한다. 외부 Storage 호출은 없다. Output의 `sha256`은 신뢰 Worker의 whole SHA이며 `verification_proof=TRUSTED_WORKER_MULTIPART`, 저장소 근거는 별도의 COMPOSITE다. COMPOSITE에서 whole SHA를 도출하지 않는다.

FINISH_STARTED 재진입은 일반 candidate/check보다 먼저 같은 finalize API의 인증된 완료 lookup을 사용한다. 같은 현재 Worker/Attempt/회차/fingerprint와 동일 transfer/version/proof의 기존 Output만 COMPLETED로 응답하고 행을 갱신하지 않는다. Output이 없다면 현재 RUNNING/유효 Lease 등 기존 완료 자격이 있어야 최초 확정할 수 있다. 다른 성공·취소·재할당은 성공으로 정리하지 않으며 영구 거부는 HELD, 전송 오류는 intent 보존이다. 성공 응답 뒤 FINAL_ACKNOWLEDGED를 저장한 다음 기존 저널 ACK 정리를 수행한다. 최신 version 추측·HTTP fallback은 없다. [실제 파일 fixture 검증과 한계](verification/s3-multipart-normal-finalizer-159.md)를 따른다.

### S3 확정 결과 Reader (#159)

`s3-direct-test` profile과 `rendergrid.s3-read.test-enabled=true`를 모두 지정할 때만 S3 원본 PNG/EXR 다운로드, PNG와 EXR 미리보기, DISK/S3 혼합 ZIP을 지원한다. 기본값은 false다. 기존 `rendergrid.s3-put`의 endpoint/region/bucket/서버 자격을 읽기에도 사용하며 해당 저장소의 fingerprint가 원본 전송 기록과 일치해야 한다. 읽기 활성에는 PUT TTL/크기 설정이 필요하지 않다. 업로드 활성 플래그를 false로 되돌려도 읽기만 true이면 기존 S3 결과를 조회할 수 있다. endpoint/자격을 제거하거나 target이 다르면503 `OUTPUT_STORAGE_UNAVAILABLE`다. Worker에 읽기 credential이나 URL을 반환하지 않는다.

기존 원본/ZIP/preview URL과 표시 파일명은 유지한다. 서버는 DB가 확정한 정확한 bucket/key/version으로 HEAD하고 응답 version/size를 확인한다. Job/결과 projection을 재조회한 뒤 GET을 지연해서 연다. GET 응답 version/size와 DB projection을 다시 확인하고 스트림을 전송한다. HEAD/GET은 DB TX 밖이다. 미사용 리소스는 GET을 열지 않고 Content-Length는 DB 크기를 사용한다. S3 Range 요청은416 `OUTPUT_RANGE_UNSUPPORTED`이며 Accept-Ranges는 none이다. DISK의 기존 Range 처리는 변경하지 않는다. S3 EXR 미리보기는 캐시 적중 시에도 확정 버전 HEAD를 확인한다. 캐시가 없거나 손상되면 해당 버전만 다운로드해 기존 Blender 변환 정책을 적용한다. 생성 한도 초과와 변환 실패는 503 `OUTPUT_PREVIEW_UNAVAILABLE`로 처리한다. 원본 다운로드에는 미리보기 전용 크기 제한을 적용하지 않는다.

ZIP은 모든 결과의 HEAD 및 목록 재조회를 마친 뒤 첫 GET을 열고 ZIP 바이트를 쓰기 시작한다. 첫 GET 실패 시 아직 응답이 commit되지 않았다면 응답을 reset해 기존 오류 처리기로 전달한다. 첫 전송 후 다른 항목의 GET/읽기가 실패하면 이미 나간200/ZIP 일부를 취소하거나 JSON 오류로 바꿀 수 없다. HEAD 성공이 이후 GET 성공이나 동시 삭제 부재를 보장하지 않는다. 전체 ZIP/결과 본문을 서버 heap에 적재하지 않으며 입력 스트림은 순서대로 닫는다. 읽는 동안 삭제가 뒤늦게 발생하면 요청이 끝까지 전송될 가능성은 남는다. 객체 재생성·상태 복원·자동 삭제는 수행하지 않는다.

검증과 남은 제한은 [Reader 검증](verification/s3-reader-159.md)을 따른다.
