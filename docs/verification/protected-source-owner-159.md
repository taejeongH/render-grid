# 단일 보호 Source owner: parser·SHA·범위·HTTP 연결 TEST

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
