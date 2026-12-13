# SeaweedFS 직접 업로드와 결과 확정 설계안 (#147)

상태: **사용자 확정 정책에 따라 B+versionId를 우선 통합 연구 방향으로 선택 / B 운영 채택 BLOCKED**. #156은 기존 Draft #148의 문서와 PR 설명만 갱신한다. 기준 main은 `688ad95e1b6878fa1a7ed0750f75a3be1799ed4d` (#146)이다. #154/PR #155의 정상 Multipart 기능 관측을 반영하지만 해당 PR은 미병합이다. 제품 코드·API·DB·설정 변경이나 실제 실행은 이번 작업에 포함하지 않는다.

### 사용자 확정 정책 (#156)

1. 관리되는 Worker가 렌더 종료 후 PNG/EXR 형식과 whole-file SHA-256을 검사한다. **S3_DIRECT 확정에서 Server full GET/EXR 재검증을 생략한다.** 기존 서버 독립 검증을 Worker에 위임하는 신뢰 모델 변경이며, 악의적으로 변조된 Worker의 형식·전체 SHA 주장은 독립 보장하지 않는다.
2. Worker에 장기 S3 credential을 배포하지 않는다. Server가 key/transferId/uploadId와 Create/Complete/Abort를 관리하고, Worker에는 checksum/header에 묶인 presigned PUT/UploadPart만 발급한다. 정확한 응답 versionId 검증과 pin도 Server 책임이다.
3. **HTTP_DISK를 기본값으로 병행 유지한다.** 이후 별도 구현하는 TEST 플래그로 신규 전송만 S3_DIRECT를 선택한다. S3 신규 전송을 꺼도 기존 S3 결과의 version-specific reader/preview/cleanup과 기존 DISK 결과·저널·복구는 유지해야 한다. 이는 저장소 전송 선택이며 기존 배정 기본값 PULL을 바꾸지 않는다.

### 초기 보존·삭제의 최소 불변식 (#157 확정)

1. Worker의 장기 S3 credential은 없다. Server는 checksum/header/key/part/uploadId가 제한된 업로드 URL만 발급하며 DeleteObject/DeleteObjectVersion·관리 API의 URL은 발급하지 않는다.
2. 확정 결과는 정확한 bucket/key/versionId로만 참조하고 읽는다. Server가 versioning 지원·설정 상태를 확인하지 못하면 신규 S3 업로드를 비활성화한다. latest로 대체하지 않는다.
3. 살아 있는 RenderOutput이 참조하는 version은 삭제하지 않는다. 권한 있는 Job 삭제 등의 도메인 처리만 참조 해제와 영속 정리 대상을 기록한다. 삭제 전 DB 참조·정리 소유권을 다시 확인하고 특정 versionId만 삭제하며, 완료를 영속 기록해 재시도한다. prefix 일괄 삭제는 하지 않는다.
4. 업로드·DB commit·취소/재시작·소유권·late writer가 불명확하면 HELD로 보존한다. age/listing/DB 행 부재만으로 GC하지 않는다. 전송 종료와 남은 URL/진행 요청의 경합·버전 소유권/참조 해소를 증명하지 못하면 정리를 멈춘다.

이 네 계약은 초기 개발부터 적용한다. Object Lock/WORM·다중 역할 관리·자동 TTL 삭제·고급 보관 수치는 지금 확정하지 않는다. 앞선 권한·버전 삭제 검증은 플랫폼 BLOCKED/요청0 그대로이며 재시도·우회하지 않는다. 관리 credential 사고·실제 삭제/late writer·버전 보존 지속성은 미검증 gate로 남는다. #157이 별도 승인한 첫 구현은 **비활성 locator와 영속 transfer의 호환 기반**뿐이다. S3 업로드·서명·확정·정리 실행이나 운영 기본값 변경을 승인한 것이 아니다.

## 1. 목표와 근거

Worker의 큰 결과 본문을 RenderGrid 업로드 HTTP로 중계하지 않고 SeaweedFS에 직접 보낸다. 서버는 허가, 검증, Task/Attempt 소유권과 DB 결과 확정을 담당한다. **서버가 본문을 중계하지 않는 것과 서버가 결과를 전혀 읽지 않는 것은 다른 목표다.** S3_DIRECT 확정의 서버 full GET 생략은 위 사용자 확정 정책이다. 현재 제품 구현에서 서버 독립 검증이 이미 제거됐다는 뜻은 아니며, 다운로드·ZIP·preview의 서버 GET까지 없앤다는 뜻도 아니다.

[#145 실제 결과](verification/seaweedfs-s3-145-result.md)와 [증거](verification/seaweedfs-s3-145-result.json)는 SeaweedFS4.55 고정 digest의 로컬 단일 인스턴스에서 기본 PUT/HEAD/GET/DELETE, presigned PUT, Multipart part 재전송·complete/abort, 조건부 생성, BadDigest를 확인했다. PASS18개는 전체 S3 호환성이나 운영 통합의 보증이 아니다. 일반 PUT은 덮어썼고 Multipart ETag는 SHA256과 달랐다. abort/complete는 한 번 abort 승리를 관측했을 뿐이다.

추가 근거는 미병합 [#149/PR #150 보고서](https://github.com/taejeongH/render-grid/blob/32203473bc7f2cb8d09c01b0f9099f15aef86bce/docs/verification/seaweedfs-integrity-149.md)와 [#151/PR #152 보고서](https://github.com/taejeongH/render-grid/blob/40deb6a29c3750da1d0a447c7cc31ceab659df35/docs/verification/seaweedfs-version-pin-151.md)다. 추가로 미병합 [#154/PR #155 보고서](https://github.com/taejeongH/render-grid/blob/78e2ef1cf6a27aefadc1504b408754ae83212c9c/docs/verification/seaweedfs-multipart-154.md)와 [원시 증거](https://github.com/taejeongH/render-grid/blob/78e2ef1cf6a27aefadc1504b408754ae83212c9c/docs/verification/seaweedfs-multipart-154-evidence.json)를 대조했다. 이들 실험 코드가 현재 main이나 운영에 포함됐다는 뜻은 아니다.

| 근거 | 실제 관측 | 한계·현재 판정 |
|---|---|---|
| #149 단일 PUT/버전 | HEAD SHA 대조, 기존 PUT URL의 다른 bytes 재쓰기, 별도 versionId의 이전 HEAD/GET 유지 | versionless key는 보호 실패. version pin 부품은 확인 |
| #149 MP | signed part checksum/key/part/uploadId 경계 확인, 잘못된 part/composite400, HEAD는 COMPOSITE | COMPOSITE≠전체 SHA. SHA256/FULL_OBJECT 조합은4.55 실험에서400 InvalidRequest |
| #149 prefix/Copy | 정적 Write action에서 incoming 허용/final403, source IfMatch·기존 destination 조건412 | IAM 전체/버전 삭제 보호/동시 조건부 Copy 원자성은 보장하지 않음 |
| #151 단일 정상 흐름 | PUT 응답 versionId→명시 버전 HEAD/size/checksum→인메모리 pin. **새 정상 URL**의 새 버전 이후 원래 pin 유지 | 실제 DB 아님. 기존 URL 다른 bytes 재사용 검증이 아님 |
| #151 응답·경합 모델 | 응답 기록 유실은 HELD, 동일 전송 재요청의 첫 pin 유지. HEAD_V1→정상 V2→모의 확정 V1 | 실제 TCP 유실/자연 동시성/DB Lock 아님. 판단 GET0은 단일 PUT과 보류 경로이며 진단 GET3은 별도 |
| #151 strict MP | ListParts와 manifest 대조에서 HELD | 실제 불일치 필드 미수집. Complete/version pin은 NOT TESTED |
| #154 ListParts 진단 | 5MiB+1MiB의 번호·크기·ETag 일치, 두 SHA 필드는 null | 이 실행의 strict HELD 원인 확인. #151 미수집 필드를 사후 추측해 바꾸지 않음 |
| #154 Complete 무결성 | part SHA 누락400 InvalidRequest, 잘못된 part SHA·COMPOSITE 각각400 BadDigest, 정상200 | 구성한 SHA256/COMPOSITE 경로의 관측이며 모든 S3 요청의 일반 보장은 아님 |
| #154 정확한 버전 pin | Complete 응답 versionId=명시 version HEAD, size6,291,456·COMPOSITE 일치, 새 정상 허가로 새 버전 생성 후 원래 pin 유지 | 인메모리 확정 모델. 판단 GET0·사후 진단 GET2. 기존 URL 재사용/실제 DB/EXR/권한 검증 아님 |
| #151 버전 삭제·권한·관리 설정·GC | 플랫폼 안전 제약으로 BLOCKED, 요청0 |403 거부나 미지원 관측으로 바꾸지 않음. 해결 전 B 운영 채택 BLOCKED |

**미검증 결합:** 실제 DB/Lease/Candidate와 내구성, 버전 삭제/보존·버전관리 변경 보호, 기발급 URL 취소. #154의 기능 모델 성공은 이 운영 결합을 검증하지 않았다. 공식 Wiki의 지원 설명과 부품 실험을 운영 불변식의 보증으로 대체하지 않는다. [#139/#141 공유 디스크 자료](shared-result-storage-poc-design.md)는 참고이며 S3에 이식하지 않는다. #143/PR #144는 미병합 종료 자료다.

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

## 3. 인증·키·불변성: B/C/A 후보 비교

**확정 정책: 서버 발급 checksum-bound presigned 업로드, Worker에 장기 스토리지 키 미배포.** 서버가 인증된 Attempt에서 bucket/key를 계산하고 전용 전송 UUID를 부여한다. 요청 body의 임의 bucket/key/endpoint를 채택하지 않는다. 내부 worker token·workerId·복구 secret의 역할은 기존대로이며 S3 서명은 Task 권한을 대체하지 않는다.

| 대안 | 장점 | 제약·선택 판단 |
|---|---|---|
| Worker 제한 스토리지 자격증명 | SDK Multipart·복구 단순 | 사용자 정책으로 미선택. #149 정적 prefix 관측은 버전 삭제·관리 권한 보장이 아님 |
| presigned PUT/part | 요청별 key/유효기간·checksum 바인딩, 장기 키 비배포 | #149의 서명 경계 부품 확인. URL 수명·정상 재발급/중단·보존을 함께 검증해야 함 |
| B: 직접 업로드 후 정확한 versionId 고정 | 추가 Copy/full GET를 줄일 연구 가능성 | **우선 통합 연구 방향**. Worker 신뢰 위임은 확정, MP 기능 모델은 #154 관측. 버전 보존 권한·실제 DB 통합은 미충족이므로 운영 채택 BLOCKED |
| C: incoming→서버 전용 final Copy+HEAD | Worker와 final writer 분리 가능성 | **대안**. Copy·스토리지 I/O와 조건부 게시·source/final identity 검증 필요. MP Copy도 COMPOSITE를 유지했으며 전체 SHA를 새로 증명하지 않음 |
| A: C+서버 full GET/형식·SHA 검사 | 기존 서버 독립 검증을 유지하는 보수안 | **보수적 대안**. 전체 읽기/cache 비용이 남고 삭제 권한 구멍은 full GET만으로 해결되지 않음 |

#149의 같은 PC/tmpfs synthetic16MiB N3에서 total 중앙값은 B184ms/C1210ms/A344ms였지만 C의 Copy 시간이 크게 달랐고 원인은 미측정이었다. 이 값으로 C를 본질적으로 느리다고 기각하거나 B의 운영 성능 개선을 확정하지 않는다. 물리 복사/네트워크·Server/Storage CPU/RSS는 미측정이며 Copy 논리량과 실제 I/O를 구분한다.

키 제안: `incoming/{jobId}/{taskId}/{attemptId}/{transferUuid}`, C/A의 `final/{taskId}/{attemptId}/{publishUuid}`. 모두 서버 생성 식별자이며 사용자 접두사는 표시 이름에만 적용한다. **B는 incoming에 있는 특정 version을 최종 참조할 수 있으므로 prefix 이름만 보고 임시 객체로 정리하면 안 된다.** B의 identity는 bucket/key/versionId이며 key만으로 읽거나 삭제하지 않는다. C/A는 Worker 서명을 final에 발급하지 않는 권한 분리안이다. versionId는 version 삭제 방지나 관리자 WORM을 보장하지 않는다.

**같은 전송 재시도:** transferId와 expected size/format·checksum 계약·attempt/round/fingerprint가 같으면 기존 session을 조회한다. 같은 PUT 재요청도 새 version을 만들 수 있으므로 이미 확정한 pin은 바꾸지 않는다. 응답 versionId가 없으면 **latest HEAD로 추측하지 않고 HELD·삭제 보류**한다. 정상 재요청에서 얻은 정확한 응답 version을 다시 검증하는 복구는 후보이며 영속 저널/DB 결합은 미검증이다. MP는 uploadId/part 번호를 유지한다. 다른 결과·바인딩은 기존 오류 계약에 맞는 충돌로 거부하며 task UNIQUE와 최종 Job Lock에서 결과1개만 유지한다. URL 재발급은 권한을 재검사하고 새 version 생성이 기존 DB pin 교체를 뜻하지 않게 한다. 고정 버전의 삭제·관리 권한 보호는 별도 BLOCKED gate다.

S3 서명 TTL과 Lease는 서로 다른 권한이다. Lease/취소가 끝나도 이미 발급한 PUT가 남을 수 있다. TTL을 Lease와 같게 정하는 것만으로 요청 도중 회수를 보장하지 못한다. **DECISION NEEDED:** URL TTL/재발급·최대 객체 크기/동시 전송/요청 수 상한, 폐기 유예·허용 clock skew. 이번에는 수치를 확정하지 않는다.

## 4. 정상·후보 처리와 TX 경계 제안

B 연구 경로: **짧은 허가 TX → Worker 직접 업로드 → 응답의 정확한 versionId에 대한 Lock 밖 HEAD 검증 → 짧은 최종 재검사 TX**. C/A는 중간에 서버 전용 final 게시·검증을 넣는다. 실제 DB 확정은 아직 구현·검증하지 않았다. 서버가 Lease를 임의 연장하지 않으며 Worker Heartbeat는 독립 실행한다. 로컬 원본/저널은 기존 확정 처분 전 보존한다.

```mermaid
sequenceDiagram
    participant W as Worker
    participant R as RenderGrid
    participant D as PostgreSQL
    participant S as SeaweedFS
    W->>R: stopped / 기존 check + 업로드 허가 요청
    R->>D: 짧은 Job Lock, normal 또는 candidate 자격·round 재검사
    R-->>W: transferId / incoming 전용 서명 / 예상 metadata
    W->>S: 단일 presigned PUT (로컬 원본 유지)
    S-->>W: PUT 응답 versionId
    W->>R: transferId와 응답 versionId 완료 통지
    R->>D: session·expected metadata 확인 (짧은 TX)
    R->>S: 명시한 key/versionId의 HEAD checksum·size 검증
    R->>D: Job Lock 재확보, 권한·round·취소·기존 결과 재검사
    R->>D: RenderOutput + Task/Attempt/Job + 중단 요청 커밋
    R-->>W: 기존 ACCEPTED 등 최종 판정
    Note over W,S: 응답 versionId 불명확은 HELD, latest로 대체하거나 삭제하지 않음
```

B의 단일 PUT은 storage가 검증한 SHA/size와 명시 version을 대조하는 안이다. versionId 문자열만 신뢰하지 않고 서버가 계산한 key 및 발급 Transfer와 결합한다. #151의 GET0은 이 정상 단일 PUT의 인메모리 판단과 보류 경로에 한하며, 실제 DB·MP 확정·형식 검증 완료가 아니다.

### Multipart 검증 계약: #154 기능 관측과 남은 통합 범위

| 정보 | 제안 근거 | 미보장 범위 |
|---|---|---|
| Worker 전체 SHA·EXR 유효성 | 사용자 확정 정책에 따른 관리 Worker의 로컬 검사 주장 | 서버가 독립 검증한 값으로 표시하지 않음 |
| ordered manifest | partNumber/size/SHA/ETag/uploadId/total과 attempt/round/fingerprint·transferId 결합 | ETag는 내용 SHA가 아니며 metadata 문자열도 검증 증거가 아님 |
| part 바이트 무결성 | signed SHA UploadPart 요청·응답 및 storage 검증 | 요청 서명만으로 수신 성공/완료를 보장하지 않음 |
| Complete/HEAD | 서버가 각 part checksum과 composite를 대조하도록 요청, 정확한 Complete 응답 versionId의 HEAD(COMPOSITE/size) 고정 | COMPOSITE≠전체 파일 SHA. #154 기능 모델은 관측했지만 운영 DB 결합은 미구현 |

```mermaid
sequenceDiagram
    participant W as Worker
    participant R as RenderGrid
    participant S as SeaweedFS
    R->>S: CreateMultipartUpload (SHA256 COMPOSITE)
    R-->>W: uploadId와 기대 part checksum에 묶인 서명
    W->>S: 정상 UploadPart
    S-->>W: part checksum / ETag 응답
    W->>R: ordered manifest와 전송 바인딩
    R->>S: ListParts의 지원 필드(number/size/ETag) 대조
    R->>S: Complete (각 part checksum + composite 검증 요구)
    S-->>R: 정확한 완료 versionId
    R->>S: 해당 versionId의 HEAD(COMPOSITE/size)
    Note over R,S: 동등한 무결성 근거가 입증돼야 최종 DB 재검사로 진행
```

#151은 strict ListParts 비교에서 HELD였고 실제 불일치 필드를 남기지 못했다. #154는 자신의 실행에서 번호·크기·ETag 일치와 SHA 필드 null을 직접 기록했다. 공식4.55 [`listObjectParts`](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/filer_multipart.go#L1636-L1645)의 SHA 미설정 코드와 일치하지만 제품 bug/MP 불가로 단정하지 않는다. [`Complete`](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/filer_multipart.go#L590-L626) 소스와 함께, #154는 **UploadPart 응답 SHA + ListParts 지원 필드 + 서버 Complete의 잘못된 checksum 거부 + 정확한 version HEAD**를 실제 정상 작은 경로에서 확인했다. 지원하지 않는 SHA 필드 비교만 삭제해 PASS를 만든 것이 아니다.

#154의 정상 Complete는 version-specific HEAD와 size6,291,456 및 COMPOSITE가 일치해 모의 pin으로 진행했다. 단, presigned 요청의 SHA/header 바인딩은 도구 구성·서명 header 확인 범위이며 TCP 캡처가 아니다. whole-file SHA는 관리 Worker의 별도 주장이고 COMPOSITE와 대체 불가능하다. 판단 GET0과 진단 GET2를 구분한다. 실제 RenderGrid DB·PNG/EXR 검사·Lease/Candidate·보존 권한은 검증하지 않았다. 응답 versionId 누락·불일치와 불충분한 근거는 HELD로 보존하고 latest로 보완하지 않는다.

C/A는 검증한 source version 또는 source 조건으로 서버 전용 새 final에 Copy하고 **실제로 참조할 final identity**를 검증해야 한다. source IfMatch는 대상 no-replace와 다른 조건이다. #149의 부품 관측은 동시 게시 원자성/버전 삭제 보호/Copy의 checksum 재계산을 입증하지 않았다. copy 응답 불명확은 보존하며 임의 덮어쓰기/삭제하지 않는다. 로컬 rename 의미를 S3에 적용하지 않는다.

정상 확정은 현재 Attempt/worker 일치, RUNNING Task/Attempt, 실행 가능한 Job과 유효 Lease를 마지막 TX에서 검사한다. 중복 완료는 같은 확정 결과 identity/SHA이면 멱등 응답한다. 기존 다른 성공은 덮지 않는다. expired 후보는 기존 secret/fingerprint/round/started·physical stopped 검사와 새 결과 우선 규칙을 유지하며 old Lease를 복원하지 않는다. 후보가 먼저 확정되면 DB 등록·집계와 대체 Attempt의 `requestSupersededStop`를 함께 커밋한다. currentAttempt를 결과 생성 Attempt로 바꾸지 않는다. 현재 코드의 fencing은 Attempt ID/currentAttempt 참조와 실행 회차 검사로 이뤄지며, 이 설계에서 별도의 fencing 토큰을 새로 도입하지 않는다. 실제 중단 전 슬롯을 반환하지 않는다.

현재 HTTP_DISK의 서버 PNG/EXR 검증은 유지한다. S3_DIRECT는 사용자 확정 정책에 따라 관리 Worker에 형식/whole SHA 검사를 위임한다. 이는 **독립 검증을 줄이는 신뢰 모델 변경**이며 보안 완성을 뜻하지 않는다. A는 참조할 final을 full GET하여 기존 OutputValidator/전체 SHA를 검증하는 보수안이며 서버 다운로드·임시 cache 비용이 남는다. streaming SHA만으로 랜덤 접근 EXR 검증까지 끝났다고 가정하지 않는다. HEAD checksum은 형식·올바른 씬을 보장하지 않으며 user metadata/ETag/COMPOSITE/전체 SHA를 같은 증거로 취급하지 않는다. #149의 synthetic 비용 표본은 이 계약 선택을 대신하지 않는다.

## 5. API·DB·저널·설정 변경 제안 (미구현)

기존 HTTP upload/complete/candidate 경로와 오류 계약은 유지한다. S3 신규 전송은 사용자 확정 정책에 따라 별도 TEST 플래그에서만 켠다. 다음 이름은 초안이다.

| 제안 인터페이스 | 책임 |
|---|---|
| `POST internal/attempts/{id}/result-transfers` | normal/복구 자격 검사 후 서버 계산 transferId/방식/expected metadata/서명 허가. 임의 key 입력 금지 |
| `GET .../result-transfers/{transferId}` | 인증 후 상태·동일 입력 확인, URL 원문을 로그/상태에 영속 노출하지 않음 |
| `POST .../{transferId}/parts` | MP part 번호·길이·필요 checksum 한정 서명 발급. URL 재발급도 권한 재검사 |
| `POST .../{transferId}/finish` | PUT 응답 versionId 또는 서버 Complete의 versionId로 pin. MP manifest·checksum 종류를 결합하고 중복은 첫 확정 identity 유지. latest 추측 금지 |
| `POST .../{transferId}/abort` | 해당 업로드 중단 요청. abort 성공만으로 Task 취소 완료/로컬 삭제 승인하지 않음 |

MP의 Create/Complete/Abort는 서버가 조정하고 Worker에는 서명된 part 업로드만 위임한다(확정 정책). 기존5초 RenderGrid HTTP timeout 안에 긴 검증을 강제로 넣지 않는다. **DECISION NEEDED:** finish가 검증 작업을 접수해202와 상태 조회를 줄지, 제한 동기 처리할지. 초기16MiB smoke의 짧은 응답만으로 큰 파일을 동기 처리 가능하다고 정하지 않는다. 새로운 무한 대기/무한 retry는 도입하지 않는다.

DB 제안: `RenderOutput`에 DISK/S3 backend, bucket/key/**versionId**, size/format, verified checksum의 algorithm/type/value, Worker claimed whole SHA를 구분한다. 기존 sha256 필드에 MP composite나 미검증 whole SHA를 넣어 뜻을 바꾸지 않는다. 기존 storage_path는 DISK 행에 그대로 남기고 endpoint/secret을 섞지 않는다. task당 UNIQUE·결과 생성 Attempt FK·adopted_at 유지. 기존 sha256=null 로컬 fallback과 S3 후보 중복 판정은 별도 처리 제안이며 #93의 정상 권한을 완화하지 않는다.

전송 허가를 메모리 map만으로 두면 재시작/late writer 추적이 어렵다. **권고(승인 필요): 최소 `result_transfer` 영속 이력**에 transferId/attempt/round/fingerprint, key, expected size와 checksum 계약, uploadId·ordered manifest/part 응답, 발급 만료 상한, 정확한 응답 versionId·pin·검증 상태를 저장한다. ResultJournal에도 복구에 필요한 동일 식별자/manifest를 기록하되 RecoveryCredential의 secret/fingerprint/round 계약과 구분한다. 서명 URL/비밀값은 로그에 남기지 않는다. 새 Task 상태나 범용 workflow는 만들지 않으며 삭제 시 소유권을 기존 영속 cleanup으로 넘긴다. #151의 인메모리 map은 이 내구성을 검증한 것이 아니다.

```mermaid
stateDiagram-v2
    [*] --> ISSUED: 허가 이력 영속화
    ISSUED --> VERIFIED: 정확한 key/version/checksum 근거 검증
    VERIFIED --> CONFIRMED: Job Lock 재검사와 DB 커밋
    ISSUED --> HELD: 취소·불명확·중단
    VERIFIED --> HELD: 권한 변경·커밋 불명확
    HELD --> VERIFIED: 소유권 확인 후 재조회·재검증
    note right of HELD: 자동 삭제 상태가 아님
```

상태는 **전송 관리 제안**이지 Task/Attempt 상태 변경이 아니다. HELD에서 Task의 종료 판정을 무시하고 확정할 수 없으며 기존 candidate 규칙을 다시 적용한다.

설정 초안: 신규 업로드 선택 `HTTP_DISK|S3_DIRECT`, S3 endpoint/region/pathStyle/bucket/서버 자격증명 주입, presign TTL/part 크기/전송·검증 자원 한도. 비밀값은 서버 환경/비밀 저장소에만 두며 Worker에 관리자 키를 전달하지 않는다. HTTPS·원격 노출은 별도 배포 승인 대상이다. **현재 HTTP 디스크/PULL 동작은 그대로**이며 HTTP_DISK/S3_DIRECT는 아직 없는 설정 제안이다. 전환은 신규 전송만 선택하고 이미 저장된 결과 backend는 행에 고정한다.

## 6. 실패·경합·정리 매트릭스

| 경계 | 남는 것·판정 | 복구/보존 계약 |
|---|---|---|
| part 전송 실패 | 로컬 PENDING, 일부 MP parts | 같은 uploadId/part 번호로 제한 재시도. 실제 전송 중 장애는 #145 미검증 |
| PUT/Complete 응답 유실 | S3 성공/versionId 불명 | latest로 확정 추측 금지. HELD·보존 후 transfer별 정상 복구. 전송 재시도와 렌더 재시도 구분 |
| notify 유실/서버 재시작 | incoming/final과 영속 session | 저널·서버 상태 대조 후 같은 finish. 메모리 토큰 복원에 의존하지 않음 |
| Worker 재시작 | 기존 원본·저널·S3부분 | 기존 ensureStopped/recoverReady 후 복구. MP 중단/미전송을 Blender 종료 증거로 쓰지 않음 |
| 업로드 중 Lease 만료 | S3 전송이 계속될 수 있음 | 정상확정 거부→기존 candidate 자격으로 재검사. 권한 부활 금지 |
| old/new 결과 경쟁 | 검증된 key/version이 여러 개 존재 가능 | Job Lock+task UNIQUE에서 먼저 확정된1개. 미채택 버전은 보존/정리 소유권으로 분류 |
| 검증 중 취소/round 변경 | 검증 성공하더라도 부적격 | 최종 TX에서 CANCELLED/ROUND_CHANGED 등 기존 판정. 객체 존재를 완료로 간주하지 않음 |
| DB 커밋 실패/결과 불명확 | 객체 버전 존재, DB 참조 불명 | 보상 DELETE 금지. 동일 transfer의 정확한 identity 재조회·확정 결과 비교. #136 보존 원칙 유지 |
| Delete와 late writer | DB 삭제 후 PUT/MP가 늦게 끝날 수 있음 | 기존 physical stop 조건만으로 S3 네트워크 중단을 증명할 수 없음. URL 만료·진행요청/MP중단과 정리 소유권을 별도로 다뤄야 함 |
| S3 삭제 실패 | 영속 cleanup row 유지 | 동일 locator 재시도. 다른 key/prefix 전수 삭제 금지 |
| listing에만 보이는 객체 | active/crash/미확정 여부 불명 | #133 UNKNOWN 보존. 생성시간/DB행 부재만으로 삭제 금지 |
| 버전 삭제·관리 설정·GC | pin이 있어도 바이트 보존이 깨질 수 있음 | 필수 권한 검증 BLOCKED, 요청0. 정책/플랫폼 승인 전 우회 검증 금지·B 운영 채택 보류 |

간결한 순서: **normal**은 허가→업로드→응답 version 검증→Job Lock 재검사→DB 확정, **expired candidate**는 기존 check/secret·round·stopped→버전 근거 검증→adopt와 대체 실행 중단 요청 커밋이다. **다른 Attempt 경쟁**은 미확정 버전이 먼저 도착해도 기존 성공을 덮지 않는다. **cancel/delete**는 최종 Job Lock에서 확정과 직렬화하고, 객체 정리는 승인된 영속 목록으로 분리한다. **응답/commit 불명확**은 HELD로 보존한다. 이 순서는 제안이며 실제 DB/S3 결합은 미검증이다.

stopped는 렌더 프로세스 종료 증거다. S3 writer/MP 완료 요청 종료와 같지 않다. 앞으로 Worker가 전송을 멈추고 진행 HTTP 종료를 확인한 뒤 응답하는 계약이 필요해도, 발급된 URL 자체의 즉시 회수는 별개다. **DECISION NEEDED:** 기존 취소 확인 응답에 전송 종료를 묶을지, 전송 session과 정리를 별도 추적할지. 권고는 기존 렌더 stopped 의미를 바꾸지 않고 전송 수명을 별도 추적하는 것이다.

DB 삭제와 객체 삭제는 원자적이지 않다. 기존 cleanup 목록을 재사용하되 실제 S3 삭제는 긴 DB TX 밖에서 수행하고, 작업 전후 목록 소유권/세대를 짧게 재검사한다. 새 Claim을 가진 정리 작업만 목록 완료 처리할 수 있게 해야 한다. **DECISION NEEDED:** 정리 동시성·백오프·보관 기간·영구 삭제 승인. 이번에 TTL 기반 auto-delete/격리/일괄 정리를 확정하지 않는다. late writer가 끝났음을 증명하지 못하면 목록을 완료시키지 않고 보존한다.

## 7. 조회·롤백과 호환성

첫 통합 권고는 기존 사용자 URL/인증·#68 이름·ZIP `job-{id}.zip`를 유지하고 backend별 stream을 여는 것이다. S3는 **DB에 확정한 key/versionId**로만 읽으며 latest로 대체하지 않는다. 개별 GET/ZIP의 서버 I/O는 남고 미리보기는 bounded 로컬 cache를 쓴다. cache key는 version identity/checksum에 묶고 소유권 원천이 되지 않게 한다. DB 조회 TX 종료 뒤 읽으며 버전이 없으면 오류로 처리하고 다른 bytes로 바꾸지 않는다.

대안인 presigned GET은 서버 egress 감소 장점이 있지만 인증 후에도 TTL까지 URL 재사용·삭제 후 접근·Content-Disposition·오류/기존 Response 계약이 달라질 수 있다. **DECISION NEEDED:** 개별 다운로드에 별도 opt-in API를 둘지. ZIP/preview를 presigned GET 하나로 대체할 수는 없다.

S3 신규 업로드를 꺼도 기존 S3 결과의 version-specific 조회·삭제·후보 중복 판정을 지원해야 한다. key-only DeleteObject의 marker와 version-specific 삭제/버전 보관·GC는 다르며 후자는 권한 검증 BLOCKED 상태다. DISK/S3 혼재 migration은 nullable 확장과 기존 DISK backfill로 시작하고 파일을 옮기지 않는다. 롤백은 S3 reader/cleanup을 제거한 구버전 복귀가 아니며 기존 S3 pin을 계속 제공할 호환 버전/복원 계획이 필요하다. 구형 HTTP 저널과 새 S3 저널의 복구 호환성을 검증해야 한다.

## 8. 단계별 구현 계획과 수용 기준

이번에는 구현하거나 새 이슈를 발행하지 않는다. [#154](https://github.com/taejeongH/render-grid/issues/154)/PR #155의 작은 기능 검증은 이미 수행됐으며 반복 실행하지 않는다. 다음 순서는 **계획**이고 Phase 1 이후 구현·실행은 별도 승인이 필요하다.

| 단계 | 범위·완료 조건 | 차단 조건·승인 경계 |
|---|---|---|
| Phase 0 권한·보존 gate | 관리자 credential 보관, versioning/버전 보존, 제한된 URL 범위·만료/재사용, 서버 version-specific 삭제와 DB 소유권·미확정 보존을 검토. 합법적으로 허용되는 검증 방법과 근거 정리 | 플랫폼 차단 권한·DeleteObjectVersion·관리 설정 요청은 BLOCKED/요청0 유지, 우회 금지. 불충족이면 운영 기본값 전환 불가. 관리자 credential 보호만으로 영속성 보장 주장 금지 |
| Phase 1 TEST 작은 vertical slice | 작은 유효 결과1개부터 durable transfer·backend locator→허가/presign→Server Complete·정확 version HEAD→짧은 Job Lock 재검사/Task당 RenderOutput UNIQUE→Worker Journal→DISK/S3 조회·ZIP·preview·영속 cleanup 연결 | 최소 보존 계약은 #157에서 확정. #157의 locator/transfer 기반만 별도 승인됐으며 실제 전송 연결은 추가 승인 필요. 기존 HTTP_DISK 기본·PULL·레거시 행/저널 유지. 정상+candidate 최소 경로가 통과해도 운영 채택으로 확대하지 않음 |
| Phase 2 장애·경합 | 응답/notify 유실, Worker·서버 재시작, MP part/Complete/Abort, Lease·candidate·round·cancel/delete·late writer, commit unknown·cleanup 재시도 | 일회용 자원·자기 프로세스와 별도 실행 승인. 기존 성공 불변·Task당 결과1개·잘못된 확정0·불명확 보존을 DB/해시로 확인. 플랫폼 차단 항목은 계속 BLOCKED |
| Phase 3 HTTP 대 S3 AB/BA | 동일 결과/자원/유입으로 전송 종료→DB 확정과 전체 자원·재전송/단계 지연 비교. 작은 기능·장애 확인 뒤256MiB 총10프레임/2 Worker,512MiB 총20프레임/3 Worker 단계 검토 | 기능 안전성과 보존 gate 충족 후 별도 예산·실행 승인. 로컬과 원격 결과 분리. 미래 측정 제안이며 이번 실행 없음 |

Phase 1의 작은 구현 순서는 (1) 최소 전송 영속 이력·DISK/S3 locator와 기존 데이터 읽기 호환, (2) 기존 normal/candidate 인증·transfer 바인딩과 서명 발급, (3) Server 소유 MP 완료·version HEAD 및 최종 짧은 TX, (4) Worker 로컬 검사·저널·제한 재시도, (5) 사용자 조회·ZIP·preview와 영속 정리/롤백 연결이다. 데이터 모델 변경만 끝내고 S3 전송을 먼저 노출하지 않는다. 범용 큐/플러그인이나 별도 Task 상태는 만들지 않는다.

수용 기준은 다음과 같다. 체크되지 않은 항목은 제품 구현/검증이 남아 있다는 뜻이다.

- [ ] Worker 형식/whole SHA 주장과 storage-verified algorithm/type/value를 분리 저장하고 metadata/ETag로 대체하지 않는다.
- [ ] 허가·재발급·finish가 attempt/round/fingerprint/transfer/uploadId/ordered manifest에 결합된다. Worker 장기 credential과 임의 key 입력이 없다.
- [ ] 정확한 응답 versionId가 없으면 HELD이며 latest HEAD 추측·보상 삭제·기존 pin 변경이 없다.
- [ ] S3 I/O는 긴 Job Lock 밖, 확정 직전 기존 Lease/취소/후보 자격을 재검사하고 UNIQUE로 중복 결과를 막는다.
- [ ] commit 결과 불명확과 응답 유실/재시작에도 원본·저널·미확정 버전을 보존하고 같은 transfer 상태를 재확인한다.
- [ ] 기존 #93 secret/round/physical stopped·새 성공 우선·슬롯 반환 규칙이 유지된다. MP abort는 physical stop 증거가 아니다.
- [ ] DISK/S3 혼재 개별/ZIP/preview와 다운로드 해시, 신규 S3 비활성화 후 기존 pin 읽기·정리까지 회귀 확인한다.
- [ ] cleanup은 영속 locator와 DB 소유권 재검사에 따르며 UNKNOWN·진행 요청·late writer가 불명확하면 보존한다. 자동 TTL 삭제를 도입하지 않는다.
- [ ] 권한/버전 삭제 보존 gate가 미충족이면 운영 기본값을 바꾸지 않고, 검증 불가 항목을 PASS로 표시하지 않는다.

### 측정 단계와 자원 예산 초안

16MiB 기능1개→작은 장애 검증→256MiB **총10프레임을 Worker2개가 분담**→512MiB **총20프레임을 Worker3개가 분담** 순서다. 마지막은60프레임이 아니다. 1GiB/100개·무제한 반복은 범위에 넣지 않는다. 아래는 미측정 **파일 논리량 추정**이며 이미지/SDK 설치·DB/WAL·임시 EXR 검사/preview·캐시·재전송 잔여를 별도로 예약해야 한다.

| 조건 | 입력 논리량 L | 기존 HTTP(원본+서버,2L) | B(원본+고정버전,2L) | C(원본+incoming+final,3L) | A(C+검증cache,4L) |
|---|---|---|---|---|---|
|16MiB×1 |16MiB |32MiB |32MiB |48MiB |64MiB |
|256MiB×10 total |2.5GiB |5GiB |5GiB |7.5GiB |10GiB |
|512MiB×20 total |10GiB |20GiB |20GiB |30GiB |40GiB |

기존 HTTP 대 S3의 동시 보존은 B4L/C5L/A6L이며 B/C/A를 HTTP baseline과 혼동하지 않는다. 전체 재전송으로 새 버전/미확정 세트를 보존하면 매회+L 이상, 여러 대응 라운드를 보존하면 그만큼 누적한다. 물리 copy/복제/CoW·MP parts/preview/DB/WAL은 별도다. **DECISION NEEDED:** 보존량/설치·RAM·CPU·시간·재전송 상한을 실행 전에 승인한다. 데이터 삭제로 예산을 맞추지 않으며 이번 문서가 대용량 실행을 승인하지 않는다.

AB/BA 대응 순서로 같은 파일 크기/해시/format/압축 구조와 Worker·네트워크 제한을 고정한다. 초기 최소3쌍은 변동 확인용 제안이며 P95의 정밀 추정 표본이 아니다. 입력 생성과 warmup/JIT·파일캐시 효과를 기록하고 콜드/웜을 섞어 평균내지 않는다. 기존 #134는 작은 입력·동일 JVM HTTP/fixture 조건이라 큰 파일 A/B 대조군을 그대로 대신할 수 없다.

지표는 렌더 종료→DB 확정, 전송·게시copy·HEAD/GET/형식/SHA·최종TX 단계, 실제 전송량/재전송, Server/Storage/Worker 각각 CPU·RSS·디스크·네트워크, DB Lock 대기/유지, Heartbeat/claim/cancel 지연, Job Flow/P95/Makespan, 다운로드 해시다. 단일 PUT 대 MP 튜닝은 구조 A/B 이후 별도 비교한다. 같은 PC S3는 서버 프로세스 비용을 저장소 프로세스로 옮길 수 있으며 전체 자원 감소나 별도 호스트 효과를 자동으로 뜻하지 않는다.

## 9. 남은 결정과 이번 변경 범위

위 세 사용자 정책은 확정됐으며 다시 승인 대기로 표시하지 않는다. 아직 결정할 항목은 URL TTL/clock skew·재발급, 단일 PUT/MP 임계값과 part 크기, endpoint/배포·HTTPS, 최대 크기/동시성/자원 quota, transfer 만료/보관, finish 동기/비동기, 최소 영속 필드·migration 상세, cleanup 백오프·보관/영구 삭제 승인, presigned GET 별도 제공 여부다. 수치·만료에 의한 자동 처분을 임의 확정하지 않는다. 전송 수명은 기존 렌더 stopped와 별도 추적하는 안을 권고한다.

이번 #157 문서 단계는 **기존 설계 문서1개에 네 최소 정책 반영**이다. #156의 PR 설명은 유지한다. 문서 링크·표·fence·diff만 정적으로 확인하며 컴파일/단위 테스트/DB/S3/컨테이너/Blender/권한·부하 실험은 실행하지 않는다. #147/#153/#154/#156 상태와 #150/#152/#155 자료는 변경하지 않는다. #148은 Draft·미병합으로 유지한다. 다음 구현이나 실제 검증 착수는 별도 승인 대상이다.
