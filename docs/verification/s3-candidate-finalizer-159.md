# S3 단일 PUT CANDIDATE 채택 검증 (#159)

## 변경과 정책 재사용

제품5파일, 스키마 변경0이다. 기존 ResultTransferFinalizeService/Controller에 별도 adopt 경로를 연결했다. Project→Job 잠금과 영속 VERIFIED/PUT·target/bucket·소유자 확인은 NORMAL과 공유한다. Worker가 locator/sha를 입력하지 않는다. `X-Recovery-Secret`과 공통 내부 인증을 사용하며 Worker ID로 대체하지 않는다.

ResultCandidateService의 기존 lock/decision은 secret, started/stopped, 회차/fingerprint, CANCELLED/ROUND_CHANGED/기존 성공 우선 판정을 그대로 담당한다. DISK adopt의 파일 검증·출력 구성 순서를 유지하고, 그 뒤 출력 저장→다른 같은 회차 Attempt 중단 요청→필요 시 source expire→Task.adoptResult→Job 집계만 공통 helper로 추출했다. S3는 이미 검증된 출력 모델을 그 helper에 전달한다. NORMAL의 권한/Lease 알고리즘을 복제하지 않았다.

동일 source 성공이면 공유 `RenderOutput.sameS3Identity`로 transfer/locator/Task·Attempt/sha/format/size/proof/raw checksum을 모두 대조한다. 비교는 시각/DB id를 제외한다. 다른 source의 성공은 ALREADY_COMPLETED이며 기존 결과를 바꾸지 않는다. 새 채택과 stop 요청은 같은 TX다. commit 실패/응답 불명확을 객체 삭제 허가로 바꾸지 않는다. 원격 HEAD/GET/서명 발급을 추가하지 않았다.

## 실제 정상 후보 protocol1건

Project/Job/Task와 source 만료는 전용 DB fixture다. Worker 등록/Heartbeat/claim/start는 실제 서비스이며 source의 중단은 기존 stopped HTTP204로 보고했다. 별도 Worker 레코드의 실제 claim/start로 대체 Attempt를 RUNNING으로 만들었다. **Worker 애플리케이션/Blender 프로세스는 실행하지 않았다. stopped204는 이 격리 하네스의 protocol 보고이며 실제 OS 프로세스 종료 증명이 아니다.**

ImageIO 생성2×2 PNG68바이트, SHA256 `d2809211f64314037d6fe3cb7bb784b6a19c986fa35850a0caaf5ad8fd4b97d4`를 실제 CANDIDATE 허가→presigned PUT200→exact HEAD200/verify200→S3 adopt ACCEPTED로 처리했다. 정확한 버전은 `6713c78b0d4224c65e4e656e40a89b3e`다. HEAD는 type null/SHA 일치/size68, TX inactive였다. 출력은 S3 exact version/sha/transfer와 기존 AUTHORIZED_SINGLE_PUT 근거를 보존한다.

- 이전 source는 EXPIRED였다. Lease/status/finished_at/execution_stopped_at을 전후 직접 대조해 불변을 확인했다.
- Task/Job은 COMPLETED이며 current_attempt_id는 대체 Attempt 그대로였다. 이전 실행 권한/current 참조를 복원하지 않았다.
- **별도 대체 Attempt**는 EXPIRED+stop_requested이며 stop_confirmed와 execution_stopped는 null이었다. 실제 종료를 자동 확정하지 않았다. Job 삭제는 JOB_EXECUTION_STOP_PENDING으로 거부됐다.
- 동일 adopt는 ACCEPTED다. transfer rowVersion/updatedAt, Task 상태/시각/current, Job 상태/finished_at, 출력 adoptedAt의 불변을 대조했다.
- adopt/replay 동안 gateway spy는 로컬 target fingerprint2회만 확인했고 다른 gateway 메서드는0회였다. 제품 GET 없음은 소스와 gateway 경계 근거이며 TCP 전수 측정이 아니다.

## 테스트 집계와 중간 실패

선택 단위25 PASS(기존 후보 서비스10+신규S3 후보1, 후보HTTP4, finalizeHTTP 기존2+secret필수1, 기본OFF1, 기존OutputHTTP3, locator3). 컴파일/diff 검사를 수행했다.

고유 PG 테스트56건은 최종 통과했다. 실제 정상 protocol1과 나머지55는 다음 구성이다.

| 범위 | 건수 |
|---|---:|
| 신규 후보 정상 protocol |1|
| 신규 거부/disposition fixture: secret/stopped/started/ISSUED/HELD/NORMAL/round/fingerprint/hash/cancel/project |11|
| 신규 다른 기록 version 재요청409 |1|
| 신규 저장 trigger rollback + afterCommit 응답 실패 대역 |1|
| 신규 두 과거 source 후보 경쟁 |1|
| 기존 NORMAL S3 전체20 |20|
| 기존 DISK 후보 취소/저장실패/대체 완료 경쟁 |3|
| 기존 조회3·삭제9·transfer6 |18|

처음 두 phase에서는 정상1 PASS, 후속55 중54 PASS/1 FAIL이었다. 경쟁 fixture가 임의28자 비밀값을 만들어 기존 `RecoveryCredential.matches`의43자 계약에 거부됐다. 스택은 기존 후보 lock의 invalidCredential이다. 이는 제품이 정상적으로 거부한 fixture 오류이며 제품 권한을 완화하지 않았다. fixture만 기존 `RecoveryCredential.issue()`로 생성하고 길이/hash쌍을 사전 검사하도록 수정했다. 실패1건만 새 전용 환경에서1회 재검증해 PASS였다. 첫 실패 XML/원시 자료는 보존했다.

따라서 고유 테스트 기준 **단위25+PG56=81 PASS**다. PG 실행 횟수로는57회 중56 PASS/1 fixture FAIL이다. 같은 테스트의 재실행을 독립적인 성공 표본으로 늘리지 않는다. 이전 NORMAL PR의 전체88건을 이번에 모두 다시 실행했다고 주장하지 않는다. 관련 NORMAL20과 DISK 후보3을 골라 helper/identity 추출 회귀를 확인했다.

경쟁에서는 한 후보 ACCEPTED, 다른 source ALREADY_COMPLETED와 출력1개/승자 transfer 일치를 확인했다. version 충돌과 손상 근거는 DB fixture이며 실제 Storage 변조 실험이 아니다. rollback은 SQL trigger, 응답 실패는 커밋 후 callback 예외 대역이다. 실제 네트워크 단절/JDBC commit 결과 불명확은 재현하지 않았다. 과거 권한·버전 삭제 공격 BLOCKED는 재시도하지 않았고 요청0회다.

## 자원과 증거

첫 run `ec2a213b004744abacdb32a9fdee59f0`는 2026-11-28 13:26:44.7127721~13:27:36.0937528 UTC,51.382초다. 실패1건 진단 run `a43986826ec943db9cf1ffe0049e9c65`는13:28:55.3620125~13:29:18.2592326 UTC,22.898초다. 준비 포함 합계74.280초이며900초 한도 내 유한2회다.

새 전용 PG17-alpine1CPU/512MiB/tmpfs192MiB, Seaweed1CPU/768MiB/data tmpfs256MiB, JVM512MiB/2CPU를 사용했다. 첫 run의 두 bucket은 volume.max2×64MiB 계획이다. 문자열 argv와 Config.Cmd를 검사했다. Seaweed 고정 이미지는 `chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`다.

두 run의 새 컨테이너4개는 전체 ID/이름/issue·phase·run 라벨을 확인해 회수했다. 해당 phase 컨테이너0건과 env/S3 credential 파일 제거를 확인했다. tmpfs는 컨테이너와 제거됐고 공유 이미지 캐시·기존 DB/볼륨/자료/다른 worktree는 보존했다. [허용 필드 JSON](s3-candidate-finalizer-159-evidence.json)은 raw API 관측/receipt/XML 집계/소스 및 실패 class hash다. 원문 secret·서명 URL·개인 절대 경로는 커밋하지 않는다.

## 남은 범위

S3 다운로드/ZIP/preview는503, DISK 삭제 큐 배제와 HELD output+transfer snapshot은 기존대로다. 실제 Worker/Blender 중단/재배정·저널 자동 연결, Multipart, reader/GC, 네트워크·프로세스 장애는 미검증/미구현이다. active 대체 Attempt의 실제 stopped/Heartbeat 후 슬롯 복귀는 별도 기존 protocol 책임이며 S3 정상 case에서 자동 확인하지 않았다. DISK 후보 경쟁 회귀의 stop-confirm 분기는 어느 쪽이 승리했는지에 따라 실행되므로 항상 실행했다고 일반화하지 않는다.

DISK-only audit/exporter 호환과 운영 권한/버전 보호 gate도 남아 있다. HTTP_DISK/PULL 기본값과 S3 이중 TEST 기본OFF를 유지한다. Draft PR만 제출하며 #159는 OPEN으로 둔다.
