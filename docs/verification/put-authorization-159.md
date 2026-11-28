# TEST 단일 PUT 전송 허가·재발급 (#159 단계2 첫 PR)

## 구현 범위

기준 main `038ee2eabdae99fdb16ae1a57306e707577af161`의 삭제 인계 위에 새 독립 브랜치로 작업했다. [API 계약](../api-spec.md#test-단일-put-전송-허가-159-단계2-첫-구간)과 [V17](../erd.md#test-단일-put-허가-근거-159--v17)을 추가했다. 기존 HTTP_DISK·PULL과 V15 DISK-only는 그대로다. 기존 Draft #148/#150/#152/#155를 합치거나 수정하지 않았다.

새 API는 공통 내부 Bearer와 기존 normal/candidate 판정을 재사용한다. Project→Job Lock 아래 자격 확인→TX 밖 versioning 확인→짧은 TX의 재검사/동일 전송·메타데이터 결합/로컬 서명/저장/마지막 검사→커밋 성공 뒤 URL 반환 순서다. endpoint/region/bucket 대상 fingerprint·mode/만료 근거를 저장하지만 URL/장기 credential은 저장하지 않는다. 응답 expiresAt은 이번 URL, 영속 상한은 기발급 URL의 최대 만료다. 재발급으로 과거 권한 수명을 잊지 않는다.

NORMAL은 현재 RUNNING/Lease/Worker/회차/fingerprint가 일치해야 하며 기존 HTTP의 완료 중복 허용을 새 S3 허가로 확대하지 않는다. CANDIDATE는 기존 check의 UPLOAD만 허용한다. 실제 중단·복구 secret·회차/입력·기존 성공/취소 검사를 새로 복제하지 않는다. 공통 토큰+Worker ID의 기존 신뢰 모델을 유지하며 새로운 Worker별 암호 신원을 구현한 것은 아니다.

기본 OFF에서는 S3 bean/credential/network가 필요 없다. `s3-direct-test` profile과 명시 TEST 플래그를 함께 켜야 하며 TTL·상한 크기·endpoint·서버 자격을 설정해야 한다. 실험의30초/1024바이트는 테스트 값으로 운영 정책이 아니다. SDK2.59.10을 고정했고 공식 [presigner API](https://docs.aws.amazon.com/java/api/latest/software/amazon/awssdk/services/s3/presigner/S3Presigner.html)를 확인했다. SDK의 자동 checksum 응답 검증 설정과 달리 PUT의 SHA256은 명시한 서명 header로 유지한다.

## 실제 결과와 환경 차이

[허용 원시 필드·소스 hash·영수증](put-authorization-159-evidence.json)을 보존했다. 같은 테스트의 재시도를 독립 표본처럼 합산하지 않는다.

| 검증 | 결과 | 실제 범위·제약 |
|---|---|---|
| 최종 선택 단위/HTTP |51 PASS |새HTTP4·Gateway/모델4, 기존 ResultTransfer25·OutputHttp3·OutputQueryHttp11·CandidateHttp4 |
| 첫 PG 기존 회귀 |49 PASS |Job삭제29·Project13·transfer4·Output조회3. 기존 기본OFF 기동도 S3 설정 없이 유지 |
| 새 도메인 통합 |첫9건 중8 PASS/정상PUT1 FAIL, 진단9건도 같은 분포 |권한·영속/재발급·취소/삭제 재검사·rollback/afterCommit 응답 실패는 검증. 하지만 두 run의 저장소 argv가 잘못되어 정상 S3 인증 구성/전송 성공의 근거로 쓰지 않음 |
| 수정된 환경의 마지막 정상1건 |PASS |실제 Spring HTTP→PG 영속→checksum/header-bound URL→정상 PUT200→PUT 응답의 정확 version 진단 GET 바이트 일치→삭제 HELD 인계 |
| 실제 Worker/Blender/EXR |NOT TESTED |입력은 ImageIO가 생성한 유효2x2 PNG68바이트. Worker 애플리케이션은 실행하지 않음 |
| MP/제품 HEAD·pin/finish/Output확정·reader/GC |미구현 |저장소에 파일이 생겨도 transfer ISSUED/RenderOutput0/Task RUNNING |
| 권한·버전 삭제 공격 |BLOCKED/요청0 유지 |자기 신규 버킷의 정상 versioning 초기 설정과 공격 검증은 다름 |

정상 입력 SHA256은 `d2809211f64314037d6fe3cb7bb784b6a19c986fa35850a0caaf5ad8fd4b97d4`, PUT200의 응답 version은 `6713e8c7b95f5789529bc6bef8801086`이었다. 사후 GET은 이 버전을 명시한 테스트 진단이다. 제품은 GET/HEAD로 결과를 검증하거나 version을 pin하지 않았다. 로컬 원본/Worker 저널 처분도 수행하지 않았다.

새 통합은 실제 loopback Spring HTTP와 PostgreSQL/S3를 사용한다. Job/Task 입력은 SQL fixture이고 Worker 등록·Heartbeat·claim·start는 실제 도메인 서비스를 호출했다. candidate 만료 상태는 SQL fixture, 실제 중단 확인은 기존 서비스다. 취소/삭제는 versioning 확인과 다음 TX 사이의 결정적 callback으로 주입했다. 네트워크 단절·자연 동시성·실제 Worker 종료가 아니다. afterCommit callback 예외는 실제 커밋 성공 후 응답 실패이며 JDBC commit 결과 불명확을 재현한 것이 아니다.

첫 단위7건 중1건은 MockMvc reissue servletPath fixture가 잘못돼404였다. fixture를 고친 후 통과했다. 이후 재발급 TTL을 줄이면 과거 URL 상한을 잊는 단위 RED1건을 확인해 최대기한 보존으로 고쳤다. NORMAL 누락 헤더 guard도 단위에서400으로 확인했다. **마지막 실제 run 뒤 이 두 보완은 단위만 검증했으며 실제 run을 추가하지 않았다.** measured/final 소스 hash를 분리했다.

## 두 실패와 마지막 수정의 근거

처음 PUT는 두 번 모두500 InternalError였다. 두번째의 마스킹 저장소 로그에는 `lookup 127: no such host`가 기록됐다. 원인은 용량/서명으로 추측해 고치지 않았다. PowerShell native argv collector로 unquoted `-ip=127.0.0.1`가 `-ip=127`, `.0.0.1`로 나뉘고 점이 든 다른 flag도 분리됨을 확인했다. 공식 [mini flag](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/command/mini.go)는 해당 이름을 받고, main #145 Python runner는 문자열 argv 배열을 사용한다.

마지막 실행은 **제품 코드/서명/정책을 그대로 두고 하네스의 argv 보존만 수정**했다. Docker create 후 Config.Cmd가 정확한 IP/bind/s3.config/volume.max/volumeSizeLimit 문자열 배열과 같음을 검사한 뒤 기동했다. readonly 자격 파일 mount도 확인했다. 이는 보안 권한 시험이 아니다. 앞선500을 지우거나 제품 검증 PASS로 바꾸지 않았다. 저장소 내부 오류 chunk cleanup 로그는 있었지만 클라이언트의 Object/Version DELETE 요청은0이다.

## 비용·자원·재현 조건

각 run은 새 UUID 이름/라벨의 PostgreSQL17와 공식 SeaweedFS4.55 digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`만 사용했다. loopback 동적 포트·새 DB/schema/버킷·임시 root/credential이었다. 기존 DB/컨테이너/볼륨/자료는 변경하지 않았다.

- PG: CPU1/512MiB/tmpfs192MiB. S3: CPU1/768MiB/data tmpfs256MiB/tmp16MiB, 마지막은 volume1·64MiB flag 검사. JVM heap512MiB/CPU2.
- run1 `c4dc139d3ab9460f91358a56480a935f`:33.241초, 실패.
- run2 `7c19d4c3f8ed46f5bfc8ba6e253a66fb`:23.767초, 진단 실패.
- run3 `233cf839bfb948f086d0c8173af48061`:21.643초, 정상1 PASS.
- 합계78.651초,900초 목표 내. 테스트 입력은 각68바이트, 성공1건. wire 전송량/성능 수치로 해석하지 않는다. S3 data 사용량은 최대344KiB 관측이며 Docker 물리 사용량 전체가 아니다.
- 세 run의 생성 ID/이름/이슈·run 라벨을 확인한 뒤 컨테이너6개와 credential 파일을 회수했다. 캐시 이미지는 보존했고 해당 run 자원/자격 파일 부재를 확인했다. 원시 XML·마스킹 로그·영수증은 새 worktree ignored data/issue159-put 아래 보존, 공개 JSON은 allowlist 값만 담는다.

재현 시 기존 DB 대신 새 일회용 PostgreSQL의 TEST_DB_URL/USERNAME/PASSWORD, 전용 storage의 TEST_S3_ENDPOINT/ACCESS_KEY/SECRET_KEY/BUCKET, 새 TEST_PUT_EVIDENCE 파일을 지정해야 한다. 테스트는 새 bucket을 만들고 초기 versioning을 설정하며 운영 대상에 사용하면 안 된다. Gradle 실행은 다음 선택 범위다.

```text
:server:test --tests '*ResultTransferPutHttpTest' --tests '*S3PutGatewayTest' --tests '*ResultTransferTest' --tests '*OutputHttpTest' --tests '*OutputQueryHttpTest' --tests '*ResultCandidateHttpTest'
:server:integrationTest --tests '*ResultTransferPutIntegrationTest' --tests '*ResultTransferIntegrationTest' --tests '*OutputQueryIntegrationTest' --tests '*JobDeletionIntegrationTest' --tests '*ProjectLifecycleIntegrationTest'
```

## 남은 제한과 후속 순서

미리 발급한 URL은 취소/Lease 만료/도메인 삭제 직후에도 수명 내 PUT를 할 수 있다. 재발급은 거부하지만 기존 URL을 즉시 회수하지 못하며 HELD 보존 근거는 정리 승인이 아니다. versioning 확인 뒤 관리자 설정 변경, 악의적 Worker/자격 유출·버전 삭제, 진짜 DB commit unknown·네트워크/프로세스 장애는 미검증이다. storage 보안 완료/운영 전환을 주장하지 않는다.

후속은 별도 검토 후 Server MP/정확 version HEAD·checksum 근거→최종 Lease/Candidate·RenderOutput 확정→Worker 전송/저널→DISK/S3 reader/ZIP/preview·영속 cleanup 순서다. 실제 metadata 바인딩 전체 조합·경쟁 순서를 완전 검증한 것은 아니다. 여러 미확정 기록/과거 기초 행/HELD/VERIFIED는 자동 재개하지 않는다. bindMultipartUpload의 같은 ID 재시도 시 updatedAt 갱신 문제는 이번에 고치지 않았다. 다른 이슈·PR을 자동 착수/병합하지 않았으며 #159는 OPEN, 새 PR은 Draft다.
