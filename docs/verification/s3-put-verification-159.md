# 단일 PUT 버전 검증 API: 지원 조건 미충족 기록 (#159)

## 범위와 결론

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

## 남은 검토

FULL_OBJECT 타입을 명시하지 않는 서버에 대해 SHA 값만으로 동등한 검증을 인정할지 별도 근거/계약 검토가 필요하다. SHA 값이 존재한다는 사실은 확인됐고, 타입 미노출 상태에서 전체 객체 checksum 보장으로 판정할지는 미확정이다. Storage의 모든 SHA 검증이 불가능하다는 결론이 아니다. 단일 PUT mode와 정확한 version을 추가 근거로 사용하는 대체 계약도 이번에는 미승인·미구현 검토안이다. 이번 변경에서 완화하지 않는다. 그 결정 전 정상 VERIFIED·멱등·후속 경합/롤백은 미검증이다. 저장소 권한·버전 삭제·관리 공격은0회이며 과거 BLOCKED를 재시도하지 않았다. 실제 네트워크 유실, commit 결과 불명확, 운영 Worker/Blender, MP/Output 완료/읽기/GC는 범위 밖이다. #159는 OPEN, PR은 Draft로 유지한다.
