# W-SENSOR-0 Journal 참조 교체 P1 최소 보완 — 실패 후 중단

## 변경과 선택

기준 PR HEAD `2f382323a8b2a10d1dc80b49bf0462320a101245`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. 실행 소스 `7a35e582ea1637989888814989c280075af8f4e8`.

`consume_handoff()`의 전후 검사만으로는 `save_receipt()` 내부 콜백 중 참조 변경을 막지 못한다. caller 복사본을 넘기기만 하면 원래 dict 변경을 숨기므로 채택하지 않았다. 같은 파일의 두 함수가 각각 원본 J0를 지역 참조로 보유하고 협조적 콜백 전후 identity를 검사하는 좁은 방식을 선택했다.

- consume: 공통 clock/준비, root, capture/record 전후 및 save 직전/반환 직후에 caller Journal이 J0인지 검사한다. 변경 시 더 이상 capture/record/save하지 않는다.
- save: snapshot은 entry J0에서만 만든다. root/create/write/flush/fsync/close/publish/accept 콜백 전후 검사로 변경을 발견하면 인수 claim=false다. J1을 덮어쓰거나 J1에 오류를 기록하지 않는다.
- create 반환 handle은 사후 검사보다 먼저 보유한다. 확정 handle의 정리 close는 identity 상실 뒤에도 최대 한 번 시도한다. 추측 handle/파일 삭제·rollback·재시도는 없다.
- 원래 예외를 먼저 기록하며 후속 identity/close 오류는 J0 secondary다. 같은 identity 오류의 연속 재검출은 중복 등록하지 않는다. J0 validated records는 보존한다.
- Journal/Binder/SensorInvocation/Filesystem adapter 변경0. 두 native 첫 unconditional raise 유지. canProceed=false/stop=true, proof=false, complete=false/NOT_ADMITTED 불변.

## 단일 실행 및 중단

runId `281dd66ceb914098bf02c73c437cc843`. 명령 `python -B -S -E scripts/test_w_sensor0_caller_handoff.py`.

**계획 CASE33 / PASS4 / FAIL1 / ERROR0 / SKIP0 / NOT_RUN28, suite1/retry0, exit1, 0.0863914초. FAIL_SYNTHETIC_STOP.**

기존 25개 + 새 8개 메서드다. 새 메서드 안에는 storage 8지점 및 capture/record 두 지점의 loop 반례가 있으므로 이를 독립 PASS 건수로 부풀리지 않는다. 첫 실패는 `test_capture_record_callbacks_journal_swap_keep_original_staging`의 AssertionError이며 메서드가 완주하지 않았다. 남은 테스트와 과거 suite는 수행/승계하지 않았다.

정적 원인 분석: 새 테스트가 `events == []`를 기대하지만 함수는 capture 전에 정상 root 사전검사를 한 번 실행하고 기존 memory fixture가 `root` 이벤트를 남긴다. 원시 runner는 assertion line/traceback을 제공하지 않는다. 이 source-derived 불일치를 원인 후보로 기록하며 실제 assertion 위치를 재실행으로 확인하지 않았다. **실패 이후 코드/fixture 수정0, 재실행0. P1 보완 검증 완료라고 주장하지 않는다.**

실행 전 source-only import/call closure를 확인했다. sys, JSON Python fallback(`_json` 차단), import 부작용 없는 sensor/observation, 기존 Fake 정의와 memory receipt setup만 사용한다. 기존 다른 suite main은 호출하지 않는다. 별도 AST suite0. 실제 receipt 파일 I/O/native/DLL/WinAPI/Job/G1/G2/collector/OS 실험0. 신규 raw/evidence/report 기록만 수행했다. 임시 root 조회/정리0.

## 한계 및 다음 승인

전후 검사 사이 콜백의 내부 변경 후 복원(ABA), 동시 변경, 악의적인 Python interpreter는 검증 범위 밖이다. 이미 콜백이 만든 파일/수신 부작용을 취소했다고 주장하지 않는다. 저장 후 secondary의 영속 인수, 운영 root/receiver, global reservation, 실제 native ABI/DLL/hang/OOM/creator death는 미해결이다.

다음 가장 작은 별도 승인 후보: 새 테스트의 root 이벤트 기대만 source 계약에 맞게 수정하고 새 source 고정 후 직접 영향 순수 suite를 한 번 실행한다. 이번 실패 원장/이전25 PASS는 그대로 보존한다. 이 단계도 실제 native/receipt filesystem I/O 승인이 아니다.

sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 Draft 미병합 유지. 모든 기존 정책/한도 불변. 추가 자동 진행 없이 리뷰 대기.

## 원장

raw SHA `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d`.
Evidence SHA `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d`.
