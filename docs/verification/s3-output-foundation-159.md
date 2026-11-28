# S3 최종 확정의 저장·조회·삭제 선행 기반 (#159 stage1)

## 이번에 구현한 범위

**최종 확정 API와 Task/Attempt/Job 완료·후보 채택은 구현하지 않았다. 실제 S3 PUT→최종 확정 E2E도 실행하지 않았다.** 사용자 승인에 포함된 안전한 단계 축소를 적용했다. 기존 DISK consumer를 유지한 채 CHECK만 완화하면 다운로드가 null 경로를 열거나 S3 key가 디스크 삭제 목록에 들어갈 수 있어 먼저 저장/조회/삭제 경계를 연결했다.

변경 제품은7개 Java 파일과 V19 migration1개다. 새로운 storage framework, 외부 SDK, 설정 flag, cleanup 실행기는 없다. 기존 HTTP_DISK/PULL 기본값과 S3 TEST 기본OFF를 유지한다. S3 모델 factory는 테스트 외 운영 호출부가 없고 기존 complete/adopt의 상태 변경 로직은 수정하지 않았다.

| 확인한 실제 소비 경로 | 적용한 경계 |
|---|---|
| RenderOutput.locator의 DISK 고정 | backend별 exact locator. S3 key를 storage_path에 넣지 않음 |
| ConfirmedOutput JPQL·개별 다운로드·ZIP·PNG preview | backend를 내부 projection에 포함하고 S3 읽기를503으로 명시 거부. 공개 목록 응답은 불변 |
| OutputPreviewCacheService.open/snapshot | 요청과 재조회 결과 모두 DISK guard. S3에서 Blender/파일 열기 없음 |
| JobDeletionRepository.outputPaths | DISK 행만 디스크 큐로 보냄 |
| 기존 transfer 인계→output/Attempt 삭제 순서 | live output FK를 커밋까지 검사. 동일 TX에서 exact 출력 snapshot도 인계하고 그래프 제거 |

V19는 기존 V18 DISK 경로/크기/행을 보존한다. S3 행에는 bucket/key/정확한 non-null version, transfer UUID와 소유 Task/Attempt, 전체 SHA와 검증 proof/raw checksum type/value가 필요하다. `RenderOutput.verifiedS3`는 VERIFIED PUT의 기존 서버 허가와 일치하는 whole SHA 근거만 복사한다. ISSUED/HELD/COMPOSITE/다른 checksum은 거부한다. 이 factory 자체는 인증·Lease·회차·취소·현재 Attempt 검사를 하지 않으며 호출 권한이나 Task 완료를 부여하지 않는다. 후속 finalizer가 반드시 기존 도메인 검사를 해야 한다.

출력→전송 복합 FK는 기본 NO ACTION/DEFERRABLE INITIALLY DEFERRED다. transfer→Attempt의 기존 RESTRICT는 바꾸지 않았다. live output을 남긴 채 transfer 삭제/인계만 커밋하면23503으로 실패한다. 기존 도메인 삭제 TX는 `confirmed_output`을 포함한 HELD 근거를 보존하고 output과 Attempt를 모두 제거하므로 커밋한다. 이미 미확정이던 transfer는 기존 snapshot 형태를 유지한다. S3 객체 DELETE·격리·GC·보관 기간은 추가하지 않았다.

## 검증

선택 단위 **53 PASS / 0 FAIL / 0 SKIP**:

- 신규 RenderOutputS3LocatorTest3: exact locator/proof·raw null 보존, 명시 FULL_OBJECT, 잘못된 상태/COMPOSITE/checksum 거부.
- OutputQueryHttpTest12: 기존11+S3 다운로드/preview/혼합 ZIP503 및 공개 metadata 불변1.
- OutputPreviewCacheServiceTest11: 기존10+S3에서 TX/Blender 호출 전 거부1.
- 기존 ResultTransferTest26, OutputQueryServiceTest1.

실제 PostgreSQL17-alpine **47 PASS / 0 FAIL / 0 SKIP**:

- ResultTransferIntegrationTest6: V18 DISK→V19 경로 보존, S3 위치/근거 영속 재조회, live output이 있는 transfer 단독 삭제 및 인계-only 커밋 거부(SQLSTATE23503), CHECK/기존 소유권 회귀.
- JobDeletionIntegrationTest32: 신규3건은 S3 fixture의 Job/Project 삭제 snapshot 인계와 디스크 큐 배제, 삭제 trigger 실패 전체 롤백 후 재시도. 기존29건은 DISK 파일/preview/중단·재시도/동시삭제/transfer 인계 회귀.
- JobDeletionQueryIntegrationTest6, OutputQueryIntegrationTest3: 기존 쿼리·DISK 공개/다운로드 회귀.

새 S3 행은 실제 Storage에서 생성한 결과가 아니라 VERIFIED 근거를 가진 **DB fixture**다. fixture가 이미 완료 상태인 Job/Task/Attempt를 사용한 것은 모델/삭제 그래프를 검증하기 위한 것이며 실제 최종 확정이나 상태 집계의 증명이 아니다. 혼합 ZIP/preview503은 MockMvc 및 캐시 단위 테스트다. SQL trigger 오류는 대역 실패이며 프로세스 crash/실제 네트워크 장애가 아니다. 원본/루트 밖 파일을 대상으로 접근하거나 손상시키는 실험은 하지 않았다. guard가 로컬 파일/Blender 호출 전에 종료되는 범위를 검증했다.

소스 컴파일 및 diff 검사를 수행했다. Docker 검증은 run `096e9cc5ddfc49f3b58867697077acd1`, 2026-11-28 10:20:40.9238058~10:21:04.8279217 UTC, 준비 포함23.905초다. 새 PG1CPU/512MiB/tmpfs192MiB, 테스트 JVM512MiB/2CPU,600초 상한을 사용했다. S3/Blender/Worker는 기동하지 않았다. [집계 증거](s3-output-foundation-159-evidence.json)는 XML 집계와 허용 필드 receipt이며 DB 덤프가 아니다.

전용 컨테이너 ID `e5bf12fdb73b57407625dde4a6016e0aad089816c6c68b26983485a96cfe7918`의 전체 ID/이름/issue/phase/run 라벨을 확인해 회수했다. 해당 run 컨테이너0건과 credential 파일 제거를 확인했다. tmpfs는 컨테이너와 제거됐다. 공유 이미지 캐시/기존 DB·파일·다른 worktree는 변경하지 않았다. 권한/버전 삭제/관리 공격은0회다.

## 다음 finalizer의 선행 조건과 미검증

1. `OutputService.lockOwned/complete`는 DISK 파일 검사·완료 멱등·최종 Lease 재검사를 결합한다. `ResultCandidateService.decision/adopt`는 secret/실제 stopped/회차·fingerprint·다른 성공 우선과 대체 Attempt 중단·집계를 결합한다. S3 finalizer는 이를 보존하는 별도 좁은 경로로 연결해야 한다. 이번 PR은 이 판정을 복제하거나 완화하지 않았다.
2. VERIFIED transfer와 exact output identity를 같은 Project→Job TX에서 확정하고 UNIQUE(task)·롤백·commit unknown 보존·동일 결과 멱등/다른 transfer 충돌을 검증해야 한다. verify 직후의 Lease/취소/삭제 변경과 후보 대체 실행 중단도 실제 테스트가 필요하다.
3. 실제 S3 reader를 만들거나 TEST의503 제한을 명시해 사용해야 한다. 구버전으로 단순 롤백하면 S3 row를 읽지 못하므로 S3 producer 활성 이후에는 backend-aware 호환 코드가 필요하다.
4. `scripts/audit_mvp.py`, 일부 복구 증거 exporter/비교 스크립트는 storage_path를 직접 로컬 경로로 해석한다. `export_file_ownership.py`도 DISK 전제다. 이번에 수정하지 않았으며 실제 S3 producer를 활성화하기 전 적용 범위를 제한하거나 호환 검토해야 한다. 기존 #133 진단 코드를 변경하지 않았다.
5. live version 보호와 영속 인계는 객체 삭제 완료가 아니다. version-specific reader/cleanup, late writer, 실제 commit 불명확, Worker 저널 및 실제 PUT/HEAD/finalize E2E는 후속이다. 기존 플랫폼 BLOCKED 권한 gate도 그대로다.

단계1 기반을 제출하는 Draft이며 전체 #159 완료가 아니다. 새로운 이슈를 만들거나 다른 PR을 병합하지 않는다.
