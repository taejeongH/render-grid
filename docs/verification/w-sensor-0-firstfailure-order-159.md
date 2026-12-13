# W-SENSOR-0 pre-owner 최초 실패 순서 수정

검토 기준/이전 PR HEAD: `c058d32cf5ef347aa95d653f9b1610744513b377`. base/main: `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
실행 소스: `5a46c744dbfd319d63409975232949ec5d51f057`.

## 최소 수정

`controller_os_observation.py`의 기존 Journal 함수 두 개만 변경했다(14줄 추가/5줄 삭제).

1. `record_preowner_failure`는 context/byte/row/writer 검사 전에 원형 오류의 phase/code/exceptionType를 firstFailure에 보존한다. 이미 firstFailure가 있으면 덮지 않고 새 오류만 secondary로 추가하고 반환한다.
2. `record_partial`의 private `_preowner_first` 인계는 같은 Journal이 이미 보존한 firstFailure 객체인 경우만 기존 실패 뒤의 partial 기록을 허용한다. row.errors의 동일 오류는 공개 부분 observation에 유지하되 Journal에 다시 등록하지 않는다. 잘못된 row/byte/binding 및 writer 오류는 secondary다. 기본 인자로 호출하는 일반 post-owner 동작은 유지했다.

기존 정상 fake ack의 observation/writeClaim/receiptBinding 구조는 유지된다. pre-owner 실패의 반환은 계속 false다. 재호출은 추가 writer 실행 없이 거부한다. 이 내부 인계는 보안 capability나 악의적 interpreter에 대한 attestation이 아니다. 원형 exception object는 기존 caller handoff에만 남으며 공개 Journal에는 민감한 문자열/traceback을 추가하지 않았다.

## 단일 직접 영향 검증

실행 전 소스 전체 import/call closure를 읽었다. test는 sys builtin, 기존 순수 observation/sensor import, 기존 provenance Fake/context 정의만 사용한다. 이전 fixture main은 실행하지 않는다. sensor의 ctypes 후보는 첫 unconditional raise 아래 미도달이며 bind/native owner factory를 호출하지 않았다. 별도 AST/과거 suite 실행은 0회다.

명령: `python -B -S -E scripts/test_preowner_failure_order.py`
runId: `748fc98b941c480fa43442c385d6c2de`

CASE21/PASS21/FAIL0/ERROR0/SKIP0/NOT_RUN0, suite 1회/retry0/exit0, PASS_SYNTHETIC_ONLY.

- expected_bytes: 0, 음수, None, 문자열, bool, float, 16MiB 초과.
- malformed context/row/receiptBinding, ack의 runId 불일치.
- OSError와 SensorError 원래 코드/phase/예외 타입의 firstFailure 유지.
- 정상 ack에서 오류 중복0, 기존 부분 구조 유지, writer short/exception/fsync unknown의 secondary 보존.
- 기존 firstFailure, 반복 호출/cleanup, 일반 post-owner 오류 거부 동작 유지.
- 위험 모듈 import 부재 및 모든 native/source proof false 확인.

raw SHA256: `0e832459dcf546406799198e11930e23314ce7df48bab95f785753cede63cdee`
evidence SHA256: `d94c189b85fecd71364e0b1532bab723a9bfd0526e0d2c1eab3c973bcb87eb6d`

원장에는 source/runtime image hash, 도구 byte hash, 경과 시간과 실행 횟수를 별도로 기록했다. 과거24/12/35/49/62/43/76/186/292 결과를 이번 source PASS로 전이하거나 재실행하지 않았다. 이전24 raw/evidence와 기존 보존 목록39/20/11/5개는 해시 일치를 확인했다. 현재 bridge running 기록은 이 요청과 동일 request이며 별도 agent는 없었다. 과거 usageLimitExceeded failed 및 복구 완료는 변경하지 않았다.

## 남은 경계

실제 DLL/WinAPI/native/Job/G1/G2/collector/OS 실험은 0회다. 허용된 pure Python interpreter만 1회 실행했다. 센서의 bind_windows와 _from_native 첫 unconditional BLOCKED raise 및 파일 전체는 변경하지 않았다. 제품/G2/runner/collector/config/Gradle 변경도 없다.

fake ack는 실제 영속 writer/fsync 증거가 아니다. owned root/operator receipt 인수, 통합 byte reservation, source/runtime/DLL attestation, OS 비용과 native hang/OOM/creator death 회수는 여전히 미검증이다. threadCount unsupported, complete=false/NOT_ADMITTED, 모든 native/source proof false를 유지한다. 기존 workload/시간/byte 정책과 미채택 PJ-256/768MiB는 변경하지 않았다.

sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 미착수, A full SHA 유지/B 비권고, #157/#159 OPEN, PR205 OPEN Draft·미병합. 이번 수정은 확인된 순수 코드상 오류 순서 결함의 보완이며 실제 W-SENSOR-0 승인이나 native 안전성 입증이 아니다. 추가 작업 없이 사용자 리뷰를 기다린다.