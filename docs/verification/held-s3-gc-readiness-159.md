# HELD S3 보존 상태의 읽기 전용 준비도 진단

## 최상위 gate와 결론

**실제 Storage 권한/버전 삭제 보호 gate는 여전히 BLOCKED이며 요청0이다. 삭제 기능은 구현하지 않았다.** 이번 도구의 모든 결과는 `canDelete=false`다. `PROTECTED`/`NOT_ENOUGH_EVIDENCE`/`BLOCKED`를 구분해 무엇이 부족한지 설명할 뿐, 안전한 GC 실행이 완성됐거나 특정 객체 삭제가 승인됐다는 뜻은 아니다.

새 DB/S3/Worker/Blender를 기동하지 않았다. 실데이터/저널/객체 목록을 조회하지 않았다. 구현은 제공된 작은 오프라인 JSON projection을 읽는 독립 Python 도구와 순수 테스트다. clean `261fcc0dfed9bb3e687266b47c8f121716501b0f`에서15개 단위 PASS 및7개 **합성** dry-run을 수행했다. [sanitized 결과/실행 소스 SHA](held-s3-gc-readiness-159-evidence.json)를 보존한다. 이후 문서 커밋과 구분한다.

## 현재 코드가 이미 보존하는 것

사용자 확정 정책은 #157/#159다. live RenderOutput이 참조하는 exact bucket/key/version은 보호하고, 불명확한 commit/late writer/권한은 HELD로 보존한다. age/listing/DB 행 부재나 TTL 경과만으로 삭제하지 않는다.

| 현재 근거 | 실제 책임과 한계 |
|---|---|
| V16 `held_result_transfer` | Job/Project 도메인 삭제의 보존 책임. DOMAIN_DELETION/HELD 및 원 snapshot을 저장한다. 실행형 GC queue가 아니다. |
| `JobDeletionRepository.retainResultTransfers()` | Project→Job TX에서 source 전체 JSON을 인계하고 연결된 `confirmed_output`도 보존한다. 이 Output은 삭제된 참조의 과거 snapshot이지 live 참조가 아니다. |
| V19/V21 locator와 FK | Output은 정확한 bucket/key/version 및 transfer 소유권을 참조한다. whole SHA 신뢰 출처와 Storage COMPOSITE는 별도다. 외부 객체의 실제 존재/보존을 FK가 증명하지는 않는다. |
| V20 plan/operation/manifest/receipt | uploadId/완료 근거/불명 상태도 전체 snapshot으로 남는다. unknown Create의 uploadId나 Complete의 정확 버전이 없으면 추측하지 않는다. |
| `MultipartReceiptRepository.retain()` | 삭제 후 늦게 온 관측을 같은 transfer/bucket/key/원 operation 안에서만 추가한다. 관측이 하나 추가됐다고 이후 모든 writer가 끝났다는 뜻은 아니다. |
| `ResultTransfer.recordPutAuthorization()` | 재발급의 `upload_authorized_until` 최댓값을 보존한다. 짧은 새 TTL로 이전 긴 URL 수명을 잊지 않는다. |
| `authorizeMultipartUntil()`/`ResultTransferMultipartService.partUrls()` | 실제 발급 part URL의 expiration 최댓값을 기록한다. 이것도 이미 시작된 요청 종료·서명 철회·스토리지 시간 정책의 증명은 아니다. |
| `S3PutGateway.presign()`/`S3MultipartGateway.partUrl()` | checksum/대상/part에 결합된 URL만 발급한다. Worker 장기 credential을 주지 않는다. 발급된 URL은 도메인 취소만으로 자동 철회됐다고 볼 수 없다. |
| 실제 원격 변경 경로 | 기존 server 관리 Multipart Abort API는 있지만 도구와 연결하지 않았다. 현재 DeleteObjectVersion/GC 실행기는 없으며 이번에도 만들지 않았다. |

삭제 FK와 인계의 실제 PG 검증은 [기존 감사42개](s3-deletion-ownership-audit-159.md)와 [참조 정리 후 회귀](s3-deletion-ownership-audit-followup-159.md)를 재사용한다. 이번 분류기가 실제 DB를 읽거나 그42개를 다시 실행한 것은 아니다. HTTP_DISK 기본 삭제 목록/흐름도 수정하지 않았다.

## 판단표

| 입력에서 관측한 조건 | 분류/근거 | 더 필요한 사실 |
|---|---|---|
| live Output이 exact tuple을 참조 | PROTECTED, 다른 handoff 충돌보다 우선 | 삭제 대상이 될 수 없음 |
| live transfer가 남거나 같은 key의 진행권이 존재 | PROTECTED | 현재 도메인/전송의 실제 종료와 인계 |
| source version/locator 누락, live 동일 key의 version 미상 | NOT_ENOUGH_EVIDENCE | latest 추측이 아닌 정확 버전과 참조 관계 |
| CREATING/COMPLETING/HELD 등 미확정 | NOT_ENOUGH_EVIDENCE | commit/응답 유실·uploadId/완료 판정의 정당한 복구 근거 |
| late receipt 존재 | NOT_ENOUGH_EVIDENCE | 원 source와 새 관측의 조정, 다른 writer/요청의 종료 증명 |
| confirmed_output과 source/transfer/Task/Attempt 불일치 | BLOCKED | 모순 원인 확인. 잘못된 한쪽을 임의 선택하지 않음 |
| 삭제 인계의 confirmed_output 일치 | BLOCKED | live 참조 해소 외에 보존/처분 책임·권한·진행 요청 종료 증거 |
| 오래된 행/빈 참조 목록/TTL 경과/이전 회차 | BLOCKED 또는 NOT_ENOUGH_EVIDENCE | 비원자 snapshot 완비성, writer drain, 실제 권한 gate |
| caller가 permissionApproved 등 임의 승인 주장 | BLOCKED | 해당 입력으로 승인하지 않음 |

참조가 비어도 전역 DB/다른 backend/복제본/진행 TX를 완전히 관측했다고 증명할 수 없다. 종료된 과거 round나 후보 채택/새 결과 우선 정책은 결과 확정 권한의 근거이지 자동 객체 폐기의 근거가 아니다. CANDIDATE는 도메인 판정 근거 부족을 별도로 남긴다. Complete 응답 유실로 서버 VERIFIED와 Worker HELD가 갈리는 경계도 snapshot만으로 안전한 처분을 추론하지 않는다.

이 도구에는 ELIGIBLE/APPROVED 분류가 없다. 형식이 일관된 detached VERIFIED도 권한·버전 보존 gate와 writer 종료 증명이 없으므로 BLOCKED다. 삭제 허가나 SDK 작업 목록을 반환하지 않는다. 다른 프로그램이 결과를 무시해 삭제하는 행위를 제어하는 보안 장치도 아니다.

## projection 형식과 개인정보 범위

루트 v1 필드는 정확히 `schemaVersion`, timezone이 있는 `capturedAt`, `held`, `liveOutputs`, `liveTransfers`다. `held`는 V16 행의 transfer_id/job_id/project_id/state/reason/snapshot_schema_version/source_snapshot 구조를 따른다. `source_snapshot`은 원래 `to_jsonb(moved)`의 **객체**이며 문자열 dump는 호출자가 안전하게 parse해야 한다.

- `liveOutputs`: S3의 storage_bucket/storage_object_key/storage_version_id 및 storage_backend projection. DISK는 S3 exact 참조로 취급하지 않는다.
- `liveTransfers`: 기존 result_transfer의 id/bucket/object_key/version_id 등 필요한 소유권 projection. 존재하면 보수적으로 보호한다.
- source의 `confirmed_output`, `late_multipart_receipt`, `late_put_receipt`는 기존 인계와 관측 필드를 그대로 따른다. 새 DB 컬럼이나 운영 훅은 만들지 않았다.
- capturedAt/CLI observed-at은 timezone을 실제 parse한다. 수집 시각이 미래거나 형식이 이상하면 보수적으로 진단한다. 두 시각은 DB의 새 보존 정책/유예기간이 아니다.
- 제공자는 목록의 완비성을 주장해도 도구가 검증할 수 없다. `inputClaimsVerified=false`와 비원자 참조 view 미증명 사유를 유지한다. 별도 read-only DB exporter는 이번에 구현하지 않았다.

출력에는 locator 원문, bucket/key/version, source JSON/개인 필드/서명 URL/credential을 복사하지 않는다. 정확한 `[bucket,key,version]` JSON tuple의 SHA256만 `locatorFingerprint`로 표현한다. 버전이 다르면 해시도 다르다. 이 식별자는 **제공된 storage namespace 안의 비교용**이며 endpoint 신뢰나 전역 동일성을 증명하지 않는다. 익명화/암호화 보장도 아니다. version이 없거나 URL/개인 경로처럼 부적절한 locator이면 해시를 만들지 않는다.

입력은256KiB, 각 참조 목록256개로 제한한다. 이는 진단 도구의 처리 상한이며 저장소 보관 기간/객체 수 정책이 아니다. #133의 `read_snapshot()`을 그대로 재사용해 일반 파일/링크·reparse point/읽기 중 교체/중복 JSON 필드/크기 상한을 검사한다. 저장 객체 경로를 열거나 파일시스템의 orphan을 순회하지 않는다. CLI 읽기 오류에도 원문 예외/개인 경로를 출력하지 않는다.

## #215 지연 관측과 쓰기 종료

v1 출력 필드와 기존 사유를 유지한다. 지연 관측이 있으면 `LATE_RECEIPT_REQUIRES_RECONCILIATION`과 함께 `LATE_PUT_` 또는 `LATE_MULTIPART_`로 시작하는 사유를 표시한다. `MISSING`은 비교에 쓸 값이 없거나 형식이 유효하지 않다는 뜻이다. `SOURCE_*_UNCONFIRMED`는 ISSUED 또는 HELD 원본에서 아직 값이 null인 경우다. `CONFLICT`는 관측과 원본 또는 저장 규칙이 상충하는 경우다. 관측이 일치해도 조정이 필요하다.

- `PutReceiptRepository.retain`은 관측에 소유자 ID를 복제하지 않는다. 인계와 원본의 전송 ID를 대조하고 소유 근거의 존재를 검사한다. 저장 시점의 DB 조건 충족 여부는 독립적으로 증명할 수 없다. PUT의 `content_length`는 원본 `expected_size`와 비교한다. SHA256 값은 원본 전체 파일 해시를 Base64로 변환해 대조한다. 타입이 명시적 null이면 AUTHORIZED_SINGLE_PUT, FULL_OBJECT이면 STORAGE_CHECKSUM이 필요하다.
- `MultipartReceiptRepository.retain`과 `ResultTransferMultipartService`의 관측은 camelCase다. 원본 CREATING, COMPLETING, ABORTING을 각각 CREATE, COMPLETE, ABORT와 연결한다. CREATE 직전에는 원본 upload ID가 아직 null일 수 있다. COMPLETE의 `uploadId`와 `versionId`를 원본과 대조한다. `listParts`의 크기 합계와 개별 크기를 확인한다. `MultipartEvidence.composite`와 같이 원본 `multipart_plan` 문자열에서 순서대로 읽은 파트 해시로 COMPOSITE를 계산한다. 파트별 `checksumSHA256`은 명시적 null을 허용한다. CREATE와 ABORT에는 완료 버전이나 파트 목록을 요구하지 않는다.
- 원본 또는 관측 버전에 대해 같은 bucket과 key의 살아 있는 Output이 있으면 충돌 검사보다 먼저 PROTECTED로 판정한다. `locatorFingerprint`는 계속 원본만 가리킨다. 관측으로 원본을 보충하지 않는다.

URL이 만료돼도 만료 전에 시작한 요청은 진행 중일 수 있다. 단일 HEAD와 Complete 응답도 다른 쓰기의 종료를 증명하지 못한다. 일반 진단은 `INFLIGHT_WRITE_COMPLETION_UNPROVEN`을 남긴다. v1에는 재시작 후 복구 내역과 DB 커밋을 독립적으로 확인할 자료가 없어 `RESTART_RECOVERY_UNPROVEN`과 `DB_COMMIT_OUTCOME_UNPROVEN`도 남긴다. 실제 장애가 발생했다는 판정은 아니다. COMPLETING이면 응답이 남아 있어도 `MULTIPART_COMPLETE_OUTCOME_UNKNOWN`을 표시한다.

### 삭제 전 관측과 완료 명세

완료 명세나 ListParts가 없어도 `MultipartTransferRequest` 기준으로 계획을 검사한다. 각 파트는 1바이트 이상 5 GiB 이하의 정수 크기여야 한다. 마지막을 제외한 파트는 5 MiB 이상이어야 한다. 단일 파트도 마지막 파트로 본다. 파트 크기 누락이나 위반은 `PLAN_SIZE_MISSING` 또는 `PLAN_SIZE_INVALID`로 표시한다. 계산 가능한 합계가 계획의 `metadata.fileSize`와 다르면 `PLAN_TOTAL_SIZE_CONFLICT`로 표시한다.

`ResultTransfer.holdMultipart`와 `completeMultipartEvidence`가 삭제 전에 저장한 `multipart_receipt`는 TEXT다. 삭제 후 추가하는 `late_multipart_receipt`는 JSON 객체다. 각각 `STORED_MULTIPART_`와 `LATE_MULTIPART_` 사유로 구분한다. 계획과 완료 명세를 포함한 TEXT 내부 JSON에서도 중첩 중복 키를 거부한다. 손상된 문자열에서 버전을 추출하지 않는다. COMPLETE의 관측 버전이 원본과 달라도 살아 있는 Output이 그 버전을 참조하면 보호한다. 두 관측끼리 버전이 다르면 일반 진단에서 `MULTIPART_RECEIPT_VERSION_CONFLICT`로 표시한다.

COMPLETING에서는 `multipart_completion_manifest`의 파트를 순서대로 계획과 ListParts에 대조한다. `MultipartCompletionRequest`와 `MultipartEvidence`에 맞춰 파트 번호와 크기는 정수로 검사한다. SHA256은 계획과 명세의 16진수 및 관측의 Base64를 바이트로 비교한다. ETag는 양끝 공백과 큰따옴표 한 쌍을 제거해 비교한다. `MISSING`은 필수 값 누락, `INVALID`는 형식 손상, `CONFLICT`는 유효한 값 사이의 상충을 나타낸다. 관측이 없어도 명세와 계획을 대조한다.

입력 및 저장 대상 fingerprint와 전체 SHA256은 Java 요청의 소문자 16진수 64자리 형식을 검사한다. 축약 v1에서 생략된 필드는 임의 생성하지 않는다. JSON 불리언은 소유자 ID로 인정하지 않는다. ISSUED 원본의 미확정 체크섬 타입은 `SOURCE_CHECKSUM_TYPE_UNCONFIRMED`로 표시한다. AUTHORIZED_SINGLE_PUT의 명시적 null은 정상이다.

### 조기 반환과 생략되는 사유

입력 구조와 시각을 읽은 뒤 원본 또는 관측의 정확한 live Output 참조를 먼저 보호한다. 이때 인계 충돌과 이후 검사는 생략한다. 다음으로 인계 불일치, 도메인 소유 근거 오류, confirmed_output 충돌을 순서대로 검사하며 첫 오류에서 BLOCKED를 반환한다. 여기까지 통과하면 live transfer 참조를 PROTECTED로 반환한다. 이들 조기 반환에서는 URL 만료, 쓰기 종료, 재시작 복구, DB 커밋, 관측과 완료 명세의 상세 대조, 후보 및 보존 검토 사유가 출력되지 않는다. 사유가 없다는 사실로 검증 통과를 추론할 수 없다.

## 실행과 검증

```text
python -B scripts/diagnose_held_s3_gc.py <복제한-최소-projection.json> --observed-at 2026-12-04T00:00:00Z
python -B -m unittest discover -s scripts -p test_diagnose_held_s3_gc.py
```

#215에서는 기존 15개에 합성 테스트 21개를 추가했다. 삭제 전 관측의 중복 키와 버전 충돌, 완료 명세의 손상과 파트 순서, ETag 정규화, 소유자 타입도 검사한다. 두 가지 PUT 검증 근거와 Multipart 작업별 응답을 검사한다. 합계가 같은 파트 크기 변경, 누락과 상충, 복구 근거 부족, 지연 버전의 live 참조 보호도 포함한다.

#189 당시 순수 단위15개 PASS다. live exact 참조 우선, version 차이, version null/빈값, unknown MP, late receipt, confirmed 충돌, 만료/age/round 단독 근거, 위조 승인, timezone/schema/상한, 출력 마스킹, 중복JSON/읽기 실패를 포함한다. 합성 dry-run7개는 PROTECTED1/BLOCKED4/NOT_ENOUGH_EVIDENCE2이며 전부 canDelete=false다. 새 실제 객체/DB 상태를 관측한 결과가 아니다.

재사용 reader의 기존 순수 회귀는31개 중29개 PASS/2개 SKIP이다. SKIP은 자기 임시 symlink 생성 권한 부족이며 권한을 변경하거나 우회하지 않았다. 기존 #151 Storage 권한/버전 삭제 공격의 플랫폼 BLOCKED와 별개의 로컬 파일 테스트 제한이다. 그 Storage 공격은 이번에도 요청0/미재시도다.

테스트는 자기 임시 디렉터리의 작은 JSON만 생성/정리했다. DB/컨테이너/Storage/Worker/Blender 기동0이며 기존 자원/자료/과거 evidence는 변경하지 않았다. 제품 변경이 없어 Java 전체 빌드/실PG/HTTP 삭제 suite는 다시 실행하지 않았다. 운영 활성화, GC/Delete/Abort, 부하/대형 파일 실험은0이다.

## 후속 설계 제안과 미구현 범위

아래는 필요한 증거의 종류이며 **새 schema/정책으로 확정하거나 이번 코드가 검증한 필드가 아니다.**

1. 대상 storage namespace와 exact version의 authoritative 식별, live 참조 조회와 삭제 결정 사이의 원자적 보호 방식.
2. 모든 발급 URL의 최종 만료와 이미 진행 중인 PUT/part/Complete/late writer가 종료됐음을 확인할 정당한 근거. 단순 TTL+시간 여유 수치는 임의로 정하지 않는다.
3. unknown commit/receipt 및 복구 저널과 HELD 소유권의 조정 절차. 정보가 없으면 보존한다.
4. 기존 플랫폼 BLOCKED를 우회하지 않는 실제 권한/버전 보존 gate의 검증 가능 방법.
5. 위 gate를 통과한 뒤에만 별도 승인으로 version-specific 처분·완료 영속화·재시도 계약을 설계할 수 있다. 현재는 해당 실행기/자동 스케줄러/보관기간/추가 정책을 만들지 않는다.

따라서 #157/#159를 종료하거나 운영 GC를 승인한 결과가 아니다. 후속 이슈/PR/실험을 자동 시작하지 않고 이번 Draft 리뷰를 기다린다.
