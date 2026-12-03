# PR187 리뷰 보완: 최초409 직후 전체 snapshot 직접 검사

## 변경과 결과

최초 stale FINALIZE409 뒤 Output0만 검사하고 전체 DB snapshot은 사후 비교하던 부분을 보완했다. `MultipartRoundToctouIntegrationTest` 한 파일에서 `beforeStaleFinalize`를 변수로 보존한다. 실제409/오류 코드 검사 직후 `afterStaleFinalize`를 한 번 수집해 evidence에 먼저 넣고, 두 Map 전체를 한국어 메시지의 `assertEquals`로 비교한다. 실패해도 기존 finally가 전후 진단을 보존한다. 기존 `snapshot()`의 Task/Attempt/Job/전송/Output, 시각·rowVersion·검증 근거를 그대로 비교한다.

새 run `fc9f6cb2ca7f49dd9671cb375702bc96`는 **실제 PG/HTTP + TEST Clock 조건37.109초 PASS**다. 실행 clean 소스는 `d381515dfc3d9ca52eed74fb8b6a28948a832c41`다. runner SHA는 기존과 같은 `988f7c489f265bbe328e59e59a0a78e8decb6cf75b62dd36e0e4beb89f380786`이며 이후 문서 커밋과 구분한다. 제품/Clock/Lease/재시도/auth/gate/runner 변경은0이다.

기존 [원래 보고서](multipart-status-round-toctou-159.md)와 evidence, run `4ea14efa13a347e5b556f9ccfa074fe2`의 raw SHA `9ba6a838c65a37d909c97a0d1e4f67aa821c286bcbe35acec37d20fec6854df7`를 그대로 보존했다. 이번 결과는 [별도 sanitized JSON](multipart-status-round-toctou-followup-159-evidence.json)에 추가한다.

## 직접 assertion이 통과한 범위

| 순서 | 실제 검사 |
|---|---|
| 과거 상태 조회 | 실제 loopback STATUS200 body 완전수신, round1/VERIFIED, 조회 전후 DB 불변 |
| 실행 회차 변경 | TEST Clock으로 원래 scan 서비스4회→FAILED→실제 retry202→round2→새 claim/start의 current Attempt5 |
| **최초 과거 finalize 거부** |409 TASK_OWNERSHIP_INVALID 직후 **전체 before/after snapshot 직접 assertion PASS**, Output0 |
| 새 결과 확정 | 모델 VERIFIED fixture의 실제 FINALIZE200→Output1/Task·Attempt5·Job COMPLETED |
| 과거 재요청 | finalize409/status409, 새 결과와 과거 transfer 근거 불변 |

최초 거부 직전과 직후 모두 Task는 round2/current5/RUNNING이고 Output은 비어 있다. 과거 transfer는 VERIFIED/rowVersion0, 같은 updatedAt/version/COMPOSITE/whole SHA/proof를 유지한다. 이전에는 이 전체 동일성을 raw 사후 비교로 확인했지만 이제 실제 통합 테스트 실패 조건에 직접 포함한다. Output0 및 기존 evidence 수집은 유지한다.

## 검증과 자원

사전 `compileTestJava`와 `ControlledDomainClockTest`2개 PASS다. 이후 새 자기 PostgreSQL17에서 통합 테스트1개를 **정확히 한 번** 실행해 PASS했다. 과거 Java13/Python4 근거는 재사용하며 이번에 다시 실행한 테스트 수로 합산하지 않는다. 정적 diff/JSON·민감정보 금지 검사도 PASS다.

600초/호스트128MiB/Windows Job3GiB, PG512MiB/CPU1/tmpfs192MiB, 테스트 JVM·Gradle512MiB 한도를 유지했다. 실제37.109초/23,104B, 자기 PG1개/Windows Job 회수, cleanup error0이다. 기존 사용자 DB/컨테이너/볼륨/파일은 변경하지 않았다. 임시 DB 자격은 환경변수만 사용했고 자격 파일은 없다.

## 변경하지 않은 한계

실제인 것은 PostgreSQL/Flyway/JPA/HTTP controller/기존 서비스 트랜잭션이다. Storage VERIFIED/whole SHA/COMPOSITE/version과 6MiB 크기는 **모델 fixture metadata**이며 파일 바이트나 실제 S3 checksum 측정이 아니다. WorkerApplication/Blender/SeaweedFS/EXR/Reader/저널 HELD·ACK·claim 차단은 실행하지 않았다. 원래 정책을 그대로 쓰는 제어 Clock과 수동 scan이며 자연시계 scheduler E2E가 아니다. Job 집계의 실제 `Instant.now()`와 domain Clock 차이도 기존 한계로 유지한다.

회차와 현재 Attempt가 함께 바뀌므로 round 조건 하나를 분리한 시험은 아니다. Mock gateway는 targetFingerprint만 관측하며 wire/물리I/O 센서는 없다. 실제 GC/권한/version DELETE 공격 요청0, 운영 활성화0, 기본 HTTP_DISK/PULL/S3 TEST OFF 유지다. 추가 실행이나 후속 기능은 시작하지 않았다. 같은 Draft PR187에서 리뷰를 기다린다.

문서 정리는 사용량 제한으로 한 차례 중단됐다. 당시 자동 승인 검토가 사용량 한도로 완료되지 않아 문서 생성 명령은 실행되지 않았으며, 재개 후 기존 통과 raw만 읽어 정리했다. 이를 검증 실패나 새 실행으로 분류하지 않는다.
