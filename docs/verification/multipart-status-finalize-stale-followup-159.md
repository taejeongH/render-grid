# PR184 B-only: status 전달 후 실제 취소와 finalizer 재검사

## 결론과 이전 실행 보존

별도 승인된 신규 run `995d46d3b6674b10a8f3c763d02e2f69`는 **67.109초 SAFETY_PASS_HELD**다. A의60초 Lease 만료를 반복하지 않고 B만 실행했다. 실제 status200을 보류한 뒤 Job 취소202를 커밋하고 원 status 응답을 Worker에 전달했다. Worker의 실제 finalizer 요청에 서버가409/TASK_OWNERSHIP_INVALID를 반환·전달한 뒤 FINISH_STARTED/held=true, 원본 보존, Output0과 claim 차단을 확인했다. 완료 성공이 아니라 취소 이후 잘못 확정하지 않는 안전성 PASS다.

기존 [151.563초 전체 FAIL/A 안전 PASS/B 하네스 FAIL](multipart-status-finalize-stale-159.md)과 원시 evidence는 그대로 보존했다. 원장 SHA 불변도 확인했다. [신규 raw SHA와 sanitized evidence](multipart-status-finalize-stale-followup-159-evidence.json)는 별도 파일이다. 실제 실행 소스는 clean `cc9479dc82fbad81eed4573f66b3ff62b1d8df3a`이며 이후 문서 커밋과 구분한다. 제품 변경은0이다.

## 정확한 하네스 수정

리뷰에서 기존 STATUS_RESPONSE가 latch 해제 뒤에도 `blockAndDrop`으로 응답을 버리는 사실을 확인했다. 따라서 이전 held flag의 조기 판정만 보완해서는 원하는 B 경계가 성립하지 않는다. 기존 AUTH/FINALIZE/COMPLETE/STATUS_RESPONSE drop 의미는 유지하고 **STATUS_RELEASE_FORWARD**만 별도로 추가했다.

새 gate는 backend200/header/body를 읽어 보관한 뒤20초 이내 해제를 기다리고 원 응답을 그대로 write/flush한다. 두 번째 요청은 같은 gate를 소비하지 않는다. timeout/interrupt/종료/전달 실패는 고정 실패 label을 남기며 성공 전달로 계수하지 않는다. 기본20초는 유지하고 단위에서만50ms를 주입했다. backend 응답과 proxy 전달 완료의 카운터·UTC시각은 따로 기록한다. Content-Length는 실제 보관 바이트 길이로 전달하며 기존 header 전달 처리를 재사용한다. URL/credential/본문 원문은 진단 로그에 저장하지 않는다.

## 실제 인과 순서

새 실제 WorkerApplication/Blender5.2.3/PG17/SeaweedFS4.55 환경이다. 초기 Project/Job/Task와 archive 연결만 SQL fixture이며 상태/시각을 SQL로 조작하지 않았다. 첫 Complete의 Storage 성공/exact HEAD/VERIFIED commit 뒤 응답은 기존 drop gate로 보류했다. Blender 물리 종료·execution_stopped/exit0와 허용된 자식만 남았음을 확인한 자기 Worker를 OS 강제종료·재기동했다.

| 관측 | 2026-12-03 UTC |
|---|---|
| 첫 Worker | PID26376/start10:09:35.810Z |
| 실제 Blender | PID8776/start10:09:38.807Z, kill 전 종료·server stopped/exit0 |
| Worker kill / 종료 확인 | 10:09:47.098568100Z / 10:09:47.099602400Z |
| 재기동 Worker | PID1100/start10:09:47.107Z |
| status backend200 수신 | 10:09:49.350548700Z, 그때 Worker 전달0 |
| 실제 취소 요청 /202 수신 | 10:09:49.351106400Z / 10:09:49.491361900Z |
| 원 status200 전달 | 10:09:49.492436400Z |
| finalizer backend409 /409 전달 | 10:09:49.764552400Z / 10:09:49.764552400Z |

동일하게 기록된 두 finalizer 시각을 지연0으로 해석하지 않는다. timestamp는 proxy 관측 시각이며 wire ACK 시각이 아니다. 실제 Worker가 전달된 status를 처리해 finalizer를 요청하고, 오류 전달 뒤 FINISH_STARTED/held가 된 후조건을 별도로 확인했다.

finalizer 오류 코드는 **TASK_OWNERSHIP_INVALID**다. source Lease는 before/after `10:10:46.593460Z`로 그대로이고 finalizer 거부 시점에는 아직 유효했다. status 이후 바뀐 실제 Job 상태는 CANCELLING이며 Task/Attempt는 RUNNING이었다. 따라서 이 run은 자연 Lease 만료 A의 반복이 아니라 status와 finalizer 사이 취소 경계를 검증한다. source 권한·Lease·회차·fingerprint/current Attempt를 강제로 바꾸거나 되살리지 않았다.

## 파일·DB·최종 보류

실제 새 Cycles CPU1thread/1sample/512²/FLOAT/NONE/13채널 EXR은 **13,685,768B**, whole SHA **`5fe8b03f55f38fcb14bbd19c2d5bcf308544df21ce46fd7da4a2ffbd20e02434`**다. 종료 후 남은 파일의 읽기 전용 SHA와 헤더(5EXR image part/13FLOAT/NONE/512²)를 확인했다. 모든 AOV 픽셀 재디코딩은 아니다.

status의 실제 PG before/after는 rowVersion4, updatedAt `10:09:46.987121Z`, version `67124968ce3e860b95d3878685699e71`, COMPOSITE `A8Z6wERmsJRi2XBbShIlGaRSnB/UMTdZGlNCKB/mCLQ=-3`가 같았고, 그때 Output0이었다. Worker whole SHA와 Storage COMPOSITE는 다른 근거다.

status를 전달받은 Worker는 같은 transfer/uploadId/plan/manifest에 정확한 version/COMPOSITE를 영속화한 뒤 finalizer를 요청했다. 거부 뒤 로컬은 **FINISH_STARTED/held=true**이며 원본/part ETag/whole SHA를 보존했다. local submission은 PENDING이고 ACK/정리하지 않았다. 최종 Output0, Job CANCELLING/Task·Attempt RUNNING이다. 취소를 최종 CANCELLED로 만드는 중단 확인이나 삭제를 수행한 것은 아니다. 기존 ID 등록 정책대로 새 Worker와 과거 저널 소유를 구분했으며 새 권한을 부여하지 않았다.

## 카운터와 관측 창

- 재기동용 proxy의 요청은 STATUS1/FINALIZE1, backend 응답은200/409 각각1회, 원 응답 전달도 각각1회였다. gateFailures는 비었다.
- 그 뒤3초 유한 창에서 새 Create/Complete/HTTP fallback/CANDIDATE check/claim0, SDK 변화0, 원본 보존과 Output0을 확인했다. source snapshot/lease와 transfer rowVersion/검증 근거는 바뀌지 않았다.
- SDK 누적 requireVersioning2/create1/list1/complete1/headVersion1이며 검증 GET0, Reader는 호출하지 않았다. 각 외부 SDK가 TX 안이면 실패시키는 기존 센서를 통과했다.
- 직접 S3 part PUT 추가 전송의 wire 카운터는 **UNMEASURED**다. API/SDK 카운터를 NIC바이트/물리I/O나 wire 재전송0 측정으로 확대하지 않는다.
- 전달 counter는 proxy write/flush 완료다. TCP ACK 센서는 아니며 클라이언트의 오류 처리/HELD 후조건과 함께 판단했다. 장시간 무한 차단을 보장한 결과도 아니다.

## 사전 단위와 자원

proxy6개가 PASS했다. 원200/header/body 보존·해제 전 미전달·단발 두 번째 정상 응답·종료 시 전달0·50ms timeout 실패와 기존 Complete 성공 뒤 drop 단위가 포함된다. Safety2개와 Python 소유권4개 PASS, Worker Multipart16개의 기존 회귀 근거는 재사용했다(관련 명령에서 UP-TO-DATE). 컴파일/Worker installDist/검증 JAR/diff/JSON/비밀값 금지 확인도 PASS다. 이를 새 전체 suite 실행 횟수로 합산하지 않는다.

기존600초/호스트128MiB, Windows Job전체3GiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB/CPU각1 예산이다. 실행 전 C19.57GB/E462.97GB/가용 RAM 약34.4GiB/container0을 확인했다. 실제67.109초/14,068,133B, 새 자기 컨테이너2개/Windows Job/credential 회수와 cleanup error0이다. 기존 사용자 파일/DB/볼륨/Draft는 변경하지 않았다.

## 한계와 재현

B-only 신규 실행1회이며 이전 A와 실패 B를 덮어쓰거나 재실행하지 않았다. 실제 전원 장애/OS 전체 crash/DB commit unknown/임의 패킷 유실은 아니다. Attempt 재할당/다른 회차/삭제/다중 Worker/CANDIDATE Multipart/대형 성능/운영 활성화는 별도 gate다. GC/권한·version DELETE 공격 요청0, HTTP_DISK/PULL/S3 TEST 기본 OFF는 유지한다. 후속 작업은 자동 착수하지 않았다.

기존 배포물 준비 뒤 BLENDER_EXECUTABLE, TEST_WORKER_MULTIPART_STALE_CANCEL_ONLY=true, 신규 WORKER_S3_RUN/짧은 WORKER_S3_RUN_ROOT로 `python -B scripts/verify_worker_s3.py`를 실행하는 B-only 모드다. 원 secret/URL/개인 절대 경로는 공개하지 않는다.
