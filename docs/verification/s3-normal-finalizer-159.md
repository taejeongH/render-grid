# S3 단일 PUT NORMAL 최종 확정 검증 (#159)

## 실제 구현

이 PR은 V19 기반 위에 **NORMAL 최종 확정 API 자체**를 연결한다. 스키마 변경은 없다. 새 `ResultTransferFinalizeController/Service`와 기존 `OutputService`의 완료 전이 공통화까지 제품3파일만 변경한다. Worker·Multipart·CANDIDATE·reader·GC는 구현하지 않는다.

`finalizeNormal`은 scalar 소속 조회 후 Project→Job 잠금 아래 Attempt/Task/전송을 읽는다. NORMAL/VERIFIED/PUT 발급 이력·현재 설정 대상과 bucket·Worker/current Attempt·회차·fingerprint·취소/삭제/중단 요청을 검사한다. V18 proof와 whole SHA를 보존한 `RenderOutput.verifiedS3`를 구성하고 `OutputService.completeVerifiedS3`로 기존 완료 권한/Lease 검사를 재사용한다. 새 출력·Task.complete·Attempt.complete·JobService.aggregateJobStatus·최종 Lease 확인은 하나의 TX다.

기존 DISK complete의 파일 검사/중복 응답은 그대로다. 완료 전이만 `finishOwned`로 추출했고 최초 생성 시각과 완료 시각 및 Clock 호출 순서도 유지한다. JobService는 기존 flush→집계→SchedulingRequested 발행을 사용한다. CentralTaskScheduler의 기존 TransactionalEventListener 커밋 후 경계를 변경하지 않았다. 이벤트 전달 자체를 별도 계수한 실험은 아니며 기존 호출 경계와 롤백을 검증했다.

새 API는 본문 없이 attemptId/transferId와 기존 내부 Bearer/X-Worker-Id만 사용한다. 임의 객체/버전/sha 입력은400이다. 이중 TEST 조건은 기본OFF다. 저장소 호출은 하지 않으며 target fingerprint의 로컬 계산만 한다. 성공은 `{taskId,status:COMPLETED}`200/no-store다. 완료된 동일 현재 실행은 Lease 만료 후라도 모든 output identity/proof가 같은 경우만 no-op이다. 다른 근거·회차·Worker·취소/삭제/HELD는 거부한다. 기존 결과와 VERIFIED 전송은 실패/응답 유실 때 보존한다.

## 실행 결과

선택 단위 **47 PASS/FAIL0/SKIP0**:

| 클래스 | 건수 |
|---|---:|
| 신규 ResultTransferFinalizeHttpTest |2|
| 신규 ResultTransferFinalizeServiceTest 기본OFF 무접근 |1|
| 기존 OutputHttpTest |3|
| 기존 OutputQueryHttpTest |12|
| 기존 RenderOutputS3LocatorTest |3|
| 기존 ResultTransferTest |26|

실제 PostgreSQL+SeaweedFS 환경은 **정상 protocol1 PASS**, 이후 **fixture/회귀40 PASS**, 합계41건이다. 전체 **88 PASS/FAIL0/SKIP0**다. 소스 컴파일/diff 검사도 수행했다.

정상1건은 ImageIO로 만든 유효2×2 PNG68바이트를 사용했다. SHA256은 `d2809211f64314037d6fe3cb7bb784b6a19c986fa35850a0caaf5ad8fd4b97d4`다. Project/Job/Task는 전용 SQL fixture이며 Worker register/Heartbeat/claim/start는 실제 서비스를 쓴다. Spring HTTP 허가→presigned PUT200→verify HTTP200/exact version HEAD200→finalize HTTP200→실제 DB S3 output/Task/Attempt/Job COMPLETED까지 연결했다. **실제 Worker 애플리케이션/Blender 렌더 E2E는 아니다.**

정확한 버전은 `6713cda9ec45209ca9fda57c6d606b9e`였다. HEAD는 checksumType null, SHA/size68 일치, TX inactive였다. 기존 AUTHORIZED_SINGLE_PUT proof가 출력에도 보존됐다. 완료/동일 재요청 동안 spy는 로컬 targetFingerprint2회만 관측했고 HEAD/versioning/presign 등 원격 gateway 메서드는0회였다. 제품 GET 없음은 소스 근거와 이 gateway 경계 검사이며 TCP 전수 계측은 아니다.

최초 완료 뒤 SQL fixture로 Lease를 만료시킨 동일 요청도200이었다. transfer rowVersion/updatedAt, Task updatedAt/current reference/round, Attempt finishedAt/status의 불변을 직접 대조했다. **Job의 완료 시각 불변은 별도 직접 대조하지 않았다.** 코드상 replay는 집계를 호출하지 않는다. 출력1개와 exact locator/sha/proof를 확인한 후 실제 도메인 Job 삭제를 호출해 DISK 경로 큐0, exact output HELD snapshot, 삭제 후 재요청409까지 확인했다. 실제 S3 DELETE는 호출하지 않았다.

나머지40건의 구성은 다음과 같다.

- 신규19건: 거부 fixture13(ISSUED/HELD/CANDIDATE/다른Worker/회차/fingerprint/current reference/Task/Attempt/Lease/stop/취소/Project삭제), DB 저장 실패 rollback+커밋 후 응답 실패 대역1, 동시 finalizer1, 다른 기록 버전 충돌1, 최종 Lease 경계1, 취소/삭제 직렬화2.
- 기존21건: DISK 업로드/완료 동시성·파일검사 중 Lease 만료·스트리밍 후 권한 재검사3, OutputQueryIntegration3, ResultTransferIntegration6, JobDeletionIntegration 선택9(S3 소유권 Job/Project삭제2·삭제 실패 rollback1·종료상태 DISK삭제4·미중단 삭제거부1·Project 전송 인계1).

신규 fixture19건은 실제 S3 업로드 증명 대신 전용 DB에 적법한 VERIFIED 근거를 준비해 도메인 판단을 검증한다. 저장 실패는 SQL trigger, 응답 실패는 실제 커밋 뒤 TransactionSynchronization.afterCommit 예외, Lease 경계는 제어 Clock 대역이다. **JDBC commit 결과 불명확/실제 네트워크 유실을 재현한 것이 아니다.**

동시 finalizer는 두 요청과 outer TX/latch로 Job NOWAIT55P03 및 출력1개를 확인했다. 취소/삭제 경쟁은 pg_blocking_pids로 확정 TX에 대한 대기를 확인한 뒤 커밋했다. 완료가 먼저 이긴 취소는 기존 JOB_CANCEL_NOT_ALLOWED이며 삭제는 완료 출력/전송을 HELD로 인계했다. 취소/삭제 표시가 먼저인 경우의 거부도 별도 fixture다. 이 latch 검증을 임의 타이밍의 모든 경합 보장으로 일반화하지 않는다.

## 환경·자원 회수

run `f423c7f2958e4b24b83e13f084511362`, 2026-11-28 11:34:36.6454933~11:35:22.7113010 UTC, 준비 포함46.067초,900초 상한 내1회였다. PG17-alpine1CPU/512MiB/tmpfs192MiB, Seaweed1CPU/768MiB/data tmpfs256MiB, JVM512MiB/2CPU였다. phase별 두 새 bucket에 대해 volume.max2/volume64MiB 계획을 적용했다. 문자열 argv와 실제 Config.Cmd가 일치했다.

Seaweed 이미지는 `chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`다. 새 전용 DB/schema/loopback 포트/임시 credential과 자기 소유 프로세스만 사용했다. 생성한 컨테이너2개의 전체 ID/이름/issue·phase·run 라벨을 확인해 회수했고 해당 run0건을 재조회했다. PG env/S3 credential 파일도 제거했다. tmpfs는 컨테이너와 제거됐다. 기존 자원·파일·다른 worktree·공유 이미지 캐시는 보존했다. 권한/버전삭제/관리 공격0회다.

[허용 필드 증거 JSON](s3-normal-finalizer-159-evidence.json)은 raw API 관측과 XML 집계/receipt/소스 해시다. DB 전체 덤프나 비밀값·서명 URL·개인 절대경로는 커밋하지 않는다. 기존 실패 증거/다른 PR은 변경하지 않았다.

## 남은 범위

S3 download/ZIP/preview는 계속503이며 DISK 큐 배제와 HELD snapshot 정책을 유지한다. CANDIDATE 최종 채택, Worker 자동 전송/저널, Multipart, reader/GC와 실제 프로세스·네트워크 장애는 미구현/미검증이다. DISK 전제 audit/exporter는 S3 환경에 그대로 실행하면 안 되며 별도 호환 검토가 필요하다. 기존 플랫폼 BLOCKED 권한 gate도 해결하지 않았다. 이 기능은 관리 Worker의 형식/whole SHA 검사를 신뢰하는 TEST opt-in이며 운영 활성화/악성 주체 안전성 완료가 아니다. HTTP_DISK/PULL 기본값과 S3 기본OFF를 유지하고 #159 OPEN/Draft PR로 제출한다.
