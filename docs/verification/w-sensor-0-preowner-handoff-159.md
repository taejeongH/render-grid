# W-SENSOR-0 pre-owner Journal handoff — 제한된 합성 결과

## 변경과 책임 경계

검토 기준은 `87018e3d1f4c73f05433ba671bac841fd58c9789`, 실행 소스는 `dabad5bd8f8e27c7593f5fd2b64bcf856979a16f`다. main은 `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`이다.

- `controller_self_windows.call_preowner`: caller가 먼저 만든 기존 ObservationJournal을 받는다. prepare부터 owner 반환까지 phase와 원형 예외를 private handoff로 전달한다. 반복 호출은 builder/writer를 재호출하지 않는다.
- `bind_windows`의 미도달 후보는 이 경계를 거쳐 같은 Journal을 owner에 전달한다. `SensorInvocation._from_native`도 같은 Journal을 인수하도록 후보를 정리했다. 두 함수의 첫 실행문 unconditional `WINDOWS_SENSOR_BIND_BLOCKED`는 유지된다. 이번에 native 후보는 실행하지 않았다.
- `ObservationJournal.record_preowner_failure`: 공개 부분 증거에 exceptionType/code/phase와 runId/sourceCommit을 넣는다. 원형 예외 객체는 공개 직렬화하지 않는다. 일반적인 writer/short-write/fsync/cleanup 후속 실패는 secondary로 보존한다.
- owner 반환 성공 조건은 같은 Journal과 context의 인계다. ownerReturned=false는 native 자원이 없다는 증거가 아니다. 모든 결과는 complete=false/NOT_ADMITTED이며 native/API/source/runtime proof는 false다.

## 단일 검증

실행 전 직접 import/call closure를 source-only로 읽었다. 신규 test는 기존 provenance Fake 정의만 재사용하며 이전 suite의 main을 호출하지 않는다. ctypes/DLL/WinAPI/OS child 경로는 실행하지 않는다. 정수 layout 검사는 실제 Windows ABI 검증이 아니다.

명령: `python -B -S -E scripts/test_w_sensor0_preowner.py`

runId: `b302261250bd4ff99a52c399dfb814b0`

- suite 1회, retry 0, CASE24/PASS24/FAIL0/ERROR0/SKIP0/NOT_RUN0, exit0, 0.0566636초.
- phase별 예외, context/clock 불일치, owner 미반환/다른 Journal, 같은 Journal 인계 후 기록, writer/short-write/fsync 오류, cleanup 후속 오류, 재시도 거부, 기본 native 차단, source-only ABI/import 부재를 검사했다.
- 별도 AST suite 0회. 과거 12/35/49/62/43/76/186/292 결과는 재실행하거나 이번 소스 결과로 승계하지 않았다.
- raw SHA256: `f3c49477aa85a236ad125b56013bda77bbf459d09d45d661de14db86d269578a`
- evidence SHA256: `3e6d2ec0c91523d580699f6be26aa21d21b495a9af10fc8f80b2318441ad40d1`
- 실제 native/DLL/WinAPI/sensor/Job/G1/G2/collector/OS 실험 0회. 허용된 pure Python interpreter 1회만 실행했다.

## 결과 정리 중 발견한 미해결 경계 — NO-GO

24개 통과 후 추가 source 대조에서 `record_preowner_failure → record_partial`의 입력 오류 우선순위가 완전히 닫히지 않았음을 확인했다. `record_partial`은 errors를 Journal에 넣기 전에 expected_bytes를 검사한다. 따라서 pre-owner 원형 오류가 발생한 상태에서 expected_bytes가 0/누락/잘못된 타입이면 WRITE_UNCONFIRMED가 firstFailure가 되고 원래 오류는 Journal의 firstFailure에 남지 않을 수 있다. private handoff.error에는 원형 오류가 남지만 공개 원장의 최초 원인 보존 요구를 충족하지 못한다.

이는 source로 확인한 반례이며 이번 24개에 포함되지 않았다. 테스트 FAIL로 소급 재분류하지 않으며 추가 실행도 하지 않는다. 실패 우선순위의 일반적 해결을 주장하지 않는다. 이번 단일 실행 이후 자동 수정/재실행은 하지 않고 사용자 리뷰를 기다린다.

가장 작은 다음 코드 범위는 기존 Journal에 원래 오류를 먼저 보존하고 partial writer를 중복 기록 없이 호출하도록 이 한 경계를 고치는 것이다. invalid expected_bytes와 기존 firstFailure를 반례로 별도 승인된 단일 pure subset에서 확인해야 한다. 새 actor/native 경로는 필요 없다.

## 보존과 운영 한계

기존 정적 원장의 priorEvidence 39개, priorReport 20개, 보존 test tool 11개, 이전 reviewed source 5개의 byte SHA가 모두 일치했다. 이전 bridge usageLimitExceeded failed와 후속 reconcile completed는 별도 이력이며 성공으로 재분류하지 않았다.

fake writer ack는 disk/flush/fsync 영속 증거가 아니다. 실제 writer/owned root/operator receipt 인수, 통합 byte reservation, runtime/DLL/ABI attestation은 미해결이다. native hang/creator death/지속 OOM에서 항상 receipt 또는 hard120초 종료를 보장하지 않는다. threadCount unsupported, 기존 예산과 미채택 PJ-256/768MiB 정책은 변경하지 않았다.

G2/collector/I3 및 sensor native는 BLOCKED, C1 HOLD, D2 미착수, A full SHA 유지/B 비권고다. PR #205는 OPEN Draft/미병합, #157/#159 OPEN을 유지한다. 제품/G2/runner/collector/설정/Gradle 변경은 없다. 실제 W-SENSOR-0 실행 승인은 없으며 이번 코드도 실행 준비 완료가 아니다.