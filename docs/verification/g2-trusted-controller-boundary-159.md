# 실제 신뢰 경계와 신규 launcher 없는 G2 후보 재평가 (#205 / #159)

## 1. 결론과 검토 범위

검토 source는 `bc12b63d8be41f5e7367f321336f58eb5c239ec8`, base/main은 `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`다. 이번에는 코드, 테스트, 정책을 바꾸지 않았다. **기존 controller를 명시적으로 신뢰하고 대상 workload만 생성 시점부터 별도 Job에 넣는 A는 기술적으로 성립 가능한 최소 후보**다. controller 자신도 생성 전부터 별도 관리 Job에 들어가야 한다는 추가 조건을 채택하지 않는다면, 새 launcher는 논리적 필수가 아니다. 이는 현재 A가 검증되었거나 실행을 허가받았다는 뜻이 아니다.

지난 [bootstrap 검토](g2-management-bootstrap-feasibility-159.md)는 관리 actor 생성 전 격리를 요구하는 PJ-256 후보에서 root admission 부재를 지적했다. 이번 검토는 그 조건의 출처를 구분한다. 이전 결론과 원장을 소급 변경하지 않는다. **G1 controllerOutsideThisJob는 관측 사실, controller를 충분히 신뢰할 수 있다는 결론은 별도 승인·검증이 필요한 판단**이다. A 채택 및 관리 비용의 적절한 통제 여부는 사용자 미결정이다.

검토 시작의 원격 HEAD/base·clean checkout가 일치했다. 같은 native chat의 현재 turn 외 활성 agent는 없었다. bridge의 과거 request `rendergrid-pr205-pjob-scope-g2-native-p1-testonly-targeted-fixes-20261210`는 failed로 남고, 후속 대조·복구 turn은 completed다. failed를 성공으로 바꾸거나 과거 PASS를 이번 source에 이전하지 않았다.

## 2. 제품 목적과 테스트 목적을 분리한 source 표

아래 링크는 모두 검토 commit에 고정된다. 역할이 신뢰 영역에 있다는 것과 악성/결함에서 안전하다는 것은 별개다.

| 영역 | source와 실제 책임 | 다루는 위험 / 보장하지 않는 것 |
|---|---|---|
| Spring backend | [architecture 40–68](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/architecture.md#L40), [requireTransferSource](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferPutService.java#L81) | 서버가 할당·Lease·현재 Attempt·회차·권한을 판단한다. 로컬 channel token이나 helper 성공은 서버 권한/ACK가 아니다. Spring도 장애 가능한 제어 소프트웨어이며 Windows sandbox 구현체가 아니다. |
| 제품 Java Worker / Blender | [NFR-015](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/requirements.md#L74), [실행 한계](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/architecture.md#L200), [ProcessBuilder](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L123) | 초기에는 신뢰 가능한 사용자 프로젝트만 허용한다. `--disable-autoexec`, 지정 작업 디렉터리, 결과·진단 검사, 취소/종료 추적이 있다. 악성 프로젝트에 대한 완전 OS 파일 격리는 제공하지 않는다고 문서화했다. Blender의 오류/정체/자원 폭주는 여전히 고려 대상이다. |
| 제품 Worker의 종료·복구 | [BlenderExecution 158 이후](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L158), [architecture 283](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/architecture.md#L283) | 조회 가능한 자손과 PID/시작시각을 확인한다. 분리된 모든 외부 프로세스 포획이나 120초 절대 종료 보장은 아니다. 재사용 PID를 임의 제어하지 않는다. |
| 기존 Linux 격리 | [worker-memory-isolation](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/worker-memory-isolation.md#L5) | 옵션 CGROUP_V2는 Worker control과 Blender를 분리하고 운영자 위임/예산을 요구한다. 기본 NONE이며 Windows Job을 구현하지 않는다. Linux proof를 Windows proof로 이전할 수 없다. |
| #157/#159 S3 전송 | [ERD 258](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/erd.md#L258), [MultipartSubmission](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L17), [migration 증거 구분](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/verification/worker-source-session-migration-159.md#L127) | 관리 Worker whole SHA와 storage COMPOSITE는 다른 근거다. current authorization·version pin·저널·ACK·HELD가 중요하다. 관리 Worker 신뢰는 악성 Worker 방어 완료나 source immutability의 증명이 아니다. |
| C1/D1/D2 | [SourceCapability](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/worker/src/main/java/io/rendergrid/worker/SourceCapability.java#L25), [migration close gate](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/docs/verification/worker-source-session-migration-159.md#L159) | opener는 모든 플랫폼 UNSUPPORTED, 제품 호출 연결은 inactive다. 보호 동일 handle과 consumer 수명이 목적이지 새 범용 프로세스 sandbox 개발이 목적은 아니다. 기존 full SHA 유지. |
| G1/G2 TEST harness | [G1 summary](g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-summary.json), [G1 controllerOutside](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/scripts/g1_empty_job.py#L279), [G2 setup/native 경계](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/scripts/g2_single_helper.py#L314) | G1은 child0 기준선만 PASS. G2는 고정 non-Java helper 한 개를 대상으로 할 미실행 설계다. 제품 Blender나 Worker 전체를 검증하지 않았다. PID2 실패 원인은 미확정, JUnit17도 실행 성공 근거가 없다. |
| PS/Git source collector | [source checkpoint](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/scripts/g2_single_helper.py#L246), [수집기](https://github.com/taejeongH/render-grid/blob/bc12b63d8be41f5e7367f321336f58eb5c239ec8/scripts/prepare_g2_source_preflight.ps1) | Git image/config/filter/submodule/환경·입출력·source freshness와 S5 owner binding의 별도 경계다. helper Job proof로 Git executor를 안전하다고 증명하고 그 결과로 같은 G2 native를 안전하다고 증명하는 순환은 금지한다. |

제품의 FR-021은 Worker당 Blender 렌더 프로세스 하나다. 이와 G2 Job active1, host 전체 프로세스 하나는 서로 다르다. 제품의 신뢰 프로젝트 가정은 같은 SID의 비협조적 agent, credential 탈취, 관리자 writer까지 배제한다고 쓰여 있지 않다. 이 위협들은 명시적 제외 승인이 없으므로 S5/C1의 미해결 경계로 남는다. stdout 대량 출력은 제품 파일 로그와 G2 artifact/collector cap을 각각 봐야 하며 하나의 한도가 자동 전파되지 않는다.

## 3. 요구 출처 분류

| 분류 | 내용 | 현재 처분 |
|---|---|---|
| (i) 사용자 명시 한도 | workload Job active≤1/commit≤512MiB/CPU affinity1, normal100+cleanup20 cooperative, handshake5, host logical16MiB, explicit metadata read16MiB, freshness30; 현재 실행0/Blocked | 그대로 유지. controllerOutside가 비용 면제를 뜻하지 않는다. |
| (ii) 실제 관측·OS 계약 | G1은 빈 Job limits/ABI·Accounting/PID0·close를 기록. controller는 그 Job 밖. Windows active limit은 그 Job 소속 프로세스에 적용 | G2 child admission/cleanup/관리자의 한도 집행 증거가 아님. G1의 설정과 빈 기준선을 child 부하에서 측정한 peak로 표현하지 않는다. |
| (iii) 미채택 제안 | PJ-256 관리 Job, 관리actor 자체 birth containment, host-wide 관리+Git peak1, runpeak2/768MiB, RAM1.5GiB/disk64MiB reserve, M1 권고, Git6×5초 cap | 기존 확정 사실로 취급하지 않는다. 승인 없이는 해당 수치/위협모델을 채택하지 않는다. |
| (iv) 검증 불충분 | 실제 G2 Job-list ABI/오류/cleanup, process graph/outer Job, S5 동일SID·root identity, collector 독립성, PS 런타임, loaded Python/DLL, UNKNOWN/creator death/hang/OOM | BLOCKED/NOT_TESTED 유지. 합성 PASS는 OS proof가 아니다. |

공식 근거: [Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects), [Nested Jobs](https://learn.microsoft.com/en-us/windows/win32/procthread/nested-jobs), [Basic Limit 구조체](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_limit_information), [UpdateProcThreadAttribute](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-updateprocthreadattribute). 공개 문서를 읽었을 뿐 로컬 WinAPI를 호출하지 않았다. 문서 계약은 특정 Python adapter 통합의 검증을 대신하지 않는다.

## 4. launcher 없는 후보와 반증 경로

### A — 기존 controller를 신뢰의 기점으로, controller는 대상 Job 밖

순서 후보: 기존 controller의 image/source/권한·관리 비용·실패 책임 admission → controller가 Jw 생성 → 정확한512MiB/active1/affinity1/kill-on-close set/requery → STARTUPINFOEX Job List backing 준비 → Job List 생성에 의한 suspended helper → 동일 반환 handle 신원/membership 확인 → resume/READY/release/exit 확인 → process/thread·attribute 정리 → 마지막 Job handle close·영수증.

추가 launcher 프로세스는 없다. controller1+helper1이 동시에 있을 수 있다. **workload active1은 충족 후보지만 host 전체 active1 해석이면 충돌**한다. controller가 Jw 밖이라는 사실만으로 다른 상위 Job에도 안 속한다고 단정할 수 없다. 로컬 outer-job 조건과 생성 결과를 나중에 별도 검증해야 한다. 기존 G2 경로는 후보 코드이며 지금은 owner/native/entrypoint 모두 BLOCKED다.

관리actor가 Jm(active1/256MiB) 안에 있을 때와 달리, A에서 controller가 제한된 Jm에 속하지 않는다면 Jm을 helper가 상속하는 충돌은 생기지 않는다. controller가 순차적으로 peer workload Job을 소유할 수 있는 OS 구조 후보다. 다른 환경의 outer Job이나 child의 간접 생성은 여전히 조건부다. 512MiB는 Jw commit 한도이며 controller RAM/commit은 별도 미승인 관리 예산이다. 따라서 총768MiB, manager256MiB, CPU 전체1bit는 현재 보장되지 않는다. controller CPU/메모리/로그/수명을 별도 계상할 입력·센서·상한이 없으면 실행 admission은 NO-GO다.

last-handle kill은 Job 소속 process 종료 조건이며 증거 쓰기 완료·hard120초·알 수 없는 handle 회수를 약속하지 않는다. controller가 중단되면 OS가 닫는 자기 handle과 외부에 복제/상속된 handle을 구분해야 한다. unknown Create/Init/Delete, pin 실패, creator death, hang/OOM은 해결되지 않는다. Job은 ACL/SID/filesystem sandbox의 대체가 아니므로 같은 SID writer나 S5는 A에서도 남는다.

### B — 기존 제품 Worker를 장기 owner로 활용하는 미래 구조

Worker가 렌더와 결과 전송을 관리한다는 기존 책임 분리에 맞는 장기 방향이다. 기존 Worker가 별도 Job의 Blender를 생성부터 제한하면 새로운 상주 launcher는 불필요할 수 있다. 그러나 현 Windows 제품 경로는 ProcessBuilder 직접 실행이며 Job-list birth containment 구현/검증이 아니다. Linux cgroup 기능을 Windows로 재명명할 수 없다. 제품 Worker와 native adapter를 연결하는 새 구현·dependency·배포 승인, 장애/취소/복구·ACK 회귀가 필요하다.

따라서 **이번 PR의 최소 해결책으로 B 제품 변경을 권고하지 않는다**. C1/D2 이전에 Blender용 범용 native 격리까지 확대하면 원래 전송 안전성 목표에서 멀어진다. SourceSession owner와 process owner는 다른 책임이다. 이 선택은 제품 Windows isolation roadmap을 별도로 승인할 때 검토한다.

### C — 관리actor 자체의 birth containment를 반드시 요구

기존 controller도 생성되기 전부터 정확한 관리 Job/256MiB/CPU 제한이 필요하다면 이미 실행 중인 controller를 신뢰 root로 쓸 수 없다. 신뢰된 기존 parent/OS 배포 환경 또는 새 launcher/service가 먼저 있어야 한다. 그런 배포물이 현재 존재한다는 근거는 없다. 자기 자신을 나중에 Assign하는 것은 생성 전 제한 proof가 아니다. L+M+W의 actor 수·custody 인계·Job topology 문제도 [앞선 검토](g2-management-bootstrap-feasibility-159.md)대로 남는다. 이 조건에서는 현재 **NO-GO**이며 코드 복사나 prototype 추가가 답이 아니다.

| 항목 | A 기존 controller / Jw | B 제품 Worker / Blender | C 관리 birth containment 필수 |
|---|---|---|---|
| 추가 launcher | 불필요한 구조 후보 | 불필요할 수 있으나 제품 변경 필요 | 신뢰 parent 없으면 필요/NO-GO |
| Job512/active1/CPU1 | 대상에만 적용 후보, native 미검증 | 현재 Windows 제품은 미구현 | 관리/대상 topology와 새 비용 필요 |
| Create→Assign 빈틈 | Job List 후보로 회피, 실제 proof 없음 | 현 ProcessBuilder는 동등 proof 없음 | 신뢰 root에서도 Job List 등 검증 필요 |
| process 비용 | controller+helper2; controller는 공짜 아님 | Worker+Blender 및 runtime 비용 | L 겹치면3; 자동 peak2 불가 |
| UNKNOWN/죽음/hang/OOM | 미해결 P1 | 제품·OS 경계 별도 필요 | root를 추가해도 절대 보장 안 됨 |
| S5/collector 독립성 | 별도 P1 | 제품 workspace/원격권한 별도 | service만으로 자동 충족 아님 |

## 5. trusted controller의 필요한 의미와 결정 트리

여기서 신뢰란 단순히 '우리 Python 코드'라는 이름이 아니다. (1) 검토한 clean source와 실행 image·import/config provenance, (2) 실행 principal 및 권한 범위, (3) 누가 시작·승인·종료 책임을 지는지, (4) workload와 분리한 관리 CPU/RAM/파일/수명 비용, (5) Job/attribute/process handle의 단일 custody와 중복·상속 방지, (6) native 불명/증거 실패 시 fail-closed와 잔여 위험의 명시적 처분이 필요하다. loaded DLL/import와 mutable checkout의 TOCTOU를 파일 hash 하나로 완결 attestation했다고 할 수 없다. 이 조건들은 아직 모두 입증/승인된 상태가 아니다.

```mermaid
flowchart TD
 Q[관리 actor 자신의 생성 전 격리가 확정 요구인가] -->|예| C[신뢰된 parent 또는 배포 root 증거 요구]
 C -->|없음| N[현재 NO-GO]
 Q -->|미채택 제안| T[기존 controller 신뢰와 별도 관리 회계의 승인 여부]
 T -->|미승인| N
 T -->|명시 승인 후| A[추가 launcher 없는 A 후보]
 A --> G[ABI·Job List·cleanup·S5·증거 독립 gate]
 G -->|증거 부족| N
 G -->|별도 검증과 실행 승인 필요| R[제한 검증 검토 대상일 뿐 자동 실행 아님]
```

기존 요구를 변경하지 않은 현재 상태는 두 분기 모두 실행 NO-GO다. 차이는 A를 검토할 때 신규 root 인프라 개발을 먼저 필수화할 근거가 없다는 것이다. 문서화된 제품 신뢰 가정은 악성 관리자·동일SID 비협조 writer의 제외 동의가 아니므로 이들을 조용히 빼지 않는다.

## 6. G-A~G-D에서 실제 필요한 것

| gate | 현재 확보 | 부족한 artifact / 승인 전 조건 |
|---|---|---|
| G-A 생성/ABI | G1 child0 layout·limits·빈 기준선, Job List 미실행 코드·pure 모델 | 고정 Windows/runtime/provider와 outer Job 상태, 실제 생성 시 membership·limit·PI identity·단일 child·원시 ReturnLength. G1을 child proof로 승격 금지. 실제 시험은 별도 승인 필요. |
| G-B 장애/cleanup | firstFailure/UNKNOWN/attribute/custody의 정적·fake 근거 | 실제 init/update/create/delete 오류·종료·close, UNKNOWN·hang·OOM/creator death에서 보장 불가한 회수/receipt 범위의 사용자 처분. absolute120초/지속OOM 영수증은 인수조건으로 보장할 수 없음. |
| G-C 관리/소유 | G1 controllerOutside, 제품 trust source | A 신뢰 principal·관리 비용/센서/상한·owner 결정, S5 private parent와 같은SID writer 처리. Git 실행기는 미검증 G2 native를 독립 신뢰 근거로 쓸 수 없음. collector 필요성을 충족 못하면 collector/G2는 계속 차단. |
| G-D evidence/예산 | 고정 source manifest·30초·파일/read 계산의 pure 근거 | 실제 PS/Git/환경/clock·handoff/partial 실패·원장 저장 proof. M1/M2/M3, stream caps, 16MiB global ledger/S5 미결정. hash/marker는 writer 배제 인증이 아님. |

A는 새로운 trust principal이 논리적으로 꼭 필요한 것은 아니다. **기존 principal을 신뢰하기 위한 승인·독립 검토와 OS proof는 필요하다.** 같은SID 비협조 writer를 강하게 배제해야 하는 S5 요구를 유지하면서 기존 principal/ACL로 불가능하면 별도 principal/containment가 필요할 수 있다. 그런 권한·서비스를 이번 문서로 허용하지 않는다. 소스 collector는 독립 preflight gate로 남으며 G2 성공이 collector를 허가하지 않는다.

## 7. 사용자 결정 질문 두 개와 단일 권고

1. **관리 actor 자체 birth containment를 추가 필수조건으로 채택할 것인가, 아니면 기존 controller를 신뢰 root로 두고 workload만 생성부터 제한하는 A를 다음 검토 기준으로 삼을 것인가?** 권고는 A 검토다. 단 관리 상한/센서·owner와 잔여 실패 위험을 먼저 확정해야 하며 manager256MiB/새 프로세스/실행 승인을 포함하지 않는다. birth containment 필수라면 현재 NO-GO로 멈추고 독립 배포 root를 별도 과제로 승인해야 한다.
2. **C1/D2 선행 범위를 기존 controller 기반의 최소 G2 검증 gate로 한정할 것인가, 아니면 sameSID hostile writer까지 차단하는 범용 S5/독립 Git executor 구축을 선행할 것인가?** 권고는 위협을 지우지 않은 채 전자는 한정 gate의 조건부 검토, 후자는 별도 BLOCKED 과제로 유지하는 범위 결정이다. 현재 collector precondition을 우회하거나 같은SID 위협을 제외하는 승인은 아니다. 그 precondition 없이는 G2 실행 불가라면 이번 PR을 BLOCKED 상태로 정지해야 한다.

당장 권고하는 **단일 후속 방향은 A의 신뢰/회계·gate 범위를 사용자 결정으로 좁히는 아키텍처 결정**이다. 새 prototype/enum/launcher 개발을 권고하지 않는다. 결정 이후에만 기존 native 후보를 독립 리뷰·제한 OS proof 대상으로 삼을지 검토한다. C1은 파일 handle 수명/interrupt/consumer close의 검증이 핵심이고 Windows 범용 supervisor를 개발하는 것과 동일하지 않다. #205를 운영 executor 완성까지 무기한 늘리는 비용보다, 미충족 gate를 명시한 채 분리하는 편이 원래 #159 일정에 맞다. D2는 아직 승인·착수하지 않는다.

## 8. 정적 원장과 완료 경계

새 원장 `g2-trust-boundary-bc12b63d8be4-static.json`은 리뷰 식별자이며 실험 run이 아니다. 기존 원장25개(앞선24+bootstrap), 보고서11개(앞선10+bootstrap), tool11개·reviewed source5개의 byte hash를 보존 대조했다. 원격/base/clean·현재 turn만 관측한 사실과 해시 대조는 일반 repository/document 관리이며 OS containment 실험이 아니다. 초기 읽기 명령의 PowerShell 구문 오류는 파일을 읽기 전에 발생했고 수정된 읽기로 대조했다. suite/native 실패로 재분류하지 않는다.

새 코드/runner/test/config/제품/Gradle 변경0, 신규 suite/AST/합성0, 실제 PS/Git collector·OS child 실험·WinAPI/Job/G1/G2/helper/native·JVM/JUnit/Gradle·Blender/server/worker·설치/다운로드/서비스/ACL 변경0. 일반 Git 상태 확인·문서 commit만 허용 범위로 사용했다. G2 owner/entrypoint/native adapter 및 collector/I3 BLOCKED, PR205 Draft·미병합, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지. 실행·정책 채택·ready·merge·issue close·후속 자동 구현 없음.