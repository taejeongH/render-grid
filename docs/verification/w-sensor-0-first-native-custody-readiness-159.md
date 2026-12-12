# W-SENSOR-0 최초 Native 1회 전 caller/root/receipt 책임 검토

검토 source/기준 PR HEAD: `9a1668499f85cb00f94aac16faf8a432391c36ad`. base/main: `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.

**판정: 첫 실제 Native 호출 NO-GO.** 현재 Native 전체 진입점은 없으며, 절대적인 120초 종료·회수·영수증 기록을 요구하면 process1/child0/Job0 경로로 충족한다는 근거가 없다. 문서만 추가한다. 기존 코드/테스트/설정/정책과 증거는 변경하지 않는다. 아래의 책임 배치는 실행 전 확보해야 하는 제안이며 담당자·수신자가 이미 존재한다는 선언이 아니다.

## 1. 지금 있는 연결과 없는 연결

링크는 모두 검토 source에 고정했다. 함수 본문과 호출 검색을 읽었으며 Python import, AST/suite, API, fixture는 실행하지 않았다.

| 소스 | 실제 연결/반환 | 끊긴 경계와 판단 |
|---|---|---|
| [prepare_caller L7](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/w_sensor0_caller.py#L7) | context/공통 clock/static ABI/root token/예약값을 검사한 **뒤** ObservationJournal을 생성한다. writer=None staging을 지원한다. | root 생성 또는 prepare 검증 실패 때 Journal이 없을 수 있다. 이를 받는 실제 최외곽 호출자/실패 수신자는 없다. opaque token은 ACL·lease 증거가 아니다. |
| [prepare_w_sensor0 L33](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L33), [call_preowner L44](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L44) | 같은 Journal/context를 인계한다. factory 오류의 phase/code/type와 private 원형 error를 handoff dict로 돌려준다. Journal._preowner_attempted는 객체 단위1회다. | binder 반환은 owner가 아니다. binder 후보 내부가 call_preowner를 한 번 호출하므로 외부에서 다시 factory로 감싸면 이중 호출/잘못된 반환 타입이 된다. 새 Journal로 재시도할 허가도 아니다. |
| [bind_windows L82/85](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L82) | 첫 실행문 unconditional SensorError('WINDOWS_SENSOR_BIND_BLOCKED'). | L88의 factory 및 L165의 내부 call_preowner는 **미도달**이다. 현재 gate 예외는 내부 Journal에 자동 기록되지 않는다. 실제 Native caller가 호출한 근거는 없다. |
| [binder 후보 L93](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L93) | 미실행 ctypes→x64 layout(80B/private offset72)→System32 검색 요청 WinDLL→5 export/signature→table→owner factory 후보가 있다. | ABI/runtime/loaded DLL·export/source principal 미검증. 경계 통과 전 failure는 내부 call_preowner가 받는 설계지만 실제 동작 증거는 아니다. DLL 로드 자체 비용/부작용과 constructor 실패도 caller 책임이다. |
| [_from_native L229/232](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L229) | 첫 실행문도 unconditional BLOCKED. 미도달 후보는 같은 Journal/writer를 받고 OS_REPORTED_UNATTESTED owner를 만든다. | 두 raise 삭제만으로 안전 승인/통합 완료가 아니다. 후보의 _binder_call_observed 표시는 attestation이 아니며 실제 binder 반환 후에만 설정하는 설계다. |
| [consume_handoff L115/185](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/w_sensor0_caller.py#L115) | 주입된 handoff만 소비한다. 같은 J0/context, one-shot, MOCK_ONLY+FAKE_BINDING만 허용한다. J0 교체를 콜백 전후에 검사한다. | Native owner는 명시 거부한다. 호출 검색상 사용자는 기존 순수 테스트뿐이다. Native handoff→capture→최종 운영 결과를 잇는 외곽 진입점은 **없다**. canProceed=false/stop=true는 정상 Mock에서도 불변이다. |
| [capture L260](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L260), [record L278](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_self_windows.py#L278) | capture1회→baseline3→성공 시 sample7→ticket/view. record1회→context/partial 변환→동일 Journal→summary. | API/clock 오류가 raw에 남는 것과 원형 예외·영속 receipt 보존은 별개다. record는 일부 예외를 요약하므로 summary 반환만으로 성공 판정하지 않는다. |
| [record_partial L266/299](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/controller_os_observation.py#L266) | 검증된 row를 records에 먼저 staging한다. writer=None이면 writeClaim=None, callable writer 실패에도 유효 row를 유지한다. | staging은 메모리다. fake 고정100B/flush/fsync ack를 실측 증거로 재사용하면 안 된다. 무효 row는 staging 전 거부된다. |
| [save_receipt L22/59](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/w_sensor0_caller.py#L22) | entry J0 snapshot→UTF-8→2×size 지역 예약→create/write/flush/fsync/close/publish/accept 각각 한 번. 교체 시 claim=false, 확정 handle만 close한다. | snapshot 뒤 write/accept/late clock/cleanup 오류는 파일에 자동 반영되지 않는다. 반환 receipt와 최신 J0 firstFailure/secondary를 함께 받는 주체가 필요하다. |
| [ReceiptFilesystem L26/62/127](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/w_sensor0_filesystem.py#L26) | TEMP 직하 새 UUID root 생성, root/ancestor/file identity 검사, exclusive xb, Windows 한정 rename, 실제 bytes/run/source readback acceptance가 있다. | TEST-only 임시 root adapter다. 운영 parent lease/ACL/hostile same-SID 차단·독립 수신자 구현은 아니다. [cleanup L153](https://github.com/taejeongH/render-grid/blob/9a1668499f85cb00f94aac16faf8a432391c36ad/scripts/w_sensor0_filesystem.py#L153)은 accepted final도 unlink한다. 실측 후 무조건 호출하면 증거가 사라진다. |

현재 경로는 `prepare_caller → 주입 Mock handoff → consume_handoff → Fake capture/record → Journal staging → save_receipt → 주입 storage`다. 별도 filesystem 테스트만 ReceiptFilesystem을 사용했다. `실제 호출자 → bind → Native handoff → consumer → 보존/수신`은 미연결이다. 일반 제품 Spring/Worker/Blender 실행 경로와 연결됐다는 근거도 없다.

센서 후보의 GetCurrentProcess는 자기 pseudo handle을 빌리는 경계다. OpenProcess/타 PID/CloseHandle/Terminate 경로를 추가하지 않는다. DLL과 함수·ctypes backing의 closure 참조와 파일 adapter의 실제 file handle 정리는 다른 책임이다. self PID/creation before-after 비교도 관측 구간의 자기 일치 검사이며 외부 principal/parent 신뢰 증거가 아니다.

## 2. 첫 Native 호출 이전 필수 blocker와 미룰 수 있는 항목

현재 도달 가능한 경로가 차단돼 있으므로 새 P0 런타임 사고를 확인했다는 뜻은 아니다. 다음 P1은 첫 실행 admission 조건이며, 아래 수신자/owner는 **미지정**이다.

| 경계/등급 | 첫1회 전 반드시 확보할 artifact·책임·중단 기준 | 이후로 미룰 수 있는 범위/미룰 수 없는 조건 |
|---|---|---|
| 실행 주체 P1 | 한 명의 실행 승인 owner가 source/run/runtime/clock/시작·취소·중단·결과 인수를 맡아야 한다. 최외곽 caller가 준비 이전 오류, gate/owner 전후 실패를 한 번만 인수하는 호출 계약과 정확한 변경 diff가 필요하다. binder 내부 handoff를 한 번만 소비하며 새 owner/Journal 재시도로 우회하지 않는다. | 범용 launcher/service/CLI는 불필요하다. 실제 Native consumer 연결은 별도 코드 승인 필요. 현재 Mock guard를 조용히 완화할 수 없다. |
| **hard120초/회수 P1** | source의 budget L141/209/217/241/250은 호출 사이 cooperative 검사다. 미반환 DLL/API/fsync, creator crash, 지속 OOM에서 스스로 중단·영수증 기록을 보장하지 못한다. **절대 hard120초가 필수면 현재 조건 NO-GO**. 한정 보장으로 위험을 수용할지 사용자의 명시 결정 없이는 실행 불가다. | 기존 operator 수동 관찰도 hard deadline 증거가 아니다. 외부 watchdog/Job/launcher는 child0/Job0/추가 actor 금지와 충돌하거나 별도 자원·custody 승인이 필요하다. 새 actor를 만들었다고 무조건 hung OS/OOM 회수 보장이 생기지도 않는다. 이 요구를 단순 후속 개선으로 미룰 수 없다. |
| root 소유·경로 P1 | 실행 owner가 새 root의 정확한 parent/UUID/identity/보존 위치·수신자를 지정하고 운영/기존 증거 root 사용을 거부해야 한다. adapter의 lstat/ancestor/fstat 비교는 순간 관측일 뿐 열린 directory handle lease/ACL 배타성·동일 SID writer 배제는 아니다. 허용된 위협 모델과 race 잔여 위험을 결정해야 한다. UNKNOWN 생성/교체/충돌이면 저장·cleanup 중단, 추측 삭제 금지. | 제품 수준 S5의 전체 lease/독립 Git executor 구현을 센서 단독의 무조건 선행 인프라로 강제하지 않는다. 다만 hostile same-SID 배제가 필수면 현 TEMP adapter로 대체할 수 없고 별도 격리/권한 경계 없이는 NO-GO다. |
| receipt 수신·보존 P1 | 실행 owner와 결과 receiver가 누구인지, 어느 시점에 정확한 bytes/SHA/run/source/오류·종료 상태를 인수하는지 지정해야 한다. fsync 호출·readback은 제한된 local 관측이다. accepted final을 실제 수신 확인 전 cleanup하지 않는 보존 계약이 필수다. save 후 secondary/late error도 파일과 별도로 receiver가 인수해야 한다. | 원격 receiver/service는 자동 필수는 아니다. 명시적으로 승인된 기존 operator의 독립 인수가 대안일 수 있으나 현재 구현/접속 근거는 없다. 무조건 전원장애 후 durability/creator 사망 시 receipt 필달을 요구하면 현 구조로 보장 불가다. |
| 전체 byte/메모리 P1 | 하나의 실행 소유자가 root+partial+final+raw+report+evidence+복사본의 동시 보유를 예약/계수해야 한다. caller 2×JSON 검사(L72)와 adapter 누적 write/read 각각16MiB(L87/132)는 global logical16MiB/explicit-read16MiB ledger가 아니다. 기존 잔여 한도와 실패/UNKNOWN 예약 보존, 쓰기 전 부족 시 STOP 증거가 필요하다. | 원격 quota 서비스는 불필요하다. 단일 run의 보수적 수동 manifest/고정 상한도 검토 후보지만 아직 승인·집행되지 않았다. Python/JSON 복사·import/DLL RAM은 파일 바이트와 별도이며 512MiB 안에 포함됐다고 할 수 없다. 디스크 여유는 quota/예약 증거가 아니다. |
| source/runtime/DLL/신원 P1 | admission owner가 clean source HEAD와 byte manifest, 정확 Python3.12.1 image hash/Windows11 x64 build/ABI 및 허용 export5개, principal/parent/outer Job과 시작 주체를 확인할 근거·시점을 정해야 한다. 현재 입력 sourceCommit/expected_context/hash와 static layout은 주장·일치 검사이지 독립 attestation이 아니다. 변경/기한 만료/신원 불명 시 NO-GO. | 적대적 interpreter/loaded DLL 전체 attestation을 범용 시스템으로 새로 만들 필요는 없다. 검증 불가 부분을 공개한 한정 실행 위협 모델에 대한 별도 선택이 필요하다. parent/Job 확인용 미승인 probe/API를 숨겨 추가할 수 없다. |
| 호출·시간·자원 P1 | baseline3/sample7의 명시 센서 API count, attempt1/retry0, self Python1/child0/Job0/Git0/network0를 단일 run artifact에 결합해야 한다. 공통 started/clock과 source freshness 기준을 미리 고정한다. binder와 개별 file callback 내부에는 hard 시간 집행이 없다. sample 중 시효 만료는 record에서 뒤늦게 거부될 수 있다. | API≤10은 5 export의 명시 센서 호출 상한이며 DLL loader/stdlib의 내부 OS 호출까지 총10이라고 주장할 수 없다. 선행 identity/parent probe가 이 수치 밖이라면 명시 승인/계수 없이는 추가 불가다. |

정책 사실: workload Job active1/commit512MiB/affinity1과 과거 G1의 controllerOutsideThisJob은 그 Job에 한정된다. **Job0인 이번 self Python에 해당 OS cap이 걸려 있다는 증거가 아니다.** 관리 PJ-256/768MiB, RAM1.5GiB/disk64MiB는 미채택이다. normal100+cleanup20 cooperative, handshake5(실제 해당 handshake가 있을 때만), freshness30, global logical/read16MiB는 유지하며 새 epoch/예산을 발급하지 않는다. G1 empty PASS나 pure33은 이 관리 프로세스 자원 집행 증거가 아니다.

## 3. 실패별 firstFailure/partial/수신 및 멈춤

아래 FAIL/UNKNOWN/PARTIAL은 operator의 해석 지침이며 새 코드 enum이나 성공 admission이 아니다. 모든 관측은 complete=false/NOT_ADMITTED, threadCount unsupported, nativeExecutionProven/apiExecutionVerified/sourceAttested/runtimeImageAttested=false를 유지한다.

| 상황 | 현재 보유자/존재 가능한 증거 | 필수 STOP와 결과 인수 책임 |
|---|---|---|
| root 생성/prepare 이전 실패 | Journal 없음 가능. root 없거나 생성 후 검증 실패로 UNKNOWN | 최외곽 실행 owner가 private 원형·run/source/phase를 받아 FAIL 또는 UNKNOWN. 안전 root가 없으면 파일 필달을 주장하지 않고 receiver에 미기록 상태를 알린다. 재사용/추측 정리 금지. |
| bind gate | 내부 call_preowner 전 즉시 예외. 자동 Journal/파일 없음 | 현재는 실행 자체 금지. 향후 caller가 BLOCKED를 성공/정상 baseline으로 해석하지 않는다. |
| import/ABI/DLL/export/factory 실패 | 후보 내부 call_preowner가 같은 J0에 최초 phase/code/type와 부분 관측, private error를 인계하는 설계 | ownerReturned=false/error이면 capture0. diagnostic save가 가능해도 센서 성공 아님. DLL 부작용/UNKNOWN을 되돌렸다고 말하지 않는다. |
| capture 검증/clock/API 실패 | 원형 예외가 밖으로 나오거나 owner raw의 failure/secondary에 남음. baseline 실패면 sample 없음 | 이후 API/재시도 금지. 안전하게 한 번의 record가 가능한 경우만 raw 부분 staging. 이미 기록된 firstFailure를 보존하고 후속 오류는 secondary. |
| invalid row/ticket/context/Journal 교체 | 원본 J0가 오류를 보관. 유효 row만 staging, J1 무변경이 pure33으로 제한 검증됨 | owner/receipt 재진입 금지. 저장 root/clock/J0가 불명확하면 save도 하지 않는다. ABA/동시 변경 배제 증거는 없다. |
| write/flush/fsync/close 실패 | J0 firstFailure/secondary, partial 파일 또는 알려진 handle. 저장 snapshot은 이전 상태 | 확정 자기 handle close 최대1회. 파일/handle UNKNOWN은 보존. receiver는 storedClaimOnly=false와 최신 Journal을 함께 받아 FAIL/PARTIAL로 분류한다. fake ack는 영속 proof가 아니다. |
| create/publish 충돌·UNKNOWN | 기존 final 또는 새 partial/rename 후 불확실 상태 가능. adapter 등록과 실제 path가 다를 수 있음 | overwrite/fallback/retry0. 원본 보호, 잘못된 identity면 cleanup도 중단. unknown path/PID를 추측 제어하지 않는다. |
| accept 거절/저장 후 late clock·cleanup 오류 | final은 존재해도 미인수일 수 있다. snapshot 뒤 오류는 메모리 J0에만 있음 | 최신 결과+기록 파일의 시간 차이를 receiver가 인수해야 한다. 기존 final 덮어쓰기/자동 재저장으로 숨기지 않는다. 인수 확인 전 final 삭제 금지. |
| hung call/OOM/crash/receipt 누락 | 최신 Journal/파일/종료 상태 모두 UNKNOWN 가능 | 한 프로세스 내부만으로 항상 보고할 주체는 없다. 별도 승인된 운영 처분 없이 성공 추정 금지. 절대120초·항상 cleanup/receipt를 약속하지 않는다. |

추가 기존 한계: ReceiptFilesystem.create_new L78~80에서 검사 실패 뒤 close도 실패하면 선행 오류의 명시 phase 보존이 약할 수 있다. 이번에 재현/수정하지 않았다. 오류 원형/cleanup 우선순위를 운영상 완전 보존한다고 주장하지 않으며 한정 실행 승인 시 이 잔여 경계도 공개해야 한다.

## 4. 책임 배치 대안과 다음 가장 작은 작업

| 대안 | 이번 목적에 대한 판단 |
|---|---|
| 기존 trusted controller/기존 operator를 기점으로 self-only 호출과 로컬 final 인수 | 추가 service 없이 가장 작다. 다만 controller의 신뢰·principal/parent, root 보존, receiver의 실제 인수 방식, global 예약, cooperative hang/OOM 잔여 위험을 명시 승인해야 한다. 현재 A는 검토 후보이며 이 문서로 채택되지 않는다. |
| 독립 receiver/관리 주체가 강제 제한과 결과 보존 | controller 사망 시 독립 기록/관찰에 도움이 될 수 있으나 현재 존재·접속·예산·수명 근거가 없다. process/Job0 조건과 충돌 여부, 자체 UNKNOWN/회수 신뢰를 별도 검토·승인해야 한다. 이번에 추가하지 않는다. |
| 현재 Mock/pure 경로 유지 | 지금 허용된 유일한 검증 경로다. Native 안전성/실측 준비 완료를 의미하지 않는다. 추가 반복 Mock suite로 hard 회수/attestation을 닫을 수 없다. |

우선 필요한 결정은 **절대 hard120초/receipt 필달이 필수인지, 아니면 공개된 잔여 위험 아래 cooperative self-only 한정 검증을 별도로 승인할지**다. 전자가 필수면 현재1process/0Job 구조는 NO-GO이며 임의 watchdog/launcher 개발로 넘어가지 않는다. 후자를 사용자 대신 선택하지 않는다.

그 결정과 root/receiver/budget 담당자를 확보한 뒤의 **최소 미구현 코드 작업 한 개**는 기존 caller 파일의 최외곽 W-SENSOR-0 호출 경계를 좁게 준비하는 것이다. 준비 전 오류부터 한 Journal/한 handoff/한 staging/한 save의 결과를 인수하고, final 자동 cleanup을 금지하며 저장 후 secondary와 파일 snapshot 차이를 수신자에게 전달하도록 하는 별도 TEST-only 변경 승인이다. 이때에도 두 Native gate와 Mock-only guard는 닫아 둔다. Native owner 수용 변경과 실제 DLL/API 실행은 이 작업과 분리해 정확한 source diff·실행 artifact를 승인받아야 한다. 이번에 구현·테스트하거나 이 작업을 자동 착수하지 않는다.

첫 실제 실행 승인에는 fixed source/runtime/ABI/export allowlist, 시작·종료/취소 owner와 receiver, root identity/보존, run 전체 예약·읽기 manifest, 공통 clock/시효, attempt1/retry0, 실패 시 보존/보고 방법, 포기할 수 없는 조건의 NO-GO 판정이 모두 필요하다. 이 조건 중 안전하게 확인할 수 없는 항목은 unchecked PASS로 넘기지 않는다. G2 S5/독립 Git preflight는 별개 미해결이며 센서 local readback으로 대체하거나 센서 실행을 G2 승인으로 전이하지 않는다.

## 5. 검토 기록과 보존

- 이번 source/제품/runner/test/config 변경0. suite/AST/Python import/synthetic/native/API/DLL/OS 실험/실제 receipt filesystem fixture/임시 root 조사·cleanup0, tests=NOT_RUN. 기존 Git 조회와 소스/기록 해시 읽기 및 이 신규 문서 기록만 수행했다.
- 동일 native thread의 이전 요청 completed와 이번 요청 running을 구분했다. 중복 활성 agent 없음, 시작 checkout clean/remote HEAD 일치. usageLimitExceeded 실패/후속 recovery 이력과 기존 정적 보고서는 소급 수정하지 않았다.
- 이전 pure33은 source `5fb0bf4d1c30632a34355aa6058a48a4007bc3b9`, runId `0ee955adb1d84042b987cdbfdd076f35`, suite1/retry0의 **과거** PASS_SYNTHETIC_ONLY다. raw SHA `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f`, evidence SHA `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed` 일치. 이번 검증 PASS로 재분류하지 않는다.
- 이전 FAIL run `281dd66ceb914098bf02c73c437cc843`의 raw SHA `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d`, evidence SHA `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 불변. PASS4/FAIL1/NOT_RUN28 그대로다.
- 기존 보존 map의 원장39/보고서20/보호도구11, 최근 raw/evidence10, 현재 도구7의 byte SHA 일치 및 이전 single-flow 정적 보고서 SHA `15e458a2ed19dcd8ae26b344df786735ed979abde3432a361a6c78f0f09f3ee5`를 확인했다. 이전 보고서의 오래된 미연결/staging 설명은 그 source의 사실로 보존하고 현재 개선과 혼합하지 않는다.
- Sensor/G2 owner·entrypoint·native adapter/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합 유지. 신규 정책 채택/ready/merge/issue close/자동 후속 진행0. **Native 첫1회 실행 승인은 아직 없다.**
