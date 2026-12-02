# 서버 Multipart 제어 기반 — 실제 통합 검증 미완료

## 결론

이 문서는 최초 실패 기록을 보존한다. 이후 사용자 승인에 따른 실제 재검증의 정상 Multipart VERIFIED 성공과 취소/삭제 fixture의 별도 실패는 [후속 기록](s3-server-multipart-followup-159.md)을 따른다. 아래 최초 실행의 FAIL/미검증 상태를 과거 시점의 사실로 유지한다.

그 뒤 별도 승인된 [Abort·삭제·late receipt gate](s3-server-multipart-gates-159.md)도 실제 통과했다. 과거 원시 실패를 수정하거나 같은 실행으로 합산하지 않는다.

**P1-1 서버 구현과 대역 회귀는 마련했지만 실제 Multipart 성공은 아직 검증하지 못했다.** 승인된 실제 실행1회는 초기 fixture가 Worker 등록 후 가용 슬롯 Heartbeat를 보내지 않아 claim=null로22.625초에 중단했다. 제품 결함으로 확인된 것은 없다. 첫 예상 밖 실패 후 새 실제 실행을 하지 않았다. fixture 호출 순서는 수정하고 순수 대역3건으로만 검증했다. 이 수정은 실제 재검증하지 않았다. 따라서 이 PR을 서버 Multipart 통합 완료나 P1-2 Worker 연결 착수의 근거로 사용하면 안 된다.

기준 main은 `08867492313b5536a536263df5446f2de6fb8b6a`다. 실제 실행 시 작업 트리는 미커밋 구현 상태였다. 실행 ID는 `91c573d284264fefb0ff5abbe822f61f`이며 [실패 및 자원 근거](server-multipart-159-evidence.json)에 원시 JSON/비공개 로그 SHA를 보존했다. 후속 수정본의 도구 해시는 원 실행본과 같지 않다. 원 실행 파일은 덮어쓰지 않았다.

원 실행에는 실행 당시 도구별 SHA를 저장하지 못했다. 원 실패 JSON/로그는 보존하지만 당시 미커밋 소스 전체를 원장만으로 복원할 수 있다는 보장은 없다. 후속 runner에 도구 SHA 기록을 추가했으며 이것도 아직 실제 재실행하지 않았다. 실패 당시 DB snapshot도 수집하지 못해 사후 상태를 추정하지 않는다. 새 실행 전에 이 증거 누락을 별도 확인해야 한다.

## 구현 범위

| 단계 | 구현 | 실제 신규 서비스 검증 |
|---|---|---|
| NORMAL/CANDIDATE 기존 자격, Project→Job 잠금 | 기존 requireTransferSource 재사용 | Multipart 요청0, 기존 자격 회귀는 대역 |
| 고정 계획/진행권 저장, 서버 Create, 파트 URL | 구현, 동일 READY만 재발급 | NOT TESTED |
| ordered manifest/ListParts/Complete/정확 version HEAD | 구현, 외부 SDK는 TX 밖 | NOT TESTED |
| VERIFIED/STORAGE_CHECKSUM/COMPOSITE 저장 | 모델·서비스 대역 PASS | 실제 PG 행 저장 NOT TESTED |
| 서버 Abort와 HELD/ABORTED | 구현, 객체 DELETE 없음 | NOT TESTED |
| 삭제 후 동일 HELD snapshot의 후속 관측 CAS | 구현, 관측 상한/필드 대역 PASS | 실제 삭제 경합/CAS NOT TESTED |
| V20 migration 및 서버 부팅 | 새 전용 PG에서 적용·부팅 | PASS, 기존 데이터 이관 검증과 다름 |
| Worker Multipart 업로드/재시작 저널, Output 확정 | 미구현 | 범위 밖, 기존 MP finalizer 거부 유지 |

API 입력/응답은 [API 명세](../api-spec.md#서버-multipart-제어-api-test-전용-실제-통합-검증-미완료), 상태/보류는 [상태 모델](../state-model.md#test-서버-multipart-진행권-159--v20-통합-검증-미완료), 컬럼과 보존은 [ERD](../erd.md#test-multipart-서버-진행권-159--v20)를 따른다.

### 설계 판단과 한계

- 새로운 테이블/범용 작업 엔진 대신 기존 전송 행의 nullable plan/operation/manifest/receipt를 사용했다. 진행권 예약 커밋 이후 외부 호출하고 새 TX에서 현재 권한을 재검사한다. CREATING/COMPLETING/ABORTING의 중복은409이며 자동 새 Create를 보내지 않는다.
- 저장소 자동 제어 재시도를 비활성화했다. 응답/commit 불명은 HELD를 시도한다. DB 장애로 보존 자체가 실패하면 pending 진행권이 남을 수 있으며 이를 완료로 해석하거나 자동 재개하지 않는다. 원 오류와 suppressed 보존 실패를 남긴다.
- ListParts SHA null은 #154/#155에서 관측된 값이다. 이번 구현도 null만으로 승인하지 않는다. 지원되는 번호/크기/ETag/대상 일치에 더해 checksum-bound UploadPart, Complete part checksum/예상 COMPOSITE, Complete 응답 COMPOSITE·정확 version, 그 version HEAD의 크기·COMPOSITE가 모두 필요하다. 이 연쇄는 신규 서비스에서 아직 실제 검증되지 않았다. 이전 독립 spike의 성공으로 대체하지 않는다.
- 단일 ListParts 응답이 truncated면 HELD로 멈춘다. 현재 pagination은 미구현이다. AWS의 최대10,000파트 입력 형식 지원과 전체 파트 수의 실제 Complete 지원을 혼동하지 않는다. 기존 TEST 파일 상한은 별도로 적용된다.
- whole-file SHA는 신뢰 관리 Worker 주장이고 COMPOSITE와 별도다. 서버 full GET/파일 형식 검증을 수행하지 않는다. ETag를 SHA로 해석하지 않는다.
- 삭제 후 append는 기존 HELD 원장에 관측 하나만 보강한다. 객체/세션을 정리하지 않는다. 서로 다른 관측이나64KiB projection 초과는 덮어쓰지 않고 보존 실패다. typed cleanup/자동 GC나 보존 완료를 뜻하지 않는다.
- 단위의 트랜잭션 대역은 실제 PostgreSQL Lock/commit/삭제 경합의 증거가 아니다. SDK 대역은 실제 SeaweedFS의 응답/서명 검증 근거가 아니다. 특히 취소/만료 후 외부 응답, JDBC commit unknown 및 실제 crash 복구는 미검증이다.

## 수행한 테스트

- Java 관련86건 PASS: 새 Multipart plan6, service9, MockMvc HTTP4, fixture 준비3과 기존 단일 PUT/verify/finalizer/HTTP 결과/후보/삭제 보호64건. 실패 주입은 저장소·트랜잭션·Worker 호출 대역이다.
- Python 소유권 순수 테스트4건 PASS. 일반 `unittest` 모듈 경로 호출은 import 오류였으며 아래 discover 명령으로 올바르게 실행했다.
- `:output-validation:jar`, 서버/Worker 클래스와 진단 클래스패스 컴파일 PASS. 한 차례 필요한 URI import 제거로 컴파일이 실패했으며 복원 후 최종 회귀가 통과했다.
- 실제 새 PG17+SeaweedFS4.55+서버 JVM+클라이언트 JVM 실행은 **FAIL**이다. migration/서버 준비 뒤 claim 전에 중단했고 Multipart API/part PUT/Complete/HEAD/Abort 요청0이다. 이전 #154의 실제 성공과 분리한다.

```powershell
.\gradlew.bat :server:test --tests '*Multipart*Test' --tests '*ResultTransferTest' --tests '*ResultTransferVerifyEvidenceTest' --tests '*ResultTransferFinalizeServiceTest' --tests '*ResultTransferPutHttpTest' --tests '*ResultTransferVerifyHttpTest' --tests '*ResultTransferFinalizeHttpTest' --tests '*ResultCandidateHttpTest' --tests '*OutputHttpTest' --tests '*JobDeletionStorageTest' --tests '*JobDeletionPendingStopTest' --no-daemon --max-workers=1
python -m unittest discover -s scripts -p test_verify_server_multipart.py
```

기존 전체 Java/PG 통합 회귀를 새로 수행한 것은 아니다. PULL/HTTP_DISK 기본값과 TEST flag, 기존 PUT/Worker/Reader/최종 완료 정책은 변경하지 않았다.

## 실제 입력·자원 및 보존

기존 소유 manifest/EXR은 읽기 전용으로 확인 후 새 루트에 복사했다. 실제 Cycles CPU 생성 EXR은13,685,571바이트, SHA256 `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`다. 예정 plan은5,242,880 +5,242,880 +3,199,811바이트다. part 파일만 만들었고 전송하지 않았다. Blender 신규 렌더/WorkerApplication은 실행하지 않았다. 초기 Project/Job/Task는 전용 DB의 SQL fixture이며 후속 상태 변경은 실제 제품 API로 수행할 계획이었다. 물리적 종료된 Blender를 실증한 것이 아니다.

시작 전 C 약25.6GB/E463GB, Docker 엔진29.1.2와 실행 중 기존 컨테이너0개를 확인했다. 새 UUID 자원만 생성했다. PG17 메모리512MiB/tmpfs192MiB, Seaweed4.55 메모리768MiB/tmpfs256MiB, 서버/클라이언트 JVM heap512/256MiB·ActiveProcessorCount1을 사용했다. 유한 상한은600초/호스트 새 파일128MiB였다. 실제 호스트 잔여27,382,598바이트,22.625초이며 실패 원본과 작은 입력/part는 재확인용으로 보존한다. 비공개 원시 로그는 커밋하지 않는다.

SeaweedFS 이미지 digest는 `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`, SDK는2.59.10이다. 새 컨테이너2개 제거, Windows Job 닫힘, private credential/args 파일 제거를 영수증으로 확인했다. 기존 컨테이너·볼륨/이미지·원본은 건드리지 않았다. 컨테이너 회수는 버킷 객체 GC 검증이 아니다. S3 객체/version DELETE·권한 공격 요청0이며 기존 플랫폼 BLOCKED gate를 유지한다.

## 다음 서버 검증 gate

이 PR은 Draft로 검토하고 실제 완료 주장은 보류한다. 새 실행 승인을 받은 뒤 수정된 초기 Heartbeat로 한정 재검증해야 한다. 실제 PG의 기존 PUT/null 컬럼 호환·V20 신규 행, checksum-bound UploadPart, strict Complete→exact HEAD→VERIFIED, duplicate rowVersion/updatedAt 불변, Abort와 실제 delete 동안의 late receipt CAS를 확인해야 한다. 과거 실패를 삭제/재해석하지 않고 새 run의 증거를 남긴다. 이 gate 이전에 P1-2 Worker 자동 업로드/재시작 저널이나 Multipart Output finalizer로 확대하지 않는다. GC·권한/버전 삭제 공격 재실행·대형 벤치마크·운영 활성화는 별도 범위다.
