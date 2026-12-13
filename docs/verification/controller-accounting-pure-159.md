# Controller 자기 프로세스 회계 기록 pure 계약 (#205)

## 변경과 목적

기준 PR HEAD는 `f6a7a0ab1f53c17a09681fcaae0af7de82602455`다. 실행 source는 `ac0dbc266ec161c380b53863be8978919a3b9f82`로 먼저 커밋하고 clean 상태를 확인했다. 실행 뒤 추가한 문서/원장 커밋은 별도다.

이전에는 Controller 관리 자원 회계가 검토 문서에만 있었다. 이번에는 **실제 센서 없이 fake snapshot을 받아 검증·기록하는 독립 TEST-only 계약**과 순수 테스트를 추가했다. G2 native/owner/controller/collector/runner나 제품 호출부에는 연결하지 않았다. 이것은 '관리 자원이 제한됐다'는 구현이 아니다.

## 계약과 상태

- `scripts/controller_accounting_contract.py`: import0. `ControllerAccounting.record(sample)`은 schema·identity·단위·순서와 fake provenance를 확인한 뒤 fake writer가 정확히 True로 수락한 경우에만 내부 record에 반영한다. 호출자/반환값/writer의 변경이 내부 기록을 바꾸지 않도록 검증된 primitive를 복사한다.
- `scripts/test_controller_accounting_pure.py`: 위 로컬 파일만 import한다. unittest/외부 discovery를 부르지 않고 이 파일의 고유 testcase43개를 순서대로 호출하는 **custom pure suite**다. JUnit/Gradle discovery나 기존 전체 suite 수행으로 주장하지 않는다. 첫 오류에서 중단하고 nonzero로 끝난다.

identity는 합성 PID+start identity+runId다. 실제 PID나 FILETIME을 조회하지 않는다. schema에는 `committedBytes`와 `workingSetBytes`, `kernelCpuNs`와 `userCpuNs`, handle/thread count, monotonic elapsedNs와 phase, 명시적 units, `SYNTHETIC_FAKE`/`SELF_REPORTED_UNVERIFIED`, complete flag와 fileLedger가 있다. PID 재사용을 모사한 start 변경과 다른 run 입력은 거부한다.

phase는 PREPARE→ACTIVE→DRAINING→CLEANUP→CLOSED 방향이다. 같은 phase의 후속 sample은 가능하지만 timestamp는 엄격히 증가해야 한다. CLOSED 이후 기록과 phase 회귀를 거부한다. 초기 표본이 PREPARE부터 모든 단계를 포함해야 한다는 보장은 없으므로 전체 lifecycle coverage proof가 아니다. CPU 누적값은 감소를 거부한다. commit/RSS/handle 수는 줄어들 수 있는 순간값이므로 감소 자체를 오류로 처리하지 않는다. 메모리 bytes와 CPU/elapsed nanoseconds를 혼용하지 않는다. Controller CPU를 단일코어로 집행하거나 wall time과 같다고 가정하지 않는다.

record 성공은 `RECORDED_UNVERIFIED`, 아직 CLOSED 없음은 `INCOMPLETE`, 첫 오류 이후는 `FAILED`다. 이 상태는 G2·서버 ACK/Lease/HELD 상태가 아니다. 처음 오류와 cause type만 보존하고 후속 cleanup/final-write/재기록 오류는 secondary로 남긴다. writer OSError/KeyboardInterrupt 등은 성공으로 삼키지 않고 AccountingError로 실패를 전파한다. 공개 record에 원본 예외 메시지/stack/path는 담지 않는다. 이미 실패하면 다음 writer를 호출하지 않는다. 가짜 writer의 True는 fsync·디스크 영속화의 증거가 아니다. 지속 OOM 중 오류 record 자체 생성까지 보장하지 않는다.

100초 이후 정상 phase와 120초 초과 snapshot은 기존 cooperative 범위의 합성 입력 오류로 거부한다. CLEANUP101초 표본은 기록할 수 있다. 이는 실제 clock sensor, interrupt 또는 강제 timeout을 구현한 것이 아니다. G2 기존 budget·cleanup 정책을 수정하지 않았다.

## 기존 예산을 새로 발급하지 않음

fileLedger의 sharedLimitBytes는 기존16MiB 값만 받는다. observed/reserved 값과 `reservationVerified=false`, `aggregateVerified=false`를 표현할 뿐, 이 계약은 reservation을 할당하거나 preflight+G2+raw+tmp+final을 합산하지 않는다. 초과 fake 값은 거부하되 실제 합산 검증으로 승격하지 않는다. explicit metadata read16MiB도 측정하지 않았다.

summary는 항상 `actualLifetimePeakProven=false`, `osResourceCapProven=false`, `trustedSensorProven=false`, `fileReservationImplemented=false`, `globalFileAggregateProven=false`, `explicitMetadataReadBudgetMeasured=false`다. 샘플 사이 peak·kernel 집행·loaded runtime/DLL/OS 안전성을 입증하지 않는다. fake memory가256MiB를 초과해도 PJ-256을 적용하지 않는 반례를 테스트했다. 512MiB workload Job/active1/CPU1과 관리 비용은 별개다. PJ-256·768MiB·관리 상한은 미채택 그대로다.

## 실행 전 import 검토

소스 전체를 읽고 import/call 문자열을 확인했다. 계약 파일은 import가 없고 테스트는 그 계약만 직접 import한다. 두 파일에는 ctypes/psutil/WinAPI/subprocess/OS PID 조회/파일 open/collector/native/G1/G2/helper import와 호출이 없다. fake writer는 리스트 append·입력 변경·예외 주입 또는 True/None 반환뿐이다. unittest 대신 작은 자체 assert를 사용해 불필요한 stdlib discovery import를 피했다. 이는 수동 source closure 검토이며 AST suite 실행이나 보편적 정적 보안 증명이 아니다.

`python -B -S -E scripts/test_controller_accounting_pure.py`로 실행했다. -B는 bytecode 생성 방지, -S는 site 자동 import 방지, -E는 Python 환경 변수 무시다. CPython 자체의 시작·loaded DLL은 별도 미검증이며 이 pure module 검토가 실행 이미지 attestation은 아니다. 실행 이미지의 byte SHA와 file version은 새 원장에 기록했고 private 절대 경로는 공개하지 않았다.

사전 읽기에서 추정했던 기존 테스트 파일명 하나가 존재하지 않아 read lookup 오류가 났다. 실제 목록을 읽어 정정했고 source/증거 이상이나 테스트 실행 실패로 분류하지 않았다. 그 단계에서 코드 실행·테스트는 없었다.

## 단일 실행 결과

- runId: `d4782159b9314dbb9df6f738791e32fb`
- source: `ac0dbc266ec161c380b53863be8978919a3b9f82`
- Python image file version: 3.12.1. image/tool byte SHA는 아래 JSON에 기록.
- suite 실행1, retry0. **고유 CASE43 / PASS43 / FAIL0 / ERROR0 / SKIP0 / NOT_RUN0**, exit0.
- 경과0.0420211초: Python 기동과 출력 포착을 포함한 외부 Stopwatch 값이다. CPU/RSS/commit/handle peak/물리 I/O/실제 센서 정확성은 **NO_SENSOR/NOT_TESTED**다. 실제 Windows Job은 만들지 않았으므로 Job memory/CPU membership 수치도 없다.
- fixture·helper·새 테스트 thread·Job0. 테스트 writer는 메모리 fake다. 승인된 pure Python interpreter 실행1을 실제 child containment/OS process 실험과 혼동하지 않는다. 실제 WinAPI·Job·G1/G2·PS/Git collector·JVM/JUnit/Gradle·Blender/서버/Worker 실행0.

| 범주 | 실제 수행한 사례 |
|---|---|
| 정상/불완전 | 정상5 phase, empty incomplete, cleanup period |
| identity | PID 불일치, 같은PID/start 변경, run 불일치, bool PID, constructor 잘못된 PID/run |
| schema/provenance | missing/extra/partial/None, fake 아닌 origin/trusted 주장, 단위/카운터 음수·float·bool·overflow·thread0 |
| 순서/시간 | kernel/user CPU regression, 역순/중복 timestamp, phase 회귀/unknown, 정상100초·전체120초 경계 |
| 파일 예산 관측 | ledger missing, 새32MiB 예산 거부,16MiB 초과 거부, reservation proof 주장 거부 |
| 실패/증거 | writer exception/None/KeyboardInterrupt, 최초 오류와 secondary 우선순위, close 뒤 접근, writer/caller 변경 격리 |
| 주장 제한 | 실제 peak/cap/센서/합산 proof=false, commit과 RSS 별도·감소 허용 |

원시 출력: [raw](controller-accounting-d4782159b9314dbb9df6f738791e32fb-raw.txt), SHA256 `da8d6a4cdbb8bf8d6d61742308c7c5d7de096d33fa556daba138a77175adfa9e`.
새 원장: [evidence](controller-accounting-d4782159b9314dbb9df6f738791e32fb-evidence.json), SHA256 `7ad2af48aea48d675f2c9d9bc510497c99526ea03b86ab57df2df2d66cb6fb59`.

고정 코드 byte SHA:
- contract: `12d23c3cc70c84706af43beeea64938529e57cd20e6286f80b6d5a8f34e9b76f`
- test: `7f8d16525cee8fc4f77dd161d208782fbe56210bf80a6beb3aace8d27cf0c09a`

## 보존·남은 gate

시작 시 기존 원장26/보고서12/tool11/source5 hash 대조와 직전 원장·보고서 SHA를 확인했다. 완료 시에도 대조한다. G1 PASS, PID2 FAIL,292/186/76 등 과거 raw/receipt/summary와 failed→후속 복구 provenance는 불변이다. 과거 suite는 이번 source에서 NOT_RUN이며 과거 PASS를 승계하지 않는다.

새 순수 파일 두 개는 G2/제품 runner의 import/call site에 붙이지 않았다. 기존 owner/native/entrypoint/collector source diff0, 제품/Worker/SourceSession/View/Capability/Path·SHA·ACK·fencing/DB/API/Gradle/config 변경0. 원시 출력·증거·보고서의 신규 byte는16MiB보다 작지만 전역 예산 예약·호스트/controller 메모리 상한 집행은 미구현/미검증이다. 시험에 소유 temp fixture가 없으므로 별도 process/Job/fixture 정리할 자원은 없다. 보존할 raw와 보고서만 남긴다.

남은 blocker는 Controller의 실제 센서·관리 자원 정책/회계 집행, 독립 preflight/S5, sameSID writer, UNKNOWN/creator death/native hang/OOM·Attribute List backing/Job handle/retained pin P1이다. 이번 synthetic PASS는 native proof나 위험 수용이 아니다. G2 entrypoint/owner/native adapter 및 collector/I3 BLOCKED, C1 HOLD, D2 미착수, A full SHA/B 비권고, PR205 Draft·미병합, #157/#159 OPEN 유지. 실제 센서 구현·OS 실행·정책 채택·ready/merge/issue close·추가 작업은 승인하지 않았고 자동 진행하지 않는다.