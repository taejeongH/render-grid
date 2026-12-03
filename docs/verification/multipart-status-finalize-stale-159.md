# NORMAL status/finalize 권한 상실 경계 검증 (#159)

## 결론: 전체 FAIL, A 안전 PASS / B finalizer 거부 미검증

신규 run `9b39ea6f686f4145a7e601a6f922ea29` 하나에서 두 순차 case를 실행했고 총 **151.563초 FAIL**이다. A의 실제 기본 Lease 자연만료 뒤 status 거부와 원본/HELD 보존은 PASS다. B는 status200 뒤 실제 취소202까지 관측했지만 하네스의 조기 held 판정에서 실패했다. **B의 finalizer409를 실제 확인한 것으로 해석하지 않는다.** 첫 예상 밖 실패 뒤 추가 실제 실행은0이다.

제품 변경은0이다. 실제 소스는 clean `1e35073eb9332329f556e8ef54ee893e6dda785c`, main은 PR#183 squash `111e39176f56d10c2d32cfa13051dffdd9d51dc2`다. 이후 하네스 대기 조건과 진단 보완은 단위/컴파일만 확인했고 실제 재실행하지 않았다. [원시 SHA와 sanitized evidence](multipart-status-finalize-stale-159-evidence.json)에 원래 실패를 그대로 보존했다.

## 검사하는 기존 계약

status는 현재 NORMAL Task/Attempt/Worker/유효 Lease/round/fingerprint/Project·Job 상태와 동일한 전송/plan/manifest를 확인하는 읽기 전용 API다. Project→Job 순서의 기존 짧은 TX를 사용하며 행 변경이나 Storage 요청은 없다. 성공 응답은 향후 finalizer 권한을 예약하지 않는다. finalizer는 별도 Project→Job TX에서 현재 자격을 다시 검사하므로 그 사이 취소/삭제/현재 Attempt 변경이 있으면 새 Output을 만들면 안 된다.

구현이나 Lease·재시도·소유권·HELD 정책을 바꾸지 않고 실제 경계를 시험했다. 기존 WorkerRestartProxy의 단발 Complete 응답 보류와 물리 종료 Safety를 재사용했다. 재시작용 별도 내부 HTTP proxy는 A에서 전달만 하고, B에서는 status200 응답을 전달 전에 한 번 보류하여 실제 cancel API를 끼웠다. 고정 route label별 상태/errorCode만 수집하며 URL/인증/메시지 본문은 저장하지 않는다.

## 공통 환경과 관측 범위

실제 WorkerApplication/Blender5.2.3 LTS, PG17, 고정 SeaweedFS4.55를 사용했다. 각 case는 외부 에셋 없는 새512²/FLOAT/NONE/13채널 Cycles CPU1thread/1sample 프레임을 렌더했다. 초기 Project/Job/Task와 archive 연결은 SQL fixture다. case 사이 fixture의 테스트 스키마 데이터 초기화가 있으며 실제 취소/Lease/Attempt 상태나 시각을 SQL로 조작한 것은 아니다. S3 객체는 fixture 초기화 때 삭제하지 않고 전용 컨테이너 회수까지 남겼다. 제품 삭제/GC 검증으로 해석하지 않는다.

Complete/exact HEAD/서버 VERIFIED commit 뒤 응답을 보류한 상태에서 COMPLETE_STARTED/all ETag/원본 whole SHA를 확인했다. 실제 Blender PID/start가 종료됐고 서버 execution_stopped/exit0와 허용된 생존 자식만 남았음을 확인한 자기 Worker만 OS 강제종료했다. 새 프로세스는 같은 workdir를 재사용한다. 이는 실제 Worker OS 재기동과 TEST HTTP gate이며 전원 장애/DB commit unknown이 아니다.

## A: status 전에 기본 Lease 자연만료

| 항목 | 실제 결과 (UTC) |
|---|---|
| 첫 Worker / Blender | PID14856/start07:09:55.461Z / PID15452/start07:09:58.931Z |
| Worker kill / 종료 확인 | 07:10:06.920363800Z / 07:10:06.920880700Z |
| 원래 Lease 만료 | 07:11:06.376575Z |
| DB 시계로 만료 관측 | 07:11:06.594269300Z |
| 재기동 Worker | PID15476/start07:11:06.604Z |
| status | HTTP409 / TASK_OWNERSHIP_INVALID,1회 |
| 결과 | COMPLETE_STARTED/held=true, 원본 보존, Output0 |

실제 날짜는2026-12-03이다. DB CURRENT_TIMESTAMP로 만료를 확인했고 기존60초 수치를 바꾸거나 제어 Clock/Lease SQL 변경을 사용하지 않았다. 해당 Attempt는 before/after 모두 RUNNING이며 lease_expires_at도 동일했다. 기존 실제 Worker 하네스는 장애감지 스캐너가 OFF이므로 **EXPIRED 상태 전이/재시도·재할당을 검증한 것이 아니다.** 현재 실행 권한이 만료된 source를 status가 거부하는 경계다.

원본은13,685,769B, whole SHA `e36db202a729b73d4aaf14052b7b8b2d56d96e4b6c402cb083b2cfaa784f6b92`다. 로컬 receipt는 held만 바뀌었고 원본 SHA/plan/ETag/transfer/uploadId를 유지했다. 서버 전송은 VERIFIED/COMPLETED/exact version `67125336bfc9fb7aa8b6f5a54b056d9f`/COMPOSITE `eJbHzvJPlvvbUO6MJABBgpVFHlpjk8FeR7d14ENOIvo=-3`/rowVersion4 그대로다.

3초 관측창에서 status1회 이외 새 API가 없었다. finalize/Create/Complete/HTTP fallback/후보 check/claim0, SDK counter 변화0/GET0, Output0/Job·Task·Attempt RUNNING이다. 무한 시간의 차단 보장으로 확대하지 않는다.

## B: status 성공 뒤 취소, finalizer 관측 전 하네스 실패

| 항목 | 실제 결과 (2026-12-03 UTC) |
|---|---|
| 첫 Worker / Blender | PID16080/start07:11:14.486Z / PID3368/start07:11:16.729Z |
| kill / 재기동 | kill07:11:23.274399200Z / PID16728/start07:11:23.291Z |
| status 읽기 | 200을 proxy가 받은 뒤 응답 보류. PG rowVersion4/updatedAt07:11:23.146912Z/version/COMPOSITE 전후 불변, 그 시점 Output0 |
| 실제 취소 API | 요청07:11:25.538648800Z / 응답202, commit 후 수신07:11:25.658893800Z |
| 남은 Job/Task/Attempt | CANCELLING / RUNNING / RUNNING |
| 전체 판정 | 하네스 FAIL, finalizer HTTP/errorCode·취소 뒤 Output 수 NOT VERIFIED/미수집 |

원본은13,685,768B, whole SHA `ab094489b6b51358a56187f389c13adc134ca3cd6fb3f8bedcdb4e5ede9ab0c3`다. status가 읽은 version은 `67125324f9d0888907057623765863af`, COMPOSITE `QEUtWUk5q7oq4Bl4vZOo09jTTYcm3kOHqspBKiTxb04=-3`다. whole SHA와 Storage COMPOSITE는 다른 근거다. 종료 후 남은 파일을 읽기 전용으로 해시 확인했고 원본은 보존됐다. 이를 완료/ACK/정리 성공으로 해석하지 않는다.

실패는 `expected FINISH_STARTED but was COMPLETE_STARTED`다. Worker는 status 조회 직전에 COMPLETE_STARTED를 held=true로 보존한다. 하네스는 응답을 푼 직후 held=true만 기다렸으므로, Worker가 응답을 소비하고 finalizer에 도달하기 전에 **기존 held flag**를 읽을 수 있었다. 실제로 그 단계에서 assertion이 실패해 자기 Worker가 cleanup 종료됐다. 이 raw에는 finalizer409와 errorCode 또는 취소 뒤 Output count가 보존되지 않았다. 추측해서 채우지 않는다. 제품 결함으로 확인한 것은 없다.

## 최소 보완과 단위

하네스만 해당 거부 API의409 응답을 먼저 관측한 뒤, 그 API에 맞는 stage/held를 기다리도록 보완했다. A는 STATUS409+COMPLETE_STARTED held, B는 FINALIZE409+FINISH_STARTED held다. status200은 finalizer 거부 완료가 아니라는 transport 단위를 추가했다. 실패 때도 카운터/Output/receipt를 finally에 보존하도록 보강했고 원인 예외와 snapshot 실패의 suppressed를 유지한다. 이 보완은 실제 재검증하지 않았다.

사전 고유 Java33개(서버17/Worker16), Python4개가 PASS했다. 이후 새 단위1개를 더한 proxy3개와 컴파일이 PASS해 고유 Java 범위는34개다. 겹친 재실행을 합산하지 않았다. 이전 HTTP/PUT/Multipart 권한·HELD 회귀를 관련 범위로 재사용했으며 전체 suite를 돌린 것은 아니다. 실제2case는 A PASS/B FAIL이며 단위 통과를 B 실제 PASS로 바꾸지 않는다.

## 비용·회수·미검증

600초/호스트128MiB/Windows Job전체3GiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB, CPU각1 조건이었다. 실행 전 C19.70GB/E463GB/가용 RAM 약36.7GiB/container0을 확인했다. 실제151.563초/생성28,035,491B로 상한 이내다. 새 자기 컨테이너2개/Windows Job/credential 회수와 cleanup error0을 확인했다. 기존 사용자 DB/볼륨/자료/다른 Draft는 변경하지 않았다.

Output을 만드는 정상 완료나 Reader를 시험한 run이 아니며 B의 finalizer 거부는 아직 gate다. 실제 재할당/회차 변경/Project·Job 삭제와의 경쟁, 장애감지의 EXPIRED/재시도 전이, 다중 Worker, 일반 HELD 해제, CANDIDATE Multipart, 대형 성능·GC·권한/version DELETE 공격·운영 활성화는 미검증이다. 공격/객체 삭제 요청0, HTTP_DISK/PULL/S3 TEST 기본값 유지다. 이후 별도 승인된 B 경계의 재검증이 우선이며 자동 착수하지 않았다.

준비는 기존 Worker installDist/server compileTestJava/output-validation JAR 후 BLENDER_EXECUTABLE, TEST_WORKER_MULTIPART_STALE_RECHECK=true, 신규 UUID/짧은 WORKER_S3_RUN_ROOT를 명시한 `python -B scripts/verify_worker_s3.py`다. 첫 예상 밖 실패 뒤 후속 case는 fixture 초기화 전에 생략하도록 보호한다. 원시 URL/secret/개인 절대 경로는 공개하지 않는다.
