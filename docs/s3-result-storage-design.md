# SeaweedFS 직접 업로드와 결과 확정 설계안 (#147)

상태: **설계 제안 / 사용자 결정 및 선행 호환성 검증 필요**. 기준 main `688ad95e1b6878fa1a7ed0750f75a3be1799ed4d` (#146). 이 문서만 추가하며 운영 코드·API·DB·설정·배포를 변경하지 않는다. 이슈 초안은 아래에만 작성하고 GitHub 이슈를 새로 생성하지 않는다.

## 1. 목표와 근거

Worker의 큰 결과 본문을 RenderGrid 업로드 HTTP로 중계하지 않고 SeaweedFS에 직접 보낸다. 서버는 허가, 검증, Task/Attempt 소유권과 DB 결과 확정을 담당한다. **서버가 본문을 중계하지 않는 것과 서버가 결과를 전혀 읽지 않는 것은 다른 목표다.** 처음에는 기존 PNG/EXR 형식 검증을 유지하므로 서버의 전체 GET 비용이 남을 수 있다.

[#145 실제 결과](verification/seaweedfs-s3-145-result.md)와 [증거](verification/seaweedfs-s3-145-result.json)는 SeaweedFS4.55 고정 digest의 로컬 단일 인스턴스에서 기본 PUT/HEAD/GET/DELETE, presigned PUT, Multipart part 재전송·complete/abort, 조건부 생성, BadDigest를 확인했다. PASS18개는 전체 S3 호환성이나 운영 통합의 보증이 아니다. 일반 PUT은 덮어썼고 Multipart ETag는 SHA256과 달랐다. abort/complete는 한 번 abort 승리를 관측했을 뿐이다.

**선행 미검증:** IAM prefix/서버 전용 final 권한, presigned Multipart UploadPart와 서명 조건, CopyObject 및 대상 조건부 생성, 버전 식별자, multipart 전체 checksum, 키/크기 강제, 기발급 URL의 취소, 재시작 내구성. 공식 Wiki의 지원 설명을4.55 실측으로 대체하지 않는다. [#139/#141 공유 디스크 자료](shared-result-storage-poc-design.md)는 책임 비교 참고이며 S3 구현으로 옮기지 않는다. #143/PR #144는 미병합 종료됐으므로 그 코드/결과를 현재 main의 기능 근거로 쓰지 않는다.

## 2. 현재 코드와 책임 매핑

경로는 저장소 기준이며 함수가 확인 기준이다. 아래 행은 **현재 동작**이고 S3 열은 **수정 제안**이다.

| 현재 위치·메서드 | 현재 계약 | S3 연결 시 변경 책임 |
|---|---|---|
| `worker/.../WorkerApiClient.java#uploadOutput,uploadCandidate` | `BodyPublishers.ofFile`로 HTTP 전송, 기존5초 요청 timeout | 직접 S3 전송 클라이언트 분리. RenderGrid 제어 API와 S3 timeout/재시도는 별도 설정 제안 |
| `worker/.../ResultJournal.java#ready,verify,recoverReady,write` | 로컬 PENDING에 format/size/SHA와 복구 식별자를 내구 기록 | 기존 원본 유지. S3 transferId/uploadId/part 번호·ETag·예상 SHA를 필요한 만큼 확장, 기존 저널 읽기 호환 |
| `worker/.../SubmissionRecovery.java#submit,recover` | stopped→check→NORMAL 또는 UPLOAD→최종 처분. 제한 요청 라운드. 확정 전 원본 보존, 삭제된 대상은 HELD | 정상/후보의 전송부만 바꿈. 전송 재시도와 렌더 재시도 구분 유지 |
| `server/.../output/service/OutputService.java#upload,complete,lockOwned` | 전송 전/후 TX, stage/validate는 전송 중 Job Lock 밖. complete는 Job Lock 안 inspect·DB 등록·집계·최종 Lease 재검사 | 대형 I/O를 Lock 밖으로 이동. 확정 TX에 이미 검증된 **변경 불가능한 객체 identity**만 전달 |
| `server/.../output/service/OutputStorage.java#stage,install,inspect` | InputStream→임시 파일 force→ATOMIC_MOVE, 기존이면 Files.mismatch. inspect 형식 재검증 | 로컬 구현 보존. S3에는 rename/로컬 Path 의미를 적용하지 않음. 객체 복사도 실제 저장소 I/O이며0바이트 rename이라고 하지 않음 |
| `server/.../output/service/ResultCandidateService.java#check,upload,adopt,decision,confirmStopped` | secret hash·fingerprint·round·started/stopped 검사. check는 예약 아님. 먼저 확정된 결과 우선, 채택과 대체 Attempt 중단 요청을 같은 TX로 커밋 | S3 검증 결과만으로 이 판정을 우회하지 않음. 기존 hash fallback의 로컬 파일 의존도 함께 변경 필요 |
| `server/.../output/entity/RenderOutput.java`, `db/migration/V1__create_core_schema.sql,V8__result_recovery.sql` | task당 UNIQUE 결과1개, 결과 생성 Attempt와 currentAttempt 구분, storage_path·format·size, adoption SHA | backend/object identity/SHA 제안. 기존 DISK 결과와 혼재 가능해야 함 |
| `server/.../output/service/OutputQueryService.java#list,get`, `output/controller/OutputQueryController.java#download,downloadZip,preview` | DB 확정 결과만 공개. Resource·ZIP 입력 스트림은 로컬 파일 | 확정 locator로 읽기. ZIP·개별 이름 규칙 유지. 공개/미확정 bucket listing을 조회 원천으로 사용하지 않음 |
| `server/.../output/service/OutputPreviewCacheService.java#snapshot,open`, `OutputPreviewService.java#create` | 원본 Path를 Blender에 전달, 캐시 파일 재검사 | S3 원본의 제한된 로컬 cache materialization 필요. preview 생성비용과 새 저장량 계측 |
| `server/.../job/service/JobDeletionService.java#deleteDatabase,cleanupFiles`, `job/repository/JobDeletionRepository.java#remember,lockFiles` | Project→Job Lock, 실제 중단 미확인 삭제 거부. DB 삭제와 영속 정리 목록 함께 기록, 파일 삭제 재시도 | 기존 목록에 객체 locator를 기록하도록 확장. S3 삭제 실패를 DB 성공으로 지우지 않음. 현재 cleanupFiles TX 안 외부 삭제는 S3 도입 시 분리해야 할 대상 |
| `server/.../project/service/ProjectService.java#uploadProject`, [#136 결과](verification/project-upload-compensation-136.md), [#133 분류](file-ownership-diagnostics.md) | DB 참조/커밋 결과 불명확 시 안전하지 않은 보상 삭제보다 보존 | 객체 확정·DB 커밋 불명확도 보존. DB 행이 없다는 이유만으로 삭제하지 않음 |

`worker/...`는 `worker/src/main/java/io/rendergrid/worker/`, `server/...`는 `server/src/main/java/io/rendergrid/server/`의 줄임이다. 기존 OutputService.complete/adopt를 그대로 호출하면 로컬 파일 검사와 Lock 내 I/O가 다시 발생한다. S3 adapter만 끼워 넣고 계약이 완성됐다고 주장하지 않는다.

## 3. 인증·키·불변성: 권고안과 대안

**권고안(승인 필요): 서버 발급 presigned 업로드, Worker에 장기 스토리지 키 미배포.** 서버가 인증된 Attempt에서 bucket/key를 계산하고 전용 전송 UUID를 부여한다. 요청 body의 임의 bucket/key/endpoint를 채택하지 않는다. 내부 worker token·workerId·복구 secret의 역할은 기존대로이며 S3 서명은 Task 권한을 대체하지 않는다.

| 대안 | 장점 | 제약·선택 판단 |
|---|---|---|
| Worker 제한 스토리지 자격증명 | SDK Multipart·복구 단순 | 키 유출·prefix 권한·회수 범위가 넓음. #145에서 IAM prefix 미검증. 기본 권고에서 제외하되 관리된 신뢰 환경 대안 |
| presigned PUT/part | 요청별 key/유효기간 제한, 장기 키 비배포 | URL 보유자가 만료까지 재사용 가능. 크기/헤더 강제와 MP 서명은 별도 spike 필요. 기본 권고 |
| Worker가 최종 key에 직접 PUT | 저장소 내 복사 감소 | 기발급 URL이 남아 DB 확정 뒤 덮어쓸 수 있음. **권고하지 않음** |
| Server 전용 final key로 게시 후 검증 | Worker에 final 쓰기 권한을 주지 않아 검증→DB 참조 TOCTOU 차단 가능 | 저장소 내 CopyObject/권한·조건부 생성 검증이 선행. 복사와 final 검증 비용 발생. 초기 안전 기본안으로 권고 |
| 객체 versionId/보존 잠금 사용 | 검증한 version을 고정 가능 |4.55 실측 없음, 운영 기능/비용 증가. 초기 필수로 가정하지 않음 |

키 제안: `incoming/{jobId}/{taskId}/{attemptId}/{transferUuid}`와 `final/{taskId}/{attemptId}/{publishUuid}`. 모든 구성은 서버 생성 식별자다. 사용자 출력 접두사는 표시 이름에만 적용하며 key에 경로를 받아 쓰지 않는다. Worker 서명은 incoming에만 발급한다. final의 쓰기/읽기/삭제는 서버 전용 권한으로 제한하고 Worker가 새 서명을 요청해도 final에는 발급하지 않는다. 관리자 권한 탈취까지 막는 영구 WORM은 이 설계의 보장 범위가 아니다.

**같은 전송 재시도:** transferId와 예상 size/SHA/format/round가 같을 때 기존 session 재조회, 불명확한 업로드는 HEAD/상태 확인 후 재개한다. MP는 uploadId와 part 번호를 재사용한다. 입력이나 SHA가 다르면409 충돌이며 다른 결과로 덮지 않는다. 새로운 전송 시도는 새 UUID로 구분한다. 한 Attempt의 복수 전송이 확정 경쟁해도 task UNIQUE와 최종 Job Lock으로 결과1개만 유지한다. URL 만료 후 재발급도 상태를 재검사하며 같은 final을 쓰게 하지 않는다.

S3 서명 TTL과 Lease는 서로 다른 권한이다. Lease/취소가 끝나도 이미 발급한 PUT가 남을 수 있다. TTL을 Lease와 같게 정하는 것만으로 요청 도중 회수를 보장하지 못한다. **DECISION NEEDED:** URL TTL/재발급·최대 객체 크기/동시 전송/요청 수 상한, 폐기 유예·허용 clock skew. 이번에는 수치를 확정하지 않는다.

## 4. 정상·후보 처리와 TX 경계 제안

핵심 순서: **짧은 허가 TX → Worker 직접 업로드 → Lock 밖 서버 전용 final 게시·검증 → 짧은 최종 재검사 TX**. 서버가 검증 중 Lease를 임의 연장하지 않는다. Worker는 기존 Heartbeat를 독립 실행한다. 데이터 전송이 끝났어도 최종 응답 전에는 로컬 결과/저널을 보존한다.

```mermaid
sequenceDiagram
    participant W as Worker
    participant R as RenderGrid
    participant D as PostgreSQL
    participant S as SeaweedFS
    W->>R: stopped / 기존 check + 업로드 허가 요청
    R->>D: 짧은 Job Lock, normal 또는 candidate 자격·round 재검사
    R-->>W: transferId / incoming 전용 서명 / 예상 metadata
    W->>S: PUT 또는 presigned UploadPart (로컬 원본 유지)
    W->>R: transferId 완료 통지
    R->>D: session 조회·필요성 확인 (짧은 TX)
    R->>S: Lock 밖 서버 전용 final 게시
    R->>S: final HEAD 및 필요 시 전체 GET/형식·SHA 검증
    R->>D: Job Lock 재확보, 권한·round·취소·기존 결과 재검사
    R->>D: RenderOutput + Task/Attempt/Job + 중단 요청 커밋
    R-->>W: 기존 ACCEPTED 등 최종 판정
    Note over W,S: 응답 불명확은 보존 후 상태 재조회, 자동 삭제 아님
```

final CopyObject는 서버 전용 새 key로 실행하고 **그 final 자체를 검증**한다. 검증 전에 incoming을 읽고 나중에 다른 bytes를 copy하는 순서로는 안전하지 않다. 검증된 final이 DB 커밋 전후 바뀌지 않는 권한·게시 불변식이 선행 spike에서 입증돼야 한다. copy 응답 불명확이면 같은 publish identity를 조회·재검증하며 임의 덮어쓰기/삭제하지 않는다. 조건부 CopyObject/버전 고정이 검증되지 않으면 운영 통합을 진행하지 않는다. 로컬 rename을 S3에 흉내 내지 않는다.

정상 확정은 현재 Attempt/worker 일치, RUNNING Task/Attempt, 실행 가능한 Job과 유효 Lease를 마지막 TX에서 검사한다. 중복 완료는 같은 확정 결과 identity/SHA이면 멱등 응답한다. 기존 다른 성공은 덮지 않는다. expired 후보는 기존 secret/fingerprint/round/started·physical stopped 검사와 새 결과 우선 규칙을 유지하며 old Lease를 복원하지 않는다. 후보가 먼저 확정되면 DB 등록·집계와 대체 Attempt의 `requestSupersededStop`를 함께 커밋한다. currentAttempt를 결과 생성 Attempt로 바꾸지 않는다. 현재 코드의 fencing은 Attempt ID/currentAttempt 참조와 실행 회차 검사로 이뤄지며, 이 설계에서 별도의 fencing 토큰을 새로 도입하지 않는다. 실제 중단 전 슬롯을 반환하지 않는다.

로컬 PNG/EXR 검증을 없애지 않는다. 첫 구현 권고는 final 전체 GET을 제한된 임시 cache에 materialize하고 기존 OutputValidator와 SHA를 실행한다. 이는 **서버 다운로드·디스크 비용이 남는 보수안**이며 업로드 중계 제거 이득을 보장하지 않는다. streaming SHA만으로 랜덤 접근 EXR 검증까지 완료됐다고 가정하지 않는다. HEAD length/checksum은 무결성 근거가 될 수 있지만 형식·올바른 씬의 렌더를 보장하지 않는다. 클라이언트가 보낸 hash/metadata는 인증된 주장이지 독립 검증 결과가 아니다. full GET 생략은 이후 별도 보장·측정 판단이다.

## 5. API·DB·저널·설정 변경 제안 (미구현)

기존 HTTP upload/complete/candidate 경로와 오류 계약은 유지한다. S3 실험 경로는 별도 TEST 설정에서만 켜는 순서를 권고한다. 다음 이름은 초안이다.

| 제안 인터페이스 | 책임 |
|---|---|
| `POST internal/attempts/{id}/result-transfers` | normal/복구 자격 검사 후 서버 계산 transferId/방식/expected metadata/서명 허가. 임의 key 입력 금지 |
| `GET .../result-transfers/{transferId}` | 인증 후 상태·동일 입력 확인, URL 원문을 로그/상태에 영속 노출하지 않음 |
| `POST .../{transferId}/parts` | MP part 번호·길이·필요 checksum 한정 서명 발급. URL 재발급도 권한 재검사 |
| `POST .../{transferId}/finish` | 작은 metadata 통지. 중복 동일 session은 재검증·멱등, 성공 처분은 기존 의미 유지 |
| `POST .../{transferId}/abort` | 해당 업로드 중단 요청. abort 성공만으로 Task 취소 완료/로컬 삭제 승인하지 않음 |

MP의 Create/Complete/Abort는 서버가 조정하고 Worker에는 part 업로드만 위임하는 방안을 권고한다. 기존5초 RenderGrid HTTP timeout 안에 긴 검증을 강제로 넣지 않는다. **DECISION NEEDED:** finish가 검증 작업을 접수해202와 상태 조회를 줄지, 제한 동기 처리할지. 초기16MiB smoke의 짧은 응답만으로 큰 파일을 동기 처리 가능하다고 정하지 않는다. 새로운 무한 대기/무한 retry는 도입하지 않는다.

DB 제안: `RenderOutput`에 DISK/S3 backend, S3 bucket/key와 검증한 identity(검증 후 안정적인 key, 지원 확인 시 versionId), size/format/sha256. 기존 storage_path는 DISK 행에 그대로 남긴다. scheme 문자열에 endpoint/secret을 섞지 않는다. task당 UNIQUE·생성 Attempt FK·adopted_at 유지. 기존 일반 완료 sha256=null의 fallback을 S3에서 로컬 Path로 호출하지 않도록 분리한다.

전송 허가를 새 메모리 map으로만 두면 서버 재시작/삭제/late writer 추적이 어렵다. **권고(승인 필요): Attempt와 연결한 최소 `result_transfer` 영속 행**에 transferId, expected identity, backend locator, uploadId, 발급 만료 상한, publish key·검증 상태를 저장한다. Task에 전송 상태를 추가하거나 범용 workflow 엔진을 만들지 않는다. 삭제 시 이 행의 정리 소유권은 기존 영속 cleanup 목록으로 넘겨야 한다. journal은 transferId/uploadId와 part ETag 목록만 확장하고 secret/서명 URL은 공개하지 않는다. 업로드이력 없이 RenderOutput만 확장하는 대안은 미확정 객체의 안전 분류가 어려워 권고에서 제외한다.

```mermaid
stateDiagram-v2
    [*] --> ISSUED: 허가 이력 영속화
    ISSUED --> VERIFIED: 서버 전용 final 게시와 검증
    VERIFIED --> CONFIRMED: Job Lock 재검사와 DB 커밋
    ISSUED --> HELD: 취소·불명확·중단
    VERIFIED --> HELD: 권한 변경·커밋 불명확
    HELD --> VERIFIED: 소유권 확인 후 재조회·재검증
    note right of HELD: 자동 삭제 상태가 아님
```

상태는 **전송 관리 제안**이지 Task/Attempt 상태 변경이 아니다. HELD에서 Task의 종료 판정을 무시하고 확정할 수 없으며 기존 candidate 규칙을 다시 적용한다.

설정 초안: 신규 업로드 선택 `DISK_HTTP|S3_DIRECT`, S3 endpoint/region/pathStyle/bucket/서버 자격증명 주입, presign TTL/part 크기/전송·검증 자원 한도. 비밀값은 서버 환경/비밀 저장소에만 두며 Worker에 관리자 키를 전달하지 않는다. HTTPS·원격 노출은 별도 배포 승인 대상이다. **현재 기본 DISK_HTTP/PULL은 그대로**이며 설정 전환은 신규 전송만 선택한다. 이미 저장된 결과의 backend는 행에 고정한다.

## 6. 실패·경합·정리 매트릭스

| 경계 | 남는 것·판정 | 복구/보존 계약 |
|---|---|---|
| part 전송 실패 | 로컬 PENDING, 일부 MP parts | 같은 uploadId/part 번호로 제한 재시도. 실제 전송 중 장애는 #145 미검증 |
| PUT/Complete 응답 유실 | S3 성공 여부 불명 | HEAD/MP 상태와 transferId 재조회. 전송을 새 렌더로 취급하지 않음 |
| notify 유실/서버 재시작 | incoming/final과 영속 session | 저널·서버 상태 대조 후 같은 finish. 메모리 토큰 복원에 의존하지 않음 |
| Worker 재시작 | 기존 원본·저널·S3부분 | 기존 ensureStopped/recoverReady 후 복구. MP 중단/미전송을 Blender 종료 증거로 쓰지 않음 |
| 업로드 중 Lease 만료 | S3 전송이 계속될 수 있음 | 정상확정 거부→기존 candidate 자격으로 재검사. 권한 부활 금지 |
| old/new 결과 경쟁 | 검증된 final이 여러 개 존재 가능 | Job Lock+task UNIQUE에서 먼저 확정된1개. 미채택 final은 보존/정리 소유권으로 분류 |
| 검증 중 취소/round 변경 | 검증 성공하더라도 부적격 | 최종 TX에서 CANCELLED/ROUND_CHANGED 등 기존 판정. 객체 존재를 완료로 간주하지 않음 |
| DB 커밋 실패/결과 불명확 | final 존재, DB 참조 여부 불명 | 보상 DELETE 금지. 동일 transfer 재조회·확정 결과 비교. #136 보존 원칙 유지 |
| Delete와 late writer | DB 삭제 후 PUT/MP가 늦게 끝날 수 있음 | 기존 physical stop 조건만으로 S3 네트워크 중단을 증명할 수 없음. URL 만료·진행요청/MP중단과 정리 소유권을 별도로 다뤄야 함 |
| S3 삭제 실패 | 영속 cleanup row 유지 | 동일 locator 재시도. 다른 key/prefix 전수 삭제 금지 |
| listing에만 보이는 객체 | active/crash/미확정 여부 불명 | #133 UNKNOWN 보존. 생성시간/DB행 부재만으로 삭제 금지 |

stopped는 렌더 프로세스 종료 증거다. S3 writer/MP 완료 요청 종료와 같지 않다. 앞으로 Worker가 전송을 멈추고 진행 HTTP 종료를 확인한 뒤 응답하는 계약이 필요해도, 발급된 URL 자체의 즉시 회수는 별개다. **DECISION NEEDED:** 기존 취소 확인 응답에 전송 종료를 묶을지, 전송 session과 정리를 별도 추적할지. 권고는 기존 렌더 stopped 의미를 바꾸지 않고 전송 수명을 별도 추적하는 것이다.

DB 삭제와 객체 삭제는 원자적이지 않다. 기존 cleanup 목록을 재사용하되 실제 S3 삭제는 긴 DB TX 밖에서 수행하고, 작업 전후 목록 소유권/세대를 짧게 재검사한다. 새 Claim을 가진 정리 작업만 목록 완료 처리할 수 있게 해야 한다. **DECISION NEEDED:** 정리 동시성·백오프·보관 기간·영구 삭제 승인. 이번에 TTL 기반 auto-delete/격리/일괄 정리를 확정하지 않는다. late writer가 끝났음을 증명하지 못하면 목록을 완료시키지 않고 보존한다.

## 7. 조회·롤백과 호환성

첫 통합 권고는 기존 사용자 URL/인증·#68 다운로드 이름·ZIP `job-{id}.zip`를 유지하고 서버가 backend별로 스트림을 여는 것이다. S3 개별 GET을 중계하므로 다운로드 I/O는 남는다. ZIP은 각 객체를 순차 stream, 미리보기는 bounded 로컬 cache를 쓴다. 캐시 key는 RenderOutput identity+검증 SHA에 묶고 cache가 결과 소유권 원천이 되지 않게 한다. DB 조회 TX 종료 뒤 S3 stream을 열며 열지 못하면 기존 성공 파일을 다른 bytes로 대체하지 않는다.

대안인 presigned GET은 서버 egress 감소 장점이 있지만 인증 후에도 TTL까지 URL 재사용·삭제 후 접근·Content-Disposition·오류/기존 Response 계약이 달라질 수 있다. **DECISION NEEDED:** 개별 다운로드에 별도 opt-in API를 둘지. ZIP/preview를 presigned GET 하나로 대체할 수는 없다.

S3 신규 업로드를 끈 뒤에도 이미 확정된 S3 결과의 조회·삭제·후보 중복 판정은 지원해야 한다. DB migration은 nullable 확장과 기존 DISK backfill로 시작하고 파일 이동은 하지 않는다. 진정한 롤백은 S3 reader/cleanup을 제거하는 구버전 바이너리로 돌아가는 것과 다르다. 구버전 복귀가 필요하면 S3 결과를 계속 제공할 호환 버전 또는 별도 복원 계획이 선행돼야 한다. Worker 이전 저널은 HTTP로, 새 transfer 정보는 지원 버전에서 재개하도록 호환 테스트한다.

## 8. 후속 개발 이슈 초안과 완료 조건

다음은 **제안만**이며 새 이슈를 발행하지 않는다. 제품 정책 승인이 필요한 항목은 선행 결정 후 시작한다.

| 순서 | 범위·완료 조건 | 의존·검증 |
|---|---|---|
| S1 호환성/권한 spike |4.55 고정, incoming/final 권한 분리·기발급URL overwrite·presigned MP·copy final 조건·checksum 의미·버전/크기 강제 검증. 실제 상태/코드와 미지원 기록 | 독립 작은 run, 운영 DB/Worker 없이. final 불변성 확보 불가면 통합 차단 |
| S2 최소 통합 | TEST 단일16MiB 결과, durable transfer·저널 확장·짧은 TX·검증 final locator·기존 complete/candidate불변식·다운로드 해시 | S1 및 승인된 API/DB/검증방식. DISK 회귀·서버 restart·같은 transfer 재요청 |
| S3 실패 검증 | notify 유실, part 실패, complete/abort, old/new·cancel/delete 경합, DB commit unknown, final 변경 시도, cleanup 실패 | 일회용 PG/Storage/루트·자기 프로세스만. 잘못된확정/덮어쓰기0을 해시·DB로 검증. 불명확은 보존 |
| S4 구조 A/B | HTTP_DISK 대 S3_DIRECT로 같은 유효 결과/CPU·메모리/유입/재시도조건 비교, 로컬과 원격 분리 | S2/S3 통과 후 별도 실행 승인·예산 확인. 정책/입력 유리하게 변경 금지 |

S2의 전체 GET+형식 검증/로컬 cache를 숨기면 안 된다. 큰검증 작업 수 제한, temporary cache 예산·실패 보존, 비동기 finish가 필요하면 S2 내부를 별도 검토 가능한 단계로 나눈다. 초기에 범용 Storage plugin 체계나 큐 서버를 새로 만들지 않는다.

### 측정 단계와 자원 예산 초안

16MiB 기능1개→작은 장애 검증→256MiB **총10프레임을 Worker2개가 분담**→512MiB **총20프레임을 Worker3개가 분담** 순서다. 마지막은60프레임이 아니다. 1GiB/100개·무제한 반복은 범위에 넣지 않는다. 아래는 미측정 **파일 논리량 추정**이며 이미지/SDK 설치·DB/WAL·임시 EXR 검사/preview·캐시·재전송 잔여를 별도로 예약해야 한다.

| 조건 | 입력 논리량 L | A의 로컬원본+서버결과(2L) | B의 원본+incoming+final+서버검증cache(4L) | A/B 동시 보존 보수치(6L) |
|---|---|---|---|---|
|16MiB×1 |16MiB |32MiB |64MiB |96MiB |
|256MiB×10 total |2.5GiB |5GiB |10GiB |15GiB |
|512MiB×20 total |10GiB |20GiB |40GiB |60GiB |

한 라운드에 전체 파일 재전송/미확정 세트 하나를 더 보존하면 최대+L을 가정하고, 블록 저장소의 쓰기 증폭/복제/CoW·MP parts 중복은 추가다. 삭제하지 않고 두 paired 라운드를 보존하면 위6L도 다시 누적된다. 따라서 **DECISION NEEDED:** 보존 라운드 수·동시 저장량/설치 별도 상한, 여유 안전분, RAM/CPU/실행시간/재전송 상한을 실제 기동 전에 승인한다. 여유가 없으면 원본을 지워 예산을 맞추지 않고 미실행으로 남긴다.

AB/BA 대응 순서로 같은 파일 크기/해시/format/압축 구조와 Worker·네트워크 제한을 고정한다. 초기 최소3쌍은 변동 확인용 제안이며 P95의 정밀 추정 표본이 아니다. 입력 생성과 warmup/JIT·파일캐시 효과를 기록하고 콜드/웜을 섞어 평균내지 않는다. 기존 #134는 작은 입력·동일 JVM HTTP/fixture 조건이라 큰 파일 A/B 대조군을 그대로 대신할 수 없다.

지표는 렌더 종료→DB 확정, 전송·게시copy·HEAD/GET/형식/SHA·최종TX 단계, 실제 전송량/재전송, Server/Storage/Worker 각각 CPU·RSS·디스크·네트워크, DB Lock 대기/유지, Heartbeat/claim/cancel 지연, Job Flow/P95/Makespan, 다운로드 해시다. 단일 PUT 대 MP 튜닝은 구조 A/B 이후 별도 비교한다. 같은 PC S3는 서버 프로세스 비용을 저장소 프로세스로 옮길 수 있으며 전체 자원 감소나 별도 호스트 효과를 자동으로 뜻하지 않는다.

## 9. 설계 검토 체크리스트

- [ ] presigned 방식·final 권한과 검증 객체 고정안을 사용자 승인하고 S1에서 입증
- [ ] transfer 영속성/API·finish 비동기 여부·MP 임계값/part 크기·TTL/동시성/최대크기 승인
- [ ] full GET 형식 검증 유지와 비용, SHA/HEAD 신뢰 수준 결정
- [ ] 취소/삭제·late writer·정리 지연/보존·롤백 reader 계약 승인
- [ ] 실제 실행 전 단계별 격리/자원/증거 보존/회수 범위 승인

이번 수행은 현재 코드와 기존 실험 자료를 읽은 설계다. 문서 링크·경로·diff만 정적으로 확인하며 컴파일/단위/DB/Storage/Blender/부하 실험은 실행하지 않는다. #147 OPEN 및 설계 Draft PR 유지, 자동 병합 없음.
