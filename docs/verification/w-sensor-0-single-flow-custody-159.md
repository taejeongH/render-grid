# W-SENSOR-0 단일 흐름 SOURCE-ONLY 연결·책임 검토

검토 source/기준 PR HEAD: `d41bd7426e64b50899be6b19628276de28b487f6`. base/main: `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
결론: **native 단일 실행 caller는 아직 없다. 두 gate를 삭제하는 것만으로 연결 완료가 아니다. native/실측 NO-GO 유지.** 이 문서와 별도 정적 원장만 새로 추가하며 코드/fixture/기존 보고서 수정0, 신규 테스트/AST/파일 I/O 실험/native 실행0이다.

## 1. 실제 연결과 정확한 반환 경계

아래 링크는 검토 source에 고정한다. 함수명 검색과 본문을 직접 읽었으며 동적 Python 호출의 모든 가능성을 증명한 것은 아니다.

| 함수 시그니처 | 실제 caller/반환 및 연결 상태 |
|---|---|
| [`prepare_caller(context, expected_context, clock, budget_clock, writer, *, now_unix_ms, receipt_root, reserved_bytes)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/w_sensor0_caller.py#L7) | 테스트 setup만 호출한다. prepare_w_sensor0 검증 **후** 새 ObservationJournal을 만든 caller dict를 반환한다. binder를 부르지 않는다. |
| [`call_preowner(journal, create_owner, context, expected_context, clock, budget_clock, *, now_unix_ms, expected_bytes)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_self_windows.py#L44) | 현재 테스트는 순수 OSError callback만 넘긴다. 성공도 owner 자체가 아닌 `{owner,error,journal,ownerReturned,...}` handoff dict다. owner의 같은 Journal/context를 검사하며 원형 예외 객체는 private error로 반환한다. |
| [`bind_windows(*, clock=None, budget_clock=None, context=None, expected_context=None, writer=None, now_unix_ms=None, journal=None, expected_bytes=None)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_self_windows.py#L82) | 첫 실행문 L85 unconditional BLOCKED. Journal에 들어가기 전에 raise한다. 미도달 후보 L88~165에 ctypes/ABI/DLL/export/factory와 **내부 call_preowner 한 번**이 있다. 후보의 최종 반환도 handoff dict다. |
| [`SensorInvocation._from_native(cls, table, *, clock=None, budget_clock=None, context=None, expected_context=None, writer=None, now_unix_ms=None, journal=None)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_self_windows.py#L228) | 첫 실행문 L231 unconditional BLOCKED. 미도달 후보는 받은 Journal/writer identity를 검사하고 같은 Journal의 owner를 만든다. callback/ctypes storage는 closure에 남는 후보일 뿐 실행 proof가 없다. |
| [`capture(self, phase, *, now_unix_ms)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_self_windows.py#L258) | 현재 Mock owner에서만 실행 근거가 있다. native mint 이후의 실제 호출 주체는 없다. ticket/issued view를 반환하며 owner-return→capture edge는 미연결이다. |
| [`record(self, ticket, view, expected_context, *, now_unix_ms, expected_bytes)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_self_windows.py#L276) | 검증/Journal 기록 후 summary를 반환한다. callable owner 성공이나 exit0를 뜻하지 않는다. 실제 native record→save_receipt 연결도 없다. |
| [`save_receipt(caller, storage)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/w_sensor0_caller.py#L22) | 테스트 store가 호출한다. Journal을 파일 snapshot으로 한 번 저장한다. storedClaimOnly와 firstFailure는 별개이며 기존 오류가 있어도 진단 파일 저장 claim은 true일 수 있다. |
| [`ReceiptFilesystem(root)` / `storage(self, run, source)` / nested `accept(token,name,size)`](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/w_sensor0_filesystem.py#L24) | 테스트 main/setup이 생성/주입한다. accept는 같은 adapter의 예상 payload와 실제 readback 및 context를 비교하는 **동일 프로세스의 인수 검사**다. 별도 operator 수신 인수가 아니다. |

```mermaid
flowchart TD
  T[현재 filesystem 테스트] --> R[ReceiptFilesystem 신규 UUID root]
  T --> P[prepare_caller / Journal + Fake.writer]
  P --> C[call_preowner / 주입 OSError]
  C --> J[Journal 부분 실패 기록]
  J --> S[save_receipt snapshot]
  S --> F[storage 파일 write/fsync/publish/readback]
  P -. 미연결 .-> B[bind_windows 첫 BLOCKED]
  B -. 미도달 후보 .-> N[native factory 첫 BLOCKED]
  N -. 미연결 .-> O[capture / record]
  O -. writer 계약 미연결 .-> S
```

기존 17/17은 `Fake.writer`와 주입 OSError로 만든 **진단 Journal을 파일에 보존한 시험**이다. native owner의 정상 baseline/sample을 파일까지 보존한 end-to-end 시험으로 확장해서 해석할 수 없다. [테스트 setup](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/test_w_sensor0_filesystem.py#L19)이 실제 이 순서를 보여준다.

## 2. context·clock·writer·보유 증거

- [validate_context L169](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_os_observation.py#L169)는 run32/source40/Python image64 hex, ASCII clockId, caller가 준 expected_context와 같은 값 및 supplied wall-clock freshness30초를 검사한다. 이 함수는 git HEAD/clean 상태, 실행 image bytes, loaded DLL, principal/parent/outer Job을 직접 관측하지 않는다. 같은 자기 선언 dict를 두 번 넘기는 것이 attestation은 아니다.
- prepare_w_sensor0는 clock과 budget_clock **callable identity** 및 static ABI를 대조한다. context.startedSeconds와 실제 monotonic_ns가 같은 epoch라는 사실을 직접 입증하지 않는다. 미래 caller가 원래 run의 시작점·ns clock·벽시계 freshness를 구분해 전달해야 하며 새 epoch를 만들면 안 된다.
- native 후보는 GetCurrentProcess borrowed pseudo handle을 사용한다. baseline은 self handle/PID/times의 3회, sample은 self handle/PID/times/memory/handles/PID/times의 7회다. baseline 실패면 sample을 시작하지 않는다. clock 조회·DLL loader/export 조회·Python import 비용은 **10개 직접 센서 API** 수와 별개다. 실제 direct sensor call은 지금0이다.
- 같은 Journal 인계는 call_preowner L67 및 native 후보 L240에서 검사한다. 반면 Mock constructor는 자기 Journal을 새로 만들며 과거 handoff 테스트는 명시적으로 같은 Journal을 인계했다. 이것은 native owner 경로 검증이 아니다.
- **P1 writer edge:** [Journal.record_partial L265](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_os_observation.py#L265)는 `writer(row)`의 writtenBytes/flushConfirmed/fsyncConfirmed/run/source ack를 검사한 뒤에만 records에 observation을 append한다. [실제 fixture writer L43](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/test_w_sensor0_provenance.py#L43)는 메모리에 row를 넣고 고정100B와 flush/fsync true를 주장한다. native에 재사용할 수 없다. ReceiptFilesystem.storage는 이 writer(row)가 아니라 최종 snapshot용 콜백 dict다. save_receipt payload 크기와 Journal expected_bytes=100도 별개다. 적법한 실제 writer/단일 저장 ack bridge가 없고, 임의 true ack로 이 edge를 메울 수 없다.
- writer가 실패하면 observation은 Journal.records에 append되지 않을 수 있다. owner private capture에는 남을 수 있지만 save_receipt는 Journal만 읽으므로 raw 부분 관측의 파일 보존까지 보장하지 않는다. pre-owner 경계는 원형 오류를 firstFailure에 먼저 보존하지만 row가 writer에서 거부되면 상세 부분 row는 동일하게 미저장일 수 있다.

## 3. 상태별 Journal/파일 custody와 중단 책임

아래는 소스로 도출한 책임표이며 이번에 재현 시험하지 않았다. 현재 없는 최상위 caller/operator는 구현·승인 필요 대상으로 표시한다.

| 경계/상태 | 최초·후속 오류 보유자 | 파일 가능 상태 / 누가 다음 일을 멈추는가 |
|---|---|---|
| 정상 native 후보 | 같은 Journal의 owner가 필요. 현재 Mock/부품만 존재 | 아직 전체 caller 없음. `ownerReturned`, capture/record 오류, 저장 claim을 합쳐 판단할 caller 필요. complete=false/NOT_ADMITTED를 admission PASS로 바꾸지 않음 |
| root 생성·prepare_caller 오류 | 현재 filesystem 생성/prepare 검증이 Journal 생성 **이전**일 수 있음 | root 없음 또는 생성 후 identity 확인 중 partial/UNKNOWN. 이번 초기 context 실패처럼 Journal이 없을 수 있음. 기존 Journal을 최외곽에서 먼저 보유하고 prepare/root 실패를 받아줄 caller 필요. 안전 root가 없으면 파일 저장 보장도 없음 |
| bind 첫 BLOCKED | bind가 즉시 raise; 내부 call_preowner에는 미진입 | 자동 Journal/파일 없음. 바깥 caller가 명시적으로 받아야 함. 그 예외를 성공으로 삼키면 안 됨 |
| import/ABI/DLL/export/factory 오류 | 미도달 create_owner를 감싼 내부 call_preowner가 원형 error 객체와 Journal을 handoff하는 후보 | row/파일 없음 또는 부분 진단. 지금은 실행 proof0. ownerReturned=false는 DLL 부작용/소유 native 상태가 절대 없다는 증거가 아님 |
| capture의 gate/재시도/시효/phase 검증 오류 | capture L260~264의 예외는 Journal에 자동 추가되지 않고 밖으로 나옴 | 아직 파일 없음. owner 생성 후 예외를 포착하는 최상위 caller가 원형 오류를 보존하고 다음 API를 중단해야 함. attempted는 소모될 수 있으며 재시도 금지 |
| baseline/sample/사후 clock 실패 | adapter가 phase/code/type를 raw failure/secondaryErrors에 넣음. record가 변환 후 Journal로 넘김 | record 또는 writer 이전에는 owner private raw만 있을 수 있음. baseline 실패 시 sample0. raw 오류를 무시하고 API를 재시도하면 안 됨 |
| record ticket/context/writer 실패 | record가 Journal.failure에 요약; preowner 원형 error와 달리 원형 exception 객체를 caller에게 반환하지 않음 | summary의 firstFailure를 해석할 caller 필요. SensorError는 일부 경로 exceptionType=None이고 private 원형/traceback 보존은 별도 확인 필요. summary 반환 자체는 성공 아님 |
| writer short/flush/fsync unknown | Journal이 최초 실패 또는 secondary를 보유 | observation 기록 자체가 빠질 수 있음. Fake ack를 실제 fsync proof로 쓰지 않으며 최종 filesystem 저장 성공으로 과거 허위 ack를 소급 정당화하지 않음 |
| save 직렬화/byte 부족/root 유실 | save_receipt가 기존 firstFailure 뒤 secondary를 추가 | 파일0 또는 root만 존재. root_current가 false/예외면 다음 저장 단계를 중단. 안전 close만 시도하고 parent/root 추측 복구 금지 |
| create-only temp 충돌 | 기존 firstFailure 유지, RECEIPT_CREATE secondary | 기존 temp 불변, 새로운 receipt 없음. 충돌 파일을 인수/삭제/재사용하지 않음 |
| write/flush/fsync/close 실패 | save가 오류 요약 후, 확정 handle close 오류는 secondary | 빈/partial temp 또는 close UNKNOWN. 알려진 handle만 close1회 시도. 실패 시 저장 retry0. 디스크 고장/OOM에서는 기록 필달을 약속하지 않음 |
| publish 충돌/UNKNOWN | save/adapter 메모리 Journal | 기존 final+새 temp 또는 rename 후 상태 기록 전 UNKNOWN. final overwrite 없음. root identity·등록 파일이 불일치하면 cleanup도 STOP/보존 |
| accept 실패 | RECEIPT_ACCEPT secondary는 메모리 Journal | final이 존재해도 미인수. snapshot은 accept **이전** 만들어져 이 오류가 final에 없을 수 있음. storedClaimOnly=false를 받은 caller/operator가 진행 중단·보존해야 함 |
| 저장 후 cleanup/late clock 오류 | 호출자가 Journal에 추가해야 함; 자동 최종 재저장 없음 | 이미 저장된 immutable final에는 후속 오류가 없음. 기존 파일 overwrite/retry로 수정할 수 없음. 별도 인수 경로나 오류를 파일 밖에 보존할 주체를 승인해야 함 |
| KeyboardInterrupt/SystemExit/OOM | 일부 함수가 BaseException을 요약해 반환하므로 caller가 non-success/중단을 결정해야 함 | creator death/지속 OOM/native hang에서는 finally/Journal/파일 자체가 남는다는 보장 없음. hard120초·항상 영수증 불가 |
| 정상/실패 root cleanup | adapter는 자기 파일 identity와 closed object를 확인함 | [cleanup L153](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/w_sensor0_filesystem.py#L153)은 **accepted final까지 삭제하는 테스트 fixture 정리**다. 실제 수신자의 인수 전 자동 호출하면 증거가 사라진다. cleanup 실패/unknown이면 다른 경로를 삭제하지 않고 보존·operator 처분 필요 |

[save_receipt L49](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/w_sensor0_caller.py#L49)의 snapshot은 Journal을 복사한다. 따라서 파일 저장 전 secondary는 포함되지만 write/close/publish/accept/후속 cleanup에서 새로 생긴 secondary는 메모리와 파일이 다를 수 있다. success claim은 저장 시점 snapshot과 local readback의 인수이지 모든 후속 상태의 영속 proof가 아니다.

추가 P2: filesystem create_new L78~81의 검사 오류 뒤 file.close가 다시 실패하면 밖으로 전해지는 예외는 close 오류가 될 수 있다. Python context가 원형을 연결할 수 있어도 공개 Journal은 type/code 요약뿐이라 선행 파일 검사 오류를 명시적으로 기록했다는 보장은 없다. 이번에는 재현/수정하지 않았다. post-owner callable/cleanup 원형 보존이 전부 해결됐다고 주장하지 않는다.

## 4. 활성화 전에 필요한 최소 작업과 승인 순서

**P0 관측 없음. P1은 gate 개방 이전 차단 조건이다.** 부족한 edge를 실제 callable이 이미 존재하는 것처럼 합성하지 않는다.

| 우선순위 | 가장 작은 변경/책임 후보 | 승인과 종료 조건 |
|---|---|---|
| 1 — 다음 코드 작업 **한 개** | **Journal 관측 staging과 최종 save_receipt 실제 저장 ack의 단일 인수 경계를 정렬**. 기존 Journal/writer/caller를 수정하는 좁은 TEST-only 작업으로, fake flush/fsync true·고정100B를 요구하지 않고 부분 관측을 잃지 않게 보유하며 실제 파일 byte/flush/fsync/readback 결과만 인수하도록 설계해야 함. 별도 service/runner/새 Mock 모델 불필요 | 이 검토는 구현 승인이 아님. 다음 별도 승인에서는 기존 mock 계약 유지 범위·변경 함수와 pending observation/firstFailure 보존을 정하고 native 두 gate를 닫은 채 직접 영향 pure 검증만 허용하는 것이 최소 범위. 최종 저장 후 secondary를 어디서 인수하는지 결정 없이 native 실행 금지 |
| 2 | 기존 caller 파일의 단일 호출 함수를 준비: 외곽 Journal 보유 → context/root admission → bind handoff를 **한 번** 소비 → owner.capture1/record1 → 저장/인수1 → 명시 결과와 cleanup 처분. prepare/root/bind/capture 예외를 첫 오류로 요약하고 원형은 private 인수 | bind 후보는 내부 call_preowner와 handoff dict 반환이므로 이를 바깥 call_preowner의 create_owner로 그대로 넣으면 이중 boundary/owner 타입 불일치가 된다. 이 구조를 한 번의 handoff로 정리하는 정확한 최소 diff 검토가 필요. default BLOCKED와 source allowlist 유지, fake callback으로 native owner를 대체하지 않음 |
| 3 | 별도 명시 승인으로만 native bind/mint 활성화 diff 검토 및 고정 source/정확 runtime·ABI/DLL export·principal/parent/outer Job·operator·receipt root/수신자 확인 | 두 raise 삭제 자체는 실행 승인/안전 proof가 아님. 기본 미승인 상태에서 args/env/import로 우회 금지. source/owner/runtime 불명·시효/byte 부족이면 NO-GO. actual self-only 측정1회는 구현 검토와도 별도 승인 |

이 세 항목을 한 번에 구현하라는 권고가 아니다. 먼저 1번의 ack/staging 의미를 닫지 못하면 caller를 더 연결하거나 native gate를 열지 않는다. 운영 receiver와 root custody가 미정이면 파일 readback을 외부 인수로 포장하지 않고 STOP한다. G2의 S5/독립 Git executor는 별개이며 W-SENSOR self-only의 source proof로 우회하거나 역으로 G2 미검증 코드를 신뢰 근거로 재사용하지 않는다.

## 5. 기존 budget의 적용 위치와 진입 NO-GO

- process: 미래 **자기 Python interpreter1**, child/helper/Job/Git/network0. Python import/DLL loader/CPU/commit/handles/temp/file 비용도 관리 비용이다. workload Job active1/512MiB/CPU1이 이 self process에 집행된 것이 아니다. 관리 PJ-256/768MiB는 미채택이다.
- attempt: Journal._preowner_attempted, owner._attempted/_redeemed, caller.receiptAttempted는 서로 다른 객체의 1회 제약이다. 전체 invocation1/API최대10은 하나의 명시 caller가 모두 묶어야 한다. 새로운 owner/Journal로 재시도하는 허가가 아니다.
- time: [변환 L123~126](https://github.com/taejeongH/render-grid/blob/d41bd7426e64b50899be6b19628276de28b487f6/scripts/controller_os_observation.py#L123)의 100초/cleanup120초 검사는 **sample 수집 후** elapsed 판정이다. 현재 binder/factory/파일 저장의 각 작업 이전에 공통 deadline을 강제하는 단일 caller가 없다. future caller는 같은 시작점의 remaining normal/cleanup을 매 phase에 확인해야 하며 native/filesystem call이 반환하지 않는 경우 hard deadline을 보장할 수 없다. 적용 시 handshake5초를 지키되 센서 단독에 없는 handshake를 새로 만들지 않는다.
- freshness: supplied now_unix_ms를 prepare/capture/record에서 검사한다. save_receipt는 시효와 monotonic budget을 다시 관측하지 않는다. 만료된 관측은 진행 중단하고 diagnostic만 보존할 수 있음을 caller가 분리해야 한다. 오래된 context를 새 시각/epoch로 바꿔 PASS 처리하지 않는다.
- bytes: save는 local reservedBytes≤16MiB 및 JSON staged+final 2x만 대조한다. adapter의 cumulative write/read≤16MiB는 각 센서일 뿐 전체 raw/log/staged/final/global logical ledger, explicit source/metadata read·EOF probe, serializer RAM peak와 다르다. 전체 예약 담당자/잔액 인수는 미연결이며 새 예산을 발급한 것으로 볼 수 없다.
- 결과: threadCount unsupported/complete=false/NOT_ADMITTED, nativeExecutionProven/apiExecutionVerified/sourceAttested/runtimeImageAttested=false는 유지한다. OS에서 보고받는 값과 source/DLL 서명 attestation, OS-enforced cap/true lifetime peak/전원장애 durability는 서로 다른 증거다.

## 6. 이번 정적 원장과 과거 증거

이번 code/runner/fixture/config 변경0, suite/AST/synthetic/실제 파일 I/O/임시 root cleanup/WinAPI/DLL/native/센서/G1/G2/collector 실행0. tests=NOT_RUN. 일반 Git 상태·hash 조회와 이 문서/정적 원장 새 파일 기록만 수행한다.

과거 filesystem17 PASS는 source `55155d889c3602dc79226f378ba85ca110972552`, root UUID `31e7a8cc1d7a40f58d50d6e6e31a1353`에서 수행한 독립 근거다. raw SHA `9e725f2d5c1fec0e806e9e7975e4028dfc57add49087e3952e1bcc43a2eb6062`, evidence SHA `eae8bff69a035c91e609165cf79d8aaeca133a3f167007394f3ed8a541be7e5d`가 일치했다. 이를 이번 source 실행 PASS로 승계하지 않는다.

이전 UUID4bb5254e7f904a578325a5541772cefb의 ERROR1/NOT_RUN16 FAIL raw `4099bb0b6ac83e82e532576595480ace7a87eb7dfa0f19e44344fee8f56c710d`/evidence `bcc37413e7288d7c2f1fa782b4be9d7e83752dade50eccbedf8213f179436a0c`도 불변이다. old root가 현재 view에 미확인이라는 과거 사실을 cleanup 완료로 해석하지 않으며 이번에는 어떤 temp root도 조사/정리하지 않았다.

sensor native/G2 owner·entrypoint·native adapter/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합, A full SHA/B 비권고. 운영 위협 모델/한도/정책 채택 없음. 사용자 리뷰 전에 구현/실측/ready/merge/close/후속 자동 진행 없음.