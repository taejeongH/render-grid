# Initialize/Delete 기록 전 중단과 reference 보존 — 정적 보완 종료 경계

## 1. 판정과 사전 대조

고정 source/검토 HEAD는 **`a668a4b0774eb0a458f367432f3eff104ef6ef59`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. 2026-12-11 원격 PR #205 OPEN Draft, 소유 checkout clean, 같은 native 대화의 이번 turn만 진행 중임을 확인했다. 이전76 원장 SHA는 `3875d412d6a9a9e61e846465b9c36f4626ec531d1c6a87a5b13d14434dee5cbb`로 일치했고 그 안의 기존 원장21개·보고서7개·tool11개 hash를 대조했다. 충돌·반영 누락·hash 불일치는 없었다.

**판정: 이번에 명확히 입증한 새로운 좁은 정적 결함은 없다. contract/controller/native/테스트 수정0, 신규 테스트·AST·합성 실행0이다.** Initialize/Delete 불명 경계는 이미 보수적으로 release/Job close를 막는 구조다. 그렇다고 실제 native 회수가 안전하다는 뜻은 아니다. pin 실패·creator 사망·native hang·persistent OOM·마지막 Job handle 등은 소스만으로 닫을 수 없는 P1로 분리하고, 같은 상태 모델을 더 추가하는 정적 반복을 여기서 멈춘다.

직전 bridge request `rendergrid-pr205-pjob-scope-g2-native-p1-testonly-targeted-fixes-20261210`도 읽기 전용으로 다시 확인했다. **failed / execution_failed / usageLimitExceeded**, native turn `01a26009-bdcb-7780-b7de-f40504db236a`를 유지한다. 사용량 제한 실패를 완료나 테스트 실패로 재분류하지 않는다. 이후 재개 완료로 f3daf3b/e0b79c9가 반영된 사실과 그 뒤 Attribute Update 보완7dfad00/a668a4b를 구분한다. [이전 대조 보고서](g2-attribute-lifetime-review-159.md)와 raw는 불변이다.

## 2. 검토 source와 공식 계약의 범위

| source 지점 | 읽기 전용으로 확인한 책임 |
|---|---|
| [factory](https://github.com/taejeongH/render-grid/blob/a668a4b0774eb0a458f367432f3eff104ef6ef59/scripts/g2_job_list_contract.py#L56) | INITIALIZATION_OUTCOME_UNKNOWN을 호출 전에 설정. TRUE/FALSE 관측, Update/Create UNKNOWN 보존, Delete VOID·release 허가 분리 |
| [native adapter](https://github.com/taejeongH/render-grid/blob/a668a4b0774eb0a458f367432f3eff104ef6ef59/scripts/g2_job_list_native.py#L145) | Initialize native return→self.initialized→reply, Delete invoke→initialized/updated false 순서. backing/jobs/startup/command/info 강한 참조 |
| [controller pin](https://github.com/taejeongH/render-grid/blob/a668a4b0774eb0a458f367432f3eff104ef6ef59/scripts/g2_controller_contract.py#L120) | pinAttempted를 먼저 기록하고1회만 시도, 반환True만 referencesPinned로 관측, 실패·불확정 별도 기록 |
| [controller finally](https://github.com/taejeongH/render-grid/blob/a668a4b0774eb0a458f367432f3eff104ef6ef59/scripts/g2_controller_contract.py#L254) | storageReleased/childCleanupRequired/current lease와 backend 유무를 구분, borrowed Job close 보류, firstFailure/secondary 보존 |
| [owner registry·close](https://github.com/taejeongH/render-grid/blob/a668a4b0774eb0a458f367432f3eff104ef6ef59/scripts/g2_single_helper.py#L454) | has_backend/has_job/RETAINED_OWNERS와 close_attempts. 자기 것으로 확정된 handle만1회 닫는 후보. gate 유지 |
| [budget·lease](https://github.com/taejeongH/render-grid/blob/a668a4b0774eb0a458f367432f3eff104ef6ef59/scripts/g2_safety_contract.py) | normal100초/cleanup120초 cooperative, cleanup을 기한으로 불필요하게 막지 않되 최종 nonzero, backend/handle identity의 frozen custody |

Initialize의 NULL size query는 설계상 오류 반환이며, 필요한 backing 확보 후 실제 초기화·사용·Delete를 수행한다. **그 문서는 wrapper가 native 결과를 Python에 원자 기록한다고 보장하지 않는다.** [InitializeProcThreadAttributeList 공식 계약](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-initializeprocthreadattributelist)

Delete는 **VOID/반환값 없음**이다. BOOL·stale last_error·None 비교로 OS 성공 증명을 만들지 않는다. adapter/contract가 관측한 정상 함수 반환과 creator 사망·기록 전 중단은 별개다. [DeleteProcThreadAttributeList 공식 계약](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-deleteprocthreadattributelist)

Job 소속 process·breakaway·마지막 handle 조건의 OS 계약과 Python reference registry는 다르다. registry에 owner를 넣었다는 사실은 자원 회수/exit/120초 hard stop 보증이 아니다. [Job Objects 공식 계약](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)

공식 API 자료와 소스는 읽었지만 native adapter/owner/G1/helper를 import하지 않았다. API 문서의 좁은 보장, 현재 코드의 분기, 합성 모델 가정과 미검증 OS 현상을 분리한다.

## 3. 단계별 반례 대조 — 전부 이번에는 NOT_RUN

다음 표는 **source-derived 경로 분석**이다. 새 오류 주입·baseline·회귀 실행이 아니고 PASS 표도 아니다. Python의 모든 instruction 경계/OOM을 빠짐없이 증명한 것으로 해석하지 않는다.

| 경계/반례 | 코드에서 이어지는 상태·행동 | 보장하지 않는 것 / 위험 분류 |
|---|---|---|
| I1 Initialize 호출 진입 전 normal 만료 | INITIALIZATION_OUTCOME_UNKNOWN 설정 전에 budget 예외. initialized=false이면 비활성 backing cleanup 후보, Create0 | clock/native dispatch guard가 실제 OS에서 동작했다는 증거 아님 |
| I2 native Initialize TRUE 후 adapter의 initialized 기록 또는 reply 생성 전에 KeyboardInterrupt/MemoryError | factory는 아직 INITIALIZATION_OUTCOME_UNKNOWN, local initialized=false. Delete/release0. controller pending·pin·Job close 보류 후보 | native가 TRUE였는지 factory가 확정할 수 없음. pin/오류 기록 자체 실패는 P1 |
| I3 reply는 돌아왔지만 `dict(reply)`/replies 저장 중 MemoryError | initialized 결정 전이면 UNKNOWN으로 남아 release0 | dictionary 복사를 줄여도 native/Python 기록 간격의 완전 제거 아님 |
| I4 TRUE가 관측·기록된 뒤 size 불일치 또는 post budget 만료 | 알려진 initialized list의 cleanup Delete를 시도하고 최종FAIL. normal Create0 | FALSE/UNKNOWN을 TRUE로 승격하지 않음. 실제 Delete 완료 관측의 한계는 별도 |
| I5 FALSE는 native에서 반환됐지만 Python FALSE 기록 전에 중단 | factory는 UNKNOWN을 보수적으로 보존해 reference를 놓지 않는 후보 | 실제로 초기화 안 됐어도 불필요한 보존이 남을 수 있음. 안전한 자동 해제 근거 없음 |
| I6 factory가 FALSE를 확정 기록 | INITIALIZE_RETURNED_FALSE, Delete0, 비활성 storage release 후보 | native false contract가 아닌 arbitrary exception을 FALSE로 취급하지 않음 |
| D1 Delete native call 자체의 반환이 불명/exception | DELETE_OUTCOME_UNKNOWN, storageReleased=false. known child custody와 attribute cleanup 상태는 분리 | 정상 반환·OS side effect를 추정하지 않음. borrowed Job 수명 보존과 실제 child exit는 별개 |
| D2 Delete native VOID 반환 뒤 adapter의 initialized/updated=false 기록 전에 중단 | factory의 api.delete가 정상 반환하지 못했으므로 UNKNOWN. backing/jobs 강한 참조 유지 후보 | adapter의 initialized flag가 실제 OS 상태와 어긋날 수 있음. 상태 재추정·Delete retry0 |
| D3 adapter는 반환했으나 factory의 DELETE_RETURN_OBSERVED 기록 전에 중단 | except가 수행되면 DELETE_OUTCOME_UNKNOWN. release0·Job close 보류 후보 | except/record_failure도 OOM이면 경로 완료·원장 생성 보장 없음 |
| D4 DELETE_RETURN_OBSERVED가 기록된 뒤 cleanup clock 오류/만료 | 알려진 cleanup은 진행 가능하나 budget은 오류/만료로 최종FAIL |120초 내에 native close/delete가 반드시 복귀한다는 보장 아님 |
| D5 release_storage가 일부 참조를 놓은 후 반환 전에 중단 | factory storageReleased=false, controller pending/pin 후보 | backing이 실제 남았는지 진단 불확실. 무조건 재해제·추측 handle close 금지 |
| P1 registry append 전에 MemoryError | pinAttempted=true, referencesPinned=false·cleanup error. 불명 attribute이면 Job close 보류 | owner가 마지막 강한 참조를 잃는 것을 막는 보증 없음. **미해결 P1** |
| P2 registry append 성공 후 return/관측 전 KeyboardInterrupt | 실제 registry에 있을 수도 있으나 referencesPinned=false로 남는 보수적 관측 | false를 “실제 pin 없음”으로 확정하지 않음. registry를 뒤져 재제어하는 권한을 생성하지 않음 |
| P3 pin1회 실패 후 다른 cleanup 경로에서 pin 필요 | 기존 pinAttempted로 재시도0. 최초 오류·secondary/cleanup 유지 | 재시도를 추가해 메모리 문제를 해결했다고 할 수 없음. 안전 보존은 미확정 |
| P4 creator 종료·native hang·persistent OOM | finally/pin/receipt가 끝나지 않을 수 있음 | **정적 상태 전이로 닫을 수 없는 P1**. OS·배포·관리-plane 증거 또는 NO-GO 처분 필요 |

I2/I3/D1/D2의 보호는 소스에서 확인한 분기다. 이미 존재하는 pure 사례가 Initialize unknown·Delete failure·Update unknown 등을 다뤘다는 과거 기록은 보존하지만, 위 모든 instruction-level 반례가 과거에 실측됐다고 확대하지 않는다. 이번에는76/186/292를 다시 실행하지 않았다.

## 4. backing・Job・PI의 마지막 사용자

`NativeJobList`는 self.storage, jobs, startup, command, info를 보유한다. jobs 배열이 borrowed Job 값을 가리키므로 byte array의 Python 수명과 그 안의 OS handle 수명을 함께 고려한다. STARTUPINFOEXW는 attribute backing을, Create는 mutable command와 PI를 사용한다. `release_storage()`는 startup/command/jobs/storage를 놓지만 process/thread/Job handle을 닫지는 않는다. 각 handle의 마지막 cleanup 사용자는 controller/owner다.

factory의 storageReleased는 **함수가 정상 반환해 기록된 사실**이지 모든 OS 자원이 없어졌다는 뜻이 아니다. Create TRUE+complete PI는 초기 custody·현재 backend/handle 검증을 통과한 경우만 자기 child cleanup 권한을 준다. Create TRUE+incomplete/UNKNOWN은 마지막 PI/PID 값으로 제어권을 새로 만들지 않는다. Attribute cleanup 불명과 이미 확정된 child custody는 다른 상태이므로 하나가 다른 하나를 대신 승인하지 않는다.

controller는 `creation is None`/`storageReleased=false` 등 pending에서 backend owner를 pin하려고 한다. attribute release 미확정이면 Job close를 보류한다. 정상 경로의 has_backend/has_job은 실제 owner의 자기 필드만 읽는다. 이 계약을 위반하는 가짜 observer를 추가하고 그것만으로 실제 source 결함이 있다고 판정하지 않았다. 예외/불능 관측은 이미 보수적으로 pin/FAIL 처리한다.

반대로 pin이 실패하면 반환 result가 FAIL이어도 owner 객체와 backing을 언제까지 보존할 수 있는지는 입증하지 못한다. 추가 global registry·긴 retry·숨은 supervisor를 넣는 것은 OOM/creator death의 보증을 만들지 않으며 요청 범위를 키운다. registry 유지가 성공해도 indefinite retention·handle 누수·resource exhaustion이 남는다. **pin은 evidence의 불확실성을 숨기지 않는 수단이며 운영 회수 계획이 아니다.**

## 5. 코드 수정0의 이유와 정적 보완 종료 기준

이번에는 source로 입증한 “UNKNOWN에서 release를 허가하는 새 분기”나 “확정되지 않은 PI로 cleanup 권한을 만드는 새 경로”를 발견하지 않았다. 지난 Update 보완처럼 누락된 보수적 상태가 명확할 때와 다르다. Initialize/Delete에 같은 상태를 더 복제하거나 pin 실패 시 registry를 더 늘려도 핵심 회수 P1을 닫지 못한다. 따라서 contract/controller/native/test/runner 수정0, 새로운 synthetic test 구현0·실행0으로 종료한다.

정적 보완의 재개 조건은 **정확한 source 지점·위반 불변식·소유권이 확정된 최소 반례가 새로 제시될 때**다. 예를 들어 UNKNOWN을 FALSE/TRUE로 잘못 승격하거나 cleanup 허가가 확정 reference와 모순되는 실제 분기가 발견되면 그 범위만 수정·고정 source pure 검증을 별도 승인 범위에서 검토할 수 있다. 단지 아직 OS 증거가 없다는 이유로 새 상태를 반복 추가하지 않는다.

| gate | 소스로 더 정리할 수 있는 것 | 별도 승인·실증 또는 정책 결정이 필요한 것 |
|---|---|---|
| G-A 한정 native/ABI 검증 | 지원 build·ctypes ABI·API/last-error·수명 명세의 exact 조건 | 실제 Windows 한도/생성 전 membership·자기 handle 종료 관측. 이번에는 승인/실행0 |
| G-B interruption/creator death·OOM | 실패를 UNKNOWN/INCONCLUSIVE로 남기고 어떤 증거가 없는지 정리 | 모든 crash/hang/OOM에서120초 hard stop·완전 회수는 보장할 수 없음. 한정 시험/미검증 처분과 위험 수용을 사용자 대신 결정하지 않음 |
| G-C 관리-plane·S5 | P-Job은 workload 한도 불변/관리 비용 분리 제안, source facts와 정책 구별 | manager 상한/센서/owner·동일 SID writer·독립 executor 신뢰 기반·M1/M2/M3 선택 미결정. 충족 전 admission BLOCKED |
| G-D 증거·실행 승인 | source/run/owner/manifest·clock/freshness·원장 완결의 명세 | 실제 실행은 새 제한 승인과 preflight가 필요. source evidence가 G2 native 안전을 승인하지 않음 |

이 gate들은 다음 작업 자동 지시가 아니다. 순수 모델이 같은 상태를 반복 확인해도 G-A~D를 대신하지 않는다. 이번 결론은 실제 Windows 실행을 요청하거나 위험을 수용했다는 뜻이 아니며 G2는 계속 NO-GO다.

## 6. 새 정적 원장・보존・실행 수

새 [정적 원장](g2-init-delete-a668a4b0774e-static.json)의 reviewId는 `INIT_DELETE_REVIEW_A668A4B0774E`다. 실행 runId가 아니고 상태는 **STATIC_REVIEW_NO_NEW_DEFECT_RUNTIME_GATES_BLOCKED**다. SHA256은 `bf0986f97f5266d2b9d7a3297b5666863c4650c1ceb7de244267987cf3ae49d5`다. source hash와 기존 원장22개/보고서8개 byte hash 일치를 기록한다. 해시 대조·문서 diff 확인은 unit/AST suite 실행이 아니다.

새 CASE0/PASS0/FAIL0/ERROR0/SKIP0, 계획한 신규 suite 없음이다. 이번 표의 오류 주입 시나리오는 전부 **NOT_RUN**이다. 기존76/186/292·G1/PID2/FAIL·모든 raw/receipt/summary를 수정하거나 결과를 전이하지 않았다. 새로운 실행 raw가 없으므로 정적 원장을 synthetic PASS로 쓰지 않는다.

실제 PS/Git collector/OS child/WinAPI/Windows Job/helper/native/G1/G2/JVM/JUnit/Gradle/Blender/Server/Worker 실행·설치·다운로드·서비스/ACL 변경0이다. workload active≤1/commit≤512MiB/CPU1, normal100+cleanup20, host logical16MiB/explicit metadata16MiB, freshness30초 변경0이다. 제품/Worker/DB/API/프로토콜/Gradle/config/Path·SHA·ACK·fencing 변경0이다.

PR #205 Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고를 유지한다. 이번에는 보고서·정적 원장 두 파일만 추가했다. 추가 실행/구현/ready/merge/issue close/후속 자동 진행 없이 사용자 리뷰를 기다린다.
