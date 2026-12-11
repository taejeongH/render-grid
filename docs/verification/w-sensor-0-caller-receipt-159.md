# W-SENSOR-0 caller 준비와 주입식 receipt 저장·인수

## 기준과 변경

기준 PR HEAD `269325ab5477f213cc62654645c20ad93755a823`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
고정 실행 소스 `7d9d13ad924c6e1ac30f379ace3b484382bc6f08`. 최종 기록 커밋은 이 실행 후 새 보고서/원장을 추가하므로 실행 소스와 다르다.

기존 source에서 call_preowner의 직접 caller는 테스트 함수뿐이다. 새 범용 runner 대신 `scripts/w_sensor0_caller.py` 한 파일에 준비/저장 두 함수를 추가했다. 기존 sensor/Journal/G2/runner/collector/제품/설정 파일 변경은 없다.

- `prepare_caller`: 기존 prepare_w_sensor0로 context/runId/sourceCommit/Python image 주장/공유 clock identity·epoch·freshness와 정수 ABI 계약을 재사용한다. writer를 받아 기존 ObservationJournal을 먼저 보유한다. root는 경로 문자열이 아닌 주입용 opaque identity다. caller 준비가 거부되면 binder 실행도 receipt I/O도 없으며 준비 실패 영속화까지 보장하지 않는다.
- 기존 call_preowner는 이 Journal을 그대로 사용한다. 테스트는 기존 Fake와 순수 DLL_LOAD OSError만 주입했다. 준비 함수에 native 호출/CLI/main/실행 자동 연결은 없다. bind_windows와 _from_native의 두 unconditional BLOCKED raise 및 전체 파일은 불변이다.
- `save_receipt`: 기존 Journal의 firstFailure/secondary/records와 context를 UTF-8 JSON으로 직렬화한다. 임의 파일 경로를 받지 않으며 검증된 runId에서 partial/final 파일명을 만든다. context 변경, byte 부족, 주입 전용 gate 누락은 I/O 전에 거부한다. 저장 시도는 1회이며 실패 뒤 재호출은 새 I/O 없이 거부한다.
- 저장 순서: root identity 재확인 → create_new → 정확한 byte write → flush → fsync → close 1회 → publish_new(최종 충돌 거부) → receiver accept. 일부 단계 실패 시 Journal.failure를 재사용하므로 기존 원형 pre-owner 오류가 firstFailure이고 저장/close 오류는 secondary다. 알려진 handle만 close 1회 시도하며 불확실한 파일/handle을 추측 삭제하거나 재사용하지 않는다.

## 안전 범위와 미구현

storage는 메모리 함수 주입 경계만 존재한다. 실제 open/파일 쓰기/rename/fsync/WinAPI/ACL/root lease 구현은 추가하지 않았다. create_new/publish_new/root check/accept의 OS 의미는 실제 Windows에서 검증되지 않았다. root identity token이나 injected_only 플래그는 악의적 callback/interpreter에 대한 인증 수단이 아니다. 실제 backend를 임의 연결해도 안전하다는 주장은 하지 않는다.

일반 callback ack와 receiver accept=true는 실제 disk durability/신뢰 인수의 증거가 아니다. storedClaimOnly만 true가 될 수 있으며 durabilityProven/rootOwnershipVerified/globalReservationVerified는 항상 false다. 저장 실패 뒤 Journal에 추가된 secondary는 메모리에만 남을 수 있다. 실제 writer/operator가 이를 어떻게 보존·인수할지는 별도 blocker다. 준비 단계 실패, native hang/creator death/지속 OOM에서 receipt 필달이나 hard120초 종료도 보장하지 않는다.

JSON byte 크기는 streaming encode 중 검사하며 staged+final 동시 footprint를 보수적으로 2배 계산해 호출자가 제시한 기존 예약분 안인지 검사한다. 공유 16MiB reservation ledger를 구현하거나 새 예산을 발급한 것은 아니다. 그 외 raw/log 파일 합산, root/ancestor/reparse/same-SID writer 배제, controller RAM peak/OS 비용, JSON 한 chunk 할당과 OOM 한계는 미검증이다. source/runtime/DLL 주장은 attestation이 아니며 source의 clean HEAD를 이 함수가 자체 검증하지 않는다.

## 단일 검증

실행 전 로컬 import/call closure와 CPython JSON source를 읽었다. test는 JSON 선택적 _json 가속기 import도 None sentinel로 차단한 전용 interpreter에서 Python fallback을 사용했다. 기존 provenance Fake 정의만 재사용했고 이전 suite main은 실행하지 않았다. callable filesystem은 메모리 dict/함수뿐이며 새 filesystem class/model이나 실행기는 만들지 않았다.

명령 `python -B -S -E scripts/test_w_sensor0_receipt.py`.
runId `6f6755b003be431086dd68b6151ca627`.
**CASE20/PASS20/FAIL0/ERROR0/SKIP0/NOT_RUN0**, suite1/retry0/exit0, PASS_SYNTHETIC_ONLY. 별도 AST suite0. 과거21/24/12/35/49/62/43/76/186/292는 NOT_RUN이며 새 소스로 승계하지 않았다.

검사: 정상 Journal 인수·proof false, root 거부/중간 변경, create/final 충돌, short/write/flush/fsync/close/publish/receiver 실패, write 후 close 추가 실패, 재시도 I/O0, byte 부족·경로탈출 context·직렬화 실패·비주입 gate 거부, clock/root 준비 거부, 위험 모듈 import 부재.

raw SHA256 `b25d4ad9046c62eb92aff3a386aac2bbc03f223e716ec33dda24a35ca1a32844`.
evidence SHA256 `eb6dd622bc072d206db5efa79f471a49498da8e4f7f5919bd90c5b54af018ec9`.
실행 비용/runtime image/tool byte SHA는 새 evidence에 기록했다. 실제 receipt 파일/flush/fsync/rename0, WinAPI/DLL binding/native sensor/Job/G1/G2/collector/OS 실험0. 디스크에 새로 보존한 파일은 이 보고서와 단일 테스트 raw/evidence뿐이며 receipt I/O proof가 아니다.

기존 보존 목록39/20/11/5와 직전21 raw/evidence 해시는 일치했다. bridge current request는 이 작업과 동일하며 다른 활성 agent는 없었다. 과거 usageLimitExceeded failed와 별도 recovery 완료는 재분류하지 않았다.

## 다음 최소 gate

실제 파일 저장 준비 완료 또는 첫 실측 승인을 주장하지 않는다. 다음 코드 승인 후보는 **신규 caller 저장 인터페이스에 한정된 filesystem adapter를 자기 UUID 임시 root에만 구현하고, root lease/identity 및 create-only publish/수신자 인수 계약을 정한 뒤 파일 I/O 실패 검증만 1회** 하는 것이다. 이 단계도 센서 DLL/API/실측/G2 실행은 계속 금지해야 한다. 운영 root/parent 소유권과 receiver, 공유 byte reservation 및 UNKNOWN/부분 파일 보존 책임이 승인되기 전 실제 receipt backend는 NO-GO다.

향후 W-SENSOR-0 후보 self process1/helper-child-Job-Git-network0/baseline3+sample7 API최대10/attempt1은 미승인이다. workload active1/commit512MiB/CPU1, normal100+cleanup20 cooperative, handshake5/freshness30, logical file/read16MiB 및 미채택 PJ-256/768MiB는 불변이다. threadCount unsupported/complete=false/NOT_ADMITTED/모든 native/source proof false. sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합을 유지하고 사용자 리뷰를 기다린다.