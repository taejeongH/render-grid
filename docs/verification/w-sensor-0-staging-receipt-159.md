# W-SENSOR-0 Journal staging / 최종 receipt 인수 정렬

기준 PR HEAD `fb67fd3a868ad744f9866dff04d5022808fdb4f9`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
고정 실행 source `ec3fab8778a9b8efa527d625364e2592e7f23525`. 최종 기록 커밋은 실행 후 새 raw/evidence/보고서만 추가한다.

## 최소 변경과 전후 의미

`controller_os_observation.py`의 기존 ObservationJournal constructor/record_partial만 동작을 변경했다. `w_sensor0_caller.py`는 docstring/주석만 변경했다. `SensorInvocation.record`, Binder와 filesystem adapter 코드 변경0. 새 실행기/서비스/Mock 모델/Native caller 연결0.

| 경계 | 변경 전 | 변경 후 |
|---|---|---|
| 명시적인 메모리 staging | writer callable/가짜 fsync ack가 필요 | ObservationJournal(None) 또는 prepare_caller(..., writer=None)만 명시적인 staging. record_partial에서 expected_bytes=None은 아직 직렬화 길이 미확정을 뜻함. 잘못된 writer나 writer가 반환한 None을 staging으로 fallback하지 않음 |
| 유효한 관측 + writer 실패 | ack 검사 뒤 append하므로 부분 raw가 records에서 사라질 수 있음 | 기존 row/byte/errors/run-source binding 검증을 통과한 관측을 먼저 copy/append. writer raise/short/미확정 ack 뒤에도 관측 유지 |
| records 형식 | observation/writeClaim/expectedBytes/... | 같은 키를 유지한다. 미인수 상태는 writeClaim=None, staging의 미측정 expectedBytes=None으로 표현. 새 필드/상태 enum은 없다 |
| ack | Mock의 100B/flush/fsync claim만으로도 형태 검사 가능 | legacy Mock ack 형식은 유지하되 검증 완료 후에만 writeClaim에 채운다. 이것도 durability/native proof가 아니다. writer=None은 ack를 합성하지 않음 |
| 최종 저장 | save_receipt가 Journal snapshot을 callback에 전달 | 동일하다. staged records를 snapshot에 넣을 수 있으나 storedClaimOnly와 미영속 writeClaim은 별개이며 기존 claim을 실제 파일 ack로 승격하지 않는다 |

record_partial의 True는 오류 없는 **메모리 검사/staging** 결과일 수 있다. 파일 저장/인수·admission 성공으로 해석하지 않는다. 원래 오류 firstFailure/후속 secondary 순서와 pre-owner 오류 단일 등록, owner ticket/retry/admission 정책은 유지했다. invalid row/위조 apiExecutionVerified/nativeExecutionProven/잘못된 binding은 staging 전에 거부한다. 일반 record()의 writer 계약을 자동 staging으로 바꾼 것은 아니다.

## 단일 직접 영향 순수 검증

실행 전 import/call closure를 직접 읽었다. sys/JSON Python fallback/기존 observation/sensor import와 기존 provenance Fake 및 메모리 receipt fixture setup만 사용한다. optional _json 가속기를 차단했고, 기존 fixture suite main은 실행하지 않았다. 실제 filesystem adapter 모듈도 import하지 않는다.

명령: `python -B -S -E scripts/test_w_sensor0_staging.py`.
runId `f48eb6189cd94d4b88de67478fe9b574`.
**CASE25/PASS25/FAIL0/ERROR0/SKIP0/NOT_RUN0**, suite1/retry0/exit0, 0.1016166초, PASS_SYNTHETIC_ONLY. 별도 AST0/실제 receipt 파일 I/O0/native0/temp root 조사·cleanup0.

- explicit None staging과 writer-return-None 실패 구분; legacy Mock ack는 proof로 승격하지 않음.
- API/raw error, writer raise/short/fsync unknown 뒤 관측과 firstFailure/secondary 보존.
- invalid complete/proof/binding/byte, 기존 firstFailure 및 pre-owner 중복 오류 방지.
- 원본 row 변경과 staged copy 분리, Mock SensorInvocation.record 경유 staging과 ticket 재사용 거부, pre-owner 재시도 거부.
- 기존 메모리 storage fixture로 최종 snapshot 저장/거부, writer 실패 raw 보존, 저장 재시도 I/O0.
- accept 이후 새 secondary는 메모리에는 있지만 이미 직렬화한 snapshot에 자동 추가되지 않음을 확인. 이 한계는 의도적으로 미해결이다.

raw SHA256 `493543ba566c7a80a220d022b31089275fed53eb37ab807dc35a28b49c0402c5`.
evidence SHA256 `65c2eeeb93c7839e2ca3a7609bf8f39ddf1afcf8b148d13325d5593e6ef67be7`.
원장에는 source/runtime/tool byte SHA, 실행 횟수/경과 시간, actual file I/O0와 import 경계를 기록했다. 디스크에 새로 만든 것은 이 검증 raw/evidence/보고서이며 테스트용 receipt 파일을 만든 것이 아니다.

## 보존과 검증 범위 변화

기존39개 artifact/20개 report/11개 test tool/5개 과거 source 목록과 최근10개 raw/evidence, 직전 정적 보고서/원장 SHA가 모두 일치했다. 과거 G1/PID2/FAIL/PASS를 수정·재분류하지 않았다. previous usageLimitExceeded failed와 별도 recovery completed를 이번 결과와 합치지 않는다. 같은 bridge의 current request만 확인했고 다른 활성 agent는 없었다.

과거 filesystem17/순수20·21·24·12·35·49·62·43·76·186·292를 이번 source PASS로 승계하거나 재실행하지 않았다. **의도적인 계약 변화 때문에** 과거 standalone `test_preowner_failure_order.Tests.test_writer_short`의 records==[] 기대는 현재의 partial 보존 계약과 다르다. 해당 오래된 assertion은 이번 허용 subset에 포함되지 않아 NOT_RUN이며 전체 회귀/CI 성공을 주장하지 않는다. 기존 테스트/원장은 원문 보존했다. 이번 새 subset이 실패 관측 보존을 현재 source에서 직접 검증한다.

## 남은 blocker / 다음 최소 작업

실제 최종 filesystem 저장은 기존 adapter가 담당하지만 **새 staging source에서는 이번에 실제 I/O를 재검증하지 않았다**. 메모리 callback accept=true는 영속 receipt가 아니다. operator 수신/production root lease·same-SID writer·global reservation·directory power-loss durability·관리 비용·native hang/OOM/creator death 회수는 미해결이다. snapshot 뒤 accept/cleanup 오류의 영속 인수 문제도 남는다.

두 native 함수 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED와 파일 byte는 그대로다. native 미도달 후보는 아직 callable(writer)를 요구하므로 None staging과 실제 binder의 정합성/단일 handoff caller는 별도 검토·승인 대상이다. 이를 우회하거나 Native ready라고 주장하지 않는다. G2/collector 연결은 없다.

다음 최소 코드 작업 후보는 **기존 standalone의 writer-failure records==[] assertion을 새 retention 계약에 맞춰 보완하고 해당 기존 직접 영향 subset의 현재 source 검증 범위를 확정하는 것**이다. 이는 별도 승인 대상이며 실제 파일 I/O나 native 활성화를 포함하지 않는다. 그 뒤에도 단일 caller/실제 writer 인수 및 native gate 활성화·센서1회는 각각 명시적 승인과 잔여 안전 조건 확인이 필요하다. 이번에는 후속 작업을 하지 않는다.

threadCount unsupported, complete=false/NOT_ADMITTED/모든 native-source-runtime proof false, workload/시간/byte policy 불변, PJ-256/768MiB 미채택. sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합, A full SHA/B 비권고를 유지하고 사용자 리뷰를 기다린다.