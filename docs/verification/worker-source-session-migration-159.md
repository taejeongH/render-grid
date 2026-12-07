# 보호 Source session의 Worker 연결 설계와 단계별 도입안

## 문서의 지위와 권고

기준은 #202 squash main **`ddaa6565f2775f5a5934aa51458a94fe7de9a79c`**다. 이 문서는 **제안 계약과 다음 PR의 승인 조건**이다. 제품에 적용된 설계나 안전성 입증으로 읽지 않는다. 이번 변경은 이 파일과 README 링크뿐이며 제품/테스트/runner/config/Gradle/API/schema/evidence 변경0, 새 테스트/빌드/프로세스 실험/서비스 기동0이다. GitHub·Git 상태 조회와 문서 제출 외 네트워크 실험도 없다.

**A 전체 SHA 검증을 유지하고 B 제품 비권고를 유지한다. C1 제품 통합과 중복 SHA 제거는 HOLD다.** 권고하는 다음 최소 작업은 D1의 비활성 Source session API·capability 결과 설계에 한정한다. 지원되지 않는 플랫폼을 기존 Path로 조용히 우회하지 않으며, native I/O 종료와 영속 복구 계약이 갖춰지기 전 실제 Worker 업로드를 활성화하지 않는다. UI/서버 API/DB를 먼저 바꿀 이유는 현재 발견되지 않았다. #157/#159와 기존 Draft는 그대로 둔다.

## 1. 근거의 실제 범위

| 근거 | 확인된 사실 | 제품 연결에 사용할 수 없는 주장 |
|---|---|---|
| [#193 local 비용 probe](multipart-journal-hash-cost-followup-159.md) | 13,685,571B 파일에서 READY1+verify19=20F, save11/write10. JFR whole read273,711,420B, hash read duration155.488ms, inclusive verify567.027ms | WorkerApplication E2E, 비계측 순수 hash 비용, 물리 디스크/CPU/NIC 절감 |
| [#194 설계](repeated-sha-safety-design-159.md), [#195 B 대조](receipt-view-equivalence-159.md) | 호출 경계 분석과 B 비동등 반례, S_proven=0 | receipt decode나 duplicate ACK를 먼저 반환해도 동등하다는 주장 |
| [#196 플랫폼 검토](immutable-source-feasibility-159.md) | C1 handle/C2 snapshot/C3 checkpoint의 전제 비교 | 같은 handle 또는 read-only 속성이 절대 immutable이라는 주장 |
| [#197 Windows 시험](windows-read-handle-preflight-159.md) | 특정 Windows11/NTFS/Temurin에서 제한된 공유 거부 관측 | 모든 writer/mmap/관리자/파일시스템/OS로 일반화 |
| [#198 모델](protected-source-chain-159.md) | 자체 positional range 연결 | 당시 ImageIO decoder를 제품 parser 동등성으로 간주 |
| [#199 parser seam](output-validator-cursor-159.md) | 실제 PNG/EXR parser의 Path/channel 판정 대조와 caller 소유권 | Worker 호출부가 이미 channel을 사용한다는 주장 |
| [#200 수명](shared-channel-lifetime-159.md) | pre-interrupted 실제 read 진입의 channel-wide close, peer·claim 거부 | block된 native read 중 interrupt/close 재현 |
| [#201 HTTP](http-protected-source-lifetime-159.md) | 실제 loopback HTTP4요청, 취소 후500ms view close 미관측, 명시적 재구독 | 자동 재시도·제품 S3 복구·원격 ACK 동등성 |
| [#202 단일 owner](protected-source-owner-159.md) | 같은 handle의 실제 PNG/EXR parser/whole/part/HTTP와 producer-only 취소·cooperative drain·INVALID·새 generation 모델6항목 | 서버 prefix 수신 후 취소, native drain timeout, 실제 Worker journal/ACK/discard 안전성 |

#202 최초 run `012c68fa96b14481979c86d791b464e3`의 FAIL은 유지한다. 후속 `ae37806c034844f29ef96ff1e11e1a9a`는 producer gate 경계로 좁힌 PASS_NARROW_ONLY다. cancel 요청의 server prefix는 끝까지 NOT_OBSERVED였다. 범위를 바꾼 별도 성공을 이전 FAIL의 원인 확정이나 재분류로 사용하지 않는다. 이번 문서는 과거 수치를 읽기만 했고 새 PASS를 만들지 않았다.

## 2. 현재 제품 코드와 수명 지도

아래 링크는 전부 고정 main 기준이다. Source session 이름은 **제안 타입**이며 현재 제품 타입으로 존재하지 않는다.

| 순서 / 소스 | 현재 open·close·영속화·권한 책임 |
|---|---|
| [WorkerWorkspace L16](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/WorkerWorkspace.java#L16) | `.worker.lock`의 FileChannel/tryLock을 Worker 프로세스 수명으로 보유한다. 협조하는 Worker끼리의 디렉터리 중복 사용 방지이며 result 파일의 writer/다른 사용자/관리자/mmap 방어가 아니다. |
| [WorkerApplication L48](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/WorkerApplication.java#L48), [복구 gate L77](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/WorkerApplication.java#L77) | workspace/API/slot 수명을 열고 새 workerId 등록 후 SubmissionRecovery를 만든다. 첫 성공 heartbeat 또는 재연결 generation에서 recover하고 복구가 안전하지 않거나 보관 압력이 높으면 claim을 막는다. entry의 과거 workerId를 새 등록 ID로 덮지 않는다. |
| [render.py L64](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/resources/render/render.py#L64) | Blender `write_still`이 output/result에 쓴다. 이 코드에서 결과 파일의 별도 atomic publish/snapshot을 만들지는 않는다. journal JSON의 rename과 혼동하지 않는다. |
| [BlenderExecution L143](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L143), [종료 정리 L165](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L165) | process.waitFor와 조회 가능한 자식 종료 확인, memory scope stopAndAwait를 거친다. 다른 프로세스가 writer를 갖고 있지 않다는 전역 증거는 아니다. |
| [ready 호출 L228](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L228), [ResultJournal.ready L98](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L98) | 성공/비interrupt 조건에서 Path의 size와 새 InputStream whole SHA를 읽어 PENDING submission.json을 기록한다. EXR/PNG 구조 검사를 대신하지 않는다. |
| [entries L141 / verify L157](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L141), [hash L235](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L235) | entries는 submission JSON을 읽고 경로를 대조하며 자체 whole hash는 하지 않는다. verify는 링크/size/hash를 검사하고 hash는 Path를 새로 열어 끝까지 읽고 닫는다. |
| [LocalResultValidator L11](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/LocalResultValidator.java#L11), [OutputFileValidator L22/L32](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/output-validation/src/main/java/io/rendergrid/validation/OutputFileValidator.java#L22) | Worker는 여전히 Path→새 RandomAccessFile을 사용한다. validateChannel은 caller channel의 처음부터 독립 cursor로 같은 parser를 실행하고 caller position/close 소유권을 유지한다. |
| [MultipartReceiptStore L16](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java#L16) | load는 receipt 유무 확인 전 원본 verify. save도 load 이후 prior equality/plan/stage를 비교한다. duplicate ACK save의 noop도 검증 뒤다. recoverCompleted 역시 expected receipt를 load/검증한 뒤 제한된 정상 Complete recovery만 기록한다. |
| [MultipartReceipt.prepare L49](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java#L49) | Path로 별도 FileChannel을 열고 모든 part 범위를 한 번씩 읽어 SHA를 계산한다. 순서/offset/size/whole claim/Attempt 결합을 저장한다. close 후 upload는 다른 open이다. |
| [MultipartSubmission L15](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L15), [part 경계 L47](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L47) | 초기 verify·형식검사·load, PREPARED/AUTHORIZED/UPLOADING 저장, part 전 verify·현재 요청 예산·upload·ETag 저장, COMPLETE_STARTED 저장 후 Complete와 SERVER_VERIFIED 저장. 저장 자체의 원본 검증도 별도 시점이다. |
| [WorkerApiClient L292/L308](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java#L292) | 서명 URL/header/SHA/size 대조 후 ofInputStream supplier가 Path를 매번 새로 연다. partStream은 offset까지 건너뛰고 count를 제한한다. HttpClient/요청5초와 stream close의 의미는 session parent close와 다르다. |
| [SubmissionRecovery.submit L49](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L49), [finish L176](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L176) | submit 진입 verify, stage별 복구/요청 예산, FINISH_STARTED 선저장, 인증된 finalize/동일 Output 확인 후 FINAL_ACKNOWLEDGED 저장. store.save가 다시 원본을 검증한다. 정상 Multipart finalization은 NORMAL만 지원한다. |
| [recover L229 / ensureStopped L280](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L229) | PENDING은 submit에 들어간다. 다른 실행 phase는 PID/start로 이전 실행 종료 확인 후 recoverReady 또는 stop report를 한다. 일반 IOException은 원본 보존과 claim 차단이다. PENDING이 모든 외부 writer 부재를 증명하는 것은 아니다. |
| [writeDocument L217](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L217), [discard L195](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L195) | JSON은 temp→force(true)→atomic rename. Linux directory force가 있으나 Windows에서 같은 directory fsync를 주장하지 않는다. submission과 receipt 두 파일은 한 commit이 아니다. discard는 확정된 서버 처분 이후 로컬 전용 디렉터리를 삭제한다. |
| [취소 L351](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L351), [SubmissionRetry L53](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/worker/src/main/java/io/rendergrid/worker/SubmissionRetry.java#L53) | execution thread interrupt/download close, 제한된 transport/API 재시도와 cancel 검사가 있다. 단순 로컬 IOException을 transport 재시도로 둔갑시키지 않는다. |

```mermaid
flowchart TD
    A["renderer/조회 가능한 자식 종료"] --> B["ready: Path size/hash → PENDING"]
    B --> C["submit verify / stage별 receipt load"]
    C --> D["Path parser / 별도 plan channel"]
    D --> E["각 part: verify → Path stream → ETag save/verify"]
    E --> F["COMPLETE_STARTED → server Complete/exact version → SERVER_VERIFIED"]
    F --> G["FINISH_STARTED → 현재 권한 finalize → ACK 저장"]
    G --> H["확정 처분 뒤 discard"]
    C --> R["불명 결과: 지정 status 또는 HELD/원본 보존"]
    R --> C
```

## 3. whole SHA 호출 수: 같은 이름이어도 범위가 다르다

F=파일 크기, n=part 수, P=형식 parser가 읽는 논리 byte다. 아래는 **코드에서 유도한 호출 수**다. 측정한 속도·물리 I/O가 아니며 short-circuit 오류/재전송/추가 요청은 별도다.

| 범위 / 전제 | whole hash 횟수 | 추가 원본 읽기 |
|---|---:|---|
| fresh `MultipartSubmission.transfer`만, receipt 없음, 전체 part 한 번 성공 | **2n+7 verify** | prepare range digest F + upload F + parser P → 총 `(2n+9)F+P` |
| ready부터 fresh NORMAL submit/finish/ACK/discard, 기존 PUT/MP 없음, 첫 check=NORMAL, retry0 | 위 수에 ready1 + submit 진입 verify1 + finish intent save1 + ACK save1. **whole hash 2n+11**(verify는2n+10) | transfer의 추가2F+P를 더하면 `(2n+13)F+P`. 로그·JSON I/O 제외 |
| #193 실제 local probe | **READY1+verify19=20F**. source-derived verify식으로는 해당 scripted 흐름2n+13 | range prepare F 별도. 실제 네트워크 업로드가 아닌 local probe이므로 위 fresh 제품 경로와 동일하다고 하지 않음 |

transfer의 상수7은 초기 verify/load/PREPARED save/AUTHORIZED save/UPLOADING save의5와 COMPLETE_STARTED/SERVER_VERIFIED save의2다. part 전 verify와 성공 ETag save/load가 각각n이다. save11이라는 probe 수치를 모든 submit 경로의 save 횟수로 고정하지 않는다. n=3인 단순 fresh 제품 가정은 transfer verify13, 외부 submit·finish를 포함한 verify16+ready1=whole17F이며, probe20F와 같은 수가 아니다.

재개 경로도 따로 센다. 다음 수는 **현재 enum 목적2개(NORMAL/CANDIDATE)를 순회하고 NORMAL만 존재하며, 별도 정책 오류·retry0인 한 번의 submit**을 가정한다. ready는 이미 있으므로 제외한다.

| receipt로 submit 재진입 | whole verify 경계 | 정적 계수 / 유의점 |
|---|---|---|
| SERVER_VERIFIED | 진입1 + purpose load2 + retry lambda load1 + FINISH_STARTED save1 + ACK save1 | **6회**. transfer/plan/upload 반복 없음 |
| FINISH_STARTED | 진입1 + purpose load2 + retry lambda load1 + ACK save1 | **5회**. 인증된 finish 재요청/동일 Output 판단은 필요 |
| FINAL_ACKNOWLEDGED | 진입1 + purpose load2 + retry lambda load1 | **4회** 뒤 finish의 조기 반환과 discard. duplicate save의 별도 verify를 추가로 호출했다면 다시 더함 |
| COMPLETE_STARTED, 이미 held=true | 진입1 + NORMAL load1 + held 재load1 + recoverCompleted의load1 + CANDIDATE load1 + lambda load1 + finish/ACK save2 | **8회**, status 성공/정확 binding/현재 권한이 성립한 경우만. held=false이면 hold save의verify1을 더해9회 |
| UPLOADING 미완료 part 있음 | 위 고정식으로 합치지 않음 | 전송 전 기존 receipt 검사, purpose load, lambda load, transfer load, 누락part별 전후verify, URL 재허가/Complete 결과에 따라 달라짐. 성공 ETag가 있는 part는 skip하되 기존 검사 생략 아님 |
| transport retry / 원본 mismatch / 취소 / 삭제 | 도달한 경계만 합산 | retry loop 밖의 진입verify를 매 attempt로 중복 계산하지 않는다. 원본 mismatch는 size/link short-circuit로 hash까지 못 갈 수도 있다. 횟수는 trace 없으면 UNKNOWN |

D2에서는 이 호출 위치와 횟수를 그대로 보존해야 한다. 같은 handle을 재사용하더라도 각 whole verify마다 F를 다시 읽는다. #202 모델의 `3F+P`는 journal·현재 권한·모든 receipt checkpoint를 제외한 장난감 정상 경로이며 제품 비용 절감량이 아니다. 향후 계측도 `WHOLE_SHA`, `PART_SHA`, parser, HTTP source read, JSON force, wire를 분리해야 한다.

## 4. 제안 계약: Source session은 한 제출 세대의 로컬 자원

### 4.1 소유자와 획득 시점

권고 scope는 **한 ResultJournal.Entry의 한 로컬 output generation에 대한 한 submission/recovery invocation**이다. Job 전체나 Worker 프로세스 전체에 하나를 공유하지 않는다. part마다 owner를 새로 만들지 않고 SubmissionRecovery의 제출 coordinator가 최종 close 책임을 가진다. renderer 실행의 FileChannel이나 서버 TX/HTTP 응답객체가 owner가 되지 않는다.

첫 구현에서는 ready를 바꾸지 않는 편을 권고한다. 기존 순서로 renderer/조회 가능한 자식·memory scope 종료를 확인하고 ready를 영속화한 다음, submit 진입 시 보호 handle을 연다. handle의 size/whole SHA를 **기존 PENDING 값과 다시 대조**하고 실제 parser 결과도 일치해야 한다. 이 추가 gate는 기존 검증 횟수 제거의 근거가 아니다. 나중에 ready 자체를 같은 handle로 게시하는 것은 별도 변경이다. 두 방식을 한 PR에서 동시에 바꾸지 않는다.

`.worker.lock`만으로 writer 배타성을 가정하지 않는다. 보호 open이 기존 writer/mapping 때문에 거부되면 그 writer를 강제 종료하거나 Path로 우회하지 않는다. close되지 않은 renderer/알 수 없는 source 소유권/해시 mismatch는 전송 전 보류다. 현재 `ensureStopped`가 PENDING과 다른 phase를 다루는 정책을 몰래 바꾸지 않으며, 외부 writer 부재를 PENDING의 의미에 추가하지 않는다.

Owner는 Path가 아니라 caller가 연 channel과 immutable binding(Entry의 attempt/round/fingerprint/purpose/size/whole claim)을 보유한다. Path는 보호 open과 최종 로컬 정리 경계에서만 coordinator가 취급한다. local generation은 프로세스 내 객체·수명 식별이며 서버 executionRound와 다르다. 새 프로세스/새 owner는 반드시 새 generation이다. identityHashCode나 fileKey/size/mtime을 재시작 가능한 검증 token으로 쓰지 않는다.

### 4.2 최소 seam과 플랫폼 gate

제안되는 최소 연산은 acquireView(offset,count,purpose), validateFormat, verifyWhole(entry), digestRange, invalidate(firstCause), beginDrain/close(deadline)다. 아직 새 public API를 확정한 것은 아니다. parser는 기존 `validateChannel`에 전달하고 규칙/endianness/EOF/error code를 복제하지 않는다. HTTP supplier와 range digest는 같은 owner의 positional view를 받는다. caller position 불변, bounded length, stream.close와 parent.close 분리 계약이 필요하다.

| 실행 선택 | 정책 제안 |
|---|---|
| 기존 기본 경로 | HTTP_DISK/PULL/S3 TEST OFF와 기존 Path+full SHA를 그대로 유지. 기능 선택 전부터 legacy로 시작한 작업은 기존 정책을 따른다. 이를 “보호 실패 fallback”이라고 부르지 않는다. |
| 보호 session을 명시적으로 요구한 작업 | capability 미지원/보호 획득 실패/INVALID이면 원본 보존·새 전송 금지. mid-flight 자동 legacy/HTTP/PUT 전환 금지 |
| Windows local NTFS + 지정 JDK/provider | #197~#202 근거의 출발점일 뿐 runtime capability 확인이 필요. `ExtendedOpenOption`의 vendor/module 의존을 제품에 넣는 별도 승인이 선행해야 함 |
| Linux/다른 JDK/FS/네트워크 share | FileLock/read-only 권한을 NOSHARE와 동등하다고 보지 않음. 해당 보호 mode는 UNSUPPORTED/HOLD. Linux용 별도 불변성 보장 없이 지원 선언 금지 |

D1은 generic owner 계약과 capability 결과만 먼저 도입할 수 있다. 실제 Windows opener는 `jdk.unsupported` 필요 여부·지원 JDK 범위·배포 runtime image를 리뷰하기 전 연결하지 않는다. reflection/JNA/PATH 변경으로 gate를 우회하지 않는다. 다른 OS를 지원하지 못해도 기존 A 경로를 전역 중단시키지 않되, 보호 mode에서 실패한 기존 결과를 자동으로 A로 되돌리지 않는다.

### 4.3 재시작 fallback을 막는 영속 간극

현재 journal에는 source 보호 mode를 영속적으로 요구했다는 표식이 없다. memory session만 실패시킨 뒤 재시작하면 기존 PENDING가 기본 Path 경로로 다시 들어갈 수 있다. **실제 protected 제품 activation 전에 이 간극을 해결해야 한다.** 아직 receipt가 없는 시점도 포함한다. 단순 receipt.held만으로 충분하다고 가정하지 않는다.

권고는 D4a에서 최소한의 버전 있는 로컬 intent를 검토하는 것이다. 예를 들어 해당 output이 protected 재진입을 요구하는지와 고정 entry binding을 영속화하되, channel identity/메모리 Proof를 영속화하지 않는다. 필드·파일명·포맷은 미확정이다. 기존 구형 Entry/receipt와 새 intent의 순서·torn write/unknown version/missing marker 정책을 먼저 결정해야 한다. 해석 불가하면 보존하며 새 Create/기본경로 fallback을 하지 않는다. DB/서버 schema 추가는 현재 필요 근거가 없다.

## 5. 검증과 권한은 서로 다른 증거

| 증거 | 제안 책임 / 수명 | 영속성 | 승인하지 못하는 것 |
|---|---|---|---|
| local generation / channel reference | 한 owner의 모든 consumer를 같은 객체에 연결 | scratch-only, restart 무효 | OS file identity·절대 snapshot·서버 권한 |
| Entry size/whole SHA | ready의 claim과 각 기존 checkpoint의 full 재읽기 대조 | 기존 submission.json | 유효 format/과거 변경 없음/미래 불변 |
| parser format | 실제 제품 parser, 동일 channel에서 expected format 대조 | 기존 entry format과 비교, session 결과는 scratch | whole-file digest/픽셀 전체 정확성/ACK |
| range SHA/순서/size | 같은 handle의 plan, immutable part binding | 기존 MultipartReceipt | whole SHA와 COMPOSITE의 동치 |
| body EOF/count/digest | 특정 supplier view의 로컬 완료 token. source ACTIVE 여부를 사용 시 재검사 | scratch-only | socket 전송 완료/원격 저장 성공 |
| HTTP 성공 + part ETag | 정확한 part/manifest에 결합하고 기존 save force/rename 완료 뒤 성공으로 기록 | 기존 part receipt | ETag=whole SHA, 미영속 응답의 crash 안전성 |
| Complete/HEAD version+COMPOSITE | 기존 서버 proof chain과 exact version pin | DB transfer + 로컬 receipt | COMPOSITE=whole SHA, latest 추측 |
| 관리 Worker whole SHA | Worker 신뢰 경계 유지, 서버 full GET 재검증을 추가하지 않음 | 기존 claim/proof origin | 악성 Worker 방어 완료 |
| lease/fence/owner/round/fingerprint | 서버가 authorize/상태 조회/finalize 시 현재 정책으로 판정 | 서버 도메인 상태 | local token을 보고 만료 Lease 복원 |
| FINAL_ACK / 확정 처분 | 서버가 동일 transfer/version/result를 승인하고 로컬 ACK가 durable | 기존 receipt/처분 | future.cancel이나 단순 HTTP body 완료를 ACK로 대체 |

[서버 source 검사 L81](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferPutService.java#L81), [Multipart status L70](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferMultipartService.java#L70), [finalize L53/lock L86](https://github.com/taejeongH/render-grid/blob/ddaa6565f2775f5a5934aa51458a94fe7de9a79c/server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferFinalizeService.java#L53)의 현재 Project→Job lock·검증·멱등 예외 규칙을 유지한다. status 성공은 권한 예약이 아니고 finalize는 독립 TX에서 다시 판단한다. 현재 status는 POST로 binding을 받는 read-only 의미의 operation이며 새 GET API를 만들 필요는 없다. 네트워크 I/O를 DB TX 안으로 옮기지 않는다. Completed replay 허용 여부도 기존 서버 계약을 따른다.

## 6. 수명·동시성·오류 제안

| state | 신규 format/hash/view/서명 URL 요청 | 기존 consumer·Proof | 다음 전이 |
|---|---|---|---|
| ACTIVE | 동일 Entry/source binding과 현재 요청 budget 확인 후 가능 | 매 사용 시 generation/state 재검사. Proof 재사용으로 full SHA checkpoint 생략 금지 | DRAINING 또는 INVALID |
| DRAINING | 신규 작업·view·Proof 사용 금지 | 이미 발급된 read의 종료를 추적. policy에 따라 cooperative read 완료/명시 close. 원격 ACK 처리와 별도 | consumer·active I/O0 확인 후 CLOSED; 실패 시 INVALID |
| INVALID | 모두 거부. 새 presign/part retry/implicit reopen 금지 | 과거 성공 Proof도 폐기. in-flight HTTP가 원격에 남긴 bytes는 취소됐다고 주장하지 않음 | 정리 확인 후 CLOSED; 원본/기록 보존 |
| CLOSED | 모두 거부 | 객체를 되살리지 않음 | 명시적 새 invocation/generation에서만 새 보호 open과 전체 재검증 |

acquireView와 “발급 중단”은 한 짧은 owner lock에서 직렬화한다. 실제 parser/hash/channel read/HTTP callback을 그 lock 안에서 수행하지 않는다. active operation 등록과 release를 finally로 대칭화한다. diagnostics는 gate의 View.read monitor를 잡지 않는 best-effort snapshot으로 수집하고, 그 snapshot을 업무 승인에 쓰지 않는다. source firstFailure는 최초 원인으로 보존하고 close/정리 실패는 suppressed로 남긴다. 기존 HTTP 오류 응답 의미를 바꾸지 않는다.

View.close는 view 수명만 끝낸다. `future.cancel(true)`는 요청 취소 신호이며 stream 자동 close나 parent close 확인이 아니다. subscriber/view 목록을 owner가 추적하고 정상 EOF/오류/취소 각각에 release 책임을 가진다. 동일 publisher의 재구독은 새 offset cursor와 EOF/digest 상태로 시작한다. 병렬 part를 당장 허용할 이유는 없으므로 첫 제품 후보는 직렬 part에 한정한다. HttpClient의 자동 재구독도 supplier를 다시 호출할 수 있으므로 명시적 replay 테스트만으로 전부 안전하다고 판단하지 않는다.

### native I/O 종료는 아직 hard gate

`FileChannel`은 InterruptibleChannel이다. 자기 read thread를 interrupt해도 공유 channel 전체가 닫힐 수 있다. 다른 consumer의 성공 token도 폐기해야 한다. 취소 신호를 잠시 지우고 재시도하거나 IOException을 WorkerTransportException으로 바꿔 새 upload를 시작하지 않는다.

#202의 cooperative drain은 read가 native I/O에서 block되지 않은 경우다. synchronized View.read의 monitor를 close가 기다리는 구조에서는 close 자체가 deadline을 확인하기 전에 막힐 수 있다. owner lock 밖의 `channel.close()`도 native provider가 언제 반환할지 이번 근거로 보장할 수 없다. **5초 timer를 작성했다는 이유로 termination bound가 입증됐다고 하지 않는다.**

| 대안 | 장점 | 남는 위험 / 판단 |
|---|---|---|
| 단일 shared channel + active I/O 추적 | 한 바이트 identity와 단순 positional view | interrupt 전파가 전체 source에 영향. native 종료·모든 consumer release 증거 전 활성화 HOLD |
| 전용 I/O executor + 협조적 cancel | Worker execution thread의 무조건 interrupt와 정상 source I/O를 분리 가능 | HttpClient의 내부 취소/interrupt까지 통제된다는 뜻 아님. raw I/O 오류에는 전체 INVALID 필요 |
| view별 별도 channel | 한 view의 interrupt 영향 축소 가능 | Path 재open이면 byte identity 재획득 문제. Java 공개 API로 동일 handle의 안정적 복제/공유 제한을 동일하게 보장한다는 근거 없음. 별도 C 후보이며 자동 대안 아님 |
| supervisor deadline 뒤 fail-closed | coordinator가 무한히 다음 업무를 승인하지 않게 할 수 있음 | 원본·receipt 보존/claim 차단은 가능하나 실제 I/O·handle 종료를 허위로 보고하면 안 됨. 프로세스 종료 정책 변경은 별도 승인 필요 |

권고는 직렬 consumer와 active I/O 추적, source-wide INVALID를 최소 계약으로 삼되 **안전한 close가 입증될 때까지 worker activation을 막는 것**이다. native block을 억지 대용량·공유디스크 시험으로 만들지 않는다. 단일 channel의 장점보다 장애 격리 요구가 크면 C1을 No-Go로 남기는 선택지도 유지한다.

## 7. 실패·복구·정리 순서 matrix

| 경합/장애 | 필요한 처리 순서와 보존 불변식 | 검증 gate |
|---|---|---|
| format/hash 중 source 변경·IO 오류 | firstFailure→INVALID→모든 새 작업/기존 Proof 거부. full hash 실패를 transport retry로 바꾸지 않음 | 동시 변조/ABA·기존 writer/mmap/reparse·정상 예외 비교 REQUIRED |
| future cancel vs part 성공 응답 | cancel 신호→subscriber/view 종료 관측→현재 서버 처분/정확 part 응답 구분. 성공 ETag가 있으면 기존 intent·원본 검증·durable save 규칙 유지. response 없음은 성공으로 추정하지 않음 | 실제 Worker 취소/receipt save 경합 REQUIRED. #202 producer-only로 대체 금지 |
| source INVALID vs 늦은 HTTP 성공 | local Proof는 폐기하되 원격 bytes/ETag를 지웠다고 하지 않음. 무조건 ACK/discard 금지. 새 generation·전체 재검증과 기존 binding/서버 권한 판단 후에만 회복 | late callback/owner close 및 no-new-Create trace REQUIRED |
| part 성공, ETag 저장 전 crash | 이전 uploadId/part/size/SHA와 성공 여부를 기존 프로토콜로 판정. 임의 새 Create/다른 전송 방식 금지 | 기존 bounded part restart 근거를 유지하고 session 결합 후 실제 회귀 REQUIRED |
| Complete 응답 불명 | COMPLETE_STARTED intent 유지, 특정 NORMAL authenticated status→동일 manifest/version/COMPOSITE 대조→recoverCompleted. 거부/불명은 HELD. latest HEAD/전체 GET/무조건 Complete 재시도 금지 | real SeaweedFS4.55/PG exact-version chain와 현재 권한 회귀 REQUIRED |
| status 후 권한 상실 | local source가 유효해도 finalize 거부를 존중. 새 attempt/round로 token 이동 금지 | #184~#187/#185/#186의 cancel·lease·round 근거를 session 추가 뒤 회귀 REQUIRED |
| finalize commit 뒤 ACK 유실 | FINISH_STARTED 유지→기존 인증된 finish/동일 Output replay→durable FINAL_ACK. 불명 DB commit을 성공으로 추정하지 않음 | 실제 response loss/restart + Output1/시각/rowVersion/SHA REQUIRED |
| ACK와 cancel 동시에 발생 | 모든 callback 관측·서버 처분을 직렬화. 로컬 cancel만 보고 성공/삭제를 결정하지 않음. source를 닫아도 영속 ACK는 취소되지 않음 | 실제 프로토콜 경합 REQUIRED, 로컬 모델은 불충분 |
| ACK 뒤 local close/discard | 새 consumer 차단→I/O/view 종료→handle close→기존 authoritative 처분과 entry/디렉터리 소유권 재확인→기존 discard. close 실패나 path 소유권 모호함은 보존, 삭제 성공으로 위장 금지 | Windows NOSHARE_DELETE와 삭제 경합·재시작 cleanup REQUIRED |
| 보호 mode 선택 뒤 receipt 전 crash | durable source-mode intent가 없으면 legacy 재진입을 막을 근거 부족 | **D4a 선행 blocker**. 기존 JSON 포맷에 임의 필드 추가 승인 아님 |
| Worker 재등록/재시작 | memory generation 전부 무효. 새 protected open, 기존 Entry workerId/secret/round/fingerprint·full SHA/size·receipt를 유지해 재검사. 새 workerId로 옛 lease 복원 금지 | source-mode marker torn write, unknown version, 두 store/작업공간 경쟁 REQUIRED |

원본 파일의 임의 age/listing/DB row 부재를 정리 승인으로 사용하지 않는다. source handle 종료는 S3 version 정리 권한이 아니다. 확정 Output의 exact version과 HELD ownership handoff, 운영 권한/version 보존 gate는 별도 BLOCKED 상태를 유지한다. S3 Delete/Abort/GC 실행은 이 계획의 범위도 아니다.

close와 discard 사이에는 Path 재바인딩 위험이 남는다. `.worker.lock`과 현재 directory 검사는 동일 사용자 악성 writer/관리자 방어의 완전한 증거가 아니다. 첫 지원 위협모델을 관리 Worker의 통제된 로컬 workspace로 제한할지 사용자가 결정해야 한다. 더 강한 공격자에 대한 원자적 delete identity가 필요하면 별도 OS API·정책 검토가 선행이며 이번 최소안에서 보장하지 않는다.

## 8. 최소 PR 단계와 의존성

아래는 **향후 별도 승인할 작업 목록**이며 이번에 실행하지 않는다. 실제 migration은 각 단계가 review 가능한 diff와 회귀를 갖춰야 한다. 모든 단계에서 기존 full SHA 호출·저널 저장 순서·HTTP_DISK/PULL·S3 TEST OFF를 유지한다.

| 단계 | 최소 범위·수정 모듈 제안 | 검증·지표·Go/No-Go | 롤백 경계 |
|---|---|---|---|
| **D1: 비활성 owner API/capability** | worker 내부의 caller-owned channel/view/invalidation 책임과 capability 결과. output-validation core에 OS 옵션을 추가하지 않음. 실제 opener/JDK 확장 승인과 Windows/Linux 미지원 분리. 아직 product call site 연결 없음 | tiny fixtures에서 실제 parser 계약/원인·close 소유권, UNSUPPORTED가 legacy fallback으로 번지지 않음. OS/JDK/provider/firstCause 기록. 안전 close/플랫폼 표가 불명확하면 활성화 No-Go | 호출되지 않는 seam 제거 가능. 기존 데이터 변환 없음 |
| **D2: parser/whole/part 한 session** | ResultJournal hash/LocalResultValidator/MultipartReceipt.prepare의 작은 overload 또는 reader 인자. 기존 Path API 유지. Store의 행동 전 verify 위치/횟수 그대로, session에서도 매번 전체 SHA 재읽음. 아직 실제 Worker 전송에서 비활성 | Path와 같은 format/예외/whole·range 값, 각 caller verify 호출수 동일, 재open0, cursor/세대 거부. 여전히 source trust/권한 입증 아님 | source mode 선택 전만 legacy로 배포 유지. 도중 자동 Path 우회 금지 |
| **D3: 실제 publisher/session** | WorkerApiClient supplier에 session view를 전달하는 별도 경로, subscription/view 등록·cancel/drain, MultipartSubmission 요청 전 current budget·binding 유지 | 실제 작은 정상/취소/response loss, 단일 part 반복·URL expiry·late completion, callback별 bytes/EOF/close. native drain/권한 회귀 불충분이면 제품 활성화 No-Go | 새 작업 선택을 끄고 기존 protected receipt는 동일 보호 recovery로 보존. 조용한 PUT/HTTP fallback 금지 |
| **D4a: 영속 mode·재진입 guard** | 최소 로컬 intent 포맷 검토, 보호 선택부터 network 전 durable 요구, unknown/torn record fail closed. 메모리 generation/Proof 영속화 금지 | 구형 기록 호환/새 기록 두 파일 원자성 간극/crash-before-receipt/설정 OFF 재진입/새 workerId. 모드 유실 가능하면 No-Go | reader가 인식 못하는 새 intent를 legacy로 무시하지 않음. 구버전 binary로 무조건 다운그레이드 금지 |
| **D4b: finish/ACK/discard lifetime** | SubmissionRecovery가 entry별 owner 수명 소유, 인증된 status/finish/ACK 저장과 view drain/parent close/local discard 순서 연결. 필요하면 BlenderExecution 호출부에 작은 소유권 전달 | ACK 유실/commit-unknown 대역·실제 구분, close 실패·cancel+ACK·삭제/재할당·claim gate. old worker identity 보존. native stuck I/O에 정리 성공 허위 보고0 | 보호 mode 신규 진입 OFF, 미완료 기록 읽기·보존/운영 절차는 남김. 원본 강제 청소 금지 |
| **D5: 실제 장애 회귀 후 비용 평가** | 생산자/영속성 통합이 입증된 뒤 실제 Worker+Blender/PG/SeaweedFS 소형 경로. 이후에만 독립 성능 계획과 중복 verify 감축 제안 | exact version/whole SHA/COMPOSITE/Output1, restart/cancel/retry/timeout/순서 계측. performance는 같은 입력·AB 순서·warmup·N을 별도 승인. 작은 N으로 p95/보편 절감 주장 금지 | 실패 시 A 유지와 원본 보존. native/권한 gate 우회 금지 |

**코드 리뷰 순서와 활성화 순서는 다르다.** D1→D2 이후 D3 API를 비활성으로 리뷰할 수는 있지만, 실제 network 연결은 D4a와 D4b의 복구·cleanup 계약에 의존한다. 권고 활성화 순서는 **D1 → D2 → D4a → (D3+D4b의 상호 검증) → D5**다. D3/D4를 무리한 큰 PR로 합치지 않는다. 둘을 분리하면 D3는 호출 비활성으로 제출하고, D4b가 갖춰지기 전 runtime flag를 켜지 않는 명시적 gate가 필요하다. source-mode marker가 불필요하다고 결정하려면 restart 후 silent fallback이 없다는 동등한 근거를 먼저 제시해야 한다.

### 모든 구현 PR의 승인 체크리스트

- 제품 적용 위협모델·지원 OS/FS/JDK와 UNSUPPORTED 처분, `jdk.unsupported`의 생산 배포 의존 허용 여부가 결정됐는가?
- 같은 channel은 snapshot이 아니라는 한계, hardlink/symlink/mmap/기존 writer/ABA, source close 뒤 path ownership 위험을 명시했는가?
- 기존 full SHA checkpoint·format/error·receipt equality/force/rename·API timeout·현재 자격/lock 순서가 유지되는가?
- 로컬 Proof와 durable ETag/version/COMPOSITE/ACK를 분리하고 unknown 결과를 HELD로 보존하는가?
- phase별 실제 도달 여부와 native-block 미재현을 구분하며, 보이지 않은 byte/CPU/wire를 null/NO_SENSOR로 남기는가?
- 신규 mode가 crash/설정 OFF/구버전 실행 뒤 legacy fallback으로 바뀌지 않는가? ACK/discard 전 source 종료가 실제 확인되는가?
- 제품 도입/검증 감축/운영 S3/GC는 각각 별도 승인이라는 gate가 있는가?

## 9. 다음 검증의 안전 예산과 남은 결정

**이번에는 아래 검증을 하나도 실행하지 않았다.** D1/D2의 첫 제안은 3B~64KiB 자기 fixture, host/logical read≤16MiB, JVM heap128MiB, Job512MiB/CPU1/active1, 총120초·latch≤5초 수준이다. compiler/Gradle 비용을 별도 산정하고 공용 daemon을 재사용하지 않는다. 첫 예상 밖 실패는 immutable 원장으로 남기고 자동 반복하지 않는다. 지정 runtime/provider 확인, python -B/clean source, PID/start/Job membership, 비소유 프로세스·기존 evidence 보호가 필요하다.

D3/D4/D5의 실제 Worker/S3/PG 실험은 이 소형 예산으로 자동 승인되지 않는다. 선행 소유 UUID loopback/PG17/SeaweedFS4.55/Windows Job, 600초·host128MiB·process tree3GiB 등의 기존 근거를 참고해 **실제 fixture·재시작·동시 version 증폭까지 별도로 capacity model을 산정하고 승인**해야 한다. #192의256MiB capacity BLOCKED를 해제하거나2GiB host 예산을 승인한 것으로 읽지 않는다. 대형 EXR/OS 변형/멀티 part 성능은 각 독립 gate다. 금지된 권한·버전삭제 공격/GC/관리 설정 우회는 계속 범위 밖이다.

리뷰에서 결정할 핵심은 네 가지다.

1. **Windows 한정 opt-in부터 갈 것인가:** 권고는 그렇지만 지정 JDK 확장 의존 승인이 먼저다. Linux에는 이름만 같은 보호 기능을 제공하지 않는다.
2. **native close의 입증 한계를 허용할 수 있는가:** 허용하지 못하면 C1을 보류/No-Go로 남기고 A를 유지한다. 프로세스 종료를 안전 close의 대체 증거로 몰래 도입하지 않는다.
3. **보호 mode 요구를 로컬에 어떻게 영속화할 것인가:** 이 결정 전 runtime network 활성화 금지. 기존 JSON을 임의 변경하는 PR은 승인하지 않는다.
4. **첫 효과 목표가 무엇인가:** 우선 바이트 identity/수명 연결과 기존 검증의 보존이다. source open 수 감소 가능성과 전체 SHA read 감소는 다른 목표다. 후자는 D5의 독립 안전성·측정 승인 전에는0건 적용한다.

권장 다음 한 작업은 **D1의 비활성 owner API와 capability/오류 계약을 작은 PR로 검토하는 것**이다. 이 문서 승인만으로 제품 Windows opener, Worker 연결, 새 실험, verify 감축을 시작하지 않는다. 이번 산출물을 Draft로 제출하고 리뷰를 기다린다.
