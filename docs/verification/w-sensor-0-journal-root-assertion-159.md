# W-SENSOR-0 Journal 교체 테스트의 root 이벤트 기대 정렬

기준 PR `25707ef88b10611c6b93114057e3a48d92e238f4`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. source commit `5fb0bf4d1c30632a34355aa6058a48a4007bc3b9`.

## 최소 변경과 의미

`scripts/test_w_sensor0_caller_handoff.py::test_capture_record_callbacks_journal_swap_keep_original_staging`만 수정했다. capture 전 root 사전검사는 정상 경로이므로 빈 events 기대 대신 교체 직전 snapshot이 정확히 `['root']`인지 검사한다. 교체 후에도 events가 snapshot과 같아야 하므로 후속 저장/publish/accept를 허용하지 않는다. callback 1회, 원본 J0 records 길이 capture/record 각각0/1, firstFailure, 빈 secondary, J1의 기록/오류 무변경, receipt 미시도와 owner 시도/인수 상태도 검사한다. 다른32개 테스트 및 실행 로직·Journal·Binder·Filesystem adapter·정책 변경0이다.

직전 FAIL의 raw에는 assertion line/traceback이 없다. root 이벤트 기대 모순은 소스 분석 근거이며 이전 FAIL의 정확한 assertion 위치를 소급 확정하거나 PASS로 바꾸지 않는다.

## 새 단일 실행

runId `0ee955adb1d84042b987cdbfdd076f35`. `python -B -S -E scripts/test_w_sensor0_caller_handoff.py`.

**CASE33 / PASS33 / FAIL0 / ERROR0 / SKIP0 / NOT_RUN0, suite1/retry0/exit0, 0.1442499초, PASS_SYNTHETIC_ONLY.**

전체33개 메서드가 이번 source에서 실제 실행됐다. storage8지점 및 capture/record 두 분기는 메서드 내부 loop이며 독립 CASE로 중복 계산하지 않는다. root/저장 콜백 Journal 교체, 원본 오류와 staging 보존, foreign content accept true 거부, cleanup close1회/후속 오류, replay 및 기존 Mock/오류/시효/저장 이후 오류 경계를 검사했다. 기존 과거 suite는 재실행하거나 PASS를 승계하지 않았다.

실행 전 source-only import/call closure 확인: sys, JSON Python fallback(_json 차단), observation/sensor 정의 import, 기존 Fake 및 memory receipt setup만 실행한다. bind_windows/_from_native의 첫 unconditional raise byte 유지. 실제 native/API/DLL/receipt filesystem I/O/OS 실험/임시 root 조회·cleanup0. 별도 AST suite0. 신규 raw/evidence/report 파일만 기록했다.

## 유지한 차단과 한계

검증한 것은 협조적 순수 메모리 콜백의 J0→J1 교체 탐지/중단이다. 실제 Windows/runtime·filesystem, callback 내부 ABA나 동시 변경·악의적 interpreter를 입증하지 않는다. 이미 생긴 부작용을 rollback하지 않는다. 저장 이후 secondary 영속 인수, root/수신자 custody, global reservation, pre-Journal 오류와 native hang/OOM/creator death는 미해결이다.

모든 proof=false, threadCount unsupported, complete=false/NOT_ADMITTED, canProceed=false. workload active1/512MiB/CPU1, 100+20초 cooperative, handshake5(if applicable), freshness30, logical/read16MiB 불변. PJ-256/768MiB 미채택. sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft 미병합.

다음 최소 제안은 별도 승인하에 W-SENSOR-0 1회 실행 계획의 caller/root/receipt 수신 주체와 잔여 위험을 확정하는 정적 검토다. 실제 native 활성화·첫 실측은 이 결과만으로 승인되지 않는다. 추가 진행 없이 리뷰 대기.

## 원장 보존

새 raw SHA `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f`.
이전 FAIL raw SHA `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d`, evidence SHA `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d`는 불변이다. 과거 원장39/보고서20/보호도구11 해시 일치를 별도로 확인했다.
새 evidence SHA `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`.
