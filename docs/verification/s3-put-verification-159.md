# 단일 PUT 버전 검증 API와 타입 누락 호환성 (#159)

최초 실행에서는 필수 타입 누락으로 HELD가 됐다. 이후 사용자 승인에 따라 공식 소스와 서버 단일 PUT 발급 이력을 결합한 한정 호환성을 추가했다. 현재 검증 결과는 마지막 「호환성 보완」을 따른다. 아래 최초 실패 기록과 원시 JSON은 변경하지 않는다.

## 최초 실행의 범위와 결론

이 변경은 허가된 전송의 정확한 버전을 서버 HEAD로 확인하고 기존 ResultTransfer에 검증 근거를 기록하는 TEST 전용 구간이다. 결과 확정, Task 완료, Worker 연결, Multipart, 다운로드, GC는 구현하지 않는다. HTTP_DISK/PULL 기본값과 이중 TEST 비활성 기본값을 유지한다.

**실제 SeaweedFS4.55에서 checksumType이 누락돼 정상 VERIFIED 경로는 차단됐다.** SHA256·크기·버전이 일치해도 FULL_OBJECT라고 추론하지 않는다. 실제 행은 HELD로 남았으며 이후 대역/경합 실행을 중단했다. 병합 준비 완료나 운영 채택 가능 상태가 아니다.

## 구현 경계

- `ResultTransferVerifyController`: 정확한 versionId만 접수한다. bucket/key/purpose는 영속 전송의 값이다. 기존 공통 인증과 NORMAL Worker / CANDIDATE 복구 secret 자격을 사용한다.
- `ResultTransferVerifyService`: scalar projection→기존 Project→Job 잠금/자격 검사→TX 종료→명시 버전 HEAD→새 TX에서 재조회/권한/결합 재검사 순서다. 외부 HEAD 중 TX를 유지하지 않는다. `ResultTransferPutService.requireTransferSource`로 기존 허가 검사를 재사용한다.
- `S3PutGateway.headVersion`: versionId 누락을 막고 ChecksumMode ENABLED를 지정한다. 제품 GET 호출은 없다.
- 검증기는 응답 버전/크기/FULL_OBJECT/SHA256을 모두 요구한다. COMPOSITE·ETag·사용자 metadata를 전체 SHA로 취급하지 않는다. 저장소 오류/증거 누락은 권한 있는 ISSUED만 HELD로 보존한다. 기존 VERIFIED 근거는 실패한 재검사로 바꾸지 않는다. HELD 자동 재개는 없다.
- 스키마 변경은 없다. VERIFIED는 기존 모델의 근거 기록이며 새 RenderOutput/Lease 복원/Task 완료를 의미하지 않는다.

## 실제 실행과 원시 근거

실행 ID `2ad564b4d14b4232bac211e575227a41`, 2026-11-28 07:26:15.0336389~07:26:36.1911800 UTC, 환경 준비 포함21.158초. 단일2×2 유효 PNG68바이트를 사용했다. SHA256은 `d2809211f64314037d6fe3cb7bb784b6a19c986fa35850a0caaf5ad8fd4b97d4`다. Blender 산출이나 대용량 성능 실험이 아니다.

PostgreSQL17-alpine(1CPU/512MiB/tmpfs192MiB), SeaweedFS(1CPU/768MiB/data tmpfs256MiB), 테스트 JVM512MiB/2CPU를 사용했다. 이미지 고정값은 `chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`다. 새 전용 DB/schema/bucket/loopback 포트/임시 credential만 사용했다. 문자열 argv와 Docker Config.Cmd 일치를 확인했다.

실제 Worker 애플리케이션은 실행하지 않았다. SQL로 Job/Task fixture를 구성하고 실제 register/Heartbeat/claim/start 서비스, Spring HTTP 허가/검증 API, presigned HTTP PUT, 실제 S3 HEAD, 실제 PostgreSQL 영속화를 연결했다. [허용 필드 원시 JSON](s3-put-verification-159-evidence.json)을 보존한다.

| 관측 | 실제 값 |
|---|---|
| PUT |200, 응답 version `6713db37ad840273cc48d096e4116fc9` |
| HEAD |200, 요청/응답 version 정확히 일치, size68 |
| checksumMode |ENABLED |
| checksumSHA256 |`0oCSEfZDFAN9b+PLe7eEtqGcmG+jWFCgyq9a2P1Ll9Q=` (입력 SHA와 일치) |
| checksumType |null |
| HEAD 시 TX active |false (Lock 유지 시간 실측과는 다름) |
| 영속 상태 |HELD, rowVersion1, verified version/type/value null |
| 응답 reason |HEAD_EVIDENCE_INVALID |

정상 VERIFIED를 기대한 통합 테스트 **1 FAIL**이다. 실패를 성공으로 재해석하지 않는다. HELD 영속 값은 assertion 실패 전에 별도 조회해 기록했다. HEAD200만으로 Task/RenderOutput 상태 및 멱등 검증까지 통과했다고 주장하지 않는다. 제품 소스에 GET 경로는 없으나 실제 테스트의 최종 GET 계수 assertion에는 도달하지 않았다.

## 실행한 테스트와 미실행

`gradlew :server:test`에서 선택한 ResultTransferTest25, 기존 ResultTransferPutHttpTest4, S3PutGatewayTest4, 신규 ResultTransferVerifyHttpTest2, 신규 ResultTransferVerifyEvidenceTest13: **48 PASS / 0 FAIL / 0 SKIP**. `:server:compileTestJava` 성공. 초기 테스트 응답 builder의 SDK 타입 추론 컴파일 오류를 fixture에서 수정했다.

실제 PG/S3 정상 probe1건은 위와 같이 FAIL이며 단계2는 실행하지 않았다. 신규 통합16건 중 나머지15건(증거 불일치6, SDK 장애 대역2, VERIFIED 불변1, HEAD 중 hold/cancel/delete/expire4, candidate1, DB 저장 실패1)은 **작성·컴파일만 했고 NOT TESTED**다. 예정된 기존 허가/삭제 인계/조회 회귀11건도 이번 실행에서는 미실행이다. SDK 예외 대역은 실제 네트워크 장애가 아니며 latch는 OS 프로세스 장애가 아니다. 새 테스트가 있다는 이유만으로 동시성/롤백 안전성을 검증 완료로 표시하지 않는다.

## 자원과 자료 보존

전용 컨테이너 ID는 PG `8db1a8c60edeb8fc1ee38b7b0b5722da8c9a892df18ca138e9171dc25ea1e49f`, S3 `e135fb9a47282cbc396a6b52606ccf30b771413b00ada36b9d3381d7666f1460`였다. finally에서 전체 ID/이름/issue159·put-verify·run 라벨을 확인한 자원만 제거했다. 실행 후 해당 run 라벨 컨테이너0건을 별도 조회했다. tmpfs는 컨테이너 제거와 함께 없어졌다. PG env와 S3 credential 파일도 제거했다. 공유 이미지 캐시와 기존 자원은 보존했다. S3 data 사용량은340KiB로 관측됐다. 별도 900초 한도 내1회 실행이며 재시도하지 않았다.

개인 절대 경로/secret/서명 URL/credential은 커밋하지 않는다. 로컬 ignored run 폴더에는 receipt, 마스킹한 로그, 실패 XML과 원시 JSON을 보존한다. 원시 JSON은 검증 필드만 복사했으며 과거 실험 자료는 변경하지 않았다.

## 최초 실행 시 남은 검토

FULL_OBJECT 타입을 명시하지 않는 서버에 대해 SHA 값만으로 동등한 검증을 인정할지 별도 근거/계약 검토가 필요하다. SHA 값이 존재한다는 사실은 확인됐고, 타입 미노출 상태에서 전체 객체 checksum 보장으로 판정할지는 미확정이다. Storage의 모든 SHA 검증이 불가능하다는 결론이 아니다. 단일 PUT mode와 정확한 version을 추가 근거로 사용하는 대체 계약도 이번에는 미승인·미구현 검토안이다. 이번 변경에서 완화하지 않는다. 그 결정 전 정상 VERIFIED·멱등·후속 경합/롤백은 미검증이다. 저장소 권한·버전 삭제·관리 공격은0회이며 과거 BLOCKED를 재시도하지 않았다. 실제 네트워크 유실, commit 결과 불명확, 운영 Worker/Blender, MP/Output 완료/읽기/GC는 범위 밖이다. #159는 OPEN, PR은 Draft로 유지한다.

## 호환성 보완 (별도 승인 후 실행)

위 「남은 검토」는 최초 실행 시점의 판단이다. 이후 사용자에게 checksumType null 문제 해결 승인을 받아 아래 범위만 구현했다. 단순 null→FULL_OBJECT 치환이 아니다.

### 공식 근거와 인정 범위

SeaweedFS4.55 [putToFiler L576–585](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/s3api_object_handlers_put.go#L576-L585)는 실제 읽는 바이트로 checksum을 계산한다. [L865–879](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/s3api_object_handlers_put.go#L865-L879)는 요청 checksum과 불일치하면 BadDigest를 반환하고 algorithm/value를 저장한다. 이 PUT 경로는 type을 함께 저장하지 않는다. [응답 L2383–2390](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/s3api_object_handlers.go#L2383-L2390)은 저장된 type이 있을 때만 반환한다. 최초 런의 type null과 일관된다. [AWS HeadObject](https://docs.aws.amazon.com/AmazonS3/latest/API/API_HeadObject.html#API_HeadObject_ResponseSyntax)는 SHA256 값과 Multipart checksum type을 구분하므로 임의의 null 타입 객체를 whole SHA로 해석하지 않는다.

RenderGrid는 서버가 생성한 transfer/key에 대해 whole SHA를 Base64 변환한 checksum, Content-Type, 길이를 서명한다. 기존 [서명 검증 실측](put-authorization-159-review-evidence.json)은 checksum/Content-Type 변경403 SignatureDoesNotMatch와 본문 변경400 BadDigest를 구분한다. 이번 검증은 영속 PUT mode, Multipart ID 없음, 대상 fingerprint와 허가 만료 이력, size/format/whole SHA 결합을 전후 검사하고 exact version HEAD의32바이트 SHA가 해당 claim과 일치할 때만 타입 null을 인정한다. Worker 입력만으로 발급 이력을 만들지 않는다. COMPOSITE/빈 값/문자열 null/unknown·근거 부족은 여전히 거부한다. 저장소 구현에 대한 신뢰는 남으며 악성 서버/관리자 변경까지 보장하지 않는다.

V18 `verification_proof=AUTHORIZED_SINGLE_PUT`는 이 해석의 출처다. `storage_checksum_type`은 실제 null 그대로 남긴다. 명시 타입은 `STORAGE_CHECKSUM`이며 기존 COMPOSITE 모델 의미를 whole SHA로 바꾸지 않는다. 기존 근거 보유 HELD도 STORAGE_CHECKSUM으로 이관한다. DB CHECK는 proof와 타입·단일 PUT 발급 이력 조합을 강제한다. 같은 증거 재요청은 proof까지 같아야 하며 raw 타입이 바뀌는 재검사는409/무변경이다. 명시 hold는 proof를 포함한 기존 근거를 보존한다. V16 JSON 인계는 새 필드도 보존한다.

### 재현과 실행 결과

단위 재현은14건 중 호환성1건이 먼저 실패했다(RED). 최소 변경 후 선택 단위는 **50 PASS**다(기존48+허가 provenance1+proof 멱등/hold1). 명시 FULL_OBJECT의 기존 모델 경로도 유지한다. 통합 테스트 소스 컴파일을 통과했다.

| 실행 | 결과와 범위 |
|---|---|
| f8ccf24d45394332a15ec506561becd2 normal |1 PASS. PUT200→exact HEAD200/type null/68B/SHA 일치→VERIFIED. proof AUTHORIZED_SINGLE_PUT·raw type null. 중복 rowVersion/updatedAt 불변, Task RUNNING/RenderOutput0 |
| 같은 실행 fixtures |29회 중21 PASS/8 FAIL. 8건은 verify 전 PUT500 InternalError로 중단. SDK 오류/잘못된 HEAD와 DB 기초·조회 회귀는 통과 |
| 47046b0f821d4ccfb3cbd6bf01a25c80 |실패한8건만1회 재실행해8 PASS. 정상/후보 PUT·VERIFIED 재검사 불변·DB 저장 실패 롤백/재시도·HEAD 중 hold/cancel/delete/expire 재검사 |

고유 PG 테스트30건은 최종 통과했지만 실행 횟수 기준으로는38회 중30 PASS/8 FAIL이다. 최초 타입 누락1 FAIL도 별도 과거 기록으로 남긴다. 새 실행 [증거](s3-put-verification-159-compatibility-evidence.json)는 raw 관측, 단계별 집계, 소스/클래스 해시를 분리한다.

중간 PUT500은 첫 phase와 다음 phase가 서로 다른 bucket을 쓰면서 volume.max=1을 공유한 할당 부족이 유력하다. [공식 S3 문서](https://github.com/seaweedfs/seaweedfs/wiki/Amazon-S3-API)는 bucket별 collection을 설명하고, [mini4.55 L469](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/command/mini.go#L469)는 volume.max를 volume 수 상한으로 정의한다. 첫 S3 로그를 보존하지 못해 원인을 확정하지 않는다. 마지막 진단은 제품/서명 규칙을 바꾸지 않고 runner max2와 로그 보존만 보완해 작은 새 환경에서 수행했다. 2×64MiB volume 계획은 data tmpfs256MiB 이하다. 이를 제품 검증 실패/성공으로 섞지 않는다.

PG 검증은 V17→V18 HELD 증거 backfill·CHECK 거부, 같은 VERIFIED 근거의 rowVersion 불변, 후보의 기존 만료 Lease 미복원, HEAD 중 독립 연결 Job FOR UPDATE NOWAIT 성공, 권한 상실 후 확정 거부, 삭제 인계 보존, DB trigger 실패 롤백과 같은 버전 재시도를 포함한다. HEAD 실패404/timeout은 SDK 대역이며 네트워크 장애 주입이 아니다. 취소/삭제/hold 경합은 latch로 순서를 제어했고 Lease 만료는 전용 DB fixture다. 정상 Storage HEAD는 실제 요청이다.

raw의 `productGetInvocations:0`은 테스트가 넣은 literal이며 wire/spy 실측 계수가 아니다. 제품 verify와 gateway에 GET 경로가 없다는 소스 근거로만 해석한다. 기존 정상 PUT 회귀에는 별도 사후 진단 GET1회가 있다. 타입 null 허용 후 임의 latest HEAD/ETag/metadata/full GET 대체는 없다.

### 비용과 회수

새 두 실행은 각각42.480초와27.877초로 합계70.357초이며900초 상한 내다. 최초21.158초 기록까지 합치면91.515초다. 이전과 동일한 소형 자원 상한으로 전용 PG/S34개를 생성했다. 전체 ID·이름·issue/phase/run 라벨을 확인한 컨테이너만 회수했고 해당 phase 컨테이너0건을 확인했다. 두 env/credential 쌍을 제거했다. tmpfs도 컨테이너와 제거됐고 공유 이미지 캐시/기존 자료는 보존했다. 소유 테스트 fixture만 사용했으며 권한/버전 삭제/관리 공격은0회다.

이번 구간은 여전히 Task 완료/RenderOutput 확정이 아니다. HTTP_DISK/PULL 기본값과 TEST 기본OFF를 유지한다. 실제 네트워크 유실·JDBC commit 결과 불명확·Worker/Blender·MP·reader/GC·악성 Worker/관리자 안전성은 미검증이다. 이번 호환성으로 과거 플랫폼 BLOCKED 권한 gate가 해소되는 것도 아니다. PR은 Draft, #159는 OPEN으로 유지한다.
