# 결과 전송 최적화 현황 감사와 다음 비교 계획

## 감사 기준과 결론

감사 소스는 PR #189 병합 main `131c1cfdc98d20892b28c8aa3cdf2e8c68e139de`다. 이 문서는 기존 소스와 검증 기록을 대조한다. 새 코드 변경, 테스트, 부하 실험, DB/S3/Worker/Blender 실행은 하지 않았다. 과거 실패 기록과 원시 evidence는 변경하지 않는다.

**대용량 전송 최적화가 완성됐다고 말할 근거는 아직 없다.** S3 NORMAL Multipart의 실제 Worker 정상 완료와 여러 재시작 경계는 검증됐다. 그러나 현재 Multipart 제품 경로를 HTTP_DISK 및 S3 단일 PUT과 같은 입력으로 비교한 성능 결과는 없다. 기존 약13MiB 단일 PUT 비교는 업로드 시간 감소와 서버를 통과하는 본문 우회를 보여준다. 서버 CPU 감소, 원격 네트워크 절약량, 큰 EXR 처리량까지 입증하지는 않는다.

조회 당시 #159와 #157은 OPEN이다. 설계/독립 실험 PR [#148](https://github.com/taejeongH/render-grid/pull/148), [#150](https://github.com/taejeongH/render-grid/pull/150), [#152](https://github.com/taejeongH/render-grid/pull/152), [#155](https://github.com/taejeongH/render-grid/pull/155)는 Draft OPEN이다. 그 문서의 제안이나 독립 SDK 성공을 main 구현과 혼동하지 않는다. main에는 후속 #159 제품 통합과 #189까지의 검증이 별도로 병합돼 있다.

## 현재 main의 기능과 검증 수준

아래의 ‘실제’는 해당 기록에서 기동한 구성요소만 뜻한다. API fixture는 제품 API를 호출하지만 전체 Worker 프로세스를 대신하는 테스트 클라이언트다.

| 영역 | main 구현과 기존 근거 | 아직 말할 수 없는 것 |
|---|---|---|
| HTTP_DISK | 기존 Worker 파일 HTTP 업로드/완료, DISK 조회·삭제 유지. `OutputService.upload/complete`, `OutputStorage.stage/install`. [#134 HTTP 측정](result-transfer-134-http.md)은 실제 HTTP/PG와 API fixture다. | 전송 전체가 Job Lock 안에 있다는 주장, 전체 파일 메모리 적재나 항상 두 번 복사한다는 주장 |
| S3 단일 PUT NORMAL/CANDIDATE | 서버 허가·checksum-bound presign·exact version HEAD 검증·영속 VERIFIED·별도 finalizer. CANDIDATE는 secret/physical stop/round/fingerprint 정책을 사용한다. [두 실제 Worker 후보 경합](worker-s3-candidate-race-159.md)은 이전 Lease를 복원하지 않고 채택과 후속 Worker의 실제 중단을 관측했다. | 대형 EXR 후보 경합의 성능, 임의 Worker 신뢰나 만료 권한 복원 |
| S3 Multipart NORMAL | 서버 Create/part plan/Complete/Abort, Worker 범위 스트림 전송·part 영수증·최종 확정. [실제 Worker E2E 후속](worker-multipart-e2e-followup-159.md)은 신규 Blender EXR→Output/Reader 일치까지 PASS다. | Multipart가 단일 PUT보다 빠르다는 결론. **CANDIDATE Multipart 최종 채택은 미지원**이며 원본 보존 경계가 남는다. |
| 저널·재시작 | [최종 확정 응답 보류 후 재시작](worker-multipart-restart-159.md), [part ETag 영속화 후 재시작](worker-multipart-part-restart-159.md), [Complete 상태 조회 복구](worker-multipart-status-recovery-final-head-159.md). 특정 불명 Complete만 현재 권한과 동일 증거를 대조해 재개한다. | 일반 HELD 자동 해제, 전원 장애 전 구간 보장, part 성공 응답의 디스크 기록 전 중단을 모두 실제 검증했다는 주장 |
| Lease·회차·경합 | [자연 만료/재할당](multipart-status-reassignment-159.md), [실제 retry 회차 변경](multipart-execution-round-fencing-159.md), [status 뒤 취소](multipart-status-finalize-stale-followup-159.md)는 실제 Worker 근거. [회차 TOCTOU 후속](multipart-status-round-toctou-followup-159.md)은 실제 PG/HTTP와 TEST 시계·모델 저장소 근거다. | TEST 시계 검증을 자연 시간 Worker/S3 E2E로 표현하거나 모든 동시 실행 순서를 포괄했다는 주장 |
| Reader | `OutputReadService.resource/openVersion/png/recheckZip`: exact bucket/key/version HEAD/GET, DISK/S3 혼합 ZIP, PNG preview. [Reader 검증](s3-reader-159.md)과 실제 EXR MP 다운로드 해시 근거가 있다. | S3 EXR 변환 preview/cache는 `OutputPreviewCacheService`의 DISK guard로 **503**. Range는416. ZIP 응답 시작 뒤 후속 객체 읽기 실패는 부분 ZIP/200이 될 수 있다. |
| 삭제·보존·GC | [삭제 소유권 감사 후속](s3-deletion-ownership-audit-followup-159.md)은 실제 PG42개로 V16/V19/V20/V21 인계를 확인했다. [HELD 읽기 진단](held-s3-gc-readiness-159.md)은 합성 projection을 분류하며 항상 `canDelete=false`다. | 실제 S3 버전 삭제/GC가 구현·검증됐다는 주장. 플랫폼에서 차단된 권한/버전 삭제 공격은 BLOCKED, 요청0을 유지한다. |

### 코드의 책임 경계

- [OutputStorage](../../server/src/main/java/io/rendergrid/server/domain/output/service/OutputStorage.java)의 `stage`는 InputStream을 임시 파일에 복사하고 `force(true)`한다. `install`은 중복 시 `Files.mismatch`, 최초 설치 시 `ATOMIC_MOVE`를 사용한다. [OutputService](../../server/src/main/java/io/rendergrid/server/domain/output/service/OutputService.java)의 upload는 수신/첫 검증 전후에 권한을 확인하며 전송 내내 DB 트랜잭션을 유지하지 않는다. complete의 파일 검사와 일부 설치 비용은 잠금 안에 남는다.
- [ResultTransferPutService](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferPutService.java), [ResultTransferMultipartService](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferMultipartService.java)는 Project→Job 잠금과 기존 자격 검사를 재사용한다. 외부 Create/Complete/HEAD는 DB 트랜잭션 밖이며 이후 binding을 재검사한다. presign은 로컬 서명 작업이다. status는 잠금을 얻어 현재 근거를 읽지만 DB 행 변경과 SDK 호출은 하지 않는다.
- [ResultTransferFinalizeService.requireVerified/expected](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferFinalizeService.java)는 NORMAL의 완료된 MP 증거를 허용하고 CANDIDATE는 PUT만 허용한다. [MultipartEvidence](../../server/src/main/java/io/rendergrid/server/domain/output/model/MultipartEvidence.java)와 [RenderOutput](../../server/src/main/java/io/rendergrid/server/domain/output/entity/RenderOutput.java)은 **Worker whole SHA256**과 **Storage COMPOSITE**를 분리한다. COMPOSITE나 ETag에서 전체 SHA를 도출하지 않는다. 서버 full GET 없이 확정하는 것은 관리 Worker의 EXR/PNG 검사와 whole SHA를 신뢰한다는 조건이다.
- [SubmissionRecovery](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java)의 MP 완료 복구는 특정 COMPLETE_STARTED/HELD 증거만 대조한다. FINISH_STARTED 이후에는 인증된 동일 Output 조회/멱등 경로를 사용한다. 불명확하면 원본과 영수증을 보존하며 새 Create/latest 추측/HTTP fallback을 하지 않는다. `ResultJournal`과 `MultipartReceiptStore`의 force/원자 rename은 실제 OS 재시작 검증 근거와 함께 보되 파일시스템 전원 장애 보증으로 확대하지 않는다.
- [JobDeletionRepository](../../server/src/main/java/io/rendergrid/server/domain/job/repository/JobDeletionRepository.java)는 DISK 경로만 디스크 삭제 목록에 넣고 S3 transfer/확정 Output의 전체 근거를 영속 HELD snapshot에 인계한다. late receipt는 원래 operation/bucket/key 조건으로 기록한다. ‘도메인 행이 없어졌다’는 사실은 객체 삭제 허가가 아니다.

기본 배정은 [SchedulingProperties](../../server/src/main/java/io/rendergrid/server/common/config/SchedulingProperties.java)의 `PULL`이다. S3 서버는 `s3-direct-test` profile와 `rendergrid.s3-put.test-enabled`가 필요하고 Reader는 `rendergrid.s3-read.test-enabled`로 분리된다. Worker의 `WORKER_S3_DIRECT_TEST_ENABLED`, `WORKER_S3_MULTIPART_TEST_ENABLED`는 기본 false다. MP는 명시적 `WORKER_S3_MULTIPART_THRESHOLD_BYTES`와 `WORKER_S3_MULTIPART_PART_BYTES`가 필요하다. 운영 threshold를 확정한 것은 아니다. `WorkerApiClient`의 connectTimeout5초와 업로드 요청 timeout5초는 서로 다른 제한이며 이번 감사에서 변경하지 않았다.

## 성능 근거: 서로 다른 실험을 합치지 않는다

### HTTP 기준선과 독립 S3 실험

[#134](result-transfer-134-http.md)의 run `768d16cde3574e3eba82b9352a631018`은28.390초다. Blender 이미지 저장/재읽기로 만든 EXR16.02MiB는 실제 Cycles 렌더가 아니다. 서버와 클라이언트가 같은 JVM이며 WorkerApplication 전체도 아니다. EXR16.02MiB의3회 중앙값[min,max]은 최초 PUT407.33[404.44,438.17]ms, 동일 바이트 재PUT428.56[415.79,459.99]ms, complete23.13[20.31,27.97]ms, candidate PUT495.68[404.52,525.05]ms다. 개별/ZIP 다운로드는 각각6회50.34/416.83ms 중앙값이다. 수동 duplicate14회와 성공 PUT40회의 payload합326,584,536B를 관측했으며 5초 timeout은 발생하지 않았다. 자동 재전송 비용은 미측정이다. 당시 CPU/RSS는 같은 JVM 전체이므로 서버 비용으로 인용하지 않는다.

PR #150의 독립 #149 B/C/A 실험은16MiB 합성 바이트와 직접 AWS SDK를 사용했다. B=PUT+HEAD, C=PUT+Copy+HEAD, A=PUT+Copy+GET+SHA이며 EXR/RenderGrid API/DB/Worker 비교가 아니다. 로컬 cache/tmpfs 조건의 B 중앙값184.307ms만으로 제품 통합 경로가 빠르다고 결론내릴 수 없다. 공식 API 지원 설명, SDK 실측, RenderGrid 제품 구현은 별개다.

### #174: 실제 Cycles EXR, HTTP 대 S3 단일 PUT

[보고서](http-s3-medium-134.md), [CSV](http-s3-medium-134-measurements.csv), [evidence](http-s3-medium-134-evidence.json)의 run `8d7f1a00d8f14fb4ac0548fd9247317a`는40.922초다. 동일 파일은 **13,685,571B**, SHA256 `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`다. Blender5.2.3/Cycles CPU1thread/512²/1sample/FLOAT/NONE/13채널의 실제 렌더이며 외부 asset·padding이 없다. Combined 재읽기와 Java 구조 검사를 했지만 모든 AOV 픽셀을 개별 대조한 검증은 아니다.

별도 ServerApplication JVM과 각 route의 새 클라이언트 JVM에서 실제 WorkerApiClient를 호출했다. SQL 초기 fixture와 메모리 receipt를 사용했으며 비교 도중 WorkerApplication/Blender를 실행한 것은 아니다. 사전 고정 순서는 **AB/BA/AB**, 모드별3회다. warmup은 없고 cache를 비우지 않았다.

| 지표 | HTTP 중앙값[min,max] | S3 단일 PUT 중앙값[min,max] |
|---|---:|---:|
| upload(ms) | 609.001[533.935,784.593] | 145.872[126.998,276.421] |
| submission 호출시간 합(ms) | 673.817[584.336,851.368] | 400.383[374.163,946.990] |
| route_total(ms) | 3199.811[3030.344,3687.012] | 2911.569[2823.935,3580.888] |
| Reader(ms) | 127.870[106.201,142.717] | 169.280[155.293,280.847] |
| 서버 프로세스 CPU(s) | 0.265625[0.218750,0.750000] | 0.312500[0.234375,0.765625] |
| 클라이언트 프로세스 CPU(s) | 2.312500 | 2.406250 |
| 서버 RSS 표본 최대(B) 중앙값 | 481,316,864 | 500,391,936 |
| Storage cgroup CPU(s) | 0.028156 | 0.172197 |

paired S3−HTTP submission 차이는 **+95.622, −273.435, −210.173ms**, 중앙값−210.173ms다. 첫 S3가 더 느린 표본을 제외하지 않았다. upload의 paired 중앙값은−463.129ms, route_total은−206.408ms다. 서버 CPU paired 중앙값은 오히려+0.015625초다. **중앙값끼리의 차이와 paired 차이의 중앙값은 다르다.** 표본3개에서 p95나 일반 개선율을 주장하지 않는다.

Server CPU 구간은 클라이언트 spawn→exit를 포함하므로 background도 섞인다. 클라이언트 CPU에는 JVM 시작/JIT/fixture가 포함된다. RSS는50ms 표본 최대이며 OS peak가 아니다. Storage cgroup memory.current 중앙값339,402,752→356,130,816B는 RSS가 아니다. loopback/동일 PC/tmpfs/cache와 누적 version 조건이며 원격 디스크 성능을 대변하지 않는다. 모든6 route의 DB 완료와 Reader SHA 일치는 기능 근거다. 첫 S3 악화 원인을 JIT나 cache로 확정하지 않았다.

### #175: 어디를 통과했는가

[서버 span 보고서](http-s3-server-spans-134.md)의 run `5fc0ed0979fa4da296e674e893bd3ccc`는 HTTP→S3 각1회,30.656초다. 기존 N3 표본에 합치지 않는다.116개 관측 span은 중첩 시간을 포함하므로 더해서 총 비용으로 만들지 않는다.

| 관측 | 결과와 해석 한계 |
|---|---|
| HTTP 본문 | Servlet read와 OutputStorage input 각각13,685,571B. 두 계수는 같은 논리 본문의 다른 경계이며 합산 전송량이 아니다. |
| S3 경로 | DISK output endpoint 요청0. authorize/verify/finalize의 관측 요청 body는240/48/0B. register/claim/heartbeat 등을 포함한 전체 제어 트래픽이 아니다. |
| Reader | 양쪽 app response body13,685,571B. 서버 전체 egress나 NIC wire 절감은 입증하지 않았다. |
| HTTP stage | 434.963ms, thread CPU15.625ms, TX밖. copy와 force를 각각 분리하지 못했다. 첫 validate42.959ms도 TX밖이다. |
| HTTP complete | inspect36.691ms 안에 validate35.736ms가 포함된다. Job 잠금 후 작업 관측 하한57.381ms와도 합산하지 않는다. FOR UPDATE2.553/2.136ms는 SQL 실행과 대기가 섞여 순수 lock wait가 아니다. |
| S3 제어 | requireVersioning33.724ms/HEAD34.482ms는 TX밖. 로컬 presign23.509ms는 TX안. authorize 잠금 이후214.584ms 하한의 나머지를 ORM/JIT/DB 원인으로 분해하지 못했다. |
| 센서 부재 | 정확한 lock 전체 보유/대기, force 단독, 물리 I/O, NIC wire, SDK body 전량, 서버 heap peak, 계측 ON/OFF 오버헤드는 NO_SENSOR/미측정이다. |

이 표는 **원본 본문이 서버 HTTP 업로드 경로를 우회했다**는 근거다. thread CPU와 프로세스 CPU는 다른 범위다. 이 N1의 서버 CPU0.6875→0.59375초는 N3의 반대 방향 결과를 덮지 않으며 서버 비용 개선 확정 근거가 아니다.

## 기능 E2E와 스케줄링 결과의 인용 범위

실제 Worker MP 정상 E2E run `e41dc26b6ce44c0a92ed27134ff60e93`은71.562초 PASS다. 새 Blender EXR13,685,770B→3part→exact version/COMPOSITE→Output1/Task·Attempt·Job 완료→Reader SHA를 확인했다. 비교 입력 #174와 바이트가 다르며 이 총시간은 전송 벤치마크가 아니다. 검증 GET0과 Reader GET1을 구분한다. FINAL_ACKNOWLEDGED 순간 파일 자체와 다음 claim의 wire204는 미포착이고, 정리 후 조건/Optional.empty 관측이 근거다. 이전 실패92.407초는 그대로 남는다.

정상 MP 상태 조회 복구 최종 코드 run `e21a8aea361540e98f017aa78e745cb2`는51.579초 PASS다. Create/Complete 추가0은 SDK/제어 호출 관측이고 part PUT 추가 wire 전량은 센서 부재다. 응답을 보류한 TEST proxy와 실제 OS Worker 종료는 구분하며 이를 모든 TCP 단절/DB commit unknown 검증으로 확대하지 않는다.

[#106 선행 연구를 거친 #114 비교](114-delivery-main.md)는 PULL FIFO/Long Poll 수신순/중앙 FASTEST를 실제54회 비교한 배정 연구다. C−B 평균 Flow Time은 여유 조건−3.823초, 포화 조건+3.648초, heavy/light혼합+0.988초였다. 준비된 수신 후보만 선택할 수 있고 효과가 일관되지 않아 기본 PULL을 유지했다. 여기서 Flow Time, P95, Makespan은 **스토리지 업로드 지연 지표가 아니다**. S3가 전체 Job 완료시간을 그만큼 줄였다고 연결할 수 없다.

## 확실한 진술과 금지할 과장

| 근거로 말할 수 있음 | 현재 근거로 말하면 안 됨 |
|---|---|
| 같은 약13MiB EXR의 로컬3쌍에서 S3 단일 PUT upload가 더 짧았고 서버의 원본 요청 body 경유가 사라졌다. | 모든 크기/동시성/원격 환경에서 더 빠르고 서버 CPU·메모리·NIC 비용이 감소한다. |
| NORMAL MP의 실제 Worker/Blender 완료와 특정 crash/restart·권한 상실 경계를 검증했다. | Multipart 성능 우위, CANDIDATE MP 완료, 모든 crash-consistency/권한/보존 운영 gate가 완료됐다. |
| exact version Reader와 영속 HELD 소유권 인계가 구현됐다. | 객체가 절대 변경·삭제되지 않거나 자동 GC가 안전하게 동작한다. |

## 다음에 승인받을 최소 비교

**우선순위1은 기존 작은 비교를 반복하는 것이 아니라, 현재 NORMAL Multipart를 포함한3경로 비교다.** 기존 HTTP 대 단일 PUT N3는 인용하면 된다. 현재 누락된 질문은 MP의 part 제어/저널/Complete 비용과 서버 비용이다. 이번 감사에서 구현하거나 실행하지 않는다.

1. 동일 기존13,685,571B EXR/SHA를 다시 확인하고 A=HTTP_DISK, B=S3 단일 PUT, C=S3 NORMAL MP로 고정한다. MP TEST threshold/part size를 명시하고 모든 경로의 형식 검사·whole hash·저널 비용을 별도 기록한다. 모드마다 실제로 다른 검증/신뢰 책임을 같은 작업이라고 숨기지 않는다. WorkerApplication 전체인지 제품 Worker API/SubmissionRecovery probe인지 먼저 선택해 라벨링한다. 가능하면 클라이언트 JVM 시작 비용을 분리하고 지속 프로세스 상태를 통제한다.
2. 최소 순서는 ABC/BCA/CAB의3블록, 모드별3표본이다. 별도 warmup은 모드별1회로 명시해 본 표본에서 제외한다. 이는 모든 순서를 균형화한 설계는 아니므로 한계를 기록한다. 총12 route의 원시값/중앙값/min/max/블록별 차이를 보존하고 p95를 계산하지 않는다. cache를 비우지 않는다면 warm/cache/JIT/누적 version 조건을 기록한다.
3. 기존 #174/#175 계측을 좁게 재사용해 validation/hash/journal/authorize/PUT 또는 각 part/Complete/verify/status/finalize/Reader를 구분한다. `route_total`의 시작/끝, 중첩 span, SDK 호출수, payload와 wire, 서버 CPU 구간·RSS 표본·storage cgroup의 단위를 명시한다. 없는 센서는 null/NO_SENSOR로 남긴다. 작은 새 계측 프레임워크나 제품 최적화는 선행하지 않는다.
4. 신규 전용 PG17/Seaweed4.55/bucket/loopback 포트/소유 프로세스만 쓴다. 실행 직전 실제 RAM·디스크 여유와 파일/스토리지 증폭을 확인하고 총15분의 유한 예산을 다시 산정한다. 입력12회는156MiB 안팎의 논리 payload지만 물리 저장량 보증은 아니다. 기존의 수 GiB 프로세스 상한과 작은 tmpfs가12개 version을 수용하는지도 먼저 확인한다. 부족하면 반복 수나 보존 방법을 몰래 바꾸지 않고 중단한다. 첫 예상 밖 실패는 기록하고 후속 route를 SKIP한다. 기존5초 요청 timeout을 실험 중 늘리지 않는다.
5. 모든 성공 route는 DB backend/Output1/Task·Job 완료, exact version와 Reader SHA를 확인한다. 원본/영수증은 인증된 완료 전에 지우지 않는다. 권한 공격/버전 삭제/GC를 이 비교에 추가하지 않는다. permission gate는 운영 승격의 blocker로 별도 유지한다.

**우선순위2는 결과를 보고 결정하는256MiB, 그 뒤512MiB의 별도 승인 실험**이다. 기존13MiB3경로에서 MP 고정 비용만 비교한 뒤 큰 파일 질문이 남을 때 진행한다. 유효 EXR의 생성 설정/채널/물리 크기/생성 시간/RAM 상한을 생성 전에 고정하고 padding이나 실패 뒤 임의 설정 변경을 하지 않는다. 예상 바이트는 실제 압축 파일 크기 보증이 아니다. 우선 파일1개·동시성1의 calibration/smoke로 시작하고5초 timeout·디스크 증폭·Reader 비용을 관측한다. 512MiB×20프레임×3Worker 또는 원격 스토리지 부하는 이번 계획의 실행 승인이 아니다.

그 결과까지도 loopback/tmpfs 결과다. 원격 환경이나 실제 디스크의 처리량 주장은 별도 네트워크·물리 I/O 관측이 필요하다. 현 단계에서는 **정합성 기반 전송 경로는 상당 부분 구현됐고, 최적화의 일반성·대용량 이득은 아직 측정 과제**라고 정리한다.

## 이번 변경의 확인 범위

문서 링크/소스 경로 존재와 diff를 정적으로 확인한다. 제품 코드0, 신규 테스트0, 실제 실행0이다. 기존 PASS/FAIL은 위 보고서의 당시 소스·조건에만 귀속되며 이번 문서 작성의 새 테스트 결과가 아니다. #159/#157 및 다른 Draft의 상태는 변경하지 않는다.
