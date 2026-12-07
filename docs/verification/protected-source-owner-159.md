# 단일 보호 Source owner: parser·SHA·범위·HTTP 연결 TEST

> **별도 승인 후속 실행:** 최초 FAIL은 아래에 그대로 보존한다. 새 run `ae37806c034844f29ef96ff1e11e1a9a`는 취소 경계를 producer gate로 명시적으로 한정해 PASS_NARROW_ONLY였다. [후속 보완 절](#후속-보완과-별도-승인-실행)과 [새 JSON](protected-source-owner-159-followup-evidence.json)을 참조한다. 서버 prefix 수신은 NOT_OBSERVED였고 C1 제품 통합은 여전히 HOLD다.

## 현재 판단

**전체 실행 FAIL. 정상 PNG/EXR 연결 2개 시나리오는 제한된 실제 관측에 성공했지만 취소 사전 handshake에서 중단했다. C1 제품 통합·SHA 검증 감축 HOLD를 유지한다.** 실패 뒤 재실행이나 소스 수정은 하지 않았다. 제품 Worker/서버/parser/DB/API/config/Gradle 의존성/검증 횟수 변경0이다. A 전체 SHA 유지, B 비권고, #157/#159 OPEN이다.

이번에 확인한 것은 “하나의 살아 있는 FileChannel 인스턴스를 실제 제품 parser·whole SHA·범위 digest·실제 HttpClient body supplier에 전달할 수 있다”는 작은 정상 경로다. 취소·원본 변경·재시작·동시 close까지 안전하다는 결론은 아니다. 메모리의 expected fixture SHA는 저널 인증이나 서버 ACK가 아니다.

## 기반과 증거 구분

| 선행 근거 | 실제 입증 범위 | 이번 판단에 사용한 방식 |
|---|---|---|
| [#193 비용 probe](multipart-journal-hash-cost-followup-159.md) | 약13MiB local TEST에서20F/verify19, receipt save11. 실제 WorkerApplication E2E 아님 | 비용 문제의 출발점. 이번 작은 실행 시간과 합치지 않음 |
| [#194/#195 판단](repeated-sha-safety-design-159.md) | 호출/안전 분석, B 반례·S_proven=0 | A 유지와 검증 감축 미승인을 유지 |
| [#196 설계](immutable-source-feasibility-159.md) | C1/C2/C3의 플랫폼·위협모델 분석 | handle을 snapshot으로 간주하지 않음 |
| [#197 Windows 시험](windows-read-handle-preflight-159.md) | 지정 NTFS/Temurin의 작은 공유 제한 결과 | 보호 획득 전 기존 writer/mapping 등 미확정 범위 확대 안 함 |
| [#198 연결 모델](protected-source-chain-159.md) | 자체 positional view와 synthetic PNG 모델 | 제품 parser 동등성으로 사용하지 않음 |
| [#199 parser seam](output-validator-cursor-159.md) | 실제 Path/channel parser 판정 비교 | 이번에도 **실제 validateChannel** 호출 |
| [#200 수명](shared-channel-lifetime-159.md) | 실제 parser와 view10항목. pre-interrupt read-entry의 공유 channel close | invalidation의 필요 근거. blocked native read 재현 아님 |
| [#201 HTTP](http-protected-source-lifetime-159.md) | 실제 HTTP4요청, cancel 후500ms stream close 미관측, 명시적 재구독 | 취소와 owner close를 분리. 이번 취소 실패를 과거 PASS로 대체하지 않음 |

main은 #201 squash **`96937540dc8514a5727d02143ef8fb2c624434ab`**, 실행 소스는 **`92e50a8f07ca5f66547f5375fcafe61dda95b6a6`**이다. 최종 보고서 커밋과 실행 소스 차이는 README·새 보고서·새 JSON뿐이다. 과거 파일은 수정하지 않는다.

## 현행 제품의 open·close·권한 책임

아래 링크는 모두 위 고정 main 기준이다. 기존 코드를 이번 TEST owner로 교체하지 않았다.

| 지점 | 현재 동작과 경계 |
|---|---|
| [BlenderExecution L228](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L228) | 성공 exit0/실행 오류 없음/interrupt 아님을 확인한 뒤 ready를 호출한다. 사용자 파일이 영구 불변이라는 보장은 아니다. |
| [ResultJournal.ready L98](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L98) | output path의 size/whole SHA를 읽고 PENDING 기록을 만든다. 결과 바이트의 immutable snapshot을 만들지 않는다. |
| [verify L157](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L157), [hash L235](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L235) | 링크·size·기록된 SHA 대조. hash는 Path의 새 InputStream을 열고 닫는다. path/size/mtime만으로 동일 바이트를 보증하지 않는다. |
| [LocalResultValidator L11](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/LocalResultValidator.java#L11), [OutputFileValidator Path L22/channel L32](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/output-validation/src/main/java/io/rendergrid/validation/OutputFileValidator.java#L22) | Worker는 Path API→RandomAccessFile adapter를 사용한다. channel seam은 caller 소유 handle을 유지하고 독립 positional cursor로 실제 parser를 호출한다. 이번에 Worker 호출부를 바꾸지 않았다. |
| [MultipartReceipt.prepare L49](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java#L49) | Path로 별도 FileChannel을 열어 part 범위별 SHA를 계산하고 닫는다. immutable whole-file snapshot이 아니다. |
| [MultipartReceiptStore.load/save L16](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java#L16) | load에서 원본 verify, save에서도 load를 거쳐 검사한다. 상태·binding·영속 쓰기의 보호를 유지한다. |
| [MultipartSubmission L17](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L17), [part 전후 L47](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L47) | 초기검사/load/prepare와 단계 저장, part 전 원본 verify·요청 예산·업로드·ETag 저장을 수행한다. Complete 불명은 보존 대상이다. |
| [WorkerApiClient L292](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java#L292), [partStream L308](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java#L308) | 서명/header/part binding 뒤 supplier가 Path를 새로 열어 제한 범위를 전송한다. 전송 stream close는 그 입력 stream만 닫는다. |
| [SubmissionRecovery L176](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L176), [요청 예산 L218](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L218) | durable FINISH_STARTED/인증된 finalize/FINAL_ACK와 현재 취소·interrupt를 확인한다. local token으로 서버 자격을 대체하지 않는다. |
| [discard L195](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L195), [cancel L351](https://github.com/taejeongH/render-grid/blob/96937540dc8514a5727d02143ef8fb2c624434ab/worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L351) | 기존 원본 정리와 execution thread interrupt/download close 책임이다. 앞으로 owner를 연결할 경우 handle을 닫기 전 삭제할 수 없으며, 닫은 후 재open을 묵시적으로 허용해서도 안 된다. 이번에 이 수명은 시험하지 않았다. |

```mermaid
flowchart TD
    R["실제 renderer 종료 확인"] --> J["ready: Path size + whole SHA / PENDING"]
    J --> V["verify: Path 새 stream"]
    V --> P["형식: Path 새 RandomAccessFile"]
    P --> H["plan: Path 새 FileChannel"]
    H --> U["part 전후 verify + Path upload stream"]
    U --> C["durable receipt / Complete / exact version"]
    C --> F["현재 서버 자격으로 finalize / ACK / discard"]
```

파일 변경이 각 open 사이에 일어나면 parser·whole SHA·part SHA가 서로 다른 시점의 바이트를 볼 수 있다. 현재 full SHA도 검증 직후의 TOCTOU/ABA를 완전히 제거하는 것은 아니다. 최초 보호 획득의 후보 시점은 renderer와 자식 프로세스의 실제 종료 및 writer close 뒤, output이 선택된 직후다. ready 이전에 소유한다면 같은 handle의 SHA/size로 ready를 기록해야 하고, 기존 PENDING에서 재개한다면 **보호 획득 후 다시 읽은 whole SHA/size를 그 기록과 대조**해야 한다. 단순 filename/mtime/fileKey를 token으로 삼지 않는다. 이 두 제품 연결 방법은 아직 구현·승인하지 않았다.

## 이번 TEST-only owner의 정책

[실행 소스](https://github.com/taejeongH/render-grid/blob/92e50a8f07ca5f66547f5375fcafe61dda95b6a6/scripts/c1/ProtectedOwnerIntegrationTest.java)는 launcher만 READ+NOSHARE_WRITE+NOSHARE_DELETE로 FileChannel을 연다. Owner는 그 channel 참조를 받아 Path를 보관하지 않는다. source generation과 in-process channel identity를 각 parser/whole hash/part digest/HTTP view에 기록한다. consumer 간 field 참조가 같은 구조와 실측을 확인했지만 identityHashCode는 OS file identity 증명이 아니다.

```mermaid
flowchart LR
    O["TEST launcher: protected channel 1개"] --> A["Owner ACTIVE / pending oracle size·SHA"]
    A --> P["실제 validateChannel"]
    P --> W["동일 channel whole SHA → pending 대조"]
    W --> H["동일 channel positional range digest"]
    H --> B["동일 channel의 새 HTTP view"]
    B --> T["로컬 EOF/count/SHA token"]
    A --> D["DRAINING: 새 view·token 금지"]
    D --> X["기존 view 정리 확인 → CLOSED"]
    A --> I["I/O 오류 → INVALID / first cause 보존"]
    I --> N["기존 token·신규 consumer 금지 / no reopen"]
```

| 정책 | 코드에 작성한 내용 | 이번 실행 판정 |
|---|---|---|
| parser→pending binding | 실제 validateChannel 결과와 expected format 확인 뒤 같은 channel에서 whole SHA를 읽어 expected pending SHA에 대조 | PNG·EXR 정상 경로 PASS_NARROW. pending은 **TEST memory oracle**, 실제 submission.json 아님 |
| 범위·HTTP | 독립 offset/count view, EOF/count/digest를 충족한 로컬 Proof만 허용. supplier는 같은 Owner를 참조 | PNG·EXR 정상 경로 PASS_NARROW |
| view.close | view 등록 해제만 수행하고 parent 유지 | 정상 EOF 후 child close에서 parent 유지 관측 |
| future.cancel | request 취소와 source invalidation을 분리. 유효 owner면 기존 완료 proof는 유지하고 부분 proof는 거부하도록 설계 | **취소 사전 handshake FAIL**, 해당 정책 실행 미완료 |
| ACTIVE→DRAINING | 새 view와 token을 막고 이미 발급된 view의 제한된 read는 허용. 등록 view/active read가0이 되면 parent close | cleanup에서 view0의 close만 관측. **active consumer drain 시험 NOT_TESTED** |
| timeout | 최대5초 drain 대기 후 INVALID와 close, 실패 nonzero | NOT_TESTED. native close 자체가 무한 block하지 않는다는 보장 미입증 |
| INVALID | first cause를 보존하고 기존 Proof/format/whole/part/publisher 생성 거부, silent reopen 금지 | 계획 코드는 있으나 **이번엔 NOT_TESTED** |
| 새 generation | 새 protected open + size/format/whole SHA 재검사, 과거 Proof 거부 | NOT_TESTED. OS restart/영속 receipt/auth 복구는 모델 범위 밖 |

format 작업도 active-read 계수에 포함하고 view read는 중앙 owner guard를 통과하도록 작성했다. 그러나 concurrent parser와 close, cancellation과 drain의 모든 interleaving을 검증한 것은 아니다. 실제 Claim의 kind/generation은 로컬 수명 표식이며 Attempt/round/fingerprint/recoverySecret/Lease/서버 권한이 아니다. 원격 HTTP200 body가 이미 전달된 뒤 로컬 token을 폐기해도 서버의 바이트가 사라지는 것이 아니고 원격 ACK를 취소하는 것도 아니다.

## 단 1회 실행 결과 — 전체 FAIL

- run: `012c68fa96b14481979c86d791b464e3`
- [새 원장](protected-source-owner-159-evidence.json)은 private 최종 JSON의 원시 바이트 복사본이다. SHA256 **`c502ee68b67445f5407a0ac1c3bf40293d06a4165e97a4a33918ad9c072b7760`**.
- 실행 소스 `92e50a8f07ca5f66547f5375fcafe61dda95b6a6`, Java SHA `b42b5489bf8ac537ed618fd40a7c2ce461ce270fce9d8b53d0479e7d647fa06b`, runner SHA `d3b86a9c0733c2fd242de6e88a775b84f4d7031097b8d09e4c6aa615b74c60f8`.
- javac1회 exit0, TEST JVM1회 exit1, 재실행0, Gradle0. controller wall **8.422초**, Java 내부 **5834.8014ms**. 실패 대기 포함이며 비용 우열 비교가 아니다.
- before/final 원장 파일시각은 `2026-12-07T03:21:33.891492Z` / `2026-12-07T03:21:42.317588Z`다. event sequence와 elapsedMillis는 TEST JVM 기준이며 HTTP wire timestamp가 아니다.

### 관측된 정상 연결 두 경우

| 입력 | 실제 제품 parser / size | whole SHA | 범위와 실제 HTTP |
|---|---|---|---|
| 생성한 정상 PNG | PNG / 68B / caller channel position1 유지 | `9126c80b9983a3a08a7958b356d26fa6371243d187db963627ddae2d3edd9798` | 34+34B, HTTP200 두 번 / EOF·SHA·stream close 확인 |
| 기존 tiny multipart-header EXR fixture | EXR / 191B / caller channel position1 유지 | `eff8b3937aa547414e2dac13339bd8216a54074d2cad7c082272f56f67c4c737` | 95+96B, HTTP200 두 번 / EOF·SHA·stream close 확인 |

EXR은 Blender 출력이 아닌 기존 합성 구조 fixture다. PNG도 ImageIO로 생성한 tiny fixture이며 검사는 ImageIO가 아니라 **실제 OutputFileValidator**가 담당했다. expected byte array는 fixture 생성과 oracle에만 사용했고, parser/whole hash/part digest/HTTP producer를 메모리 snapshot으로 대체하지 않았다.

PNG는 generation1/channel identity282432134, EXR은 generation2/identity266437232를 모든 consumer에 기록했다. launcher의 실제 open은 **각 파일1회, 총2회**였다. whole SHA를 같은 handle에서 읽어 pending oracle과 맞춘 다음 part plan과 HTTP view를 만들었다. 이 구조는 파일 바이트 수명 연결 가능성의 근거이며 OS 전체의 모든 writer를 차단했다는 보장은 아니다.

part SHA는 다음과 같다. 모든 HTTP 응답 body SHA와 대조했다. 실제 S3 multipart/5MiB nonfinal 제약·ETag·COMPOSITE·exact version은 이번에 없다.

| format / offset / count | SHA256 |
|---|---|
| PNG / 0 / 34 | `e8a782a85c8fc39ff1cd7a84d48af4b50a0a7bfdc1397fe679f9490963a74bbe` |
| PNG / 34 / 34 | `4c92a8c7243442577568f2cc162f744a5e6bd8da8a9f5d9eadd2a80dba51ecb6` |
| EXR / 0 / 95 | `9809a9a965fc7927d890c5c0499312dd5162ec5683b2658c71aad5832fdc58dc` |
| EXR / 95 / 96 | `d4af3913204140e3c40f6499032e629503ff12ccc5fb5155ddd0dcb348cd0f44` |

### 실패 경계와 관측 부족

정상4요청 뒤 PNG 전체를 쓰는 추가 publisher가 만들어졌고 Source에서8B를 읽었다. 다음 한 줄의 대기 구간에서 AssertionError가 발생했다.

```java
await(publisher.gate.entered); await(prefix);
```

private stack은 `await`와 실행 소스의 run L201을 가리킨다. **어느 latch의5초 대기가 끝나지 않았는지는 현재 원장으로 구분할 수 없다.** main의 FUTURE_CANCEL event가 없고 취소 호출을 실행한 증거도 없다. 서버 handler 계수는4, 성공 body 합계259B, 취소 prefix 기록은0이다. 추가 publisher의 SUPPLIER event와8B 읽기는 있지만 해당 요청이 서버 handler에 도달했다고 주장하지 않는다.

작은8B body와 read 전 gate가 HTTP 송출·수요와 상호 대기를 만들었을 가능성은 가설일 뿐 **미확정**이다. #201의32KiB/512B prefix와 같은 동작을 가정하지 않는다. HttpClient나 제품 결함으로 단정하지 않고 assert 완화, payload 증량, 재실행을 하지 않았다. cleanup의 SUBSCRIPTION_CANCEL event는 owner close 이후이며 의도한 future.cancel 성공으로 세지 않는다.

이번 판정은 **TEST handshake FAIL**이다. 파일 변조나 제품 SHA 검증의 FAIL이 아니다. 취소·재구독·interrupt invalidation·active drain·fresh generation·EOF fault는 **NOT_TESTED**다. native blocked read는 선행 #200/#201에서 NOT_REPRODUCED이며 이번에도 도달하지 않아 NOT_TESTED다.

다음에 별도 승인한다면 먼저 GATE_ENTERED/SERVER_PREFIX_READ/ON_NEXT/CANCEL_CALL을 독립 phase event로 남기고 실패 시 partial view·subscriber counter를 보존하는 최소 하네스 보강을 제안한다. timeout 연장, 조건 완화, 데이터 증량, 제품 변경은 제안하지 않는다. 이번 실행 뒤 TEST 코드도 수정하지 않았고 추가 실행도 하지 않았다.

## source-based 논리 read 산식과 이번 실측

F를 파일 크기, n을 part 수, P를 parser의 구조 읽기량으로 둔다. 현행 `MultipartSubmission.transfer`의 fresh 성공 경로만 보면 whole verify는 **2n+7회**다. 초기 verify/load/prepare 저장/authorized 저장/uploading 저장5회, part 전후2n회, COMPLETE_STARTED와 SERVER_VERIFIED 저장2회다. ready의1F, SubmissionRecovery 바깥 verify/load, finish/ACK/status/retry는 이 식 밖이다. #193 local probe의 **2n+13 verify, READY 포함20F**와 혼동하지 않는다.

이 경로의 whole 검증량은 `(2n+7)F`, prepare의 범위 SHA 총 읽기F, upload 범위 총 읽기도F이므로 **`(2n+9)F + P`**다. ready까지 포함하면 F를 더한다. 이는 중복·retry 없는 성공 경로를 코드에서 유도한 식이다. OS cache/물리 I/O/CPU/네트워크량이 아니다.

이번 정상 TEST 모델은 입력마다 wholeF + 범위 digest 합계F + HTTP source 읽기 합계F = **3F + P**였다. PNG/EXR view read는 `3×(68+191)=777B`, 실패 전 추가8B를 포함한 카운터는 **785B**다. parser 읽기량은 NO_SENSOR다. 정상4요청의 HTTP producer/onNext/서버 수신량은 각각 합계259B이며 wire bytes는 NO_SENSOR다. 추가8B가 어느 HTTP 경계까지 갔는지는 카운터가 부족하다.

3F 모델은 영속 journal/모든 receipt 경계/lease 재검사/재시작 검출을 수행하지 않았다. 따라서 `(2n+7)F`를 안전하게 생략한 성과가 아니며 CPU·디스크·시간 절감 예측에도 사용하지 않는다. 13MiB/256MiB 측정과 대형 입력 생성0, 기존 실측 재해석0이다.

## 환경·소유 자원·정리

Windows11 Home build26300, NTFS, Eclipse Adoptium Temurin21.0.11+10-LTS x86_64에서 실행했다. 실제 provider는 `sun.nio.fs.WindowsFileSystemProvider`, java.home 일치다. compiler/test heap 각각128MiB, Job512MiB/affinity1/active process1을 첫 spawn 전에 설정·재조회했다. javac PID25100, test PID22668의 image·생성 FILETIME·Job membership을 확인했다. Python controller RAM은 Job 수치에 포함하지 않는다.

clean 소스와 python -B, helper import 전 dont_write_bytecode를 사용했고 AST/안전 import를 확인했다. 공유 Java PID32648은 비소유로 보고 제어하지 않았다. 실행 전 여유 메모리는 약36.8GiB였다. Docker/DB/Blender/WorkerApplication/외부 서비스/권한 변경/GC/Delete/Abort 실행0이다. loopback만 허용하고 proxy/redirect를 사용하지 않았다. listener127.0.0.1:10416은 자기 JVM이 bind했다.

- peak Job commit **181,620,736B**, sampled aggregate RSS **121,401,344B**다. CPU 시간과 wire/물리 I/O는 NO_SENSOR다.
- 자기 fixture2개 삭제, Job close/소유 프로세스 종료, server.stop/executor 종료를 확인했다. 종료 후10416 LISTEN 조회에도 결과가 없었다.
- 자기 root의 raw/class/private log 등26파일 **98,794B**를 보존했다. 이는 정리 후 보존량이며 host peak가 아니다. host16MiB/120초는 실행 중 poll로 검사했다. payload view read785B, parser NO_SENSOR이므로 전체 read 실측이라고 하지 않는다.
- pycache0, 재실행0, 비소유 process/다른 worktree/기존 원장 변경0이다. compile PASS와 전체 FAIL을 구분한다.

## 재현법과 다음 gate

아래는 재현법이며 재실행 승인이 아니다. 사용자별 경로는 CLI 인자로만 전달한다.

```powershell
python -B scripts/test_source_owner.py --parent <소유_절대경로> --java-home <Temurin21_JDK_절대경로> --run-id <새_UUID_hex>
```

**제품 C1 통합 HOLD.** 정상 연결이 가능해도 미완료인 취소/drain/invalidation을 안전하다고 취급하지 않는다. source validity와 Attempt 권한은 별개다. status 성공 이후에도 server finalize는 현재 권한을 재검사해야 한다. 불명 Complete/commit outcome은 기존 durable receipt/정확 version/인증된 조회가 필요하며 local token으로 HELD 해제나 ACK/discard를 허용하지 않는다.

다음 최소 선택지는 실패 phase의 관측만 보강한 같은 작은 TEST의 별도 승인 리뷰다. native blocked read의 drain 보장, concurrent parser close, writer/mapping/ABA, OS restart/receipt torn write, 제품 cancel/ACK/discard는 미검증이다. source close 뒤 원래 Path를 암묵 재open하지 않으며 새 generation에는 새 보호 open과 기존 full SHA/size/receipt/auth 재검증이 필요하다는 설계를 유지한다. 이번에는 새 Draft를 제출하고 리뷰를 기다리며 재실행·제품 최적화·후속 작업을 시작하지 않는다.

## 후속 보완과 별도 승인 실행

### 가설, 변경한 경계와 변경하지 않은 조건

이전 구현은 다음 read를 멈춘 상태에서 server prefix 수신을 필수로 기다렸다. 그러나 작은8B buffer가 그 시점에 socket으로 flush된다는 계약은 없다. JDK의 InputStream publisher는 수요에 따라 stream을 읽고 downstream buffer를 넘기며 HTTP 송출은 별도 스케줄링을 거친다. 따라서 producer gate→송출→server prefix→main release 사이에 자기 대기 가능성이 있다. **이전 원장에는 두 await를 분리할 센서가 없으므로 이전 FAIL의 정확한 원인을 확정한 것은 아니다.** 기존 run/JSON/SHA/판정을 수정하지 않는다.

후속 시험에서는 “server가 이미 받았다”를 가정하지 않고 **첫8B 반환+다음 실제 FileChannel.read 전 gate 도착**을 취소 경계로 선택했다. server prefix는 별도 센서로 기록한다. 이 선택은 서버 수신 후 취소라는 원래 범위보다 좁으며, 그 시나리오를 통과했다고 소급하지 않는다. timeout5초/파일68B·191B/HTTP200·EOF·SHA 조건/오류 뒤 INVALID와 claim 거부 규칙을 유지했다. body 크기 증량, assert 무시, timeout 상향, 제품 변경은 하지 않았다.

cancel이 먼저 발생한 뒤 서버가 EOF/reset을 관측할 수 있으므로 `/cancel` handler의 짧은 EOF/IOException은 **cancelCalled 이후일 때만** 별도 관측으로 기록하도록 했다. 정상 `/data`나 취소 호출 전 오류를 성공으로 숨기지 않는다. 이번 실측에서는 cancel handler 자체가 관측되지 않았으므로 이 분기의 실제 실행은 NOT_TESTED다.

### 진단이 동작을 막지 않도록 한 방법

- SUPPLIER/VIEW_READ_RETURNED/GATE_ENTERED/ON_NEXT/SERVER_HANDLER_ENTERED/SERVER_PREFIX_READ/CANCEL_CALL/SUBSCRIPTION_CANCEL/VIEW_CLOSE/SOURCE_INVALIDATE를 고정 label·숫자로 기록한다. 최대1024 event로 한정했다. 실제222개였다.
- `awaitPhase`는 latch마다 이름, REACHED/TIMEOUT/INTERRUPTED, 남은 count, elapsed를 기록하고 timeout이면 실패한다. 실패 phase는 최초 값을 보존한다.
- `View.read`는 view monitor를 가진 채 gate를 기다린다. 이전처럼 snapshot이 synchronized view 접근을 하면 진단도 그 대기에 묶일 수 있다. 진단용 필드를 volatile, 카운터를 atomic으로 바꾸고 `evidence()`에서 view/owner monitor를 획득하지 않는다. active view 수는 별도 atomic counter다. 원래 읽기/Proof/close의 동기화는 유지했다.
- snapshot은 **NONBLOCKING_BEST_EFFORT_VOLATILE**이다. 여러 필드가 한 순간의 원자적 상태라는 주장은 하지 않는다. 성공 조건은 기존 guard/assert로 검증하며 진단 snapshot으로 대신 승인하지 않는다.
- CopyOnWriteArrayList는 작은 event 추가 시 배열을 복사하지만 그 내부 write lock을 보유한 채 owner/view 메서드를 호출하지 않는다. snapshot은 공개된 배열을 읽을 뿐이다. 따라서 gate monitor와 역방향 lock 의존성을 만들지 않도록 했다. logging 비용이0이라는 의미는 아니다.
- 실패 시 resource close 전 `beforeCleanup`/`beforeCleanupGlobal`에 owner/view/subscriber/server/latch 상태를 보존하고 이후 callback은 FAILURE_CLEANUP phase로 구분한다. 실제 실패가 없었으므로 이번 실행에서 **그 실패 경로 자체는 NOT_TESTED**다. 취소 직전 `cancelBoundary` snapshot은 실제 gate에서 activeReads1인 상태로 수집됐다.
- onNextBytes는 callback 진입 byte, downstreamReturnedBytes는 callback이 정상 return한 byte다. 어느 것도 wire나 저장 완료 byte가 아니다.

### 고정 소스와 실행 결과

| 항목 | 후속 실제 결과 |
|---|---|
| runId | `ae37806c034844f29ef96ff1e11e1a9a` |
| clean 실행 source | `8e00fec9e7370cca69792886a7015b191b2af806` |
| 결과 | **PASS_NARROW_ONLY / exit0 / failurePhase=null** |
| 호출 | javac1회 exit0 + TEST JVM1회 exit0, 재실행0, Gradle0 |
| controller / Java wall | 4.109초 / 1315.9091ms. 관측 도구 포함, 성능 개선 측정 아님 |
| raw | [별도 새 JSON](protected-source-owner-159-followup-evidence.json), SHA `df53792b6126615c1434b9ef7fb95e0fb022a3c27614ce4d4db2630a342d1751` |
| Java SHA | `228c1b1ccdab76d207647ad2be0a0d5637848c015f4d4ef2b803c49a8eb3c840` |
| runner SHA | `d3b86a9c0733c2fd242de6e88a775b84f4d7031097b8d09e4c6aa615b74c60f8`. runner 소스는 기존과 동일 |
| 파일시각 | before `2026-12-07T04:38:47.874615Z`, final `2026-12-07T04:38:51.995193Z`. event clock은 JVM 상대값 |

최종 보완 커밋과 위 실행 소스의 차이는 보고서·README·새 증거 JSON뿐이다. JSON은 private 최종 raw 파일을 바이트 그대로 복사했다. 기존 실패 JSON의 Git blob SHA `c502ee68b67445f5407a0ac1c3bf40293d06a4165e97a4a33918ad9c072b7760`는 불변이다. Windows checkout CRLF와 Git LF를 혼동해 원장을 다시 쓰지 않는다.

### case별 실제 도달 여부

6개 PASS_NARROW 시나리오 행과 NOT_REPRODUCED1행, NOT_TESTED1행이다. JUnit 전체 검사나 제품 Worker E2E 통과 수가 아니다.

| case | 실제 관측 | 판정 |
|---|---|---|
| 정상 PNG | 실제 parser/whole SHA/34+34B part digest/HTTP200 두 번/EOF/stream close가 generation1의 동일 channel에서 수행. 위 최초 run과 size/SHA 동일 | PASS_NARROW |
| 정상 EXR | 실제 parser/whole SHA/95+96B part digest/HTTP200 두 번/EOF/stream close가 generation2의 동일 channel에서 수행. 위 최초 run과 size/SHA 동일 | PASS_NARROW |
| 취소·명시적 재구독 | producer gate에서 cancel 실제 호출. 서버 prefix 수신 NOT_OBSERVED. 부분 claim IOException 거부, 같은 ACTIVE source의 기존 whole Proof는 유지. 같은 publisher의 새 요청으로68B/HTTP200/EOF/SHA 확인 | PASS_NARROW, **producer 경계에 한정** |
| interrupt invalidation | 별도 자기 thread의 pre-interrupted read 진입→ClosedByInterruptException, parent 닫힘/INVALID. 이전 Proof와 format/whole/part/publisher 생성 모두 거부, 실패 분기 reopen0, 최초 이유 보존 | PASS_NARROW |
| active view drain | ACTIVE→DRAINING, 부모는 열린 상태에서 새 view·기존 Proof 거부. 이미 발급된 view의1B read 후 close를 확인하고 parent CLOSED. activeReads/views0 | PASS_NARROW, **native block 없는 cooperative drain** |
| 새 generation·EOF | PNG를 명시적 generation3으로 새 보호 open. 실제 parser/whole SHA 재검증, generation1의 Proof 거부. TEST expected-length F+1 fault에서68B 후 EOFException, INVALID와 기존 Proof/format/whole 거부 | PASS_NARROW, **OS restart/실제 journal 아님** |
| native blocked read | 실제 파일 read가 native I/O에서 block됐다는 증거 없음 | NOT_REPRODUCED |
| native-block drain timeout | timeout→close 경로를 실행하지 않음 | NOT_TESTED |

EOF case는 정상 factory가 허용하지 않는 길이69B를 TEST fault 생성자에만 주입한 것이다. 원본 PNG68B를 변조하거나 가짜 데이터를 붙이지 않았다. 새 generation의 full SHA는 직접 재읽었지만 receipt/auth/lease까지 재검증한 것은 아니다. 테스트 Proof는 서버 ACK나 권한 예약이 아니다. Future 취소만 있고 source/가상의 권한 조건이 그대로인 모델과, source가 INVALID인 모델을 구분했다. 실제 Job 취소/Attempt 변경 이후에도 과거 Proof를 허용하는 정책이 아니다.

### 취소 phase와 바이트 경계

주요 event는 GATE_ENTERED seq163/664.6504ms → CANCEL_CALL seq164/664.7081ms → SUBSCRIPTION_CANCEL seq165/755.2520ms 및 seq167/757.3973ms였다. cancel callback2회는 별도 요청2개가 아니라 취소 API callback 호출 수다. 첫 read8B는 downstream callback도8B를 정상 return했다. 취소 직전 parent는 open, ACTIVE, activeViews1/activeReads1, view EOF=false/remaining60이었다.

서버 handler는 취소 직전에 없었고 끝까지 `/cancel` prefix 관측이 없었다. clientRequestBuilds6개, 서버 handler5개/HTTP2005개다. **요청 구성/구독과 서버 handler 수신은 다르다.** 취소 요청의 HTTP 응답/status는 관측하지 않았으며 서버 수신 byte0 또는 wire 송신0으로 추정하지 않는다. 관측된5개 정상 body는34+34+95+96+68=327B다.

gate release 이후 취소 view는16B까지 읽었지만 publisher의 취소 구독은8B만 callback에 전달했다. 500ms 창에서 자동 stream close가 관측되지 않았고 owner가 view를 닫았다. 부분 Proof는 거부됐으며 parent는 ACTIVE/open을 유지했다. 이후 동일 publisher의 두 번째 supplier/view가68B를 보내 명시적 재구독을 완료했다. 그 publisher의 누적 callback byte는76B, 두 view의 source read 합계는84B다. 이를 JDK 자동 retry, S3 part 재전송 또는 원격 ACK 검증으로 표현하지 않는다.

원래 두 단계 await의 정확한 timeout 위치는 여전히 이전 원장만으로 복원할 수 없다. 이번 결과는 “8B를 반환한 gate 시점에 서버가 아직 관측되지 않을 수 있다”는 좁은 관측과, 불필요한 peer 대기 의존성을 제거한 별도 계약의 실행이다. 이전 FAIL을 PASS로 재분류하지 않는다.

### 정리와 예산

Windows11 Home26300/NTFS/Temurin21.0.11+10-LTS, 실제 provider와 java.home 일치를 확인했다. python -B/bytecode 억제/clean 검사 유지, 첫 spawn 전 Job512MiB/CPU affinity1/active process1 재조회·각 PID/image/creation time/membership 확인, heap 각128MiB, 전체120초/phase wait5초를 유지했다. source open은 총3회(PNG·EXR와 명시적 새 PNG generation)이며 implicit reopen은 없다.

- peak Job commit **182,648,832B**, sampled RSS **122,015,744B**. compiler/test 포함, Python controller 제외다.
- 실제 view logical read **998B** = 정상777 + 취소16 + 명시적 재구독68 + drain1 + 새 generation whole68 + EOF fault68. parser byte/wire/물리 I/O는 NO_SENSOR다.
- 모든 phase await는 REACHED였다. CANCEL_GATE_ENTERED0.4957ms, VIEW_GATE_RELEASE90.7429ms, CANCEL_GATE_EXITED1.7994ms, CANCEL_REPLAY_VIEW_CLOSED0.0018ms, OWNER_DRAIN_STARTED0.5223ms였다. 실패 판정·before-cleanup capture 경로는 실제 실패를 주입하지 않았으므로 미실행이다.
- 최종 owner3개 모두 CLOSED/parentOpen=false/activeViews0/activeReads0. generation2의 최초 이유 ClosedByInterruptException과 generation3의 EOFException은 close 뒤에도 남았다.
- listener127.0.0.1:6636 및 executor 종료, 소유 JVM/Job 종료, fixture2개 삭제, pycache0을 확인했다. 종료 후 LISTEN 조회에도 결과가 없었다. 자기 root25파일 **240,084B**는 raw/class/private logs로 보존했다. host peak 수치가 아닌 정리 후 보존량이다.
- 비소유 Java PID32648과 Docker/DB/다른 worktree/기존 원장은 변경하지 않았다. 외부 서비스/Blender/WorkerApplication/S3/권한·GC·Delete·Abort 요청0이다.

**C1 제품 채택 HOLD.** 이번은 작은 유효 파일을 같은 handle로 연결한 TEST owner이며, immutable snapshot이나 악의적 writer 방어·생산 Worker 취소/ACK/discard의 안전 증명이 아니다. 다음 최소 gate는 제품 코드를 바꾸기 전 이 producer-only 취소 계약과 단일 owner의 동시 parser·consumer 수명 정책을 리뷰하는 것이다. 실제 native block, timeout drain, 영속 journal/crash, 현재 서버 자격/lease 결합, 후속 consumer 중단을 증명하기 전 full SHA 감축과 Worker 연결을 하지 않는다. 추가 실행 없이 기존 Draft #202 리뷰를 기다린다.
