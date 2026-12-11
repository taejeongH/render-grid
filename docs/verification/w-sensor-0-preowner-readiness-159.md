# W-SENSOR-0 pre-owner 실패 책임과 실제 진입 판정 (#205)

검토 source `00a5ce2541266a7ba306736d265c67ab5fe89022`, main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. 원격/base/소유 checkout clean과 현재 turn 외 agent 부재를 대조했다. **결론은 코드 변경0, 실행 준비 미완료/NO-GO**다. 새 Mock·상태·실행기를 만들지 않는다. 이전12/12는 별도 source/실행의 과거 결과이며 이번 source의 테스트 PASS가 아니다.

## 1. 정확한 단일 진입점과 두 차단문의 관계

향후 W-SENSOR-0용 native 라이브러리 진입점 후보는 [bind_windows](https://github.com/taejeongH/render-grid/blob/00a5ce2541266a7ba306736d265c67ab5fe89022/scripts/controller_self_windows.py#L43) 하나다. 인자는 context/expected_context(run/source/image SHA·clockId/epoch·source 시효), 동일 clock/budget_clock, writer, now_unix_ms다. CLI나 승인된 실행 caller는 아직 없다. [factory](https://github.com/taejeongH/render-grid/blob/00a5ce2541266a7ba306736d265c67ab5fe89022/scripts/controller_self_windows.py#L177)를 직접 호출하는 것은 승인 진입점이 아니다.

현재 첫 실행문은 binder46행과 factory180행 모두 무조건 `raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')`다. import 시 binding이 없으며 API lookup/WinDLL·owner 생성 후보는 미도달이다. **첫 guard만 열면 DLL/export 작업 뒤 두 번째 guard에서 실패할 수 있다.** 두 guard를 따로 시험 삼아 해제하거나 두 줄 삭제를 안전 승인으로 취급해서는 안 된다.

미도달 후보의 순서는 caller admission → prepare/static ABI → ctypes/구조체/runtime ABI → DLL →5export signature → callback table → native owner factory → binder-call 관측 표시 → owner 반환 → 명시 baseline3 → sample7 → opaque ticket 소비 → record_partial이다. 어떤 단계도 이번에 실행하지 않았다. owner 이후 기존 수집/기록과 pre-owner 실패는 별개 책임이다.

## 2. pre-owner 실패: 확정 정보와 전달·저장 공백

아래 행은 guard가 별도 승인으로 바뀐 미래 후보를 **source-only**로 추적한 것이다. 현 상태의 실제 함수 호출은 첫 guard에서만 끝난다.

| 경계/근거 line | 실패하면 호출자가 받을 수 있는 확정 정보 | 현재 없는 것 / 책임 |
|---|---|---|
| 첫 guard46 | 호출됐다면 SensorError와 차단 code. native body는 시작 안 함 | 이 호출을 실제 수행하지 않았다. receipt를 자동 생성하는 caller 없음 |
| prepare47–49 | context/clock/시효/정적 ABI 또는 writer 검증 예외가 원형으로 전파됨 | binder-level firstFailure/phase record 없음. 아직 owner/journal 없음 |
| ctypes import50 / ABI54–61 | import/구조체 생성 예외 또는 ABI SensorError가 원형으로 전파됨 | 반환된 owner 없음. private traceback의 source line 말고 공개 phase handoff 없음 |
| WinDLL63 | 로더 예외가 전파될 수 있음. 성공 반환을 기록하기 전 중단은 불명 | loaded image/부분 loader 효과·DLL 참조 회수/receipt 보증 없음. 추정 unload/CloseHandle을 추가하지 않음 |
| export lookup/signature68–74 | export 또는 signature 지정 실패의 원형 예외 | 일부 함수가 묶였을 수 있으나 phase/부분 table/최초 오류를 receipt로 건네는 경계 없음 |
| callback table106 / factory110 | allocation/context/table/writer 오류 또는 두 번째 guard가 전파됨 | DLL/export는 앞서 수행됐을 수 있음. owner 참조는 아직 호출자에게 없음 |
| owner 반환111–114 직전 | 정상 반환했다면 내부 binder 관측 표시가 설정된 owner를 전달 | factory 반환 직후 표시/최종 return 전 Python 중단·OOM은 caller custody/receipt 불명 |
| capture206 이후 | 기존 raw API/clock 오류와 baseline/window를 기록할 수 있는 코드가 있음 | 실제 Windows 증거는 없음. capture 사전 guard/예외가 caller에 전파되는 경우 caller 처분 필요 |
| record224 이후 | 기존 journal이 firstFailure/secondary·short/flush/fsync fake ack를 처리 | fake ack는 실제 저장/영속 proof가 아니며 pre-owner 실패를 소급 포획하지 못함 |

binder 후보에는 이 구간 전체의 try/except/finally·phase handoff·partial receipt 작성이 없다. [ObservationJournal 생성](https://github.com/taejeongH/render-grid/blob/00a5ce2541266a7ba306736d265c67ab5fe89022/scripts/controller_self_windows.py#L189)은 factory 안에서 일어나므로 owner 이전 실패를 journal에 전달할 주체가 없다. 원형 예외가 전파된다는 사실과 최초 원인이 영속 보존된다는 보장은 다르다.

**현재 pre-owner 실패는 영속화되지 않는다.** 이 한계는 새 순수 dictionary/fake writer 테스트로 닫을 수 없다. 실제 writer/root/byte 예약/receipt 인수자를 만드는 승인은 없고 이 작업에서 spooler·새 actor를 만들 수 없다. 그러므로 예외 attach 속성이나 또 다른 Mock handoff를 추가하지 않고 코드0으로 멈춘다. 현재 두 guard를 유지하는 데는 코드 변경이 필요 없다.

binder 전/반환 전 partial receipt는 향후 **기존 실행 호출 주체**가 맡아야 한다는 최소 책임안만 제시한다. 누가 그 주체인지·어디에 저장하고 언제 실패로 끝낼지는 미확정이다. 새 operator/reviewer/service가 이미 있다고 가정하지 않는다. 그 주체가 binder 호출 전에 가용한 기록 경계를 준비하고, phase·원형 cause·secondary/cleanup·source/run·알려진/불명 정보를 인수하도록 별도 승인·구현해야 한다. 실제 disk/fsync/rename이나 callback 자동 실행은 이번에 추가하지 않았다.

UNKNOWN PID/handle을 재조회·terminate하거나 native 반환을 성공으로 추정하지 않는다. 이 후보는 자기 pseudo handle을 받기 전의 binding 단계에서 real process handle을 생성하지 않는다. loaded DLL/module 참조와 process handle은 다르며 강제 정리 권한을 추측하지 않는다. native hang/creator death/persistent OOM에서는120초 hard-stop과 반드시 남기는 원장을 보장할 수 없다.

## 3. 첫 self-only 1회 후보의 예산·STOP·담당 증거

W-SENSOR-0은 **새 Python interpreter1개가 자기 read-only metric을 관측**하는 시험 후보다. 자기 process 자체와 기존 호출 주체의 CPU/commit/RSS/handle·import/DLL·파일/시작·저장·종료 비용을 누락하지 않는다. helper/child/Job/G2/Git collector/network0, baseline3+window7의 직접 self API 최대10, attempt1/retry0다. DLL/clock/writer 내부 작업까지10회라는 뜻은 아니다. threadCount unsupported·complete=false/NOT_ADMITTED이며 관리 cap·Job membership·Controller 신뢰·OS attestation 증거가 아니다.

실측 전 승인 artifact는 다음 네 묶음으로 충분히 좁힌다.

1. **실행 주체/receipt custody:** 기존 호출 주체의 이름·principal/권한·parent/outer Job 알려진 조건, own root/source/run identity, pre-owner 및 post-owner partial receipt 저장/인수·실패 종료 책임. 수집 도구나 인수자가 없으면 NO-GO다.
2. **target/source:** 정확한 Windows11 build·x64/Python3.12.1 image SHA, source/tool byte hash, actual ABI/loaded DLL의 확인 수단과 범위. sample에서 자기 PID/start를 관측하는 것과 사전에 trusted runtime을 승인하는 것을 분리한다. 없는 검사 도구를 몰래 실행하지 않는다.
3. **시간/byte:** interpreter 시작을 포함한 공통100초normal+20초cleanup cooperative, 필요 handshake5초, source freshness30초와 저장/handoff 예약. global logical file16MiB·explicit read16MiB의 소유 잔고/예약·원본/raw/tmp/final 합산과 writer 제한. 실제 sensor 비용/관리 threshold 미정이면 임의 숫자를 채우지 않는다.
4. **한정 위험 처분:** native 미반환/creator death/OOM·partial 저장 불가·receipt 없음의 인수와 성공 불가 판정. 이것을 사용자가 별도로 수용·지정하기 전 실행하지 않는다.

ABI/source/runtime/DLL/identity mismatch, 예상 밖 process/child/network/import 효과, API FALSE/partial/UNKNOWN, 공통 clock·예산·시효 부족, borrowed/owned 혼동, writer byte/run/source/flush/fsync 불일치는 STOP다. 첫 원인을 유지하고 후속 오류만 secondary로 기록한다. unknown은 재시도하지 않고 외부 PID·파일을 추측 정리하지 않는다. 원장이 없거나 partial이면 성공을 주장하지 않는다.

workload Job active1/512MiB/CPU1은 기존 제한이지만 Job 없는 W-SENSOR의 관리 hard cap이 아니다. PJ-256/256MiB/총768MiB·RAM1.5GiB/disk64MiB·M1/M2/M3·Git6×5초는 미채택이다. 수치를 새 정책으로 채우지 않았다. G2용 S5/독립 PS/Git source preflight는 별도 gate다. self-only 시험의 제한 source/root 인수 조건을 따로 승인할 수는 있지만 G2 전체 인프라 완성을 자동 선행조건으로 추가하지 않으며, 반대로 G2의 기존 precondition을 우회하지 않는다.

## 4. 종료 판정과 다음 최소 승인

현재 blocker는 **pre-owner receipt 인수/영속 경계 없음**, **target/관리 비용·예산/위험 처분 artifact 없음**, **두 native guard의 별도 실행 승인 없음**이다. 함수 연결은 있으나 실제 실행 준비 완료라고 보고할 수 없다.

다음 단일 승인 후보는 **기존 호출 주체·own root·예산/receipt 인수 책임을 먼저 지정한 뒤, binder 호출 전 가용한 실패 기록 경계와 phase handoff만 최소 준비하는 작업**이다. native gate는 그대로 두고 실제 저장/실측은 별도 승인으로 남겨야 한다. 이 인수 주체를 추가 actor 없이 정할 수 없다면 #205를 Draft/BLOCKED로 정지·별도 과제로 분리한다. 예외 상태/Mock을 반복 추가해 #159/C1/D2 일정을 늘리는 선택은 권고하지 않는다.

## 5. 정적 원장과 실행0

최근12/12 run `54a136f12f15453e8776a4e1b8e4927e`의 source는 `83996fed40d5a2388e1276b0614de57b5de6d278`다. raw SHA `779aade32893df6be54e71fa373f757ca1fdcd8999f2191032684c484b61a757`, evidence SHA `fd8dbf540d19c8c1b0a335b8c641571cde23666ddbbe23fd2fbd7ee9b0f02ba5`와 tool·report 해시를 확인했다. 자동 commit 검토1회 거부→두 unconditional raise의 source 재대조→재검토 허용 이력도 그대로다. 과거 bridge usageLimitExceeded failed와 별도 복구 completed, G1/PID2/35/49/62/43/76/186/292 raw·receipt·FAIL/PASS는 변경하지 않았다.

이번에는 **코드/runner/test/config/제품 변경0, 신규 suite/AST/합성0**이다. 테스트는 변경 없음으로 NOT_RUN이며 새 PASS를 주장하지 않는다. 실제 WinAPI/DLL/native/OS self·Job/G1/G2/helper/PS/Git collector/JVM/JUnit/Gradle/Blender/server/worker/network·설치/서비스/ACL0이다. source 읽기·hash 대조·일반 Git/doc 관리만 수행했다. 신규 정적 원장 `w-sensor-0-preowner-00a5ce254126-static.json`은 실험 run이 아니다.

sensor/G2 owner/native/entrypoint 및 collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합 유지. actual 실측/정책 채택/ready/merge/close/후속 자동 착수 없음.