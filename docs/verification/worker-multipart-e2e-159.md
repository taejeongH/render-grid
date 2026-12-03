# 실제 WorkerApplication + Blender Multipart 정상 경로 (#159)

## 결론: 전체 FAIL, Reader/ACK/후속 claim gate 미완료

신규 실행 `294b5f7bd37e4ecaa8321d95b776799a` 하나만 수행했고 **92.407초 FAIL**이다. 실제 WorkerApplication과 Blender5.2.3 LTS가 새 EXR을 만들고 NORMAL Multipart를 전송하여 DB Job/Attempt COMPLETED와 S3 Output1개까지 도달했다. 그 뒤 하네스의 잘못된 DB 컬럼 조회가 실패했다. 제품 결함으로 확인된 것은 없으며 제품 코드는 변경하지 않았다. 첫 실패 뒤 실제 재실행하지 않았다.

Reader SHA, 최종 ACK 뒤 저널 정리, 후속 claim 재개까지 통과한 E2E라고 주장하지 않는다. 원시 실패 파일의 SHA와 안전한 projection은 [evidence](worker-multipart-e2e-159-evidence.json)에 보존했다. 과거 #177/#178의 파일 fixture 결과와 이번 실제 프로세스 실행을 구분한다.

## 실행 조건과 사실

실행 소스는 `388d75e0d6abdd787d7c159513dcdab5c9723ebe`이며 원장상 clean이었다. 이후 projection 수정/단위/문서 커밋은 이 실제 실행에 포함되지 않는다. main 기반은 PR#178 squash `7c5b612bfdf398d6019823858a3a15a395e4e996`이다.

새 전용 PG17과 고정 SeaweedFS4.55 이미지 digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`를 사용했다. 실제 Server는 Gradle 통합 테스트 JVM의 SpringApplication이며 WorkerApplication은 별도 JVM이다. Project/Job/Task 초기 생성과 archive 경로 연결은 SQL fixture다. 실제 웹 업로드/metadata 분석/Job 생성 API를 검증한 것은 아니다. Worker register/heartbeat/claim/start와 Blender 실행·정상 제출은 제품 경로다.

빈 factory scene에서 brush/library를 제거하고 외부 참조가 없음을 확인하여 새 .blend를 저장했다. 단일 프레임 Cycles CPU,1sample,1thread,512×512,FLOAT,NONE 압축이며 Combined/Depth/Normal/Noisy Image/Energy AOV를 포함한다. 기존 EXR 바이트를 입력 결과로 복사하지 않았다. Worker가 새로 생성한 결과는 다음과 같다.

- 실제 크기 **13,685,768B**.
- SHA256 **`3fc8357247b8fce7ee26735a5af06cbf29d5157a3ab63f59bcabff31d0f734b9`**. 정리 전 DB Output SHA와 종료 후 남은 원본 SHA가 일치한다.
- 실제 헤더는5 EXR image part,13 FLOAT 채널,compressionCode0,NONE,512×512이다. EXR image part와 S3 Multipart part는 다르다.
- S3 part는 5,242,880 / 5,242,880 / 3,200,008B다. 영수증에는 각 part SHA/ETag와 정확한 uploadId/transferId/version이 남았다.
- Storage COMPOSITE는 **`3vLJCuyPX/vf7+ved+b751uK3/PgaHrrHMklF7j5r60=-3`**다. whole SHA와 다른 근거다.

헤더 관측은 모든 AOV 픽셀을 재디코딩한 증거가 아니다. Worker의 제품 로컬 형식/whole SHA 검증 및 서버의 기존 Complete/HEAD/finalizer를 거쳐 Output이 생긴 사실과 사후 헤더/원본 해시 확인을 구분한다.

## 단계별 결과

| 단계 | 결과/근거 |
|---|---|
| 실제 WorkerApplication 시작/Blender 렌더 | 실행됨. 새 result.exr가 보존됐고 정상 Output을 생성했다 |
| Worker whole SHA/Multipart 전송 | 영수증에3part 성공 ETag/SHA와 exact version/COMPOSITE 보존 |
| NORMAL Output/Job/Attempt | raw DB snapshot에 S3 Output1개/TRUSTED_WORKER_MULTIPART, Job/Attempt COMPLETED, failure_reason null |
| Task 완료·렌더 exit0/PID 종료 | 코드 assertion 통과 후 projection에서 실패했지만 해당 값/PID/start를 공개 원시 snapshot에 남기지 못함. 증거 보존 한계 |
| transfer VERIFIED/COMPLETED 직접 DB snapshot | **NOT TESTED/수집 실패**. 잘못된 컬럼으로 조회 실패 |
| Reader HTTP/SHA | **NOT TESTED**. 그 전에 실패하여 호출하지 않음 |
| ACK 뒤 저널 정리/후속 empty claim | **NOT TESTED**. 테스트 종료 후 로컬 FINISH_STARTED/notheld와 원본이 남아 있음 |
| SDK GET0 검증 및 Reader GET 분리 | 센서 구현/단위는 있으나 이번 결과 수집 지점에 못 도달. **미측정** |
| OS restart/응답 유실/CANDIDATE/GC | 실행하지 않음 |

테스트는 Job 완료 직후 projection 예외 때문에 자기 Worker를 종료했다. FINISH_STARTED 보존을 제품 자동 복구 실패라고 판정할 수 없다. FINAL_ACKNOWLEDGED를 직접 관측했다거나 ACK 후 claim이 성공했다고 해석하지 않는다. 후속 claim 센서는 실제 TaskAssignmentService.claim의 Optional.empty 반환을 관측하는 것으로, TCP 수신 완료204의 별도 관측은 아니다.

## 실패 원인과 최소 보완

`ResultTransfer.versionId`의 JPA/DB 컬럼은 `version_id`다. 하네스가 RenderOutput 컬럼명 `storage_version_id`를 transfer 조회에도 사용해 `BadSqlGrammarException`/PostgreSQL `column does not exist`가 발생했다. finally의 transfer snapshot에도 같은 오기가 있어 suppressed 실패가 추가됐다. 먼저 기록한 Job/Attempt/Output snapshot은 남았지만 transfer/PID 상세 보존은 불완전했다.

원시 실패 파일을 수정하지 않았다. 하네스만 `version_id AS storage_version_id`로 보완하고 JPA `@Column`과 projection의 일치 단위를 추가했다. PID/start 정보를 transfer 조회 전에 저장하도록 옮겼다. 이 수정은 단위와 컴파일만 확인했으며 새 실제 PG/Worker 실행으로 재검증하지 않았다. 운영 API/상태/Lease/timeout/proof/정책 변경은0이다.

## 테스트와 예산

초기 Java 관측기2개 + Multipart proof4/plan6/기존 HTTP3, 총15개 PASS. 실패 후 projection 매핑 단위를 추가하여 관측기3개 PASS다. 고유 테스트는16개이며 겹친 관측기2개를 두 번 더하지 않았다. Python 기존 자원 소유권/경로4개 PASS. compileTestJava/Worker installDist/output-validation JAR 준비 PASS. 처음 존재하지 않는 compileIntegrationTestJava 태스크를 지정한 사전 명령 실패도 있었으며 compileTestJava로 수정했다. 이 사전 실패는 실제 E2E 실행이 아니다.

600초/호스트128MiB 상한에서 실제 생성14,061,042B,92.407초였다. 새 UUID/loopback 포트/버킷,PG512MiB·tmpfs192MiB,Seaweed768MiB·tmpfs256MiB,Server JVM512MiB/Worker256MiB/Gradle512MiB 및 Windows Job 전체3GiB를 사용했다. 실행 전 C20.6GB/E463GB·가용 RAM 약32.7GiB를 확인했다. CPU 각1로 제한했고 Blender 추가 메모리는 같은 Job 상한에 포함된다. 새 자기 컨테이너2개/Windows Job 회수와 임시 credential 제거를 확인했고 cleanup error0이다. 기존 컨테이너/볼륨/자료는 수정하지 않았다. 제품 객체 GC/DELETE가 아니라 전용 자원 회수다. 권한/버전 삭제 공격·GC 요청0이다.

## 재현 준비와 남은 gate

`:worker:installDist :server:compileTestJava :output-validation:jar`를 먼저 준비한다. BLENDER_EXECUTABLE에5.2 실행 파일, TEST_WORKER_MULTIPART_E2E=true, WORKER_S3_RUN에 신규 UUID, WORKER_S3_RUN_ROOT에 새 `worker-s3-{UUID}` 절대 경로를 명시하고 `python -B scripts/verify_worker_s3.py`를 실행하는 전용 모드다. 짧은 루트를 사용하며 신규 경로/소유권/readable 입력 검사를 적용한다. credential과 signed URL은 공개하지 않는다.

Worker S3 직접 전송 TEST와 Multipart TEST를 함께 켜고 threshold1MiB/part5MiB를 명시했다. 이는 이번 테스트 조건이며 운영 기본값은 바꾸지 않는다. Worker 자식 환경에서 TEST_S3/AWS/TEST_DB credential을 제거한다. 다음 별도 승인 실행은 projection 보완 후 실제 NORMAL 완료→Reader200/SHA→ACK/저널 정리→빈 claim 재개를 끝까지 확인하는 것이 우선이다. 실제 restart/fault/CANDIDATE Multipart/대형EXR/성능측정은 이번 범위가 아니며 자동 착수하지 않는다.
