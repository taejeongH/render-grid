# W-SENSOR-0 단일 Mock handoff caller — 한정 구현과 잔여 identity blocker

기준 PR HEAD `0a9b94ae946ebf71f23115b091cc1842859a6b23`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
실행 source `f9bc253a319a4e0121ea1ecbe2828fb692aa2d33`. 이후 커밋은 새 보고서/원장만 추가하며 테스트 뒤 코드를 수정/재실행하지 않았다.

## 새 함수 한 개 / 실제 연결

`w_sensor0_caller.py::consume_handoff(caller, handoff, storage, expected_context, clock, budget_clock, *, now_unix_ms, phase='PREPARE', expected_bytes=None)`를 추가했다. 기존 함수 본문/Journal/SensorInvocation/파일 adapter/Binder를 변경하지 않고 기존 순수 type/helper import만 추가했다. 내부 bookkeeping closure는 새 서비스/실행기/일반 상태머신이 아니다.

경로: 준비된 caller+주입 handoff → Journal/엄격한6-key handoff 검사 → context/공유 clock/root 확인 → **MOCK_ONLY** owner.capture1 → owner.record1 → 기존 Journal staging → save_receipt 최대1 → 명시 결과. bind_windows/_from_native/call_preowner를 이 함수가 호출하지 않는다. 테스트 fixture만 기존 call_preowner를 한 번 호출해 handoff를 만든다. binder 내부 handoff를 외부 create_owner로 이중 wrapping하지 않는다. 새 CLI/자동 실행/프로세스/root 생성/cleanup은 없다.

- handoff journal과 owner._journal이 caller의 Journal인지, context/expected_context와 run/source/epoch가 맞는지 검사한다. Journal의 `_handoff_consumed`로 같은 Journal의 순차 재소비를 거부한다. 별도 caller dict로 복사해도 이 마커는 공유된다. 동시 thread의 원자적 소비나 악의적 interpreter 인증은 입증하지 않는다.
- `_preowner_attempted`, owner._attempted/_redeemed/ticket/issued_view/capture의 초기 상태를 확인한다. native binding kind/관측 플래그를 가진 owner는 capture 전에 거부한다. 실제 Native owner를 받는 진입점이 아니다.
- now_unix_ms는 호출자 제공 callable이며 공유 monotonic clock은 callable identity를 비교한다. normal100초 전후 판정과 진단 record/receipt의 cleanup120초 reserve를 구분하고, clock가 불명확하거나 root가 준비되지 않으면 저장을 추측 시도하지 않는다. native/동기 I/O가 반환하지 않는 경우 hard deadline은 없다.

## 결과·오류·custody 의미

| 경우 | 조정 결과 |
|---|---|
| 정상 Fake 관측/staging + 메모리 receipt 인수 | narrowSuccess=true가 될 수 있으나 stop=true/canProceed=false/NOT_ADMITTED. Native/업무 성공·영속 proof가 아님 |
| pre-owner 실패 handoff | owner=None/error 원형을 private 반환, 같은 Journal firstFailure 보존. capture/record0. 진단 receipt가 인수돼도 narrowSuccess=false |
| 잘못된 dict/다른 Journal/context/불명 one-shot/중첩·중복 결과 | capture 전에 거부. 소비 마커는 되돌리지 않음. 인수 실패를 다른 owner 재생성/재시도로 우회하지 않음 |
| capture/record callback 예외 또는 KeyboardInterrupt | 직접 잡은 원형 예외 객체는 private error, 공개 Journal에는 phase/code/exceptionType만 추가. 최초 오류는 유지하고 후속 오류는 secondary. 이미 helper에서 요약한 오류의 원형 객체를 복원했다고 주장하지 않음 |
| API 오류/Journal writer 오류 | 가능한 유효 raw/부분 row는 기존 staging에 남는다. receipt claim=true여도 firstFailure/secondary가 있으면 narrowSuccess=false |
| write/fsync/publish/accept 실패 또는 root 유실 | receipt claim과 Journal 오류를 함께 해석하고 canProceed=false. root가 처음부터 불명확하면 capture/저장0. 원본/부분 파일의 cleanup은 이 함수가 소유하지 않음 |
| 저장 뒤 elapsed120초 만료 | 이미 직렬화된 메모리 snapshot은 고치지 않음. 현재 Journal의 PERIOD_EXPIRED와 receiptCallJournalChanged=true를 반환하며 narrowSuccess=false |

`observationStaged`는 현재 Journal에 보유한 관측 존재를 나타내며 이번 함수가 새로 수집했다는 뜻은 아니다. `receiptCallSecondary`와 `receiptCallJournalChanged`는 현재 저장 호출 전후의 메모리 차이를 표시한다. **postSnapshotErrorsPersisted=false**이며 snapshot 뒤 accept/cleanup·반환 후 오류의 영속 인수는 별도 blocker다. cleanup을 실행하거나 수신자가 final을 가져갔다고 주장하지 않는다.

root 준비/prepare_caller 이전에 Journal이 없는 오류는 범위 밖이다. 그런 입력은 WRITER로 거부될 수 있으며 원장 필달을 보장하지 않는다. clock가 불명확해 record에 도달하지 못하면 owner private capture만 남을 수 있다. 지속 OOM/creator death/native hang에서 항상 결과/receipt/finally가 남는다는 보장도 없다.

## 단일 순수 검증

실행 전 import/call closure를 source-only로 읽었다. sys/JSON Python fallback/기존 observation/sensor 정의/caller/기존 Fake와 메모리 receipt fixture setup만 사용한다. optional _json 가속기는 차단했고 filesystem adapter와 기존 fixture suite main은 실행하지 않는다. 실제 native 함수를 호출하는 구문이나 새 native caller는 추가하지 않았다. 두 unconditional native BLOCKED raise와 파일 byte는 불변이다.

명령 `python -B -S -E scripts/test_w_sensor0_caller_handoff.py`.
runId `73a81f963b2749eba8615d5985c00c65`.
**CASE25/PASS25/FAIL0/ERROR0/SKIP0/NOT_RUN0, suite1/retry0/exit0**, 0.0952597초, PASS_SYNTHETIC_ONLY.

검사 범위: 정상/실패 handoff, 잘못된 key/결과 조합, Journal/owner context 교체, pre-owner provenance, 사용한 owner 거부, non-Mock owner 거부, capture/record 예외와 forged summary, API/writer 오류, 저장 단계/receiver 실패, 기존 오류 우선순위, 같은 Journal 재소비 거부, root 거부/저장 전 유실, initial/late budget·clock domain/불명 clock·freshness, Journal 이전 준비 경계와 import 부재. 여러 입력 변형은 해당 testcase 안에서만 다뤘으며 suite 재실행이 아니다.

raw SHA256 `40256d191c7e4d3940d35f188bcf4f0594e28afc0de852ff05ba0938281d92a3`.
evidence SHA256 `da9f0028fbb5ce8e1e217db3ed73eed28c84136df55932b035c9d994523ce504`.
source/runtime/tool byte SHA와 비용은 신규 evidence에 분리 기록했다. 과거14/21/25/17 등은 NOT_RUN/NOT_INHERITED다. 기존39/20/11/5개 보존 목록, 최근10 원장 및 직전 Binder14 raw/evidence는 hash 일치이며 과거 G1/PID2/FAIL/PASS를 재분류하지 않았다.

## 실행 후 소스 검토에서 확인한 P1 — 전체 연결 완료 아님

**이번 25개에는 없는 반례이며 실제로 실행하지 않았다.** 저장 callback이 caller dict의 Journal 참조를 바꾸는 경우를 source로 추적했다.

1. consume_handoff L100은 caller['journal']을 J0로 보관하고 owner._journal==J0를 검사한다.
2. L177의 storage.check_root callback이 `caller['journal']=J1`으로 바꾸고 true를 반환한다고 가정한다.
3. capture/record와 L183/L188 검사는 여전히 J0를 사용한다.
4. L205에서 save_receipt(caller,storage)를 부르면 기존 save_receipt L24는 **caller['journal']을 다시 읽어 J1**을 snapshot으로 삼는다.
5. J1의 내용이 인수되더라도 결과의 narrowSuccess 계산은 J0의 staging/오류 상태를 사용하므로 서로 다른 Journal의 상태가 합쳐질 수 있다. canProceed=false/Native proof false는 유지되지만 동일 Journal receipt 조정 요구를 충분히 만족하지 못한다.

즉 entry/handoff/owner의 identity 검사는 있으나 **callback 경계 이후 caller→save_receipt identity 재검증이 빠진 공백**이다. 협조적 기존 fixture는 이 참조를 바꾸지 않으므로 25개 PASS와 양립한다. 이 결과를 전체 identity 보장으로 확대하지 않는다. source-derived P1(BEFORE_INTEGRATION)이며 신규 실행 반례로 포장하지 않는다. 원장 PASS를 FAIL로 소급 수정하지 않고, 코드 자동 수정/재실행도 하지 않았다. 실제 연동/실측 NO-GO다.

다음 가장 작은 별도 승인 작업은 **같은 함수에서 callback 전후 caller['journal'] is J0를 fail-closed 재확인하고 Journal 교체 callback 반례를 추가한 뒤 새 source의 직접 영향 순수 subset1회 검증**이다. 악의적 interpreter의 모든 참조 변조를 인증하는 보장을 만들라는 뜻은 아니다. 기존 두 native gate/Journal/파일 adapter를 건드리지 않고 실제 filesystem/native 실행도 포함하지 않아야 한다. 이번에는 이 후속 수정을 하지 않았다.

실제 receipt filesystem I/O/native/DLL/WinAPI/Windows Job/G1/G2/helper/collector/프로세스 실험/네트워크/ACL0, temp probe/cleanup0이다. 승인된 Python 순수 테스트 interpreter1회와 신규 raw/evidence/report artifact 기록만 수행했다. 실제 receiver/operator/root lease·global reservation·관리 비용·OOM 회수는 미검증이며 PJ-256/768MiB 등 정책을 채택하지 않았다.

threadCount unsupported, complete=false/NOT_ADMITTED/native-source-runtime proof false, 기존 workload/시간/byte 정책 불변, sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합. 사용자 리뷰 전에 실제 실측/ready/merge/close/후속 자동 작업 없음.