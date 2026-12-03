# Multipart Complete 응답 불명 뒤 실제 Worker HELD 검증 (#159)

## 결론: 보존 안전성 PASS, 자동 완료 BLOCKED

실제 run `2ab82c1ed56a41d593b3253bc4651dba` 한 번은 **54.437초 SAFETY_PASS_HELD_AUTOMATIC_COMPLETION_BLOCKED**다. 실제 SeaweedFS Complete 성공과 정확한 버전 HEAD, 서버 VERIFIED DB commit 뒤 Complete API 응답을 Worker에 전달하기 전에 TEST proxy로 보류했다. COMPLETE_STARTED 영수증과 렌더 종료를 확인하고 자기 Worker를 OS 강제종료·재기동했다.

서버는 VERIFIED/COMPLETED를 유지하지만 Worker는 version을 받지 못했으므로 COMPLETE_STARTED/held=true로 원본을 보존했다. 추가 Create/Complete/HEAD/GET/finalize/claim/HTTP fallback을 추측 실행하지 않았고 Output0/Job·Task·Attempt RUNNING, 새 Worker slot0이었다. **결과를 자동으로 완료한 검증이 아니다.** 안전하게 멈춘 상태와 기능 재개 불가를 구분한다.

제품 변경0, 새 상태조회·복구 API0이다. [원시 SHA와 sanitized evidence](worker-multipart-complete-unknown-159-evidence.json)는 신규 파일이며 이전 자료는 변경하지 않았다. main은 PR#181 squash `dbf94434afffccc86358621dc3533c9c92c8ba75`, 실행 소스는 clean `865e85da37934273d40d317fa4de805579abcd40`다. 최종 문서 커밋과 구분한다.

## 경계와 실제 상태

기존 WorkerRestartProxy에 `MULTIPART_COMPLETE_RESPONSE` 단발 경계를 추가했다. 실제 서버의200 응답을 읽은 뒤 전달을 보류한다. 따라서 Complete 요청 전 차단이나 DB commit unknown이 아니다. 서버의 ResultTransferMultipartService는 ListParts/Complete/exact HEAD를 TX 밖에서 호출하고, 짧은 재검사 TX에서 VERIFIED/COMPLETED를 커밋한 뒤200을 반환한다. 테스트는 별도 DB 조회로 이 commit을 확인했다.

| 항목 | 실제 관측 |
|---|---|
| 서버 transfer | VERIFIED / MULTIPART / COMPLETED, rowVersion4 |
| exact version | `67125c6db5c928ec1b03510830746ed9` |
| Storage COMPOSITE | `bztwhyX65dAg8WA7YBpviCLz6z5fr3MEQbeLj/4CKSc=-3` |
| 서버 receipt | COMPLETE/uploadId/version/type/COMPOSITE/ListParts3건 보존 |
| Worker kill 전 | COMPLETE_STARTED/notheld,3part ETag 있음, exactVersionId/composite null |
| Worker 재기동 뒤 | COMPLETE_STARTED/held=true만 변경, 나머지 영수증 필드 불변 |
| 원본 | 파일·whole SHA 보존, ACK/정리 안 함 |
| 최종 Task 상태 | Output0, Job/Task/Attempt RUNNING |

서버 receipt의 ListParts checksumSHA256 null은 실제4.55 반환을 그대로 보존했다. 서버가 이미 알고 있는 version/COMPOSITE를 Worker 파일에 직접 주입하거나 최신 HEAD로 추측하지 않았다. COMPOSITE는 whole SHA가 아니다. 로컬 version null은 정보가 전달되지 않았다는 뜻이며 Storage에서 버전이 생성되지 않았다는 뜻이 아니다.

## 실제 프로세스와 파일

WorkerApplication은 별도 JVM으로 실행하고 새 Blender5.2.3 LTS가 외부 에셋 없는 factory scene을 CPU1thread/1sample/512²/FLOAT/NONE/13채널로 실제 렌더했다. 기존 결과 파일을 복사해 대체하지 않았다. 초기 Project/Job/Task와 archive 연결만 SQL fixture다.

- 파일 **13,685,767B**, whole SHA **`31efe41da5c2c11c3374c92072bf06ac1e579c3bfe76cc6a298fcf4cbf18c016`**.
- part 크기5,242,880/5,242,880/3,200,007B, 각 SHA/ETag는 evidence에 보존했다.
- 실제 EXR 헤더는5 image part/13FLOAT/NONE/512²이다. 모든 AOV 픽셀을 사후 재디코딩한 것은 아니다.
- 첫 Worker PID19236/start `2026-12-03T04:21:06.242Z`.
- 실제 Blender PID11756/start `2026-12-03T04:21:08.727Z`. kill 전 OS 종료와 서버 execution_stopped/exit0를 확인했다. 허용 conhost 이외 미확인 생존 자식은 없었다.
- 서버 VERIFIED updatedAt `2026-12-03T04:21:15.168673Z`.
- Worker kill 요청 `04:21:15.234422Z`, 종료 확인 `04:21:15.234944300Z`, 새 PID24068 시작 `04:21:15.251Z` (모두 UTC).
- receipt SHA `9c66c86fe6f5955b9c5aff60e6aac8b64df785b4e6c64cc55a8a80de4fae1253`가 OS kill 전후 동일했다. 재기동 뒤에는 의도한 held flag만 바뀌므로 전체 문서 SHA 불변을 요구하지 않는다.

새 등록 ID2와 기존 저널 소유 ID1을 구분했다. 소유권·Lease/current Attempt를 복원하거나 server version을 임의로 채우지 않았다. 실제 Worker OS 종료·재기동이며 TEST proxy 응답 미전달이라는 제어된 네트워크 경계다. 전원 장애/OS 전체 crash/임의 패킷 drop을 시험한 것이 아니다.

## 보류 뒤 요청 차단의 관측 범위

held=true를 확인한 뒤 **3,000ms** 창 동안 API/SDK 카운터와 DB transfer snapshot을 비교했다. 서버 rowVersion4/updatedAt/receipt/version/COMPOSITE는 그대로였다. 이 유한 창의 결과를 무한 시간 보장으로 확대하지 않는다.

- 내부 API 누적 count: initial CLAIM1/CANDIDATE_CHECK1/MULTIPART_CREATE1/MULTIPART_COMPLETE1, 재기동 뒤 증가0. 최초 CANDIDATE_CHECK는 정상 제출 판단이며 CANDIDATE Multipart 채택이 아니다.
- FINALIZE/HTTP_OUTPUT count0. 새 claim 서비스 반환 증가0, 새 Worker available_slots0.
- SDK 누적 requireVersioning2/create1/list1/complete1/headVersion1, 재기동 뒤 증가0. getVersion0, Reader도 호출하지 않았다.
- 원본과 receipt는 남았다. Output 확정/ACK/정리/다음 claim은 수행하지 않았다.

기존 관측기는 해당 SDK 호출이 DB TX 안이면 실패시키며 통과했다. 카운터는 고정 label만 저장하고 원시 URL/인증 정보는 수집하지 않는다. wire 패킷/바이트 또는 Storage 내부 I/O 계측이 아니다.

## 테스트·자원·한계

Java17개(서버 단발proxy1/물리 종료 Safety2/관측3, Worker submission11), Python 소유권4개가 PASS했다. 단발 proxy 단위는 새 Complete response 경계에서도 backend 성공 뒤 보류하고 두 번째 요청은 통과하는 것을 확인했다. 기존 HELD/누락 version/새 Create 금지/충돌 단위도 포함한다. 하네스의 Jackson readTree(File) 비검사 예외를 IOException으로 catch한 사전 컴파일 오류는 Files.readString의 정확한 검사 예외 처리로 수정했고 최종 컴파일/Worker 배포/JAR는 PASS다. 실제 실험 실패/재실행은 없었다. 과거 전체 HTTP/단일 PUT 회귀는 기존 근거를 재사용했으며 이번에 전체 실행한 것으로 합산하지 않는다.

600초/호스트128MiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB, CPU각1/Windows Job전체3GiB 예산이었다. 실행 전 C20.19GB/E463.10GB/가용 RAM 약40.2GiB·기존 실행 container0을 확인했다. 실제54.437초/14,066,272B이며 새 자기 컨테이너2개/Windows Job/credential을 회수했고 cleanup error0이다. 기존 DB/볼륨/자료를 변경하지 않았다. Storage 권한·version DELETE 공격과 GC 요청0, 운영 HTTP_DISK/PULL/S3 TEST 기본값 유지다.

이후 Lease 만료/재할당과의 실제 장시간 경합, CANDIDATE Multipart, 대형 전송/성능, 운영 활성화는 미검증이다. 로컬 HELD를 자동 해제하거나 server status를 조회해 복구하는 새 기능은 구현하지 않았다. 그런 후속 설계는 정확한 transfer/owner/version/proof와 취소·삭제/재할당 경계를 별도 검토해야 한다. 이번 작업에서 착수하거나 새 이슈를 만들지 않았다.

## 재현 준비

`:worker:installDist :server:compileTestJava :output-validation:jar` 준비 뒤 BLENDER_EXECUTABLE, TEST_WORKER_MULTIPART_COMPLETE_UNKNOWN=true, 신규 WORKER_S3_RUN/짧은 WORKER_S3_RUN_ROOT를 명시해 `python -B scripts/verify_worker_s3.py`를 실행하는 전용 모드다. raw secret/서명 URL/개인 절대 경로는 공개하지 않는다.
