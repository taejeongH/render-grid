# 서버 Multipart 남은 gate — Abort·취소 후 삭제·late receipt PASS

## 결과

사용자 승인에 따른 remaining-gates 모드 **단1회가 PASS**했다. 실행 ID는 `56c71f7133fa43beaf49182def8b31e2`, 실제24.828초다. 정상 part 업로드/Complete는 반복하지 않고 [이전 정상 검증](s3-server-multipart-followup-159.md)을 재사용했다. 이번에는 새 전용 PG17/SeaweedFS4.55와 실제 서버·클라이언트 JVM에서 미완료 Abort, 취소 확인 후 삭제, Create 응답과 도메인 삭제의 경계를 검사했다. [원장·DB·HTTP·자원 근거](server-multipart-159-gates-evidence.json)를 별도 보존했다.

과거 `91c573d284264fefb0ff5abbe822f61f`의 초기 Heartbeat FAIL과 `088a5434a0cc486797cf114abc3573cb`의 정상 검증 후 삭제 fixture FAIL은 원시 SHA까지 그대로다. 이전 run 전체를 PASS로 재분류하지 않는다. 이번 추가 승인 안에서 실제 실행1회이며 추가 실행은 없다. 제품 코드/상태 정책/설정/timeout 변경은0이다.

## 고정한 실행 순서와 실제 결과

| 경계 | 실제 근거 |
|---|---|
| 별도 미완료 upload 세션 생성 | API200, ISSUED/READY, uploadId 있음, versionId null, rowVersion2 |
| 서버 Abort | API200, 실제 AbortMultipartUpload 호출 정상 반환, HELD/ABORTED, versionId null, rowVersion4 |
| 중복 Abort | API200. rowVersion4·updatedAt·uploadId·receipt 전후 동일. 서버 abort gateway 진입은 총1회 |
| 취소 확인·첫 삭제 | cancel202→기존 cancelled API 확인→DB Job/Task/Attempt 전부 CANCELLED→DELETE204 |
| 삭제 소유권 | live Job/transfer 없음. HELD snapshot에 ABORTED·동일 uploadId/receipt 보존 |
| 두번째 Create | 실제 저장소 Create가 반환한 뒤 TEST proxy의 서비스 반환을 latch로 보류. DB는 ISSUED/CREATING, uploadId null |
| Create 진행 중 취소·삭제 | 기존 cancelled 확인 뒤 DB 세 상태 CANCELLED를 확인하고 DELETE204. 원 transfer/Job 제거와 기존 HELD snapshot 생성 확인 |
| 늦은 응답 해제 | 원 요청은503 RESULT_TRANSFER_UNAVAILABLE. 삭제된 권한을 부활시키지 않고 uploadId를 기존 HELD의 late_multipart_receipt에 추가 |
| CAS 반복·오류 결합 | 동일 receipt 저장 성공. 다른 receipt/bucket/key/operation은 각각0행. 현재 JSON 내용은 바뀌지 않음 |
| 최종 DB | live Job/Task/transfer0, HELD2, RenderOutput0 |

첫 Abort의 updatedAt은 DB 표시 그대로 `2026-12-02 16:30:37.650187`이며 중복 전후 동일했다. 이 값의 시간대 변환을 추정하지 않는다. Abort의 실제 S3 HTTP 응답 코드는 별도 센서로 수집하지 않았고 SDK 정상 반환과 서버 API200을 구분한다.

이번 Race는 **실제 Create 네트워크 응답 후, 제품 서비스가 응답을 받기 전 TEST proxy가 멈춘 경계**다. 네트워크 패킷 유실이나 JDBC commit unknown, 동시에 두 DB Lock을 기다리는 비결정적 경쟁을 실증한 것이 아니다. 실제 제품 API/TX가 진행권을 커밋하고 취소·삭제를 처리했으며, SQL로 Job/Attempt 상태·시간·Lease/current attempt를 바꾸지 않았다. 초기 Project/Job/Task만 이전과 같은 전용 SQL fixture다.

삭제 전 DB의 execution_stopped_at은 파일 fixture의 기존 stopped 호출로 기록됐다. stop_confirmed_at은 **실제 null**이다. cancelled API의 취소 확정과 일반 stop_requested/stop_confirmed 흐름은 서로 다르다. 이번에 실제 Blender PID를 중단하거나 Worker의 물리적 STOP을 실증한 것은 아니다. WorkerApplication/신규 Blender 실행은0이다.

## HELD 원장의 의미

Create 응답 이전 snapshot의 원 필드는 응답 이후에도 같았다. `(source_snapshot - 'late_multipart_receipt')`를 원 snapshot과 비교했다. 원 multipart_upload_id는 null을 유지하고, 늦게 알게 된 실제 uploadId는 별도 late_multipart_receipt에만 남는다. 원 소유권을 바꾸거나 삭제된 도메인을 다시 만들지 않는다.

CAS의 네 음성 검사는 신뢰된 테스트 코드가 **자기 전용 PG의 repository를 직접 호출**한 것이다. Worker 권한 공격/S3 bucket 접근·삭제 시험이 아니며 실제 S3 요청을 보내지 않았다. 동일 receipt 반복은 JSON 내용에 대한 멱등성을 확인했다. held 테이블에는 rowVersion이 없고 동일 값 UPDATE의 MVCC 쓰기 자체를0으로 측정한 것은 아니다. 자동 정리 판정으로 해석하지 않는다.

늦은 Create는 서비스가 uploadId를 영속 결합하기 전에 도메인이 삭제된 경우다. 실제 미완료 업로드 세션의 소유권을 HELD로 보존하며 **자동 Abort/GC는 하지 않았다.** 테스트 컨테이너 회수로 사라지는 disposable 저장소와 제품의 객체/세션 정리 성공을 혼동하지 않는다. 이번에도 object/version DELETE·권한 공격 요청0이며 기존 플랫폼 BLOCKED gate를 유지했다.

## 실행 원장·자원·단위 검증

실행 기준 commit은 `44ee941a6cfba60fb883695551ab7a4faba59837`이며 remaining-gates 진단3파일의 미커밋 수정이 있었다. 컨테이너 생성 전에 run/commit/dirty 여부와 도구·제품 서비스/gateway/V20 SHA, 고정 입력/part SHA를 원장에 기록했다. 최종 문서 커밋과 실행 시점을 분리한다. 제품 서비스/gateway/V20 해시는 앞선 실제 정상 검증과 동일하다.

이전 소유 EXR13,685,571바이트와 whole SHA `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`를 읽기 전용 검사 후 새 루트로 복사했다. 파트 계획/SHA는 같은 값이며 **이번 part PUT0, Complete0, HEAD0, object GET0**이다. 서버 gateway 관측은 Create2회/Abort1회/GetBucketVersioning2회이며 모두 DB TX 밖이었다. 내부 HTTP attempt/NIC 패킷을 측정한 것은 아니다.

새 고유 이름/loopback 포트/버킷·credential, PG512MiB/tmpfs192MiB, Seaweed768MiB/tmpfs256MiB, CPU각1, JVM heap512/256MiB·ActiveProcessorCount1을 사용했다. 상한600초/호스트 새 파일128MiB 안에서24.828초·27,404,539바이트를 기록했다. 컨테이너2개 제거, 소유 Windows Job 닫힘, private credential/args 제거를 확인했다. 작은 원시 근거·입력만 새 소유 루트에 보존했다. 기존 DB/컨테이너·볼륨/다른 worktree/이전 raw는 변경하지 않았다.

관련 Java26건과 Python 소유권4건 PASS, 검증기 JAR·서버/Worker 클래스·진단 클래스패스 컴파일 및 정적 검사 PASS다. 취소 확인5건에 terminal 선행조건2건을 더한 대역 테스트를 실제 실행 전에 수행했다. 이전 정상의 nullable PUT SQL fixture와 기존 HTTP/PUT64개 회귀 근거는 재사용했다. 이번에 실제 HTTP PUT나 legacy 전체 migration을 다시 실행하지 않았다.

## 리뷰 및 후속 범위

이번 승인에서 지정한 최소 Abort/삭제/late receipt gate는 통과했다. 다만 CANDIDATE Multipart 실제 자격·Lease/회차/secret 실패 경쟁, 실제 프로세스 crash/JDBC commit unknown, 네트워크 유실, 기존 데이터가 있는 migration 전체, ListParts pagination 및 대형 전송은 완료하지 않았다. 기존 대역 부정 행렬과 이번 실제 정상·제어된 경쟁을 구분한다.

Multipart 최종 RenderOutput/Task/Job 확정, 실제 Worker 전송·재시작 저널, GC·버전 삭제/보존 권한과 운영 활성화는 이번 결과의 대상이 아니다. 운영 HTTP_DISK/PULL 및 S3 TEST 기본 OFF를 유지하며 사용자 리뷰 전 후속 작업을 시작하지 않는다.
