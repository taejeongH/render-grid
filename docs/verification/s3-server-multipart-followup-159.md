# 서버 Multipart 실제 재검증 — 정상 VERIFIED 통과, 전체 실행 FAIL

## 결과와 남은 gate

이 문서는 이 run의 부분 PASS/전체 FAIL을 보존한다. 이후 별도 승인된 [남은 Abort·삭제·late receipt 실행](s3-server-multipart-gates-159.md)은 PASS했으며, 이 문서의 과거 실패/미실행 결과를 변경한 것은 아니다.

**NORMAL Multipart의 Create→3파트 PUT→Complete→exact version HEAD→PG VERIFIED/COMPLETED는 실제 통과했다.** 동일 완료 재요청과 다른 manifest 거부 뒤 영속 행도 변하지 않았다. 그러나 다음 취소/삭제 fixture 단계에서 비204 삭제 응답을 받아 승인된 단1회 실행을26.25초에 중단했다. **전체 run은 FAIL이며 Abort와 삭제 중 late receipt CAS는 NOT TESTED**다. 성공 단계만으로 P1-1 전체 완료·운영 활성화·Worker 연결 완료를 주장하지 않는다.

run은 `088a5434a0cc486797cf114abc3573cb`다. [별도 raw projection](server-multipart-159-followup-evidence.json)에 preflight 원장, 실제 HTTP/SDK 관측, DB projection, 자원 영수증 및 원시 파일 SHA를 저장했다. 최초 `91c573d284264fefb0ff5abbe822f61f`의 JSON/원시 해시는 그대로이며 [최초 실패 기록](s3-server-multipart-159.md)을 대체하지 않는다. 이번 승인에서 실제 실행1회, 실패 뒤 실제 추가 실행0이다.

## 실제 정상 경로

| 단계 | 실제 관측 |
|---|---|
| fixture 준비 | 기존 register→idle Heartbeat→claim→start와 파일 fixture의 stopped API. 실제 WorkerApplication/Blender 프로세스 실행은0 |
| Create | 제품 API200, 서버 transfer/key/uploadId 관리. 불변 계획과 part URL은 제품 서비스가 생성 |
| UploadPart | 순서1/2/3 각각 PUT200, 한 번씩 전송. 실제 part ETag를 ordered manifest에 사용 |
| ListParts | 실제3파트, 크기·ETag 일치, truncated=false. checksumSHA256은 **세 개 모두 null** |
| Complete | 실제200, `checksumType=COMPOSITE`, 예상값과 응답값 일치, 응답 version 확보 |
| exact HEAD | Complete 응답의 그 version만 HEAD200, 크기13,685,571, 같은 COMPOSITE/type/version |
| PG 검증 기록 | state=VERIFIED, operation=COMPLETED, row_version=4, exact version/COMPOSITE/Worker whole SHA 분리 저장 |
| 동일 Complete | API200, 행의 version/checksum/receipt/rowVersion/updatedAt 동일, complete/head gateway 추가 진입0 |
| 다른 manifest | ETag를 바꾼 요청409 OUTPUT_CONFLICT, 위 행/시각 불변 |
| 기존 최종 확정 | Multipart를 기존 finalize로 보낸 요청409 OUTPUT_CONFLICT. Task RUNNING 확인, RenderOutput0 |
| 과거 nullable 형태 | 기존 컬럼만 쓴 별도 SQL PUT fixture를 V20에서 재조회. upload_mode=PUT이고 새 plan/operation/receipt는 null |

실제 Complete와 HEAD의 정확한 version은 `6712a357a1977f7431426b595e05c93f`다. 두 응답의 storage checksum은 `UtVjpHZ09dNSOAzfUmvydZwHrd62aCjX3dyYunMnHOA=-3`이다. 이는 아래 whole SHA와 다른 **파트 digest들의 COMPOSITE**다. FULL_OBJECT로 저장하거나 이 값에서 whole SHA를 유도하지 않았다. ListParts null 검사를 단순 제거한 것이 아니라 고정 계획의 checksum-bound 파트 요청, ordered Complete의 파트 SHA와 예상 COMPOSITE, 응답 명시 타입/값 및 정확 버전 HEAD를 모두 연결했다. 실제 성공 입력에서의 검증이며 이번에 변조된 바이트나 storage 오류를 실측한 것은 아니다.

TEST 서버 proxy는 외부 제어 메서드의 진입/반환과 transactionActive를 고정 필드만으로 기록했다. 실제 Create/List/Complete/HEAD의 DB transactionActive는 false였다. `S3PutGateway.getVersion` 진입은0이며 이 진단의 서버 full-object GET 경로는 사용하지 않았다. 이는 gateway 호출 관측이고 NIC 패킷 센서나 SDK 내부 개별 HTTP attempt 관측은 아니다. GetBucketVersioning 같은 제어 HTTP GET을 객체 본문 GET과 혼동하지 않는다. 관측 파일 쓰기 비용을 포함하므로 성능 비교 수치로 사용하지 않는다.

## 삭제 단계 실패의 사실과 코드 분석

실제 마지막 단계는 `DELETE_AFTER_VERIFIED`다. cancel 응답202를 기록한 뒤 삭제 함수가204와 다른 응답을 받아 `IllegalStateException`으로 중단했다. 당시 삭제 helper는 응답 body/status를 버렸으므로 **정확한 DELETE 상태 코드와 오류 코드는 미측정**이다. 원 로그에도 이를 복원할 근거가 없어409라고 꾸미지 않는다. cleanup 전 DB projection에는 VERIFIED Multipart 행과 legacy PUT fixture 행이 남고 HELD0/Output0이었다. 당시 Job/Task/Attempt 상태별 snapshot은 없어 사후 추정하지 않는다.

실행 소스에는 cancel 후 `cancelled` API 확인 없이 즉시 삭제하는 fixture 누락이 있었다. 코드상 `TaskCancellationService.cancel`은 실행 중 Job을 CANCELLING으로 두고, `confirm`이 현재 Attempt/Task 취소와 집계를 확정한다. `ResultCandidateService.confirmStopped`의 physical-stop 기록은 그 취소 확인을 대체하지 않는다. `JobDeletionService.deleteLockedJob`은 종료 Job 상태와 pending stop을 검사하므로 즉시204를 기대한 fixture는 기존 계약과 맞지 않는다. 이것은 **소스에 근거한 fixture 원인 분석**이며 실제 응답/Job snapshot이 없는 부분을 검증 완료로 해석하지 않는다. 제품 결함은 확인되지 않아 제품 코드는 수정하지 않았다.

후속 진단은 파일 fixture의 기존 `cancelled` API를 확인한 뒤 삭제하도록 수정했다. 실제 렌더를 중단했다는 주장은 하지 않는다. 삭제 응답의 상태/공통 오류 코드와 cleanup 전 Job/Task/Attempt projection도 추가했다. 취소 확인 성공/불일치 거부2개는 순수 호출 대역으로만 통과했으며, **이 수정 이후 실제 실행은 하지 않았다.** 실제 Abort/late CAS 재검증에는 별도 실행 승인이 필요하다. 삭제 가드를 완화하거나 DB 상태를 직접 바꾸지 않는다.

## 입력·실행 원장·자원

동일한 기존 소유 Cycles EXR13,685,571바이트와 SHA `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`를 읽기 전용 검사 후 새 루트에 복사했다. 세 파트는5,242,880/5,242,880/3,199,811바이트다. 각 SHA와 ETag는 raw projection에 있다. 신규 Blender 렌더, padding, Worker 생산자 Multipart 연결은0이다. 초기 Project/Job/Task와 legacy PUT 행만 명시적 SQL fixture이며 이후 등록·배정·시작·전송·취소는 실제 제품 API다.

실행 기준 commit은 `efcce40ae73b6609d8c6738853a861c22f745736`, 진단 보강이 미커밋인 상태였다. 자원 생성 전에 run/commit/dirty 여부/입력·파트 SHA/실행 도구와 제품 서비스·gateway·V20 SHA를 preflight 파일로 고정했다. 최종 문서 커밋은 이 실행 기준과 다르다. 실패 뒤 수정한 fixture와 추가 DB projection은 당시 실행 도구 SHA와 다르므로 새 실측으로 취급하지 않는다.

PG17 메모리512MiB/tmpfs192MiB, SeaweedFS4.55 메모리768MiB/tmpfs256MiB, CPU각1, 서버/클라이언트 JVM heap512/256MiB 및 ActiveProcessorCount1을 사용했다. 상한600초/새 호스트파일128MiB 안에서 실제26.25초와27,390,261바이트를 기록했다. SeaweedFS digest와 SDK2.59.10은 기존 조건이다. 이 값은 부하/성능 벤치마크가 아니다.

소유 컨테이너2개 제거와 Windows Job 닫힘, private credential/args 제거를 확인했다. 소유 PID14668/22524는 종료됐다. 작은 입력/파트·원시 로그/근거 파일은 새 소유 루트에 보존하고 credential/URL/개인 절대 경로 원문은 커밋하지 않았다. 기존 컨테이너·볼륨·다른 worktree는 변경하지 않았다. 컨테이너 회수는 제품 GC 검증이 아니다. 객체/version DELETE·권한 공격 요청0, 기존 플랫폼 BLOCKED 유지다.

## 단위 검증과 후속 범위

이번 실행 전 Multipart 관련 Java22개와 Python4개 PASS, 실행 후 취소 확인 계약2개를 더해 관련 Java24개/Python4개 PASS다. 이전 PR의 기존64개 회귀는 이번에 불필요하게 다시 실행하지 않았으며 기존 결과와 구분한다. 검증기 JAR, 서버/Worker 클래스·진단 클래스패스 컴파일과 정적 검사를 통과했다. 서비스나 S3 정책, timeout, 상태 전이와 스키마의 추가 변경은 없다.

남은 우선 gate는 서버 Abort, 실제 취소 확인 후 삭제, 외부 Create 진행 중 도메인 삭제와 late receipt CAS/중복 관측 보존이다. CANDIDATE Multipart 실제 자격·만료/취소 경쟁, 저장소 오류/Complete 응답 유실/DB commit unknown은 대역과 구분해 미검증으로 둔다. V19 기존 데이터가 있는 전체 migration을 검사한 것도 아니다. Multipart 최종 Output, Worker 재시작/저널, 대형 전송/성능, 운영 활성화는 이번 결과로 완료되지 않으며 P1-2 확대로 대신 해결하지 않는다.
