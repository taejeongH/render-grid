# Multipart 성공 part 영속화 뒤 실제 Worker 재시작 (#159)

## 결론과 단일 경계

신규 run `4fd56935aeda45daa038a751445790b1` 한 번은 **54.609초 PASS**다. 실제 WorkerApplication과 새 Blender 렌더를 사용했다. part1 성공 ETag가 UPLOADING 영수증에 저장된 뒤, part2 요청을 TEST S3 proxy에서 Storage 전달 전에 보류했다. 렌더 물리 종료와 영속 기록을 확인하고 자기 Worker를 OS 강제종료·재기동했다. 같은 uploadId/transfer로 part1을 건너뛰고 나머지를 전송해 Output 완료·Reader SHA·ACK 정리와 다음 claim을 확인했다.

제품 변경은0이며 이전 실행/Draft/원시 자료는 변경하지 않았다. [신규 raw SHA와 sanitized evidence](worker-multipart-part-restart-159-evidence.json)를 별도 보존한다. main은 PR#180 squash `54d19f9e4ee90e391eb4e9d313e5cb97e321dc7b`, 실제 실행 소스는 clean `0c51714bd87ea2f1d6c542b1fa28ac02d7b8313d`다. 문서 커밋과 구분한다.

## 경계의 의미와 구현

현재 최초 authorize 응답은 모든 part URL을 한 번에 발급한다. 따라서 다음 part의 presign API 전에 멈추는 경계는 없다. 대신 part2 HTTP 요청의 헤더가 proxy에 도착한 뒤 Storage로 보내기 전에 단발 gate를 소비한다. 이 시점의 로컬 part1 ETag와 DB READY/uploadId를 확인한다. 보류된 part2는 Storage에 전달하지 않고 Worker 종료 뒤 연결을 닫았다. 재기동한 같은 part2 요청은 단발 gate를 다시 소비하지 않고 정상 통과한다.

기존 S3FaultProxy 기본64KiB 모드는 유지했다. 명시적인 part gate 모드에서만16MiB 상한으로 이번5MiB 파트와13MiB Reader를 처리한다. proxy의 제한된 메모리 버퍼를 제품 Worker의 스트리밍 또는 wire 측정으로 혼동하지 않는다. Host/서명 헤더를 그대로 전달하고 URL/secret은 기록하지 않는다. 원격 proxy로 새 스토리지를 구현한 것이 아니다.

Worker는 매 성공 part의 ETag를 기존 ResultJournal의 force/atomic rename으로 저장한다. 재시작 시 소스 whole SHA/고정 계획을 다시 검사하고 기존 uploadId로 URL을 재허가한다. 저장 ETag가 있는 part는 건너뛴다. ETag가 없는 part는 같은 번호/size/SHA로만 다시 보낸다. 응답은 성공했지만 영속 기록 전에 죽은 일반 경우의 동일 part 재전송은 단위 대역 근거이며 이번 실제 경계는 Storage 전송 전인 part2다. 전원 장애나 파일시스템 durability 전체를 증명한 것은 아니다.

## 실제 관측

| 항목 | 관측값 (시각 UTC) |
|---|---|
| 첫 Worker PID / 시작 | 31080 / `2026-12-03T02:16:34.290Z` |
| Blender PID / 시작 | 28776 / `2026-12-03T02:16:36.837Z` |
| kill 전 렌더 | 실제 PID 종료, 서버 execution_stopped 확인, exit0 |
| kill 요청 / 종료 확인 | `02:16:43.908579700Z` / `02:16:43.909101400Z` |
| 재기동 PID / 시작 | 936 / `2026-12-03T02:16:43.925Z` |
| 등록 ID / 기존 저널 소유 | 2 / 1 |
| kill 전 상태 | UPLOADING/notheld, part1 ETag 있음, part2·3 ETag null, Output0 |
| kill 전 DB | ISSUED/MULTIPART/READY, rowVersion2 |
| kill 뒤 receipt SHA | `5af529d2f65639ec838005e05f1dc5f924f13af6d937331f2189d6da02b3706f`로 전후 동일 |
| 같은 transfer | `9f83456b-2c93-4802-b941-c8952d24c5b3` |
| 최종 exact version | `671263389c9219a9055287981dd25833` |
| 완료 | VERIFIED, Output1, Task/Attempt/Job 완료, rowVersion5 |

uploadId는 kill 전 영수증/DB와 재기동 뒤 DB에서 동일하다. Worker 등록은 기존 정책대로 새 ID2이며 저널의 과거 소유ID1로 복구 요청했다. Lease/current Attempt/회차/secret을 수정하거나 복원하지 않았다. kill 전 미확인 렌더 자식이 없고 허용된 conhost.exe만 남았음을 기존 Safety로 확인했다.

새 실제 Cycles CPU1thread/1sample/512²/FLOAT/NONE/13채널 EXR은 **13,685,770B**, whole SHA **`28f82a25dada0f84b1e89034244227bca176c37e27666073eee9745b9980e76c`**다. part 크기는5,242,880/5,242,880/3,200,010B다. 종료 후 다운로드 헤더에서도13FLOAT/5EXR image part/NONE/512²를 관측했다. 모든 AOV 픽셀 재디코딩은 아니다. 초기 Project/Job/Task 및 archive 연결은 SQL fixture이며 Worker 등록·배정·실제 새 렌더·제출은 제품 경로다.

## 재전송·최종 확정의 근거

proxy가 성공 응답을 받은 Storage 전달 PUT은 part1/2/3 각각 **1회**다. kill 전 part2는 forwarded=false이며 재기동 후 part1을 다시 보내지 않았다. SDK Create는1회, 최종 ListParts/Complete/HEAD는 각각1회다. 기존 transfer/uploadId를 재사용해 완료했고 새 Create로 바꾸지 않았다. DB 완료 시각과 최종 version은 evidence에 보존했다.

Reader HTTP200의 whole SHA가 원본/Worker claim/Output SHA와 일치했다. ACK 뒤 저널과 원본이 정리됐고 같은 재기동 Worker의 실제 claim 서비스가 Optional.empty1회를 반환했다. FINAL_ACKNOWLEDGED 순간 파일과 HTTP204 수신 자체의 별도 센서는 없다.

SDK 관측으로 검증 GET0, Reader GET1/추가 HEAD1을 구분한다. 해당 외부 SDK가 DB TX 안이면 실패하는 센서를 통과했다. proxy의 옛 `objectGet=2` label은 ListParts GET과 Reader GET을 함께 세므로 전체 파일 GET2라는 뜻이 아니다. `objectPut=3`도 이번 part PUT3개이며 완성 객체를3번 업로드했다는 뜻이 아니다. 이 수치는 wire 패킷/바이트나 Storage 디스크 I/O가 아니다.

이번 projection에는 최종 Storage COMPOSITE 응답값 자체를 수집하지 않았다. Worker/서버의 기존 Complete/HEAD proof 검사를 통과한 기능 결과와 별개로 그 값을 실제 관측했다고 주장하거나 part SHA로 계산한 예상값을 원시 응답으로 대체하지 않는다. COMPOSITE와 Worker whole SHA의 구분은 기존 정책을 유지했다.

## 단위·Complete unknown·안전 예산

Java24개(서버 Safety2/관측3, Worker receipt8/submission11), Python6개(proxy2/소유권4), 컴파일/배포/JAR 및 diff/JSON/비밀값 금지 검사가 PASS다. 신규 proxy 단위는 part2가 backend에 전달되지 않는 것과 단발 소비 뒤 같은 part2 정상 전달을 확인했다. 기존 HTTP/단일 PUT 회귀 근거를 재사용했으며 전체 suite를 다시 돌린 것은 아니다.

`complete_response_failure_is_held_and_never_guessed_or_repeated`, `missing_exact_version_is_held`, `prepared_record_with_unknown_create_result_never_recreates`는 단위 대역이다. Complete unknown의 실제 OS/HTTP 응답 유실은 이번에 실행하지 않았다. 현재 COMPLETE_STARTED/결과 불명은 HELD로 원본을 보존하고 자동 재Create/재Complete/latest 추측/HTTP fallback하지 않는 계약을 바꾸지 않았다. 별도 상태 API도 추가하지 않았다.

600초/호스트128MiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB, CPU각1, Windows Job전체3GiB 조건을 사용했다. 실행 전 C20.19GB/E463.14GB/가용 RAM 약40.6GiB·기존 실행 컨테이너0을 확인했다. 실제54.609초/생성13,876,069B였다. 새 자기 컨테이너2개/Windows Job/credential 회수와 cleanup error0을 확인했다. 기존 사용자 DB/볼륨/자료는 변경하지 않았다.

준비 도중 자동 승인 검토가 과거 CANDIDATE 지시로 오인해 최초 worktree 준비 명령을 거부했다. 실행되지 않았음을 기록하고 최신 사용자 승인 원문과 PR180/main 상태를 확인한 재검토에서 허용됐다. 우회 실행이나 CANDIDATE 착수는 없었다.

## 재현과 남은 gate

`:worker:installDist :server:compileTestJava :output-validation:jar`를 준비한 뒤 BLENDER_EXECUTABLE, TEST_WORKER_MULTIPART_PART_RESTART=true, 신규 WORKER_S3_RUN/짧은 WORKER_S3_RUN_ROOT를 명시해 `python -B scripts/verify_worker_s3.py`를 실행하는 전용 모드다. Worker에 장기 S3 credential을 제공하지 않고 TEST opt-in/default HTTP_DISK/PULL을 유지한다.

후속 목록은 성공 응답 후 ETag 영속 저장 전 실제 kill, Complete 응답 불명의 실제 HELD 검증, 필요한 경우 별도 승인된 상태 조회/복구 설계다. CANDIDATE Multipart·대형/성능·GC/권한·버전 DELETE 공격은 범위 밖이며 요청0이다. 이번은 단일 기능 검증이며 성능 개선이나 운영 활성화의 근거가 아니다. 자동으로 후속 작업/새 이슈를 시작하지 않았다.
