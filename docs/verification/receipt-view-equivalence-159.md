# B 구조 조회 모델의 행동 동등성과 안전 절감 상한

## 결론: 테스트5PASS는 B 동등성 PASS가 아니다

기준 main은 PR #194 병합 **`c6cf88125b1c843da59426eb35a13e4941e16323`**다. **B의 제품 적용은 NOT RECOMMENDED, A(현재 검증 유지)를 권고한다.** TEST-only 정상 모델에서는 조회1회에서 verify를1회 줄일 수 있었지만, 일시적 변조를 복원하는 반례에서 A/B 행동 trace가 달랐다. 이 차이를 기대대로 검출하도록 작성한5개 단위가 PASS한 것이며 B의 안전성/전체 caller 동등성을 통과시킨 결과가 아니다.

현재 증명된 안전 제거 지점은0개이므로 **승인 가능한 `S_proven=0`, `F×S_proven=0B`**다. 이것은 향후 모든 설계에서 감축이 불가능하다는 정리가 아니다. 현재의 오류·보존·행동 계약을 바꾸지 않고 안전하게 제거할 지점을 아직 입증하지 못했다는 적용 판단이다. 조건부 TEST 모델의 S=1과 섞지 않는다.

실행 source는 clean **`aa80dcc2ffa886fcea85aa11af26fd5317785bb4`**, run `ea0e20ada6364357b624d81bcf9f412c`다. 단위 suite **1회/고유5case/5PASS/0FAIL/1.585초**이며 의도한 비동등 반례는 예상 밖 실패가 아니다. 제품 src/schema/API/config/정책/검증 호출 수/cache/skip/receipt shortcut 변경0이다.13MiB 옵션은 유효한 제품 절감 지점이 없어 실행하지 않았다. 새JFR/네트워크/Server/PG/S3/WorkerApplication/Blender/대형 파일 실험도0이다.

- [원시 관측의 sanitized JSON와 원장 SHA](receipt-view-equivalence-159-evidence.json)
- [TEST 코드](../../server/src/test/java/io/rendergrid/worker/ReceiptViewEquivalenceTest.java)
- [선행 설계](repeated-sha-safety-design-159.md), [기존13MiB JFR 관측](multipart-journal-hash-cost-followup-159.md)

## 모델과 실제 메서드의 경계

A는 실제 `MultipartReceiptStore.load`→실제 `ResultJournal.verify` 뒤 행동 전 실제 verify를 호출한다. B는 **TEST 안에만 있는 미검증 구조 decoder**로 JSON/purpose/entry binding만 읽고, 행동 전에는 같은 실제 verify를 그대로 호출한다. 제품의 load/save나 호출부를 바꾼 것은 아니다. 동등성 비교의 행동은 `MODELED_AUTHORIZE` 문자열 trace이며 실제 권한/API 호출이 아니다.

fixture는 자기 임시3B 파일과 실제 ResultJournal/receipt 모델이다. EXR 형식 검증이나 실제 렌더 파일 fixture가 아니다. whole SHA 알고리즘을 복제하지 않고 실제 제품 verify를 spy하여 호출 수만 셌다. JFR/read byte/CPU/RSS 센서는 이번에 사용하지 않았다. F×S는 소스 기반 논리량 산식이지 실제 FileRead/물리 I/O 측정이 아니다.

## 대표5case 결과

| case | A/B 관측 | 판정 범위 |
|---|---|---|
| 원본 불변 | 양쪽 `QUERY_RETURNED→BEHAVIOR_VERIFY_PASSED→MODELED_AUTHORIZE`. A verify2/B verify1, receipt bytes 불변 | 이 한 조건에서만 모델 S=1. 실제 caller 전체의 안전 S가 아님 |
| 같은size/복원mtime의 일시변조 | 조회 시 양쪽 파일은 달라진3B다. 조회 종료 뒤 외부 hook가 원본 bytes/mtime을 복원한다. A는 조회 verify에서 **DENIED**, B는 구조 조회 후 복원된 파일의 행동 verify를 통과해 **MODELED_AUTHORIZE** | **기대한 비동등 반례**. 마지막 원본/receipt가 같고 행동 전 verify가 있어도 오류/행동 trace는 달라질 수 있음 |
| 조회 후→행동 전 atomic replace | 별도 단위 executor/latch가 조회 완료를 알린 뒤 자기 파일을 교체한다. 양쪽 `QUERY_RETURNED→DENIED`. A verify2/B1 | 행동 검증을 유지하면 이 시점 교체는 거부됨. hash 읽기 중/검증 직후의 모든 시점을 증명하지 않음 |
| 부분 JSON | 자기 receipt를 `{partial`로 바꾸면 양쪽 DENIED/문서 보존. A verify1/B0 | B가 바이트 검증 증거를 주는 것이 아니라 파싱 실패에서 멈춘 사례. 오류 원인 우선순위 전부의 동등성은 미입증 |
| 실제 중복 ACK 저장 | 실제 모델 단계로 ACK를 저장한 뒤 새 store에서 동일 save. verify1, bytes/mtime 불변. 같은size 원본을 바꾸면 다시 verify1 후 거부, receipt/원본 보존 | 현재 duplicate save가 검증을 수행한다는 실제 동작. B shortcut은 넣지 않았음. 이 ACK는 모의 state이며 서버 인증 완료가 아님 |

반례의 외부 복원 hook는 A의 조회 실패 뒤에도 실행된다. 양쪽 최종 bytes를 같게 맞췄는데도 A는 조회 시 관측한 변조 때문에 멈추고 B는 행동할 수 있다. 이것이 반드시 손상된 결과를 업로드한다는 실증은 아니다. ‘행동 직전 현재 bytes만 맞으면 된다’는 다른 정책에서는 허용할 수도 있지만, **현재 실패 검출 동작을 보존하는 내부 최적화와 같은 것은 아니다.** 이번 요청에서 그 정책을 선택하지 않았다.

## 실제 caller 분류와 S 최소·최대

S는 **어떤 한 경로에서 안전하게 생략 가능하다고 증명된 whole verify 횟수**다. 표의 `[0,0]`은 이번 범위의 적용 가능 결론이며, 새 설계까지 포함한 수학적 최대가 아니다. 별도 caller refactor/정책 가정 아래의 후보 최대는 증거가 없으면 UNKNOWN으로 남긴다.

| 현재 caller/경로 | 구조 조회가 연결되는 행동 | 현재 S_proven 최소/최대 | 조건부 후보/미확인 상한 |
|---|---|---:|---|
| [ResultJournal.entries/retainedBytes](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java), `MultipartReceiptStore.hasAny` | 기존 mode/보존 압력 탐색. 원래 full hash 없이 metadata를 읽음 |[0,0]|이미0hash여서 여기서 절감할 F 없음. 새 권한 증거로 승격할 수 없음 |
| [MultipartSubmission.transfer L17~28](../../worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L17), fresh | verify/형식/load/prepare/save 뒤 Create |[0,0]|불변 원본 모델의 선택 조회1회는 S=1이나 실제 초기 load 교체의 오류 trace 동등성은 UNKNOWN |
| 같은 transfer의 UPLOADING 재개/part 전후 L37~55 | URL 재허가, 각part 전송, ETag 저장, Complete |[0,0]|part 전/후는 다른 시간이다. O(2n) 검증을 단순 passive read로 분류하지 않음. 감축 상한 UNKNOWN |
| [SubmissionRecovery.submit L53~78](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L53), NORMAL/CANDIDATE 목적 탐색 | mixed/held/지원여부 판정과 다음 mode/복구 행동 |[0,0]|receipt1개이면 없는 다른 목적 조회가1회 있을 수 있음. 그러나 payload 오류 우선순위/다음 행동과 연결되므로 안전1회로 확정하지 않음. 재시도 전체 횟수의 상한도 이 표에서 고정하지 않음 |
| 같은 submit, SERVER_VERIFIED | pending receipt 확인→finish intent 저장/원격 finalize |[0,0]|구조 view를 완료 허가로 쓰면 안 됨. 같은 행동 경계의 동등성 미입증/UNKNOWN |
| [finishMultipart L176](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L176), FINISH_STARTED | 인증된 동일 Output lookup/finalize→ACK/정리 |[0,0]|이미 intent가 있으므로 로컬 검증 없이 네트워크 재개해도 된다고 단정하지 않음. UNKNOWN |
| submit의 COMPLETE_STARTED status/recoverCompleted | HELD 저장/조회, 현재 자격 status, 정확한 proof 저장 |[0,0]|status 전후와 영속화 전 검사는 같은 시점이 아님. 일반 HELD 해제/다른 version 채택 불가. UNKNOWN |
| malformed/부분 receipt 또는 다른 binding | parse/binding 거부와 source 보존 |[0,0]|payload 오류와 receipt 오류 중 무엇을 먼저 관측하는지가 바뀔 수 있음. 성공 경로의 S1을 적용하지 않음 |
| [store.save L23~33](../../worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java#L23), 같은 ACK | 성공 반환이 caller 정리/claim 재개에 사용될 수 있음 |[0,0]|현재도 원본 변경 시 거부됨. ACK early return은 이번 범위에서 제외 |
| 같은 store의 모든 stage save/hold와 `recoverCompleted` | plan/기존 ETag/transfer/uploadId/version/state 저장 또는 보류 |[0,0]|현재 source와 이전 문서를 대조하고 write하는 경계. 새 token으로 여러 행동을 합치는 상한 UNKNOWN |

`confirmCancellation`처럼 서버가 인증한 최종 stop 처분 뒤 정리하는 별도 기존 경로는 애초에 full hash 감축 후보로 추가하지 않았다. 구조 조회와 원본 검증의 역할은 현재 caller가 정한 처분에 따라 다르다. 로컬 source가 같다는 사실도 서버의 Worker/Lease/current Attempt/round/fingerprint/secret/physical stop 검사를 대신하지 않는다. 이번에는 그 서버 경계를 실행하거나 완화하지 않았다.

**따라서 제품 적용 가능한 S는 현재0이다.** 모든 가능한 B 설계의 상한을0이라고 주장하지 않는다. 현재 모델의 정상 데이터에서 관측한 `S_model=2−1=1`은 구조 조회1회의 조건부 값이며 whole pipeline/반복재시도 전체의 상한은 UNKNOWN이다. passive view 결과가 status/ACK/cleanup/claim 행동 flag로 퍼지는 수정은 별도 동등성 증거 없이는 적용하지 않는다.

## F×S와 part 수 지배항의 구분

F는 유효 결과 파일의 논리 크기다. 이번 제품에 입증된 값은 `F×0=0B`다. TEST의 S_model=1이라면3B fixture에서 산식은3B지만 byte I/O를 측정하지 않았다. 기존13,685,571B 입력에 가정 적용하면1F=13,685,571B라는 계산일 뿐 이번13MiB 실행 결과가 아니다.

| 비교 분모 | n=3 | n=53 | READY 포함 여부/근거 |
|---|---:|---:|---|
| #193 관측용 probe verify |19F|119F(투영)|`2n+13`, recovery/duplicate/final load 포함. READY 제외. n=3만 기존실측 |
| 같은 probe의 전체 whole hash |20F|120F(투영)|위 verify+READY1. range prepare F와 구조검사는 별도 |
| fresh MultipartSubmission.transfer→SERVER_VERIFIED의 source 유도 verify |13F|113F|`2n+7`. 외부 SubmissionRecovery/finish/restart/READY는 제외. 새 실측 아님 |
| 위 transfer에 출판 READY만 더한 부분 합 |14F|114F|전체 Worker 경로라는 뜻이 아님. source 유도 |
| 공통 part 전 verify+성공 save의 지배항 |6F|106F|`2nF`, 고정 stage/READY/range hash/재시도는 제외 |

가상의 조회1회 감축만 비교하면 n=3 probe의 verify분모1/19와 READY 포함 whole분모1/20은 다르다. n=53 같은 probe 투영에서는1/119와1/120이다. fresh transfer만의 분모는 n=3에서1/13, n=53에서1/113이며 READY를 붙이면1/14,1/114로 바뀐다. 이 수치는 **논리 verify read 비중**이며 CPU/속도/전체 I/O 절감률이 아니다. 제품 S_proven0에 이 가상 비중을 성과로 적용하지 않는다.

263.25MiB 원시 데이터/53part 가정에서는 모델1회가263.25MiB인 반면 공통 part 검증 지배항106F는27.250GiB다. 비중은1/106(약0.94%)로, 단일 고정 조회 감축만으로 지배항을 해소하지 못한다. 원본 불변성을 입증하지 않은 채 이 106F를 제거할 수 있다는 뜻도 아니다. 실제256MiB EXR 크기/part 수/성능을 새로 측정하지 않았다.

## 검증되지 않은 것과 다음 판단

이번5case는 좁은 로컬 TEST counterpart다. 실제 SubmissionRecovery 모든 caller trace, 실제 lease/status/finalize/취소/재할당/DB rollback, 다른 transfer/uploadId/ETag 전체 matrix, hash 읽기 중/verify 직후 writer, 두 store의 동시 write, HELD/응답 유실 restart, atomic receipt write 실패는 새로 실행하지 않았다. symlink/hardlink와 전체 filesystem guard도 B decoder 모델에 구현·검증한 것이 아니다. 이 모델을 제품 reader로 재사용하지 않는다. 기존 관련 테스트 소스와 #193 근거를 읽었을 뿐 이번 PASS로 합산하지 않는다. size/mtime이 같거나 FileKey가 같아도 내용 동일성을 보장하지 않으며 full hash도 snapshot/TOCTOU 문제를 완전히 해결하지 않는다.

B를 제품에 적용하려면 최소한 일시적 변조 검출/오류 우선순위의 변화가 허용되는지 먼저 정해야 한다. 이번에는 현재 동작 보존 조건에서 A를 유지한다. 가상의 한 조회 감축은 효과도 작고 안전성 근거도 부족해 선택한 최적화로 권고하지 않는다. C의 immutable handle/snapshot은 나중에 OS/FS writer·rename·hardlink·내구성 조건을 확인할 연구 후보일 뿐 코드/실험을 자동 시작하지 않는다. ACK shortcut/검증 주기 조정/part checksum 제거도 하지 않는다.

## 실행 원장과 자원

원장과 tool SHA를 clean source aa80dcc에서 먼저 고정했다. 재현 명령은 기존 TEST init-script를 명시한 `gradlew :server:test --fail-fast --tests io.rendergrid.worker.ReceiptViewEquivalenceTest -I scripts/journal_hash_cost_classpath.init.gradle`였다. 컴파일 후 단위1회만 실행했고 추가 반복은0이다.

단위의 자기3B 파일/소형 JSON만 사용하고 latch/future를각5초로 제한했다. test JVM과 executor가 종료됐으며 임시 디렉터리는 JUnit lifecycle에 맡겼고 별도 삭제 실사는 하지 않았다.13MiB용 Job/서비스/컨테이너/credential은 만들지 않았고 회수 대상이 없다. raw XML/모델JSON/원장 사본은3672B로 자기 실행 루트에 보존했다. CPU/RSS/JFR/wire/physical I/O는 NO_SENSOR/NOT TESTED다. 공개 자료에는 개인 경로/hostname/secret/URL 원문을 넣지 않는다.

원시 XML SHA는 `7f78cb8494e680238f5bea12d0a0c65635a0817ebab8c431629aa241acbf95f6`, 모델JSON은 `5f21be7c260296595aa7a799b0425aa71d889f4a3a514e812f8c2311b8dfb026`, 실행원장은 `dbcd7a2582d7d09a28c9eeedafcce45f9405c6995f690f6ede4e418828669ec3`다. 기존 #193/#194 raw/evidence는 불변이다. 최종 문서 HEAD와 실행 source를 분리하고 실행 뒤에는 보고서/JSON/README만 추가한다.

새 Draft 하나를 제출하고 #159/#157 OPEN/HTTP_DISK·PULL·S3 TEST 기본값을 유지한다. 사용자 리뷰 전 병합/ready/이슈 종료/후속 작업은 하지 않는다.
