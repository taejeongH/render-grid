# NORMAL Multipart 최종 확정 검증 (#159)

## 구현 범위와 결론

NORMAL의 서버 VERIFIED Multipart를 S3 RenderOutput과 Task/Attempt/Job 완료로 원자 확정한다. Worker는 FINISH_STARTED를 먼저 저장하고 서버의 정확한 완료 응답 뒤에만 FINAL_ACKNOWLEDGED와 기존 저널 ACK 정리를 수행한다. CANDIDATE Multipart는 계속 검증 후 보존 대기이며 채택하지 않는다. HTTP_DISK/PULL, S3 TEST 기본 OFF, 기존 PUT 설정과 timeout은 변경하지 않았다.

실행 소스는 `de240f82f33f7e9a44e802b3f9b63f673795067e`이며 clean 상태였다. 최종 문서 커밋은 이 실행 이후다. 실제 신규 run `c1f1d84099ec46328caa2ed4a7c4ac0a` 하나만 실행했고 **31.781초 PASS**다. [원시 파일별 SHA와 비밀값 없는 projection](s3-multipart-normal-finalizer-159-evidence.json)을 보존했다. 이전 실행 자료는 변경하지 않았다.

## 근거와 트랜잭션

`MultipartEvidence.requireVerifiedNormalTransfer`는 서버가 저장한 계획/manifest/Complete receipt와 전송 소유 결합을 순수 검증한다. part 합계와 순서, part SHA/ETag, Complete uploadId/exact version/COMPOSITE, ListParts의 실제 지원 필드를 검사한다. checksumSHA256이 null인 ListParts는 SeaweedFS4.55의 관측 그대로 보존하되, 필드 자체가 없거나 다른 지원 필드가 불일치하면 거부한다. storage checksum은 서버 Complete와 exact HEAD의 기존 검증 기록이다.

`RenderOutput.verifiedMultipartS3`는 Output에 `TRUSTED_WORKER_MULTIPART` 신뢰 출처를 기록한다. 이는 전체 파일 SHA와 EXR 형식 검사를 관리 Worker에 위임했다는 뜻이다. ResultTransfer proof는 계속 `STORAGE_CHECKSUM`, 저장소 타입은 COMPOSITE다. COMPOSITE를 FULL_OBJECT나 전체 파일 SHA로 바꾸지 않는다. V21은 Output CHECK만 확장하며 기존 FK/nullable PUT/삭제 인계를 유지한다.

`ResultTransferFinalizeService`는 NORMAL에만 이 경로를 허용하고 기존 `OutputService.completeVerifiedS3`를 재사용한다. Project→Job 잠금, 현재 Worker/Attempt/round/fingerprint/유효 Lease 및 취소·중단 보호가 유지된다. 동일 TX에서 Output 삽입과 기존 Task/Attempt 완료·Job 집계를 수행한다. 네트워크 호출은 없다. 삭제 시 기존 V19 confirmed_output snapshot/HELD 소유권으로 인계하며 S3를 DISK 삭제 큐에 넣지 않는다. 이번에 실제 삭제/GC는 실행하지 않았다.

## 재진입과 응답 실패

별도 조회 API를 추가하지 않았다. 기존 finalizer는 완료된 현재 소유자의 정확한 Output/transfer/version/proof를 먼저 확인하여 변경 없는 완료 응답을 반환한다. Output이 없다면 현재 RUNNING 권한을 다시 검사한 후에만 최초 완료한다. Worker는 FINISH_STARTED 재진입을 일반 candidate/check보다 먼저 처리하므로 다른 Output의 ALREADY_COMPLETED를 자기 성공으로 오인해 원본을 지우지 않는다. 영구 충돌은 HELD이며 통신 오류는 intent를 보존한다.

실제 서버 서비스 TX가 커밋된 후 TEST controller proxy가 첫 응답만 HTTP503으로 바꿨다. 첫 제출의 테스트 요청 예산은8로 제한하여 다음 재요청 전에 라운드를 종료했다. 이는 운영 retry 기본값 변경이 아니다. 새 recovery 객체에는 테스트 예산10을 적용했다. FINISH_STARTED에서 동일 전송으로 재진입해200을 받고 로컬 원본/저널이 ACK 정리된 것을 확인했다. **TCP 응답 유실, DB commit unknown, OS 프로세스 재시작을 재현한 것은 아니다.**

## 실제 입력과 관측

- 입력: 기존 실제 Cycles CPU 생성 multilayer EXR, 13,685,571B. 새 Blender는 실행하지 않았다.
- whole SHA256: `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`.
- part 크기: 5,242,880 / 5,242,880 / 3,199,811B. part SHA는 evidence에 보존했다.
- Storage COMPOSITE: `UtVjpHZ09dNSOAzfUmvydZwHrd62aCjX3dyYunMnHOA=-3`.
- SeaweedFS4.55 고정 digest: `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`. PG17, 실제 별도 Server JVM과 Worker 제출 코드 client JVM을 사용했다.
- 초기 Project/Job/Task는 SQL fixture이며 register→idle heartbeat→claim/start와 업로드 API는 실제다. fixture의 stopped 보고는 실제 Blender 물리 중단 증거가 아니다.

| 항목 | 실제 결과 |
|---|---|
| 3part 업로드→Complete→exact HEAD | 정상, 명시 COMPOSITE/크기/응답 version 동일 |
| Output/Task/Attempt/Job | S3 Output1개, 모두 COMPLETED |
| commit 후503→새 recovery 객체 | FINISH_STARTED 보존 후 정확한 완료200, ACK 뒤 원본 저널 정리 |
| 중복 요청 DB 변화 | Output ID/transfer/version/createdAt, Task/Attempt/Job 시각, transfer rowVersion4/updatedAt 동일 |
| 잘못된 Worker | HTTP409, 최종 snapshot 불변 |
| Reader | HTTP200, exact version GET, whole SHA 동일 |
| 서버 검증/확정 GET | SDK 관측0회; Reader GET은 별도1회 |
| 외부 SDK TX | 모든 관측에서 transactionActive=false |
| V21 제약 | 새 빈 PG의 V1~V21 적용, rollback-only PUT nullable 형태 허용, 잘못된 COMPOSITE proof/type2건23514 거부 |

V21 검사는 자기 테스트 Output을 잠시 SQL UPDATE한 뒤 항상 rollback했다. 기존 PUT 데이터가 채워진 실제 V20→V21 이관이나 제품 상태 전이를 검증한 것이 아니다. finalizer 내부 저장소 호출이 없다는 관측과 Reader GET을 분리하며 wire 요청량/성능 개선을 주장하지 않는다.

## 테스트와 자원

서버 관련 단위/HTTP/Reader/삭제 회귀 **114개**, Worker 전체 **120개**, Python 소유권 **4개**가 실패0으로 통과했다. 겹친 이전 좁은 실행을 더해 개수를 부풀리지 않았다. 컴파일과 output-validation JAR/classpath 준비도 통과했다. Gradle 기본 제외인 별도 postgres/blender 태그 전체를 돌렸다는 뜻은 아니다.

재현 준비는 `:output-validation:jar :server:compileTestJava :server:processTestResources :worker:classes :server:issue134Classpath -I scripts/result_transfer_classpath.init.gradle`이다. 준비 후 `python -B scripts/verify_server_multipart.py --worker-finalize --parent <새 자원 상위 경로> --source-root <소유 EXR fixture 경로> --classpath-file data/issue134/classpath.txt`로 실행한다. 원시 credentials/URL/개인 경로는 공개하지 않는다.

600초/호스트128MiB 상한 아래 실제 생성13,710,950B였다. 새 UUID PostgreSQL512MiB/tmpfs192MiB, Seaweed768MiB/tmpfs256MiB, server heap512MiB/client256MiB와 CPU 각1을 사용했다. 실행 전 C20.8GB/E463GB, 가용 RAM 약32.1GiB를 확인했다. Windows Job 종료와 자기 컨테이너2개 제거를 확인했고 cleanup error0이다. 기존 자원/볼륨은 수정하지 않았다. 이는 테스트 전용 자원 회수이며 제품 객체 GC 구현이 아니다.

## 미검증과 다음 gate

CANDIDATE Multipart 최종 채택, 실제 WorkerApplication+Blender 전체 실행, OS kill/restart, TCP drop, DB commit unknown, commit 실패 rollback/취소·삭제·Lease 만료의 실제 동시 경합은 이번 실측에서 수행하지 않았다. 잘못된 proof/메타데이터/HELD/다른 후보/재요청 충돌은 단위와 기존 회귀 근거로 구분한다. Multipart Output의 실제 ZIP/preview·삭제 인계는 기존 Reader/삭제 구현과 단위 회귀를 재사용했으며 이번 새 실제 경로는 개별 다운로드만 확인했다. EXR preview의 기존503 제한은 그대로다. 서버 전체 파일 GET 재검증과 대용량/성능 비교도 없다. 권한·버전 삭제 공격과 GC/Multipart 벤치마크 요청은0이다. 운영 활성화 근거가 아니며 후속 구현은 별도 승인이 필요하다.
