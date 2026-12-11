# 자기-process Windows 센서의 최소 연결 경로 정적 검토 (#205)

검토 source `8ffb6560a7096392b87d2b6fcb76588533ea8339`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. A안은 next design baseline candidate이며 신뢰 검증·관리 cap·실행 승인 완료가 아니다. 이번 변경은 이 보고서와 정적 원장뿐이다.

## 1. 연결 전 명확한 두 gap

현재 [pure 계약](https://github.com/taejeongH/render-grid/blob/8ffb6560a7096392b87d2b6fcb76588533ea8339/scripts/controller_accounting_contract.py#L60)은 정확한 필드 목록·complete=true·SYNTHETIC_FAKE/SELF_REPORTED_UNVERIFIED를 요구한다. 실제 OS 값을 fake provenance로 바꿔 통과시키거나 origin 검사만 풀어서는 안 된다. OS 관측용 별도 기록 경계가 필요하다. 실제 API가 반환했다는 것과 신뢰된 센서/상한 증명은 별개다.

또한 필수 threadCount의 저부작용 자기-process 전용 source가 이번 공식 계약 조사에서 확정되지 않았다. Toolhelp TH32CS_SNAPTHREAD는 시스템 전체 스레드를 snapshot한 뒤 owner PID로 필터해야 한다. 이는 self-only 요구보다 넓고 snapshot handle/비용을 추가한다. Python threading.active_count는 native 스레드 수가 아니다. 최소 adapter는 threadCount를 명시적 unavailable로 남기며 **현재 complete snapshot admission은 BLOCKED**다. 0/1 추정값·fake fallback은 금지한다.

## 2. 필드별 API와 변환·provenance

모든 API는 향후 후보이며 이번에 호출하지 않았다. 지원 target 후보는 현재 지정 Windows11 x64/Python3.12.1이다. 정확한 build·image·ABI·DLL은 향후 별도 확인해야 하고 다른 Windows로 자동 확대하지 않는다.

| 필드 | 최소 read-only API/출처 | 변환·검증 및 미입증 경계 |
|---|---|---|
| pid/startIdentity/runId | GetCurrentProcess의 자기 pseudo handle, GetCurrentProcessId, GetProcessTimes creation FILETIME. 선택적 GetProcessId(self) cross-check | GetCurrentProcess는 hard-coded -1 대신 호출하며 pseudo handle은 닫거나 소유 real handle처럼 취급하지 않는다. OpenProcess/다른 PID 접근 불필요. pid+creation100ns+외부 고정 runId를 결합하고 sample 전후 identity 재확인. 시작시각은 UTC 기준 식별값이고 monotonic elapsed가 아니다. 실행 중 exit FILETIME은 사용하지 않는다. |
| committedBytes/workingSetBytes | K32GetProcessMemoryInfo + PROCESS_MEMORY_COUNTERS_EX, `PrivateUsage` / `WorkingSetSize` | bytes 단위. PrivateUsage는 private commit이며 RSS가 아니다. WorkingSetSize는 working set이며 전용(private) RSS와도 동일하지 않다. PagefileUsage는 구형 Windows에서0일 수 있어 대체값을 추측하지 않는다. |
| 선택적 peak 진단 | 같은 구조체 PeakPagefileUsage / PeakWorkingSetSize | 공식 API가 정의한 process-lifetime peak 관측값으로 별도 raw metadata에 보관할 수 있다. 샘플 최댓값이나 현재 contract의 true-lifetime-peak proof로 바꾸지 않는다. 종료 이후/최종 저장까지 포괄하는 run peak·전체 host peak도 아니다. |
| kernelCpuNs/userCpuNs | GetProcessTimes kernel/user FILETIME | DWORD hi/lo를 `ticks=(hi<<32)|lo`로 unsigned64 결합. CPU는100ns 누적시간이므로 `ns=ticks*100`. 사전 `ticks <= (2**63-1)//100` 검사 후 변환; overflow면 실패, wrap/clamp 금지. creation identity는100배하지 않는다. CPU 감소는 거부하되 memory/handle 순간값 감소는 허용. |
| handleCount | GetProcessHandleCount(self pseudo handle) DWORD 결과 | BOOL 성공 확인 후 count 사용. 실제 열린 executive handle 수이며 custody 목록·누수 검증과는 다르다. 관측 중 runtime handle 변동 가능. |
| threadCount | 최초 slice에서 unavailable | Toolhelp/전체 process/thread 열거·NtQueryInformationProcess의 별도 불안정 ABI/psutil·Python count 대체를 추가하지 않는다. 정확한 self source와 비용을 별도 승인/입증하기 전 full snapshot은 허용하지 않는다. |
| elapsedNs/phase | owner.budget.clock와 동일 started·clock domain, caller phase | sample 전후 clock을 기록하고 non-atomic window로 표시. 현 budget은 monotonic float초이므로 같은 clock의 차이를 검증 후 정수ns로 양자화하되 실제ns 정밀도라고 주장하지 않는다. float 유한성·음수·역행·overflow·중복 timestamp를 거부하고 임의 +1 보정 금지. 다른 monotonic epoch를 섞거나 시작점을 재설정하지 않는다. |
| fileLedger | 기존 run-scoped ledger의 caller 제공 관측 | 메모리 API로 파일 ledger를 만들 수 없다. observation만 있으면 aggregate/reservation proof=false. global16MiB와 explicit metadata read16MiB를 센서에 새 예산으로 발급하지 않는다. |
| origin/assurance | 센서 source/tool/image·API 이름·ABI·성공/lastError·sample window를 묶는 별도 OS 관측 envelope | SYNTHETIC_FAKE와 구분. API success는 OS_REPORTED에 해당하는 사실만 기록하는 후보이며 trusted attestation이 아니다. 순수 validator로 sourceAttested=true를 만들지 않는다. G2/collector 승인 token도 아니다. |

API 근거: [GetCurrentProcess](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getcurrentprocess), [GetCurrentProcessId](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getcurrentprocessid), [GetProcessId](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocessid), [GetProcessTimes](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocesstimes), [GetProcessMemoryInfo](https://learn.microsoft.com/en-us/windows/win32/api/psapi/nf-psapi-getprocessmemoryinfo), [PROCESS_MEMORY_COUNTERS_EX](https://learn.microsoft.com/en-us/windows/win32/api/psapi/ns-psapi-process_memory_counters_ex), [GetProcessHandleCount](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getprocesshandlecount), [Toolhelp](https://learn.microsoft.com/en-us/windows/win32/api/tlhelp32/nf-tlhelp32-createtoolhelp32snapshot).

## 3. binding과 관측의 부작용

Windows7 이후 K32GetProcessMemoryInfo는 Kernel32 export이며 Psapi wrapper 경로와 구분한다. x64 ABI 후보는 DWORD/BOOL32, HANDLE/SIZE_T64, FILETIME8B(DWORD 두 개), PROCESS_MEMORY_COUNTERS_EX80B·SIZE_T 필드8B 정렬이다. 정확 sizeof/offset/cb/반환 BOOL을 별도 fake 및 이후 Windows proof로 확인해야 하며 symbol 부재/ABI 불명은 unsupported다. `use_last_error`와 API 실패 직후 error 포착을 분리하고 성공에서 stale error를 실패로 오인하지 않는다. 자동 다른 DLL/version fallback은 최소 경로에서 제외한다.

self pseudo handle 사용이면 새 real process handle/Job/registry access/privilege 조정은 불필요한 후보다. 단 DLL import/binding, ctypes buffer, Python object, clock/API 호출 CPU/commit과 저장 byte는 실제 비용이다. 절대0 부작용이 아니다. thread snapshot은 제외한다. 자기 handle만 쓰는 adapter라고 해도 native call이므로 별도 승인 전 실행 금지다. loaded DLL·import/config가 신뢰됐다는 보증은 byte hash만으로 성립하지 않는다. DLL loading 경로/이미지·source provenance를 고정하는 검토와 실제 target 확인이 필요하다.

outer Job은 [IsProcessInJob](https://learn.microsoft.com/en-us/windows/win32/api/jobapi/nf-jobapi-isprocessinjob)와 [QueryInformationJobObject](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-queryinformationjobobject)의 별도 gate다. NULL Job 질의는 소속 존재/즉시 Job 정보를 보는 데 그치며 모든 ancestor handle·effective topology·breakaway·관리 cap을 증명하지 않는다. 기본 sensor slice에서 Job 생성/Assign/열거를 하지 않는다. 예상 outer Job 조건을 모르면 workload admission은 계속 BLOCKED다.

## 4. source 연결 지점과 오류 순서 — 구현은 아직 없음

[owner.__init__/prepare/setup_job](https://github.com/taejeongH/render-grid/blob/8ffb6560a7096392b87d2b6fcb76588533ea8339/scripts/g2_single_helper.py#L236), [공유 controller](https://github.com/taejeongH/render-grid/blob/8ffb6560a7096392b87d2b6fcb76588533ea8339/scripts/g2_controller_contract.py#L42), [budget](https://github.com/taejeongH/render-grid/blob/8ffb6560a7096392b87d2b6fcb76588533ea8339/scripts/g2_safety_contract.py#L9), [final_metadata/receipt](https://github.com/taejeongH/render-grid/blob/8ffb6560a7096392b87d2b6fcb76588533ea8339/scripts/g2_single_helper.py#L484)를 기준으로 한다.

미래 연결은 caller가 명시적으로 주입한 센서를 사용한다. native binding은 별도 TEST-only module의 명시 bind 함수 안에만 두고 module import 시 DLL을 로드하지 않는다. pure contract/test가 sensor/native/G2 module을 import하지 않게 유지한다. G2 실행 gate와 source guard를 sensor approval로 우회하거나 import 시 수집을 시작하지 않는다.

후속 검증을 거친 뒤에만 prepare/source admission 전후의 controller-only 초기 관측 → setup_job 직전 → known native 작업 반환 후 → cleanup 전후 → final metadata/receipt 전의 제한된 sample을 검토한다. 기존 native 작업 내부에 센서를 재진입시키거나 새 background sampler/thread/timer를 두지 않는다. 최대 sample 수/API call 수·저장 cap은 미래 승인 문서에 먼저 고정해야 하고 여기서 임의 cap을 채택하지 않는다.

sample은 identity-before → clock-before → times/memory/handles → identity-after/clock-after의 비원자 관측이다. 각 필드 API 성공·단위·범위가 확인되지 않으면 partial/error로 보존하고 complete로 승인하지 않는다. G2 생성 전 필수 관측 실패는 신규 native 작업을 시작하지 않게 한다. native 반환 후에는 known ownership을 먼저 보존하고 sensor 실패가 그 반환 정보를 덮지 않아야 한다. cleanup 중 sensor/clock 실패는 firstFailure 또는 secondary로 남기되 이미 확인된 handle 정리를 가로막지 않는다.

writer 실패·짧은 쓰기·flush/fsync·rename·receipt SHA 확인은 sensor 성공과 별개다. fake writer True는 실제 영속 proof가 아니다. partial 파일은 소유권 확인 없이 삭제/재사용하지 않으며 기존 raw를 덮어쓰지 않는다. 최종 저장 이후 resource peak를 최종 저장 파일이 완전히 포함한다는 순환 주장은 금지한다. no-retry와 firstFailure 보존을 유지하고 native hang/creator death/OOM에서 반드시 receipt를 남길 수 없음을 명시한다.

관측 비용도 공통100초 normal+20초 cleanup에 포함한다. freshness30초는 별도 source evidence 시효이며 센서 호출/시계 초기화로 갱신하지 않는다. elapsed가 부족하거나 source expires면 신규 측정/생성 admission을 거부한다. cleanup-only 작업을 관측 실패 때문에 무조건 차단해서 누수를 만들지 않는다. hard120초는 보장되지 않는다.

## 5. 최소 변경 지점 세 개와 gate

1. **명시적으로 차단된 TEST-only 자기 센서 adapter 한 파일**: self pseudo handle/API allowlist·x64 binding·identity·메모리/CPU/handle 관측만. DLL load는 명시적 gate 뒤. thread count/Job topology/ledger proof는 unavailable. subprocess/다른 PID/새 Job/권한·registry 작업은 포함하지 않는다.
2. **순수 관측 envelope/변환 경계 한 곳**: 기존 synthetic validator는 그대로 보존하고 OS provenance와 unavailable/error를 분리하는 비실행 계약만 추가할 후보. ticks→ns overflow, raw status·window·source hash와 fake/native 혼용 거부를 다룬다. 명시적 partial을 complete로 올리지 않으므로 full snapshot은 여전히 BLOCKED일 수 있다.
3. **직접 영향받는 adapter fake-binding 테스트 파일**: 실제 binding 함수를 부르지 않는 주입으로 위 ctypes 결과 처리·오류/identity/단위/firstFailure를 검증한다. 새 standalone 모델 반복보다 실제 adapter 호출 경계의 mock이다. 기존 runner/owner 주입은 이 첫 slice에 포함하지 않는다.

이 세 지점이 다음 **가장 작은 코드 승인 후보**다. 이번에는 어느 파일도 구현하지 않았다. 지원/검증 순서는 다음과 같다.

| 단계 | 인수 근거 | 계속 금지되는 것 |
|---|---|---|
| source/API 및 ABI 정적 검토 | pinned runtime/OS 후보, allowlist·sizeof/offset와 provenance/unsupported 처리, import 부작용0 | native 측정/Job/G2 |
| adapter pure mock 검증 | 실제 adapter의 fake 반환으로 CPU overflow/identity/partial·error/writer 결과 검사, 고정 source·별도 원장 | 모델 PASS를 Windows PASS로 승격 |
| 별도 승인된 self-only Windows 관측 | 정확한 OS/build/runtime·DLL·자기 PID/start, raw 성공/오류·buffer layout, 비용·원장/cleanup | thread unsupported full admission, Job/helper/G2/collector |
| 이후 독립 G2 OS proof | 관리 정책·S5/독립 source proof·실제 membership/cleanup/잔여 위험 처분 모두 충족 | 선행 gate 생략/순환 증명 |

현 gap은 세 개로 한정한다: **mandatory threadCount와 provenance schema 불일치**, **관리 예산/신뢰·센서 실제 비용 미결정**, **독립 preflight/S5 및 native cleanup proof 부재**. 첫 두 코드 단계는 대략 한 구현·한 리뷰 작업 범위의 후보지만 OS 증거/운영 승인까지 끝난다는 공수 약속이 아니다. 지원 불가를 다른 API나 hidden process로 우회하지 않는다.

## 6. 사용자 정책 결정 두 개

1. **관측+cooperative stop 우선 평가 vs management birth-time OS cap 선행 필수**: 권고는 A 기준으로 self-only 관측을 먼저 분리 검증하는 방향이다. 이것은 관리 RAM/CPU cap 승인/보장이 아니다. 숫자·metric/owner·실행 예산을 별도 결정하기 전 실제 수집은 금지한다. OS cap 선행 필수라면 현재 self adapter로 해결 못하므로 trusted root/bootstrap 별도 과제로 STOP한다.
2. **지원 source/runtime/principal/owner와 잔여 실패 처분**: 정확한 OS/build/Python/DLL/import·source·시작 주체/권한·partial 증거 인수자를 특정한 한정 지원을 권고한다. sameSID/S5·UNKNOWN·creator death/hang/OOM을 사용자 대신 제외/수용하지 않는다. 독립 collector 증명과 sensor 자기 관측은 별개이며 상호 신뢰를 순환 생성할 수 없다. 미결정이면 실제 측정/G2/collector NO-GO다.

PJ-256/관리256MiB·peak2/768MiB·host1.5GiB/disk64MiB·M1/M2/M3·Git6×5초는 미채택 후보다. workload active1/commit512MiB/CPU1, handshake5, freshness30, normal100+cleanup20, logical file16MiB/explicit metadata read16MiB는 그대로다.

## 7. 보존과 이번 결과

과거 run `d4782159b9314dbb9df6f738791e32fb`, source `ac0dbc266ec161c380b53863be8978919a3b9f82`,43/43 PASS_SYNTHETIC_ONLY는 과거 근거다. raw SHA `da8d6a4cdbb8bf8d6d61742308c7c5d7de096d33fa556daba138a77175adfa9e`, evidence SHA `7ad2af48aea48d675f2c9d9bc510497c99526ea03b86ab57df2df2d66cb6fb59`를 확인했고 재실행·재분류하지 않았다. G1/PID2/292/186/76 및 앞선 원장/보고서 hash도 대조했다. bridge usageLimitExceeded failed와 후속 복구 completed는 별개로 보존했다.

새 원장 `controller-sensor-gap-8ffb6560a709-static.json`은 실험 run이 아닌 정적 review다. 신규 코드/runner/test/config/제품/Gradle 변경0, suite/AST/합성0, 실제 측정 API·WinAPI/Job/native/PS/Git collector/helper/G1/G2/OS process 실험/JVM/JUnit/Gradle/Blender/server/worker·설치/다운로드/service/ACL 변경0. 일반 Git 상태·문서 commit만 수행했다. G2 owner/entrypoint/native adapter 및 collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 Draft·미병합 유지. 다음 구현/실행/정책 채택/ready/merge/issue close 자동 진행 없음.