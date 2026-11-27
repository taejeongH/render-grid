# 삭제 시 전송 소유권 HELD 인계 (#159 단계1)

## 결과와 범위

main `20b4204a8ce7549da7b43cd7e7e6518b6263d63b`에서 전송 기록이 있는 Job 삭제가 V15 FK에 막히는 문제를 먼저 재현했다. ISSUED/VERIFIED/HELD의 새 테스트3건 모두 `fk_transfer_attempt` 위반으로 실패했다. 수정 후 관련 단위40건과 PostgreSQL55건이 모두 통과했다. 상세 수·실행 영수증·검증 소스 SHA는 [증거 JSON](transfer-cleanup-handoff-159-evidence.json)에 있다.

기존 Project→Job Lock, 종료 가능 상태와 physical stop 확인을 통과한 삭제만 같은 TX에서 전송 원행 전체를 `held_result_transfer`로 인계한다. JSON 스냅샷은 owner/round/fingerprint·key/version/uploadId·예상 메타데이터·Worker 주장 SHA·storage checksum·원 상태/시각/row_version을 모두 보존한다. 그 뒤 원 transfer와 기존 Attempt/Task/Job 그래프를 삭제한다. Project 일괄 삭제도 같은 helper를 거친다.

단일 CTE의 DELETE RETURNING→INSERT는 삽입과 원행 제거가 하나의 SQL/TX다. 충돌을 무시하거나 보존 데이터를 덮어쓰지 않는다. INSERT/후속 그래프 삭제 실패 시 모두 롤백한다. V15 FK를 CASCADE로 바꾸지 않았다. 새 기록은 삭제 도메인의 FK 없는 역사적 ID를 저장하며, 기존 DISK 정리 목록/작업자가 처리하지 않는 **영속 HELD 소유권 보관**이다. Job/Project 삭제 성공이 S3 객체 삭제 완료를 뜻하지 않는다.

## 실제 확인

| 검증 | 실제 확인 범위 | 결과 |
|---|---|---|
| 수정 전 | 전송3상태의 기존 Job 삭제 |3/3 FK 실패(의도한 RED) |
| 전체 필드 보존 |3상태의 원 `to_jsonb(result_transfer)`와 인계 후 snapshot의 JSONB 동등성. 원행/Job 제거, 반복 삭제/디스크 cleanup 뒤 보존 행 유지 |3 PASS |
| 그래프 실패/재시도 | 인계 후 전용 PG trigger로 Attempt DELETE 실패. 원 전송/snapshot·원 파일 유지, 보존 행 롤백. trigger 해제 후 같은 요청 성공 |1 PASS |
| 보존 ID 충돌 | 다른 object_key를 가진 기존 보존 snapshot을 같은 UUID로 둔 fixture. 삭제 거부·기존 snapshot/원 transfer/Job 유지 |1 PASS |
| 동시 삭제 | 두 실행을 같은 latch로 시작, 모두 성공·보존1건 |1 PASS. 모든 스케줄 순서의 보증 아님 |
| Project 삭제 | 접수/progress 후 Project 제거, 정확한 version과 과거 Project ID 보존 |1 PASS |
| physical stop | 중단 요청 미확인 상태의 삭제 거부, 원 transfer 유지·인계0 |1 PASS |
| 기존 PostgreSQL 회귀 | 삭제 기존21+새8=29, 삭제 쿼리6, Project13, Output 조회3, transfer4 |55 PASS |
| 단위/HTTP | ResultTransfer25, OutputHttp3, OutputQueryHttp11, JobDeletionHttp1 |40 PASS |

최종 **95 PASS, 실패0, SKIP0**다. 선택 Gradle 작업의 Java/테스트 컴파일 및 diff·문서 정적 검사도 통과했다. 처음 RED 결과를 최종 실패로 섞거나 지우지 않았다. 원시 XML/로그는 새 worktree의 ignored `data/issue159/{runId}`와 `server/build` 산출에 보존한다. public JSON은 비밀값/URL/사용자 절대경로/프로젝트 원문을 담지 않는다.

```text
:server:test --tests '*ResultTransferTest' --tests '*OutputHttpTest' --tests '*OutputQueryHttpTest' --tests '*JobDeletionHttpTest'
:server:integrationTest --tests '*JobDeletionIntegrationTest' --tests '*ProjectLifecycleIntegrationTest' --tests '*ResultTransferIntegrationTest' --tests '*OutputQueryIntegrationTest' --tests '*JobDeletionQueryIntegrationTest'
```

## 전용 환경과 비용

Docker29.1.2, cached postgres:17-alpine, 새 UUID 컨테이너·DB·schema·임시 루트·loopback 포트만 사용했다. 실행 전 C 약19.97GB/E463.78GB·가용 RAM 약37GiB·기동 컨테이너0을 확인했다. 각 DB는 CPU1/메모리512MiB/데이터 tmpfs192MiB, 테스트프로세스270초 제한으로 두 run을 순차 실행했다.

- RED `1764ee6a7ccc43c3a1af84d2ab720dac`: UTC15:10:11.4318→15:10:32.5671,21.135초, loopback3224.
- GREEN `96d824eb5a7844fb8ac8bc01221ad722`: UTC15:12:01.2812→15:12:26.6684,25.387초, loopback4112.
- 두 실제 DB run 합계46.522초로 계획600초 이내. 시간은 성능 비교 수치가 아니다.
- 생성 ID·이름·이슈/run 라벨을 모두 확인하고 해당 컨테이너/credential 파일만 회수했다. 해당 라벨 자원과 credential 파일이 남지 않은 것을 확인했다. 기존 DB/컨테이너/볼륨·이미지/다른 worktree/ignored 원본은 변경하지 않았다.
- PG trigger는 전용 schema의 DB 예외 fixture다. OS/process crash·네트워크/실제 S3 장애 재현이 아니다. S3/Worker/Blender 실행0, 권한·버전 삭제 플랫폼 BLOCKED 요청0 유지.

## 한계와 다음 단계

HELD 목록의 목적은 불명확한 객체 소유 증거 보존이다. 처리기/공개 조회·재처리·GC·S3 DELETE는 없다. 목록의 존재나 age/DB 행 부재를 삭제 승인으로 해석하지 않는다. 미래 정리에는 live RenderOutput version 참조, 남은 URL/진행 전송·late writer, 정확 버전/소유권을 별도로 재검사해야 한다. JSON schema1의 후속 독자와 민감 필드 추가 시 검토도 필요하다. 이는 범용 archive 프레임워크가 아니다.

미래 transfer 생성/갱신 API는 같은 Job Lock과 도메인 자격을 검사해야 한다. 삭제와 직렬화하지 않는 직접 DB 삽입은 이 테스트가 승인하지 않으며 잔여 FK 충돌을 만들 수 있다. 현재 HTTP 흐름은 transfer를 생성하지 않는다. 실제 늦은 Worker 전송·서버 crash/commit 결과 불명확은 이번에 실행하지 않았다. DB TX 롤백과 객체 보존 정책을 구분한다.

**단계2는 미착수**다. SDK/서명 제어·인증/Lease/Candidate·서버 생성 key/transfer/uploadId·durable manifest·정확 version HEAD·HTTP 계약과 멱등 상태는 별도 규모다. 먼저 이 단계1 PR을 검토하고, 별도 작은 구현 승인 후 진행한다. Worker 전송/저널, S3 RenderOutput/reader/preview/cleanup은 그 이후다. HTTP_DISK/PULL·V15 DISK-only 제약·복구/재시도/Lease 정책은 유지한다. 다른 Draft PR을 병합하거나 PoC를 운영 소스에 가져오지 않았다.
