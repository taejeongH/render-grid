# PR #205 G1 실제 빈 Windows Job 기준선 — 단1회

## 판정

**PASS_JOB_BASELINE_ONLY / exit0**다. 별도 승인된 G1을 **1회만** 실행했고 재실행·재시도는0회다. 새 anonymous Job 하나의 정확한 상한 설정, 두 빈 기준선 snapshot, 자기 handle close와 receipt/최종 summary 결합을 확인했다.

G2/helper 생성·javac/java/JUnit/Gradle/Blender/Worker/DB/S3/서비스·네트워크 실험은0회다. 과거 PID2 관측 원인, 실제 child admission, JUnit17개 검증이 성공했다는 뜻이 아니다. A full SHA/B 비권고/C1 HOLD/D2 미착수와 #157/#159 OPEN을 유지한다.

## 실행 고정과 증거

| 항목 | 실제 값 |
|---|---|
| runId | `3e42d8c18fc74b989a9b3c3012bac4bb` |
| clean 실행 HEAD | `c6c4f37f67748c414673a079e4a05062e3e6dce7` |
| remote main/base | `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1` |
| runtime | CPython3.12.1 / Windows build26300 / x64 / NTFS |
| Python 이미지 SHA256 | `cfd05f0ad320310c4891a5fd297ec96e25f4a23fe64f3fb06df67004198c4ab5` |
| G1 도구 SHA256 | `21ec31277857d89f19a02785a8f3d49a373c87aad18630d92741c29bfc5517b6` |
| decoder SHA256 | `11e4b8319af3d4b2843c043ce5b947ca81525e6b13b3a9e087a7d0d347e8f733` |
| raw receipt | [동일 바이트 복사본](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json) |
| raw receipt SHA256 | `ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e` |
| 최종 stdout/실제 exit | [controller capture](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-summary.json) |
| capture JSON SHA256 | `bf2edb458a32544be8cfe06eb63efe9f64a4a113e12c042a3ace973bb6ef4cd0` |

원격 HEAD/base가 요청과 일치했고 소유 worktree는 clean이었다. 도구·decoder hash는 기존 AST 원장과 일치했다. 새 run root는 실행 전 존재하지 않았으며 승인 parent의 canonical/비symlink/비junction과 NTFS를 읽기 전용 확인했다. 실제 Python 이미지는 PATH fallback 없이 명시했고 기존 build26300과 고정 이미지 hash를 기대값으로 전달했다. chat 내 다른 agent는 없었다. 다른 worktree/비소유 프로세스를 변경하지 않았다.

G1 이전의 읽기 전용 환경 확인은 Job을 생성하지 않았다. CPU 사용 가능 mask는 G1의 자체 preflight가 Job 생성 전에 조회했다. 이 읽기 전용 사전확인·사후 파일 대조를 G1 재실행으로 세지 않으며, 아래 API19개는 **G1 도구 내부의 명시 dispatch 기록만** 가리킨다.

controller capture는 실제 exit0과 stdout JSON 값을 보존한 별도 요약이다. 원래 pipe의 바이트 복사본이라고 주장하지 않는다. receipt는 원본 바이트 hash와 공개 복사본 hash를 직접 대조했다. 최종 stdout의 receiptFinalized=true, 같은 receiptSha256, PASS_JOB_BASELINE_ONLY, exit0, jobHandleClosed=true가 모두 맞았다. stderr/오류 원장은 생성되지 않았으며 firstFailure=null, errors=[]다.

원본 receipt 파일의 생성 시각은 filesystem metadata상 `2026-12-07T12:33:31.1416446Z`다. 이는 API별 UTC timestamp 센서가 아니다. 실제 API·cleanup 단계는 raw의 monotonic 시각을 사용한다.

## 실제 ABI·반환 길이·빈 상태

실제 ctypes layout과 기대 layout이 일치했다. pointer8B/DWORD4B, BasicLimit64B, ExtendedLimit144B, Accounting48B, PID 구조체16B/PID 배열 offset8, flags/active/affinity offset16/40/48, MemoryStatus64B다.

| 관측 | A | B |
|---|---:|---:|
| class3 ReturnLength | 8B | 8B |
| raw PID header | `0000000000000000` | 동일 |
| assigned/listed | 0/0 | 0/0 |
| PID 목록 | [] | [] |
| decoder bounded/complete | true/true | true/true |
| class1 ReturnLength (전/후) | 48/48B | 48/48B |
| Total/Active/Terminated (전/후) | 모두0 | 모두0 |
| class9 ReturnLength (전/후) | 144/144B | 144/144B |
| flags | 8728 (`0x2218`) | 동일 |
| activeProcessLimit | 1 | 1 |
| affinityMask | 1 (bit1개) | 동일 |
| jobMemoryLimitBytes | 536,870,912B | 동일 |
| peakJobCommitBytes | 0B | 0B |

초기 set/requery도 class9 ReturnLength144B와 같은 flags/active1/affinity1/512MiB를 반환했다. class3의 빈 결과가 구조체 전체16B가 아닌 header8B라는 점은 실제 관측이며 decoder가 이를 허용했다. `processQueriesAllowed=true`는 빈 목록의 구조 완결성을 나타낼 뿐 G1에서 프로세스 조회를 실행했다는 뜻이 아니다. 실제 프로세스 상세 조회 경로는 없다.

빈 Job이므로 memory peak0은 자연스러운 관측이다. **controller RSS0, OS kernel 비용0 또는 실제 자식의512MiB/CPU1 제한 집행 성공을 뜻하지 않는다.** controller는 이 Job에 할당되지 않았고 그 RSS/CPU는 이 Job 수치에 포함되지 않는다.

## 실제 호출·수명

도구의 기록된 native dispatch는 **19개, 전부 success=true**다. CreateJobObjectW1회, SetInformationJobObject1회, QueryInformationJobObject11회, CloseHandle1회와 preflight5회다. 이 로그는 전체 OS API tracing이 아니다.

| 순서 | 기록된 호출 | phase/의미 |
|---|---|---|
| 1~5 | GetVolumeInformationW, GlobalMemoryStatusEx, GetDiskFreeSpaceExW, GetCurrentProcess, GetProcessAffinityMask | Job 생성 전 environment/CPU 선택 |
| 6 | CreateJobObjectW | 새 anonymous Job1개 |
| 7 | SetInformationJobObject | 첫 Set부터 정확한 승인 한도 |
| 8 | QueryInformationJobObject | 초기 class9 requery |
| 9~13 | QueryInformationJobObject5회 | A의 class9/1/3/1/9 |
| 14~18 | QueryInformationJobObject5회 | B의 class9/1/3/1/9 |
| 19 | CloseHandle | 자기 Job handle1회, 성공 |

Query의 **class 대응은 고정 실행 source와 snapshot 필드에 연결한 해석**이다. apiCalls는 native 함수 이름/성공/오류/시각을 기록하며 인자를 별도 OS 센서로 수집하지 않았다. 이는 stage별 ReturnLength·raw 상태와 일치했다. 자식 생성·할당/OpenProcess/legacy usage/Java/JUnit은 도구에 호출 경로가 없으며 Accounting도 Total0을 반환했다.

cleanup은 jobCreated=true/jobHandleClosed=true다. close 반환 후에만 완료 receipt를 썼다. Job handle을 재개방해 사후 query하지 않았고 OS 객체 삭제·타 Job 상태를 추가로 조사하지 않았다. 외부 프로세스 종료/조작도 하지 않았다. 자기 root의 prepared/snapshot/receipt/marker는 증거 보존용으로 남겼다.

## 예산·시간과 기록 한계

* Job 생성 직전 가용 RAM35,633,037,312B, 가용 디스크462,459,580,416B였다. CPU affinity 설정은 단일 bit1이다.
* 최종 summary elapsed는 **0.032초**, cleanup까지 raw의 측정값은0.016초다. main 이후의 cooperative clock 구간이며 Python/shell startup·프로세스 종료 전체를 포함하지 않는다. Windows clock의 coarse 표본에서 개별 call/close가 같은 시각으로 기록돼도 비용0이라는 뜻은 아니다. 성능 비교로 사용하지 않는다.
* 도구의 raw `peakObservedOwnedLogicalBytes=70,717B`는 **receipt 쓰기 전** 값이다. 사후 자기 파일만 읽어 확인한 파일 합계14,589B/root stat0B+64KiB reserve는 **80,125B**였다. 최종 receipt까지 포함해16MiB 아래임을 확인했다. 이것을 물리 디스크 allocation·독립 sampled peak 센서로 표현하지 않는다.
* `.tmp` 잔존0개, 최종 파일5개다. payload 파일 읽기0B이며 source/runtime metadata hash 읽기는 별개다. Java heap128MiB는 사용하지 않았다. handshake가 없는 G1이므로5초 handshake는 해당하지 않는다.
* 120초 cooperative 조건과20초 정리 reserve를 넘지 않았다. 이번 native 호출이 반환됐다는 사실만 입증하며, **다음 호출 hang의 강제 종료를 보장하지 않는다.** 별도 watchdog/상한 증액/Job 밖 child는 없었다.

| 소유 원본 artifact | bytes | SHA256 |
|---|---:|---|
| `.g1-owned` | 32 | `58ca215114b0dd18afd0013c2af05f86dbeff976b830086d9efb9e93f3c7b954` |
| `prepared.json` | 2,161 | `e7023be8eefa7601d081fc78a6c14beb5a87c271cbfea67ef3d6e422b5caa372` |
| `snapshot-a.json` | 1,494 | `a7b39bd8e7ff8f63003b5df74caa140d4262c926dc2b39db0fa801c8a7fd3249` |
| `snapshot-b.json` | 1,494 | `76c68fd0a1b01196a9a1ee4f3fab9130e768b572c9a4d5c9452da5642c7e51f0` |
| `receipt.json` | 9,408 | `ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e` |

## 과거 증거·미검증과 리뷰

원래 run75af3d의 FAIL/source/raw SHA `c60aef894e7486c6dcafb3f5e31a11b597ddb305085fb69b85b3ce26ab7be9e3`와 합성 run2ea66a의48 PASS_SYNTHETIC_ONLY/raw SHA `26777a5f85501c24429a7bd420bb68a510276504694cdf050f9753673a8d59c2`는 그대로다. 이들 파일을 수정하지 않았다. 실제 소유 PID가 있는 Job의 구조·종료 race/Accounting 일시 증가/추가 프로세스 연결은 시험하지 않았으므로 과거 PID2 원인을 해결했다고 주장하지 않는다.

G1이 성공한 지금도 **child admission, G2/helper, javac 완료, Jupiter17개, 실제 Worker·Blender·S3, native hang·cleanup 실패·쓰기 실패 경로는 미검증**이다. 네트워크/스토리지/GC/권한 공격0이다. GitHub CI 성공을 주장하지 않는다.

이번 후속 commit은 신규 단일 run receipt·summary·이 보고서와 README 링크만 담는다. 실행 HEAD 이후 제품/도구/test source/정책/Gradle deps/기존 원장은 변경0이다. 실제 G1은 추가 실행하지 않았으며 이후 작업도 시작하지 않았다. Draft #205를 유지하고 다음 단계는 별도 리뷰·승인을 기다린다.
