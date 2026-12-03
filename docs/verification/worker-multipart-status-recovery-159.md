# NORMAL Multipart Complete 불명 상태 조회 복구 (#159)

## 변경 이유와 범위

이전 [실제 HELD 검증](worker-multipart-complete-unknown-159.md)은 서버에 VERIFIED/exact version이 있어도 Complete 응답을 받지 못한 Worker가 안전하게 보류하는 것을 확인했다. 이번에는 현재 권한과 모든 고정 결합이 같은 NORMAL에 한해 서버의 영속 검증 기록을 읽어 복구한다. 일반 HELD·다른 목적·미완료·서버 HELD는 해제하지 않는다.

신규 run `26db894b169646e08bac9c65961c4a0c` 한 번은 **56.187초 PASS**다. 실제 WorkerApplication/새 Blender 렌더와 전용 PG17/SeaweedFS4.55를 사용했다. 서버의 Complete 성공/exact HEAD/VERIFIED commit 응답을 TEST proxy로 보류한 뒤 Worker를 OS 강제종료·재기동했다. 상태 조회1회로 같은 근거를 복원하고 기존 finalizer/Reader/ACK/다음 claim까지 완료했다. [원시 SHA·sanitized evidence](worker-multipart-status-recovery-159-evidence.json)를 보존했다. 이전 HELD/실패 자료는 변경하지 않았다.

main은 PR#182 squash `3b09959b24217c807613f2b8f9931770ec709366`, 실제 소스는 clean `1bbfbea9148a3968c74282550f0896f5c5be84bd`다. 실행 뒤 요청 예산 보완과 문서 커밋이 있으므로 최종 HEAD 전체가 실제 재검증됐다고 주장하지 않는다.

## 최소 계약

POST status는 URL에 metadata/manifest를 넣지 않고 본문으로 현재 소유권과 불변 결합을 대조하는 **조회 의미의 API**다. NORMAL Worker ID/유효한 현재 Attempt/Lease/회차/fingerprint·Project 삭제/Job 취소/중단 정책을 기존 `requireTransferSource`로 검사한다. 기존 Project→Job 잠금 순서를 위해 짧은 일반 TX를 쓰되 상태 변경/save/flush/S3 요청/URL 발급을 하지 않는다. 읽기 전용 DB 트랜잭션 플래그를 쓰면 PostgreSQL FOR UPDATE와 충돌하므로 조회 의미와 DB TX 설정을 구분한다.

서버가 저장한 metadata/ordered plan/manifest/uploadId, 정상 VERIFIED/MULTIPART/COMPLETED, durable Complete receipt와 COMPOSITE/exact version을 다시 검사한다. 다른 Worker/Attempt/현재 권한/회차/입력·다른 ETag/part SHA/크기/whole SHA/대상은 거부한다. 요청이 버전이나 locator를 임의로 바꿀 수 없고 최신 HEAD/GET으로 추측하지 않는다. 응답은 검증한 요청 binding과 영속 verification만 반환하며 parts URL은 빈 배열이다. 서버 DB를 읽었다고 파일의 전체 SHA/EXR를 새로 검증한 것으로 보지 않는다.

Worker receipt의 targetFingerprint는 query를 제외한 업로드 URL(객체 경로 포함)의 해시다. 서버 storage_target_fingerprint는 endpoint/region/bucket 해시이며 다른 의미다. 실기동 전에 이 차이를 발견해 요청 필드를 `workerUploadTargetFingerprint`로 명시했다. 서버의 기존 storage target/current config 검사는 유지하고 Worker 대상 해시는 서버 소유 bucket/key/root endpoint로 별도 순수 계산한다. **path prefix endpoint는 이번 status에서 fail-closed**다. 기존 업로드 지원 범위를 변경하지 않는다.

Worker는 NORMAL/COMPLETE_STARTED/모든 ETag 있음/로컬 version·COMPOSITE 없음인 기록만 먼저 HELD로 보존하고 현재 조회를 단1회 시도한다. 응답의 binding/transfer/state/operation/type/COMPOSITE/version을 대조한 뒤 dedicated store 메서드가 현재 파일·원본·고정 계획 불변을 확인해 SERVER_VERIFIED로 원자 저장한다. 이 메서드는 일반 save의 HELD 금지를 완화하는 것이 아니다. 이후 기존 FINISH_STARTED→인증 finalizer→ACK 정리를 사용한다. 거부/404/timeout/불명은 원본과 HELD를 보존하고 claim을 차단한다. Create/Complete/part PUT/HTTP fallback/후보 전환은 실행하지 않는다. 조회와 최종 확정 사이 취소·권한 변경은 기존 finalizer가 다시 검사한다.

## 실제 관측

| 항목 | 결과 (시각 UTC) |
|---|---|
| 첫 Worker | PID6960/start `2026-12-03T05:21:56.906Z` |
| 실제 Blender | PID24260/start `2026-12-03T05:21:59.556Z`, kill 전 OS 종료·server execution_stopped/exit0 확인 |
| Worker kill/종료 확인 | `2026-12-03T05:22:06.570439400Z` |
| 재기동 | PID16052/start `2026-12-03T05:22:06.587Z` |
| 신규 등록/저널 소유 | ID2 / 이전ID1 (기존 정책) |
| 새 EXR | 13,685,768B, CPU1thread/1sample/512²/FLOAT/NONE/13채널 |
| whole SHA | `f4d4fa1db5ef0c359b485e50929a140457d9c2a4606ab9879293f800950c347a` |
| exact version | `6712591b90313228a41ebe55419806d3` |
| Storage COMPOSITE | `17aRVrc2cDaLwO/OEfDLInsKLY0Eo/AUL9wv+Gv0mc8=-3` |
| 상태 조회 | STATUS1, DB before/after rowVersion4·updatedAt `05:22:06.508908Z`·version·COMPOSITE 불변 |
| 조회 직후/확정 이전 | 별도 PG 관측에서 Output0 |
| 최종 확정 | FINALIZE1, Output1, Task/Attempt/Job COMPLETED |
| 최종 Reader/로컬 | HTTP200/SHA 일치, ACK 정리, 새 Worker slot1·빈 claim1 |

kill 전 영수증은 COMPLETE_STARTED/notheld/all ETag/exactVersionId null이었다. receipt SHA `dcdc5e3488b8f33bf6f296f5c66d6a9a62fee54a1597141bc8c281d202ca4e9a`가 OS kill 전후 같았다. 실제 재진입의 일시 HELD/SERVER_VERIFIED 파일 순간을 각각 포착한 것은 아니며 상태 조회·최종 확정·저널 제거의 경로와 후조건을 관측했다. FINAL_ACK 순간 파일과 HTTP204 수신의 직접 센서도 없다.

동일 transfer/uploadId를 유지했고 Create1/Complete1/초기 CANDIDATE_CHECK1은 재기동 뒤 늘지 않았다. 초기 check는 정상 제출 판정이지 CANDIDATE Multipart 채택이 아니다. 상태 조회/최종 확정 전후 SDK requireVersioning2/create1/list1/complete1/headVersion1이 같았고 검증 GET0이다. Reader만 HEAD1/GET1을 추가했다. 원격 SDK가 TX 안이면 실패하는 관측기를 통과했다. whole SHA는 관리 Worker claim, COMPOSITE는 Storage 파트 근거로 분리한다.

## 단위·회귀와 실행 뒤 보완

초기 서버 관련45개와 Worker 전체123개가 PASS했다. 이후 metadata/회차/SHA/목적 부정 행렬1개, 상태 오류·timeout 보존1개, 요청 예산1개를 추가했다. 고유 실행 범위는 서버46개/Worker125개다. 서로 겹친 집중 재실행은 합산하지 않는다. 최종 서버 service13개, 결합 보완 시 HTTP 포함17개, Worker 최종 Multipart16/기존 S3 recovery8/HTTP recovery13/retry6의43개 집중 회귀가 PASS했다. Python 소유권4개와 컴파일/JAR/배포/JSON/diff/민감값 금지 확인도 PASS다.

부정 사례는 잘못된 Worker/알 수 없는 transfer·미완료/권한 거부, uploadId/target/manifest·fingerprint/회차/whole SHA/목적 변경, 응답 binding/version/type/checksum/transfer 변조다. Worker403/404/503와5초 HTTP timeout 대역에서는 조회1회 뒤 원본/HELD bytes를 유지하고 finalize하지 않았다. 만료/취소/삭제/재할당의 현재 권한 판단은 기존 도메인에 위임하며 실제 동시 경합 전체를 새로 검증한 것은 아니다.

실제 PASS 뒤 코드 검토에서 status 호출이 Round 생성 전에 실행되어 기존 요청 예산에서 빠지는 점을 발견했다. maxAttempts1이면 status 뒤 finalize를 실행하면 안 된다는 실패 재현 단위를 먼저 확인했다. Round 생성을 앞으로 옮겨 status도1요청으로 계수하도록 최소 수정했고 위43개가 PASS했다. **이 마지막 예산 보완은 단위만 검증했고 실제 재실행은0**이다. 실제 raw/code SHA를 수정하지 않았다. 일반 retry 정책/기본 수치는 바꾸지 않는다.

## 자원과 남은 gate

600초/호스트128MiB, Windows Job전체3GiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB, CPU각1을 적용했다. 실행 전 C20.20GB/E463.05GB/가용 RAM 약39.6GiB/기존 실행 container0을 확인했다. 실제56.187초/13,879,278B였다. 새 자기 컨테이너2개/Windows Job/credential을 회수했고 cleanup error0이다. 기존 DB/볼륨/실험 자료를 변경하지 않았다.

초기 Project/Job/Task는 SQL fixture, 새 .blend는 외부 에셋 없는 factory scene이며 Worker가 새 결과를 렌더했다. 웹 생성/metadata 전체 pipeline, 전원 장애/OS crash/DB commit unknown, 장시간 Lease 만료·취소·삭제/다중 Worker 경합, path prefix endpoint, CANDIDATE Multipart, 대형 성능·GC·권한/version DELETE 공격·운영 활성화는 이번 실측 범위가 아니다. 공격/객체 삭제 요청0, HTTP_DISK/PULL/S3 TEST 기본 OFF는 유지한다. 새 스키마/migration은 없다. 후속 검증/구현은 자동 시작하지 않았다.

재현 준비는 기존 Worker installDist/server compileTestJava/output-validation JAR 후 BLENDER_EXECUTABLE, TEST_WORKER_MULTIPART_STATUS_RECOVERY=true와 신규 UUID/짧은 WORKER_S3_RUN_ROOT를 지정한 `python -B scripts/verify_worker_s3.py`다. 원시 secret/서명 URL/개인 절대 경로는 공개하지 않는다.
