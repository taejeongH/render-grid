# 반복 whole SHA 재검증 감축의 안전 조건과 판단

## 결정과 근거 범위

기준 main은 PR #193 병합 **`a7f464de34b2897b0983a21c37b5a0a6a19627a3`**다. **현재는 A(기존 검증 유지)를 권고한다.** 다음 작은 후보는 B의 ‘행동을 허가하지 않는 receipt 구조 조회’와 ‘행동 전 원본 검증’을 분리할 수 있는지 TEST로 검증하는 것이다. 감축의 동등성은 아직 입증되지 않았다. 검증 생략/cache/새 epoch/불변 파일 정책을 이번에 도입하지 않는다.

산출물은 이 설계와 README 링크뿐이다. 제품/도구/테스트/schema/API/config/정책 변경0, 새 테스트/벤치마크/파일 생성/서비스 기동0이다. #159/#157과 기존 Draft/자료는 그대로 보존한다.

[기존13MiB 관측](multipart-journal-hash-cost-followup-159.md)의 실제 spy는 save11/verify19/write10이었다. JFR whole-hash **20F=273,711,420B(READY1+verify19)**, range hash F=13,685,571B였다. duplicate ACK save도 write0/verify1/F를 읽었다. hash FileRead duration 합155.488ms와 inclusive verify 합567.027ms는 다른 범위다. Mockito/JFR 기록·후처리까지 포함한 로컬 TEST이지 실제 Worker E2E나 비계측 제품 비용이 아니다. 비용 비율을 개선 효과/CPU 절감률로 바꾸지 않는다. [256MiB capacity BLOCKED](transfer-256mib-capacity-gate-159.md)도 유지한다.

## 현재 호출과 각 증거의 책임

아래 line은 위 main 기준이다. 다음 source는 변경하지 않았다.

| 호출/위치 | 하는 일과 다음 행동 |
|---|---|
| [ResultJournal.ready L98](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L98) | 현재 경로의 size/whole SHA를 읽어 PENDING submission.json에 저장한다. 이 메서드 자체가 EXR 픽셀 검증을 수행하는 것은 아니다. |
| [verify L157/hash L235](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L157) | 링크/size와 기록된 whole SHA를 대조한다. hash는65,536B stream buffer다. 파일이 변경되어도 관측 시 원본과 같으면 이전 변경 사실까지 기록하지는 않는다. |
| [MultipartReceiptStore.load L16/save L23](../../worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java#L16) | load는 영수증 유무 확인 전 원본 verify를 한다. save는 PENDING/metadata binding→load→이전 상태 비교→write 순서다. prior.equals도 load 이후이므로 원본 오류를 검사한다. |
| [MultipartSubmission.transfer L15](../../worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L15) | 초기 verify/형식검사/load, prepare/AUTHORIZED/UPLOADING 저장, part 전 verify, 성공 ETag 저장, COMPLETE_STARTED/SERVER_VERIFIED 저장이다. part 전과 part 후 저장 검사는 다른 시점이다. |
| [MultipartReceipt.prepare L49/samePlan L68](../../worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java#L49) | 범위별 part SHA를 계산하고 size/offset/순서/whole claim에 결합한다. 성공 ETag/transfer/uploadId/target/version을 다른 값으로 교체하지 못하게 한다. prepare가 whole claim과 일치하는 불변 snapshot을 만든다고 단정하지 않는다. |
| [WorkerApiClient.uploadMultipartPart L292/partStream L308](../../worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java#L292) | 허가된 번호/size/SHA/header를 대조하고 경로를 다시 열어 고정 범위를 전송한다. 같은 열린 handle을 처음 hash부터 재사용하는 구조가 아니다. |
| [SubmissionRecovery.submit L49](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L49) | 진입 verify, 기존 목적별 receipt 탐색/특정 Complete 불명 status 조회, 행동별 재시도/소유권 처리 후 확정 처분에서만 discard한다. load의 반환을 단순 화면 표시만으로 쓰는 메서드가 아니다. |
| [finishMultipart L176](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L176) | SERVER_VERIFIED→FINISH_STARTED 영속 저장→인증된 finalize/동일 Output lookup→FINAL_ACKNOWLEDGED 저장이다. 일반 completed 응답만으로 다른 결과를 정리하지 않는다. |

whole SHA는 로컬 결과와 게시된 원본의 결합 증거다. part SHA/Storage COMPOSITE는 허가된 각part와 완성 버전의 별도 증거이며 whole SHA를 대체/도출하지 않는다. ETag/mtime/fileKey 역시 whole SHA가 아니다. 서버는 관리 Worker의 PNG/EXR 검사와 whole claim을 신뢰한다. 이를 서버 full GET 재검증으로 표현하지 않는다.

서버의 [requireTransferSource L81](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferPutService.java#L81)와 [NORMAL finalize L53](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferFinalizeService.java#L53)는 Project→Job lock, Worker/Attempt/current round/fingerprint, 취소/삭제/실행 자격을 재검사한다. S3 network I/O는 기존 경계대로 DB TX 밖이다. 로컬 파일 검증 결과를 cache해도 서버 권한을 cache하거나 Lease를 부활시킬 수 없다. CANDIDATE Multipart 최종 채택 미지원도 그대로다.

## 원본은 현재 immutable하지 않다

[WorkerWorkspace](../../worker/src/main/java/io/rendergrid/worker/WorkerWorkspace.java)는 `.worker.lock` FileLock으로 같은 workdir을 쓰는 협력 Worker를 배제한다. `result.exr` 자체를 hash부터 업로드까지 독점하는 잠금은 아니다. store의 `synchronized`는 그 store 인스턴스에 한정되며 다른 객체/프로세스/임의 writer를 막는 파일 잠금이나 영속 CAS가 아니다. 단일 렌더 큐도 외부 도구의 write 권한을 제거하지 않는다.

| 변경/경합 | 현재 full SHA가 하는 일 | 보장하지 못하는 것/설계 gate |
|---|---|---|
| 같은 size의 다른 내용/경로 교체 | 다음 verify가 달라진 bytes를 읽으면 mismatch로 거부한다. | size/mtime/fileKey가 같아도 내용 동일성은 성립하지 않는다. 현재 코드는 mtime/fileKey를 검증 토큰으로 사용하지 않는다. |
| hash 중 동시 덮어쓰기 | 기록 SHA와 다른 관측 byte열이면 거부할 수 있다. | 한 번의 read가 단일 시점 snapshot이라는 보장은 없다. 쓰기/복원(ABA)이나 섞인 관측이 언제나 검출된다는 주장은 하지 않는다. 실제 공격 재현을 한 것도 아니다. |
| hash 성공 뒤 path 교체/쓰기 | 다음 part 전/성공 save의 검증이 추가 검출 기회를 만든다. | hash→사용 사이 TOCTOU(검사와 사용의 시간차)는 남는다. 모든 순간의 불변성을 증명하지 않는다. |
| symlink/상위 디렉터리 교체 | `ResultJournal.directory/outputFile/verify`의 링크/경로 검사가 관측 시점의 위험을 거부한다. | 검사 뒤 재열기까지 고정 handle/상위 경로 불변성이 구현됐다는 뜻은 아니다. hardlink/기존 열린 writer의 의미도 별도 검증이 필요하다. |
| part prepare/업로드 사이 변경 | part 전 whole 검증, checksum-bound range 전송, 성공 save의 whole 검증이 있다. | whole claim과 모든 part가 동시에 같은 원본 snapshot에서 나왔다는 완전한 보장은 아니다. COMPOSITE를 whole SHA로 바꿔 말하지 않는다. |
| receipt torn write/rename 실패 | [writeDocument L217](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L217)의 임시 JSON/force/atomic rename이 이전 문서 보존을 담당한다. | hash 재검증은 파일 저장 내구성을 대신하지 않는다. submission.json과 별도 receipt 두 파일의 동시 commit은 보장하지 않는다. Windows 디렉터리 force 한계도 유지한다. |
| 재시작/part 응답 유실 | 기존 uploadId/part plan/성공 ETag/version을 읽고 원본 검증 뒤 안전한 재개/HELD를 선택한다. | 이전 프로세스의 메모리 검증 token을 새 프로세스에 그대로 신뢰하지 않는다. 불명 Complete에서 새 Create/latest 추측/HTTP fallback을 허용하지 않는다. |
| ACK replay/취소/재할당 | 인증된 동일 Output lookup과 서버 fencing으로 잘못된 완료/소유권 회수를 막는다. | 로컬 hash가 같다는 이유로 현재 권한 검사/stop/round/claim 차단을 생략할 수 없다. |

이 표는 소스의 보장 범위를 설명한다. 새 결함을 실험으로 재현하거나 기존 full SHA를 안전성의 완전한 증명으로 간주하지 않는다.

## A/B/C/D 비교

| 안 | 줄일 수 있는 후보와 이점 | 반드시 필요한 조건/판단 |
|---|---|---|
| **A. 현재 검증 유지** | 새 캐시/플랫폼 의존성 없음. 현재 변조 검출 시점과 실패/보존 동작을 유지한다. | 반복 read 비용은 남고 TOCTOU를 완전히 없애지는 않는다. **현재 권고**다. |
| **B. receipt decode와 행동 전 검증 분리** | 단계/목적 탐색처럼 순수 조회인 부분에서만 full hash 중복을 줄일 가능성. 제품 변경 없이 작은 TEST로 동등성을 따져볼 수 있다. | decode 결과는 ‘미검증 snapshot’이다. API/상태 저장/HELD 해제/ACK/cleanup/claim 허가에 직접 쓰면 안 된다. 행동 전에 현재 receipt/원본/권한을 검증해야 한다. 현재 load 호출부 전체를 일괄 대체하지 않는다. |
| **C. 검증된 handle 또는 불변 snapshot** | 같은 bytes를 안정적으로 재사용할 수 있다면 반복 전체 hash가 아닌 최초 검증+범위 전송 모델을 검토할 수 있다. | Windows/JDK/파일시스템의 기존 write handle, rename/replace/delete, hardlink, 권한 변경까지 무엇을 막는지 증명이 필요하다. 현재 partStream은 재열기라 그대로 호환되지 않는다. read-only 속성이나 `.worker.lock`만으로 불변성을 선언하지 않는다. 복사 snapshot은 디스크 비용도 만든다. 지금 도입하지 않는다. |
| **D. epoch/checkpoint 빈도 조정** | 최초/일정part/Complete 직전 등에서만 검증하면 O(part수×F) 논리 read를 줄일 가능성. | 마지막 체크 이후 원본 변경을 더 늦게/못 검출할 수 있다. epoch는 증가·영속화·재시작 무효화가 필요하며 metadata만으로 내용 변경을 증명하지 못한다. 새 숫자·허용 지연·정책을 정하지 않는다. part checksum 검증을 줄이는 제안도 아니다. |

B에서도 **동일 ACK receipt를 먼저 비교하고 반환**하는 수정은 단순 내부 최적화라고 확정할 수 없다. 지금은 원본이 변하면 같은 ACK save도 실패한다. 먼저 반환하면 그 오류를 숨길 수 있고 호출자가 정리/claim 재개에 성공을 이용할 수 있다. 이미 서버 확정된 결과에서 로컬 오류를 더 이상 검사할 필요가 없다는 정책을 선택하려면 정확한 Output/transfer/version/proof 인증과 caller의 처분 의미를 따로 승인해야 한다. 이번 설계가 그 선택을 대신하지 않는다.

## 보존해야 할 상태 순서와 검증 token의 수명

| 상태/행동 | 유지할 순서 | B/C/D에 필요한 음성 조건 |
|---|---|---|
| READY/PREPARED | 결과 size/whole SHA 게시→part plan 결합→준비 intent 영속화 | prepare 중/직후 변경, 같은 size·복원된mtime·path 교체 때 미검증 snapshot으로 새 허가를 진행하지 않음 |
| AUTHORIZED/UPLOADING | 서버의 현재 자격/고정 uploadId·target·plan→전송 전 원본 검사→동일 part 전송→성공 ETag 영속화 | 다른 uploadId/part/SHA/ETag를 덮지 않음. 한 번 얻은 검증 token을 다른 행동·쓰레드·재시작·round로 넘기지 않음 |
| COMPLETE_STARTED | 모든 ordered part 관측을 저장→서버 Complete→정확한 version/COMPOSITE 확인 | 응답 유실 때 ‘검증했으니 성공’으로 추측하지 않음. 기존 특정 status 경로 또는 HELD만 사용 |
| SERVER_VERIFIED/FINISH_STARTED | 정확한 영속 proof 유지→finish intent force/rename→현재 서버 권한 재검사/동일 Output 인증 | 검증 token으로 취소/만료/재할당을 통과하지 않음. status 성공 후 새 round에도 finalize는 별도로 거부해야 함 |
| FINAL_ACKNOWLEDGED/정리 | 인증된 같은 Output 처분 확인→ACK 영속화→기존 discard/claim 절차 | 잘못된/다른 성공 결과로 source 정리 금지. 동일 ACK 멱등이 원본 오류를 생략해도 되는지는 미확정 |
| HELD/재시작 | 원본/plan/식별/성공 관측을 보존하고 필요한 현재 권한만 다시 확인 | 일반 HELD를 cache hit로 해제하지 않음. 잠금 상실/프로세스 교체/상태 변경 시 메모리 token 무효 |

원본 보호와 서버 fencing은 별개다. token의 범위·수명을 정하지 않은 ‘이미 검증됨’ boolean이나 size/mtime cache를 단계 사이에 전파하지 않는다. force/rename 순서, unknown 보존, 물리적 stop, 성공 Output 우선, exact version Reader와 삭제 ownership handoff는 감축 대상이 아니다.

## 기존 근거와 부족한 테스트

아래는 **기존 테스트 소스/보고서의 근거**이며 이번에 실행한 결과가 아니다.

| 기존 근거 | 확인하는 경계 | 여전히 필요한 것 |
|---|---|---|
| [MultipartReceiptTest](../../worker/src/test/java/io/rendergrid/worker/MultipartReceiptTest.java)의 `modified_local_source_is_rejected_without_changing_receipt`, `failed_atomic_receipt_replace_preserves_prior_document` | 원본 변조 거부/이전 receipt 보존 | hash 도중·성공 직후 변화, 같은size/mtime 복원/다른 handle 경합의 모든 순서 |
| 같은 `restart_preserves_fixed_plan_and_never_stores_secret_or_url`, `successful_part_etag_and_transfer_binding_cannot_change`, `held_and_corrupt_receipts_never_resume_or_overwrite` | plan/성공 관측/HELD/원자 저장 규칙 | 구조 조회와 행동 검증을 분리해도 모든 caller가 동일하게 보존하는지 |
| [JournalHashReadSensorTest](../../server/src/test/java/io/rendergrid/worker/JournalHashReadSensorTest.java)의 `replacement_before_real_verify_fails_and_preserves_prior_receipt` | 자기3B 파일을 verify 전에 교체한 한 순서 | verify 후→use 또는 verify 읽기 중 변경은 별도 미검증 |
| [MultipartSubmissionTest](../../worker/src/test/java/io/rendergrid/worker/MultipartSubmissionTest.java)의 `durable_successful_part_is_skipped_after_simulated_interruption`, `complete_response_failure_is_held_and_never_guessed_or_repeated` | 성공 part 재전송 방지/Complete 불명 보존 | 감축 후 같은 오류·저널·요청 trace가 유지되는지 |
| 같은 `lost_finish_response_replays_authenticated_finalizer_before_general_completed_check`, `conflicting_output_does_not_discard_local_source_via_general_candidate_decision`, `changed_status_binding_preserves_held_source_and_never_finalizes` | 같은 Output 인증/다른 결과와 잘못된 status 보호 | 재검증 cache가 이 인증을 대체하지 않는지 |
| [SubmissionRecoveryTest](../../worker/src/test/java/io/rendergrid/worker/SubmissionRecoveryTest.java)의 `corruptRetainedBytesAreNotUploadedAndNeverDeleted`, `authenticationRejectionDoesNotRetryOrDeleteTheResult` | 변조/인증 거부 시 원본·요청 보존 | B의 decode가 예외 원인/발생 지점을 바꿀 경우 허용 여부와 행동 trace 동등성 |

현재 `.worker.lock`만 읽고 모든 외부 writer가 차단된다고 가정하지 않는다. C를 선택한다면 같은 OS/FS에서 기존 열린 write handle과 rename/replace/hardlink/권한 규칙을 별도 TEST로 입증해야 한다. 근거 없는 플랫폼 보장이나 새 공격 실험을 이번 문서에 덧붙이지 않는다.

## 다음 작은 PR 제안과 승인 체크리스트

**다음 추천은 제품 감축 PR이 아니라 B의 TEST-only 동등성 검증 PR 하나다.** 소규모 receipt 구조 조회를 ‘행동 권한 없음’으로 모델링하고 기존 A와 요청·파일·상태 trace를 비교한다. current caller에서 pure decode 결과가 어디까지 허용될지 먼저 확인한다. production load/save를 바꾸거나 feature flag/DB field를 추가하지 않는다. 검증 결과 뒤에만 실제 작은 감축 여부를 결정한다.

- 범위: metadata만 읽는 관측용 모델/동등성 테스트와 작은 counter probe. 기존 actual A는 대조 기준으로 유지한다. 단순 duplicate ACK 선행반환, part 전/후 verify 삭제, 새 skipValidation boolean은 제외한다.
- 필수 반례: 같은size 내용 교체와 mtime 복원, path atomic replace, 읽기 중/검증 직후 writer latch, malformed/부분 JSON, 다른 binding/성공 ETag, 두 store 인스턴스 경합, 원자 rename 실패, crash 전후 상태 재구성, ACK 응답 유실/다른 Output, 현재 권한 취소/round 변경이다. 다른 프로세스·기존 데이터는 사용하지 않는다.
- 수용 기준: 미검증 view가 API/새 transfer/Complete/finalize/ACK/cleanup/claim/HELD 해제로 이어지지 않는다. 행동 전 원본 검증과 현재 서버 권한을 그대로 거친다. 실패 시 원본/영수증/실패 원인이 보존되고 캐시 실패를 성공으로 처리하지 않는다. 모든 기존 caller의 권한·처분 trace 동등성을 증명하기 전 제품 감축을 적용하지 않는다.
- 오프라인13MiB 계획: 기존 고정 SHA 입력은 읽기 전용, 자기 copy만 변경한다. 먼저 작은 단위 후 **선택한 순수 조회1회와 행동 검증1회**만 같은 JFR phase/counter로 비교한다. 기존20F 전체 fixture를 두 번 반복하지 않는다. 호출·논리 read 감소라는 기전만 확인하고 N1 elapsed를 일반 속도 개선으로 표현하지 않는다.15분/host128MiB/Job3GiB/논리read512MiB 안에 들어가는 고정 trace/횟수를 실행 전에 다시 계산하며 초과하면 중단한다. 이번에 실행하는 계획은 아니다.
- 승인할 최소 결정: B의 시험 목적과 ‘미검증 view는 행동을 허가하지 않는다’는 경계, 실패 의미/duplicate ACK 정책을 그대로 유지한다는 기준이다. C의 OS 불변성 정책이나 D의 주기는 이번에 정할 필요가 없다. 동등성이 안 나오면 A 유지/부분 결과로 끝낸다.

## 비용 산식의 사용 한계

기존 probe의 n=3은 관측용 recovery/duplicate/final load를 포함해 verify=2n+13/whole-hash=2n+14였다. 반면 새 receipt·재시도 없는 `MultipartSubmission.transfer`에서 SERVER_VERIFIED까지의 소스 유도 verify는 초기2+준비/허가/전송중save3+part별2n+Complete전후save2, 즉2n+7이다. 바깥 SubmissionRecovery/finish/재시작 분기까지 같은 상수라고 단정하지 않는다. 이 후자는 자동 Worker의 새 실측이 아니다.

2304²/FLOAT13채널의263.25MiB 원시 데이터/53part라는 계획에서 성공 part save만53F≈13.625GiB, part 전 verify까지106F≈27.250GiB는 **논리 재읽기 투영**이다. 실제 파일 크기/압축/part 수/CPU/NIC/시간은 생성·측정하지 않았다. 어떤 검사부터 줄일지의 증거는 될 수 있어도 몇초 빨라진다는 예측이나256MiB 실행 허가는 아니다.

이번 검증은 링크/소스 경로/line 및 diff의 정적 대조뿐이다. 새 테스트 PASS를 만들지 않으며 기존 #193 raw/evidence/설계 원본은 변경하지 않는다. 새 PR은 Draft로 제출하고 사용자 리뷰 전 병합·ready·이슈 종료·후속 착수를 하지 않는다.
