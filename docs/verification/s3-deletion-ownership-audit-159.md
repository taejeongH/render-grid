# S3 전송 삭제 소유권과 FK 감사 및 PostgreSQL 회귀

## 결론

**새 제품 결함은 재현되지 않았다. 제품/스키마 수정은0이다.** `result_transfer` FK 때문에 Job/Project 삭제가 무조건 막힌다는 문제는 이미 V16 인계와 V19 지연 FK로 처리돼 있다. 이를 중복 구현하지 않고, V20 Multipart 전체 진행 근거와 V21 확정 Output proof까지 보존하는지 검증했다.

새 run `2bd14305930b4f7d942102200f62bafe`는 **실제 PostgreSQL42개 PASS/실패0/생략0,45.063초**다. 기존32개 회귀와 신규10개를 같은 새 소유 DB/root에서 한 번 실행했다. 원격 main `82e38dcc5b1ce8d60a251bbffcc74e6429845002` 기반이며 실행 clean 소스는 `8df3ee3b2de59550e4bf44d43e6d49a6aa625b09`다. 이후 문서 커밋과 구분한다. [sanitized 원시 JSON/해시/전체 실행 테스트 목록](s3-deletion-ownership-audit-159-evidence.json)을 보존한다.

## 이미 해결된 계약과 근거

| 경계 | 현재 구현과 의미 |
|---|---|
| V15 transfer→Attempt | `fk_transfer_attempt(task_id,attempt_id)`가 `task_attempt(task_id,id)`를 ON DELETE RESTRICT로 참조한다. task_id에 별도 직접 FK를 추가한 구조가 아니라 복합 FK가 Task/Attempt 소유 일치를 보장한다. |
| V16 삭제 인계 | `held_result_transfer`는 삭제된 Job/Project와 독립된 HELD 보존 목록이다. FK CASCADE로 전송 근거를 버리지 않는다. |
| V19 Output→transfer | `fk_output_transfer_owner(result_transfer_id,task_id,attempt_id)`는 DEFERRABLE INITIALLY DEFERRED인 NO ACTION이다. 기존 삭제 TX가 transfer 근거를 먼저 인계하고 Output을 제거한 뒤 commit 시 검사한다. RESTRICT나 CASCADE로 바꾸지 않았다. |
| V20 Multipart | plan/operation/completion manifest/receipt/uploadId/인증 만료 근거가 transfer 컬럼이다. 인계의 `to_jsonb(moved)`가 전체 행을 보존하므로 별도 MP 인계 모듈이 필요하지 않다. |
| V21 확정 proof | whole SHA 신뢰 출처 `TRUSTED_WORKER_MULTIPART`와 Storage COMPOSITE를 구분한다. 인계 때 `confirmed_output` 전체 행도 보존해 exact bucket/key/version과 Output proof를 남긴다. |
| Job 삭제 | `JobDeletionService.deleteDatabase/deleteLockedJob()`의 Project→Job 잠금, 종료 상태 재검사, pending-stop 검사 후 파일 목록과 소유권 인계/그래프 삭제가 한 TX다. |
| Project 삭제 | `ProjectDeletionService.request/progress()`→`prepareProjectDeletion()`이 같은 Job 인계 경로를 사용한다. 모든 Job 종료 및 stop 확인 전에는 진행을 보류한다. |
| DISK/S3 분리 | `JobDeletionRepository.outputPaths()`는 storage_backend=DISK만 반환한다. S3 object key를 로컬 경로로 삭제하지 않는다. |
| 삭제 후 늦은 관측 | `MultipartReceiptRepository.retain()`은 transferId/bucket/key/원 operation을 맞추고 기존 receipt와 같거나 아직 없을 때만 `late_multipart_receipt`를 붙인다. 다른 소유권/다른 관측으로 덮어쓰지 않는다. |

실제 PG의 `pg_constraint`에서도 transfer FK는 `confdeltype=r`/즉시 검사, Output FK는 `confdeltype=a`/deferrable=true/initially deferred=true였다. 컬럼쌍은 V15/V19 적용 SQL로 확인했으며 이번 live projection에 conkey/confkey 배열은 포함하지 않았다. transfer가 연결된 **비현재** 과거 Attempt를 직접 삭제해 `fk_transfer_attempt` 거부를 확인했고, 정식 인계 경로에서는 같은 그래프가 정상 삭제됐다.

## 삭제 흐름과 rollback 의미

1. Project 다음 Job 잠금을 획득하고 실제 DB의 종료 상태 및 미확인 stop을 다시 읽는다. 단건 Job은 pending stop이면409 JOB_EXECUTION_STOP_PENDING이며, Project progress는 종료 가능할 때까지 보류한다.
2. DISK 결과·Attempt 로그/임시 경로만 영속 파일 목록에 기록한다.
3. `retainResultTransfers()`의 DELETE RETURNING+INSERT를 같은 TX에서 실행한다. 원행 전체와 연결된 confirmed_output을 HELD에 저장한다. 인계 충돌이나 후속 삭제 실패는 전체 TX를 rollback한다.
4. Output 제거→Task current 참조 해제→Attempt→Task→Job을 삭제한다. Output FK는 commit에서 검사된다. Project 제거도 별도 파일 준비·정리 완료 조건을 따른다.
5. DB commit 뒤 DISK 파일 목록만 정리한다. 파일/정리 목록 commit 실패는 기존 목록을 남겨 반복 DELETE/정리 작업자가 재시도한다. 이 기능은 S3 객체 삭제가 아니다.

`held_result_transfer`는 **보관 책임과 진단 근거**다. 즉시 실행할 S3 GC 작업 목록, 객체 삭제 승인, 물리 종료 증명이 아니다. live Output이 있는 동안 version을 삭제하는 기능도 없다. late writer/commit unknown처럼 판단이 불명확한 대상은 기존 source snapshot과 후속 관측을 보존할 뿐 시간·목록만으로 삭제하지 않는다.

## 새 PostgreSQL10개

| case | 실제 검증 |
|---|---|
| NORMAL ISSUED_PUT/CREATING/READY/COMPLETING/VERIFIED/HELD_UNKNOWN 6개 | 모델의 정상 전이로 생성한 전체 source JSON과 HELD source_snapshot의 JSONB 동일성. 삭제 반복 뒤 HELD 행 불변, 로컬 정리 목록에 object key 없음. |
| 확정 MP Output Job/Project 2개 | V21 whole SHA/COMPOSITE/exact version/TRUSTED_WORKER_MULTIPART를 confirmed_output에 보존. 실제 그래프 및 Project 제거와 S3 경로의 DISK 미혼합. |
| 삭제 후 late CREATE receipt 1개 | 원 source 필드는 그대로이고 late 필드만 추가. 동일 receipt는 논리 멱등, 다른 bucket/key/operation/receipt는 거부·보존. 실제 repository/PG이며 원격 writer 경합은 아님. |
| 직접 과거 Attempt 삭제 1개 | 예상한 FK_RESTRICT 실패를 검사한 뒤 정식 삭제 인계 성공. 의도된 FK 실패는 테스트 PASS 조건이며 예상밖 장애로 처리하지 않는다. |

MP plan은 논리5MiB+1MiB/6MiB metadata다. EXR 바이트나 Storage checksum을 생성·검증하지 않았다. `reserveMultipart/multipartCreated/reserveMultipartOperation/completeMultipartEvidence/holdMultipart`의 실제 모델 전이를 사용했지만 Job/Task/Attempt의 초기 종료 상태와 일부 기존 stop 조건은 SQL fixture다. 실제 render/중단 보고나 실제 업로드 중 삭제로 포장하지 않는다.

late receipt의 원 snapshot과 held_at 등 원필드가 유지되고 허용된 관측 필드만 추가된 것을 구분한다. 같은 receipt를 다시 넣을 때 SQL UPDATE는 실행될 수 있으므로 물리 row update/WAL0으로 주장하지 않는다. 여기서 멱등은 보존된 논리 값이 같다는 뜻이다.

## 기존32개 회귀 재사용과 계층 구분

동일 PG suite의 기존 case는 DISK Job/Project 삭제와 공유 Project 보존, PUT S3 exact locator 인계, 실패 rollback/retry, 파일 정리 실패 후 재기동 재시도, 인계 충돌, 동시 반복 삭제/수동 retry 경합, pending-stop, preview/cache 삭제 경계를 포함한다. 이번에는 그 제품 흐름을 바꾸지 않고 함께 실행했다. 새10개와 합쳐42개다.

사전 Java12개 PASS는 MockMvc 삭제 HTTP 계약1, pending-stop 단위1, 임시 파일/경로 안전6, MP proof4다. Python 소유권4개도 PASS했다. PostgreSQL suite는 `WebApplicationType.NONE`의 실제 Spring 서비스/JPA TX이며 실제 HTTP socket은 아니다. HTTP 상태 코드는 위 MockMvc 단위와 기존 별도 실제 실험을 참고하되 이번 PG 결과와 섞지 않는다.

status/finalizer가 삭제 뒤 권한을 되살리지 않는 계약은 [STATUS/별도 확정 TX 검증](multipart-status-round-toctou-159.md), 실제 취소·삭제와 후보 경합은 [기존 Worker 후보 삭제 검증](worker-s3-candidate-deletion-159.md)의 범위와 연결한다. 이를 이번 suite에서 새로 실제 Worker/S3 경합으로 재실행한 것은 아니다. actual late Create 관측은 [선행 서버 MP 남은 gate 검증](s3-server-multipart-gates-159.md)의 근거를 재사용하며 이번에는 저장소 CAS 비교만 실제 PG로 확대했다.

## 자원·증거·남은 gate

- source clean/runner 및 테스트 SHA는 preflight와 resource receipt에 있다. first unexpected failure면 `--fail-fast`와 runner 실패로 멈추며 이번 실행은 예상밖 실패0이다. 추가 실제 반복은 하지 않았다.
- 기존 TEST가 만드는 디렉터리를 TEST_RUN_ROOT 아래 새 leaf로 한정했다. 기존 사용자 파일/DB/컨테이너/볼륨/과거 raw를 변경하지 않았다. own root의 작은 DISK fixture만 생성·삭제했다.
- 실행 전 C16.9GB/E462.8GB/가용 RAM 약36.5GiB/실행 컨테이너0. 새 PG512MiB/CPU1/tmpfs192MiB, 테스트 JVM·Gradle512MiB, Windows Job3GiB,600초/호스트128MiB 한도다. 실제45.063초/51,900B, 자기 PG1개/Job 회수, cleanup error0이다.
- S3/Worker/Blender 기동0. 실제 SDK GET/HEAD/Abort/Delete, GC, version DELETE/권한 공격은 실행하지 않았다. S3 트래픽/물리 객체 보존/원격 late writer/commit unknown은 NOT TESTED이며 wire 센서는 없다.
- 새 FK/migration/소유권 모델/API/자동 처분 정책은 필요하지 않아 추가하지 않았다. HTTP_DISK/PULL/S3 TEST 기본 OFF를 유지한다. 이 감사 PASS는 운영 S3 활성화나 #159 전체 완료 판정이 아니다.

후속 운영 단계에는 exact version 삭제의 소유권 재검사, 실제 권한 gate, 불명확/고아 객체의 별도 처분 정책과 실제 장애 복구 검증이 여전히 필요하다. 이번에는 새 기능/이슈를 만들거나 그 처분을 실행하지 않았다.

재현은 Docker Linux 엔진이 이미 실행된 상태에서 `python -B scripts/verify_s3_deletion_ownership.py`다. 새 소유 PG와 임시 root만 생성하며 source SHA/원시 근거를 남긴다. 실패하면 자동 재시도하지 않는다. Draft 리뷰 전 병합·ready·이슈 종료는 하지 않는다.
