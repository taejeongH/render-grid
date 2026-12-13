# legacy pre-owner assertion의 staging 보존 계약 정렬

기준 PR HEAD `e3e15115e4324c0096317c6556f0356acd65e67b`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
고정 실행 source `20a41eaecbf538b8739e04c90ea4093aa913ea42`. 이후 기록 커밋은 새 raw/evidence/이 보고서만 추가한다.

## 최소 diff와 정적 범위

소스 수정은 `scripts/test_preowner_failure_order.py` 하나(30줄 추가/10줄 삭제)이며 testcase21개/main 실행 방식은 그대로다. Journal/Caller/ReceiptFilesystem/Binder/SensorInvocation/native guard/제품/config/정책 변경0.

scripts의 Python 파일 전체에서 빈 records 직접 assertion 패턴을 검색하고 관련 함수 본문을 읽었다. 이 계약에 맞지 않는 기대는 test_writer_short와 test_binding_mismatch_ack 두 곳이었다. 다른 일치 항목은 invalid row/byte/binding/기존 firstFailure의 올바른 staging 거부이거나, unrelated resource_collector의 records()였다. unrelated collector는 텍스트만 읽었고 import/실행하지 않았다. 동적 assertion 생성까지 완전히 분석한 것은 아니다.

두 빈 목록 기대를 retained() 공통 assertion으로 대체하고 writer_exception/fsync_unknown에도 같은 검사를 추가했다. 관측1개가 실제 Fake.writer에 전달된 row와 같고, errors=[원형 first] 단1개이며, writeClaim=None, run/source binding 유지, secondary는 정확한 순서/예외 타입의 1개, writer1회/Fake API0을 검사한다. durability/reservation/globalBudget proof false, complete=false/NOT_ADMITTED도 대조한다. 기존 invalid context/row/binding·byte 및 pre-existing failure에서는 records=[] 기대를 유지·보강했다. retry/cleanup 후 원형 오류 중복0도 확인한다. assert 삭제나 정상 로직 완화는 없다.

## 단일 현재 source 실행

실행 전 import/call closure는 sys builtin, 순수 controller_os_observation, controller_self_windows의 import-only 정의, 기존 provenance Fake/context 정의로 확인했다. bind_windows/_from_native 첫 unconditional BLOCKED(85/231행)와 파일 전체 byte는 불변이다. ctypes 후보는 미도달이다. JSON/filesystem adapter/collector/OS child를 import·호출하지 않는다. 별도 AST suite0.

명령 `python -B -S -E scripts/test_preowner_failure_order.py`.
runId `d518a8ca269b4ab89447f25535ca8e98`.
**CASE21/PASS21/FAIL0/ERROR0/SKIP0/NOT_RUN0**, suite1/retry0/exit0, 0.0488327초, PASS_SYNTHETIC_ONLY.

| 유효 row 뒤 오류 | records / writeClaim | firstFailure | secondary |
|---|---|---|---|
| short ack | 1 / None | 원형 DLL_LOAD/OSError/OBSERVATION_UNKNOWN | WRITE_UNCONFIRMED, type=None, 정확히1개 |
| writer raise | 1 / None | 동일 | WRITE_FAILED/OSError, 정확히1개 |
| fsync 미확정 ack | 1 / None | 동일 | WRITE_UNCONFIRMED, type=None, 정확히1개 |
| 응답 runId 불일치 | 1 / None | 동일 | WRITE_UNCONFIRMED, type=None, 정확히1개 |

invalid 입력과 기존 firstFailure 경로는 staging0/writer0(다른 fixture Journal의 선행 writer count와 구별)이며 원형 오류를 바꾸지 않았다. 정상 Mock ack, pre-owner 오류 단일 등록, retry0/cleanup secondary, import 부재/proof false도 실행됐다. None writer의 별도 staging25 suite나 과거 filesystem17 등은 재실행하지 않았으며 이번 source PASS로 승계하지 않는다.

raw SHA256 `0e832459dcf546406799198e11930e23314ce7df48bab95f785753cede63cdee`.
evidence SHA256 `a72a7abb24324a4d643beb6badad415c4d11731bbaac13ef2c4617ea200fbcdc`.
현재 test byte SHA `7645c12ac0dbd1fa716bd0059426337d128a7315d6da1ba2e12bf654364dba84`.

raw hash가 과거21 원장과 같은 이유는 출력이 동일한 testcase 이름/요약이기 때문이다. 기존 파일을 재사용/덮어쓴 것이 아니며 새 interpreter 실행의 runId/source/test-byte/runtime/시간과 신규 evidence가 별도로 결합돼 있다. 기존 source commit·과거 PASS/FAIL/raw/evidence/G1/PID2는 소급 수정하지 않았다. 기존 보존 목록39/20/11/5와 최근10개 원장 및 직전 staging25 raw/evidence 해시는 일치했다.

## 범위 밖과 다음 승인

실제 receipt 파일 I/O/native/DLL/WinAPI/Windows Job/G1/G2/helper/collector/프로세스 실험/네트워크/ACL0, temp root 조사/cleanup0. 허용된 순수 Python interpreter만1회다. 새 디스크 artifact는 이 raw/evidence/report뿐이며 실제 filesystem receipt 검증으로 취급하지 않는다. 전체 회귀/CI 성공이나 Native ready를 주장하지 않는다.

저장 후 secondary의 영속화, operator/receiver/root lease/global reservation, source/runtime/DLL attestation, native hang/OOM/creator death 회수는 미해결이다. 다음 가장 작은 후보는 **별도 승인으로 미도달 binder 후보의 callable(writer) 검사와 명시적 None staging 계약의 정합성만 source-only/TEST-only로 보완하는 것**이다. native 두 unconditional gate를 유지하고 실제 caller/센서 실행을 포함하지 않아야 한다. 실제 W-SENSOR-0 1회 실측은 그 이후에도 별도 승인이 필요하다. 이번에는 해당 후속 작업을 하지 않는다.

workload/시간/byte 정책 불변, PJ-256/768MiB 미채택, threadCount unsupported, complete=false/NOT_ADMITTED 및 native/source/runtime proof false. sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합을 유지하고 사용자 리뷰를 기다린다.