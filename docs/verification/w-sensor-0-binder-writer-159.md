# 차단된 W-SENSOR-0 binder 후보의 None staging / Journal 정합성

기준 PR HEAD `6b628300df24d111f68b8c0b781bee1fdb2237bb`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
고정 실행 source `d3e0f10d0bb0543be953c5b26a724b3a11d7cf4c`. 최종 기록 커밋은 실행 이후 새 원장/보고서만 추가한다.

## 최소 후보 조건 변경

`controller_self_windows.py` 두 미도달 조건만 바꿨다(4줄 추가/2줄 삭제). 기존 함수/시그니처/반환·call_preowner/Journal/Caller/Filesystem/제품/G2/config/정책은 변경하지 않았다.

- bind_windows.create_owner L91~92: 이전 `journal.writer is writer and callable(writer)`를 `type(journal) is ObservationJournal and journal.writer is writer and (writer is None or callable(writer))`로 정렬했다. 정확한 기존 Journal(None)과 None이 연결된 경우만 staging 후보이며 writer=None만 제시하거나 다른 타입의 journal을 제시하면 허용하지 않는다.
- SensorInvocation._from_native 후보 L241~242: 같은 조건을 사용한다. 기존 writer identity 검사에 None/callable 구분을 추가해 누군가 journal.writer를 False/0/문자열/dict 같은 non-callable로 변조한 경우도 거부한다.
- bind 첫 실행문 L85와 native mint 첫 실행문 L232는 **여전히 unconditional raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')**다. 함수 자체를 호출하는 테스트도 하지 않았다. 행 이동은 위 조건의 줄바꿈 때문이며 차단문을 이동하거나 조건부로 만들지 않았다.

여기서 identity는 인자로 받은 Journal→반환 owner가 같은 객체인지의 협조적 코드 계약이다. None은 모든 Journal이 공유할 수 있지만, 다른 Journal(None)을 owner에 반환하면 기존 call_preowner가 object identity로 거부한다. 처음부터 호출자가 모든 참조를 함께 바꾸거나 악의적으로 interpreter를 변조하는 상황에서 원래 caller를 인증하는 수단은 아니다. 이 한계를 닫기 위한 새 token/인증 계층은 추가하지 않았다.

bind 후보의 반환은 내부 call_preowner **한 번의 handoff dict**다. 이를 바깥 call_preowner의 create_owner 반환으로 다시 넘기거나 owner 자체라고 가정하지 않는다. 후보 어디에도 새 ObservationJournal 생성은 없고 mint는 받은 Journal을 그대로 owner에 인수한다. 실제 native caller는 연결하지 않았다.

## source-only / 순수 단일 검증

실행 전 import/call closure를 읽었다. ast/pathlib는 binder 소스 텍스트 한 번을 읽어 AST만 만들고, 기존 observation/sensor import와 provenance Fake 정의만 사용한다. 이전 fixture suite main은 실행하지 않았다. AST 검증은 두 gate의 first statement, 동일 조건, Journal 직접 인수, 한 번의 내부 boundary, ctypes import 전 writer 검사를 확인한다.

조건의 진리값 검사는 **함수 본문이 아닌 boolean Expression만** AST 허용 목록으로 제한해 평가한다. type/callable/ObservationJournal/journal/writer와 단일 journal.writer 접근만 허용하며 builtins는 비운다. gate를 제거한 FunctionDef/클래스/모듈을 compile하거나 실행하지 않는다. 따라서 native 후보 동작이나 Windows ABI/runtime proof가 아니다.

명령 `python -B -S -E scripts/test_w_sensor0_binder_writer.py`.
runId `f363587543a14ca585dc898af116bcdc`.
**CASE14/PASS14/FAIL0/ERROR0/SKIP0/NOT_RUN0**, suite1/retry0/exit0, 0.0901162초, PASS_SYNTHETIC_ONLY. 하나의 suite에 AST/조건식5 case와 기존 Fake handoff9 case가 포함된다. 과거21/25/17 등은 재실행·현재 source PASS 승계하지 않았다.

검사: None/같은 callable 허용, 잘못된 Journal 타입·mutated non-callable·동일 객체가 아닌 bound method·None/callable 혼입 거부. 다른 Journal(None) owner/중첩 handoff dict/owner source context 불일치 거부. expected source mismatch·잘못된 runId는 builder 전에 거부하고 pre-owner one-shot은 builder를 한 번만 호출한다. owner/Journal 동일 참조 및 error/ownerReturned/NOT_ADMITTED handoff를 대조했다. Fake API/writer 호출도 이번 handoff 사례에서는0이다.

raw SHA256 `45ca188df8e114560272e9edcf8ead0b66567b94844a84a1e5083b6db9ff7a96`.
evidence SHA256 `56f3ec8b21bdb009fe1d21fe8c058edc5b6cf3652e008eecbea6d97f2c82ceef`.
신규 원장은 source/tool/runtime image byte SHA·elapsed·단일 횟수를 분리 기록한다. 실제 binder/native mint/candidate 함수 본문/DLL/WinAPI/센서/receipt 파일 I/O/Job/G1/G2/collector/프로세스 실험/네트워크/ACL0. 승인된 Python 순수 테스트 interpreter1회와 소스 텍스트 읽기, 새 raw/evidence/report artifact 기록만 수행했다. temp root probe/cleanup0이다.

기존 보존 목록39/20/11/5와 최근10 원장, 직전 legacy21 raw `0e832459dcf546406799198e11930e23314ce7df48bab95f785753cede63cdee`/evidence `a72a7abb24324a4d643beb6badad415c4d11731bbaac13ef2c4617ea200fbcdc`는 해시 일치·불변이다. 과거 성공/실패/G1/PID2를 재분류하지 않았다. 같은 bridge의 이번 request만 확인했고 다른 활성 agent는 없었다.

## 미해결 gate와 다음 한 작업

이번 결과는 native owner 생성/실측 성공이나 준비 완료가 아니다. 실제 source/runtime/DLL/ABI/principal·parent/outer Job, operator/receiver/root lease/global reservation, 저장 뒤 secondary 인수, native hang/OOM/creator death·hard120초 회수는 미검증이다. None staging을 허용하는 후보 조건의 논리와 실제 Windows 동작은 구별한다. proof false/threadCount unsupported/complete=false/NOT_ADMITTED와 기존 workload·시간·byte 한도 및 미채택 PJ-256/768MiB는 불변이다.

다음 최소 구현 후보는 **기존 w_sensor0_caller 안에서 동일 Journal의 단일 handoff dict를 소비하고 원형 오류·최종 receipt 인수 실패를 진행 중단 결과로 돌려주는 작은 caller 함수 한 개를 준비하는 것**이다. 별도 코드/직접 영향 순수 검증 승인하에만 진행하며 두 native gate를 유지하고 새 CLI/서비스/프로세스나 실제 native caller 활성화를 포함하지 않아야 한다. root 준비 전 오류와 저장 이후 오류의 인수 책임도 그 좁은 diff에서 드러내야 한다. 실제 첫 self-only 측정과 gate 활성화는 그 이후에도 별도 명시 승인이 필요하다.

sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합을 유지한다. 추가 구현/실측/ready/merge/close 없이 리뷰를 기다린다.