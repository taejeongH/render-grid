# C1 동일 보호 handle의 hash·PNG·range 연결: TEST 모델과 제품 연결 gate

## 결론

기준 main은 PR [#197](https://github.com/taejeongH/render-grid/pull/197) 병합 **`ff5f93de007172228134e5a62880a2e9e18686e4`**다. **단일 FileChannel을 whole SHA와 독립 범위 stream에 공급하는 좁은 모델은 동작했다. 그러나 기존 RenderGrid 형식검사/저널/전송이 연결된 것은 아니므로 제품 C1 도입과 검증 감축은 HOLD다.** A full verify 유지, B 비권고/S_proven=0도 바꾸지 않는다.

실제 실행은 TEST-only Java 모델1회/10case PASS,2.531초다. 입력은 JDK ImageIO가 생성하고 같은 보호 handle의 stream으로 디코딩한 **1×1 PNG70B**다. Blender 렌더/기존13MiB EXR/실제 Worker/서버/DB/S3/HTTP publisher는 실행하지 않았다. 모델의3range도 실제 Multipart의5MiB nonfinal 규칙을 만족하는 manifest가 아니다.

가장 큰 제품 연결 blocker는 [OutputFileValidator.validate(Path) L21](../../output-validation/src/main/java/io/rendergrid/validation/OutputFileValidator.java#L21)가 **RandomAccessFile을 직접 생성**하고 내부 PNG/EXR parser까지 그 구체 타입을 받는다는 점이다. InputStream만 넘기면 기존 EXR의 seek/length/offset 검사가 사라진다. 이번 JDK PNG 디코더 성공을 기존 CRC/EXR chunk 검증의 동등성으로 취급하지 않는다.

이번 변경은 scripts의 TEST 모델/실행기, 이 보고서와 새 evidence, README 링크뿐이다. **production src/DB/API/config/Gradle 의존성/검증 횟수/정책 변경0**이다. 새로운 cache/snapshot/JNA를 도입하지 않고 Windows 방식을 다른OS/FS에 적용하지 않는다. 기존 [#193 측정](multipart-journal-hash-cost-followup-159.md), [#194 설계](repeated-sha-safety-design-159.md), [#195 B 반례](receipt-view-equivalence-159.md), [#196 C 감사](immutable-source-feasibility-159.md), [#197 제한 실측](windows-read-handle-preflight-159.md)은 불변이다.

## 실제 제품의 open 지점과 수명

아래 line은 위 main 기준으로 읽었다. Path를 반환/비교하는 메서드와 실제 파일을 여는 메서드를 구분한다. JSON/디렉터리 fsync는 payload read에 합산하지 않는다.

| 호출/라인 | 실제 open과 close | 동일 handle로 연결하려면 필요한 것 |
|---|---|---|
| [render.py L64](../../worker/src/main/resources/render/render.py#L64), [BlenderExecution L140/L231](../../worker/src/main/java/io/rendergrid/worker/BlenderExecution.java#L140) | Blender가 result 파일을 쓰고 `waitFor`/물리 종료 처리를 거쳐 ready 호출. Worker가 EXR을 별도 atomic snapshot으로 게시하는 흐름은 없음 | renderer/관리 자식의 종료 후 보호 open을 획득. 기존 외부 writer/mapping 때문에 거부되면 보존/보수적 실패이며 공유 제한 해제로 우회 금지 |
| [ResultJournal.outputFile L187](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L187), directory/output | 경로 정규화/심볼릭 링크 검사와 Path 조립. 내용 handle은 없음 | 검사 뒤 open까지의 경로 경합과 상위 junction/hardlink는 별도 gate. 같은 pathname이 같은 byte version이라는 가정 금지 |
| [ready L98/hash L235](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L98) | `Files.size` 뒤 hash가 `Files.newInputStream`을 열고 try-with-resources로 닫음. submission.json에 size/digest 게시 | 신규 결과는 최초 hash 전 보호 획득. 재개는 기존 PENDING size/SHA와 보호 handle을 다시 full 대조. 다른 handle의 digest를 이식하지 않음 |
| [verify L157](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L157) | link/size 대조 뒤 hash를 통해 매번 Path open/close | 현행 검증은 그대로 유지. 미래 token은 byte identity 증거와 수명/실패 의미를 입증한 범위에서만 별도 검토 |
| [LocalResultValidator L11](../../worker/src/main/java/io/rendergrid/worker/LocalResultValidator.java#L11) → [OutputFileValidator L21](../../output-validation/src/main/java/io/rendergrid/validation/OutputFileValidator.java#L21) | `new RandomAccessFile(path.toFile(),"r")`. PNG/EXR parser가 readFully/readInt/readLong/readUnsignedByte/seek/length/getFilePointer 사용 | byte 순서와 EOF/seek 의미가 같은 read-only cursor 입력 seam이 필요. FileChannel을 기존 RandomAccessFile 인자로 단순 cast/교체할 수 없음 |
| [MultipartReceipt.prepare L49~62](../../worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java#L49) | 별도 READ FileChannel을 열고 mutable channel position으로 part digest를 계산한 뒤 닫음 | 동일 source에서 각part별 positional cursor를 만들고 whole claim/offset/size/SHA를 유지. COMPOSITE는 whole SHA와 독립 |
| [MultipartSubmission.transfer L17~55](../../worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java#L17) | 직접 open보다 verify/validator/prepare/store/save 및 전송을 호출. part 전 verify와 성공 save는 다른 시점 | TEST 모델은 이 메서드를 호출하지 않음. guard만 추가하고 호출의 재open을 방치하면 동일 identity 연결이 아님 |
| [WorkerApiClient.uploadMultipartPart L292 / partStream L308](../../worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java#L292) | InputStream supplier마다 size 확인→Path newInputStream→skipNBytes(offset)→count 제한 view. view close는 이 개별 stream을 닫음 | 새 supplier 호출마다 독립 cursor가 필요. shared channel을 view close로 닫으면 다른 part/retry를 깨뜨림. 기존5초 timeout/서명 header/허가 binding은 별도 유지 |
| [MultipartReceiptStore.load L16/save L23/recoverCompleted L36](../../worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java#L16) | 원본 verify의 Path open과 별개 receipt JSON read. save는 이전 receipt 검증 뒤 원자 write | payload token으로 receipt 상태/binding 검증·force·unknown 보존을 생략할 수 없음. 동일 ACK early return도 넣지 않음 |
| [SubmissionRecovery.submit L49/finishMultipart L176/recover L229](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java#L176) | 진입/receipt 탐색/영속화가 반복 verify. Complete 불명 status/finish/ACK/claim 정책 담당 | 수명이 submit 한 호출을 넘어 HELD/재연결/재시작에 걸칠 수 있음. 메모리 token을 저널의 과거 owner 자격으로 오인하지 않음 |
| [ResultJournal.writeDocument L217/discard L195](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L217) | JSON 임시 쓰기→WRITE FileChannel force→atomic replace. Linux 디렉터리 READ channel force. discard는 확정 처분 뒤 자기 tree 삭제 | payload guard는 JSON fsync를 대신하지 않음. 삭제 전 guard close가 필요할 수 있지만 그 뒤 경로 교체 TOCTOU를 허용한 자동 discard는 별도 문제 |
| [WorkerWorkspace L16](../../worker/src/main/java/io/rendergrid/worker/WorkerWorkspace.java#L16) | `.worker.lock` 별도 channel/lock을 Worker 수명 동안 보유 | 협력 workdir 배제 장치이지 원본 내용의 봉인이 아님. FileLock/read-only로 NOSHARE 옵션을 대체하지 않음 |

## 비교한 연결 방식과 선택

| 방식 | 장점 | gate/현재 선택 |
|---|---|---|
| 모든 메서드에 같은 Path만 전달 | 가장 작은 수정처럼 보임 | 각 재open은 다른 object/시점이 될 수 있음. **동일 handle 연결로 인정 불가** |
| 임의 RandomAccessFile/FileChannel 교체 또는 parser 복사 | 빨리 연결한 듯 보일 수 있음 | parser 타입/seek/endian/예외/CRC/chunk 의미 변질 또는 복제 drift. **권고하지 않음** |
| TEST-only ProtectedSource와 독립 positional stream | 같은 channel에 전체 hash/각 range를 묶는 원리를 작게 확인 가능 | **이번에 구현한 모델**. 제품 API가 아니며 parser는 JDK PNG 대조 경로뿐 |
| 기존 parser의 read-only cursor seam + Path 기존 진입점 유지 | 같은 parser 로직을 Path와 보호 입력에 공통 적용 가능 | **가장 작은 다음 검토 후보**. 제품 source 변경 승인이 따로 필요. 이번에는 구현하지 않음 |

같은 byte identity의 신뢰 수명은 보호 획득→기존 size/SHA full 대조→형식검사→part plan→전송 소비 종료까지다. 신규 READY라면 보호 획득 후 최초 digest를 게시해야 한다. 기존 entry가 있으면 새 digest를 조용히 덮는 대신 일치 검사를 해야 한다. handle이 닫히거나 읽기 실패/프로세스 종료가 나면 token을 폐기한다. 재시작에서는 새 보호 획득+기존 full verify/receipt 검증이 필수다. fileKey+size+mtime cache나 영속 `verified=true`로 이를 대체하지 않는다.

## TEST 모델의 실제 범위

[ProtectedSourceChain](../../scripts/c1/ProtectedSourceChain.java)은 제품과 분리된 작은 `ProtectedSource` interface와 `GuardedSource` 구현이다. source 생성자 L45의 **명시적 payload FileChannel.open1회** 뒤 `read(ByteBuffer,position)`만 사용한다. `sourceFileOpenCount=1`은 이 TEST 코드 경로의 명시적 open 횟수이며 JFR/OS 전체 open 센서가 아니다. session UUID도 OS의 영구 file ID가 아니라 한 프로세스 안의 수명 표식이다.

bounded view는 자신의 offset/remaining/closed만 보유한다. seek-free란 source channel.position을 공유하지 않는다는 뜻이지 OS seek 비용을0으로 측정했다는 뜻이 아니다. view.close는 view만 닫고 parent는 유지한다. parent.close는 모든 view와 새 view 발급을 거부한다. 조기 EOF/진행 없는 read와 범위 초과는 실패로 처리한다. 제품의 소유권/저널 결정은 이 interface에 없다.

**입력은 JDK ImageIO로 생성한 synthetic valid PNG70B**이며 실제 Blender 출력이 아니다. ImageIO disk cache를 비활성화하고 MemoryCacheImageInputStream이 source range를 읽게 했다.1×1/ARGB pixel0xff336699의 재읽기를 확인했다. JDK decoder의 픽셀 복원은 제품 PNG의 CRC/IEND 정책이나 EXR chunk 검사와 동등하다고 입증한 것이 아니다. TEST reference bytes는70B만 메모리에 두며 제품 대형파일을 heap에 올리는 구현을 제안하지 않는다.

| 실제 case | 결과 | 한계 |
|---|---|---|
| claim size/whole SHA |PASS|메모리의 생성 bytes와 source whole hash 대조. 실제 ResultJournal entry는 아님 |
| 동일 handle JDK PNG decode |PASS|제품 LocalResultValidator/OutputFileValidator 호출0, EXR 검사0 |
| 범위 digest/재조립 |PASS|offset0/8/33, size8/25/37. 실제 S3 nonfinal 최소5MiB 계획이 아닌 TEST range |
| 독립 cursor 교차 읽기 |PASS|겹치는 범위의 read를 교차해 offset 간섭 없음 |
| 두 positional reader 동시 시작 |PASS|CountDownLatch2개/각5초, 두 Future 결과 확인. 네트워크 동시 전송 아님 |
| 새 stream 반복 생성 |PASS|같은 range digest 재현. BodyPublisher나 transport retry는 호출하지 않음 |
| view close와 parent 유지 |PASS|닫힌 view는 거부, parent에서 다음 whole hash 가능 |
| 잘못된 size/SHA claim |PASS|거부하는 TEST counterpart이며 실제 저널/receipt를 조작하거나 검증한 것이 아님 |
| 범위 초과 |PASS|EOF 뒤 count1 요청 거부 |
| parent close |PASS|기존 view read와 새 view 생성이 ClosedChannelException, 세션 무효화 |

합계10case PASS/FAIL0이며 JUnit test10개나 실제 제품 E2E로 세지 않는다. 기존 writer/mapping/hardlink/rename 충돌은 #197 원시 결과를 참조했고 새 mutation을 반복하지 않았다. current round/Lease/fencing, HELD 해제, ACK/discard, actual publisher backpressure, HTTP timeout, interrupt 중 read, OS kill/restart/partial receipt, EXR 및 실제 MultipartReceipt.prepare/partStream 연결은 **NOT_TESTED**다.

## 실행 원장과 자원

- clean 실행 source **`82406711f18dfd120454a99322679e8ec044fb23`**, run **`b3475b5257004f3ea8e831d85eb9df16`**. 이후 코드는 수정하지 않고 문서/JSON/README만 추가한다.
- 실제 Windows11 build26300/NTFS, Temurin21.0.11+10-LTS/Eclipse Adoptium/x86_64. 동일 home의 java/javac image, 실제 runtime java.home/vendor/version, provider `sun.nio.fs.WindowsFileSystemProvider`를 대조했다.
- compiler PID8868, 모델 PID32508의 Windows creation time을 기록했다. 모델의 Java startEpochMillis와 대조하고 Job membership 확인 후 permit/runtime 확인 후 execute로 진행했다. 둘은 순차 실행이며 동시 JVM 최대1개다. 사후 두 PID 부재를 확인했다.
- 첫 spawn 전 Job **512MiB/CPU affinity1/active process1**을 설정·재조회. compiler heap128MiB, 모델 heap64MiB. Gradle0, helper/network/service0이다. compiler와 모델은 같은 Job 측정에 포함되지만 Python controller/기존 비소유 프로세스는 제외한다.
- javac1회 exit0/모델1회 exit0, 전체 **2.531초**(Job 구성/compile/모델부터 finally 진입까지). Job peak commit **86,716,416B**, sampled RSS peak **105,193,472B**. 표본 간 순간 peak/CPU 단독 hash 비용은 NO_SENSOR다.
- 실제 FileChannel 반환 payload **381B/37 read calls**. 반복 whole 검증과 decoder/반복·겹친 범위 테스트까지 포함하므로3F라고 포장하지 않는다. 물리 I/O/캐시/NIC/전송 bytes는 측정하지 않았다. 고정된 이 모델의 코드 유도 read 상한은5F+47B이며, 입력≤64KiB면16MiB보다 작다. 상한은 일반 Worker 경로가 아니다.
- 자기 fixture 제거, sourceClosed=true, Job close, 모든 소유 process 종료 확인 true. 최종 자기 root의 로그/원장/classes13파일 **27,670B**를 보존했다. host16MiB/payload16MiB/120초 상한 안의 실행이며 fixture byte70B/원본 SHA는 아래와 같다. 로그/원장에 있는 개인 경로는 공개하지 않는다.
- 원본 SHA256 **`66df17c1ff6c28d21923b02c8119287cab10243528537fa20a248655b1342649`**. [sanitized evidence](protected-source-chain-159-evidence.json)는 원시 evidence와 동일 bytes이며 SHA **`9439ee80d02a9a46851a256fcee503df25874b7f598ac414fedec48a2142bd28`**다. chain-result 원시 SHA `2f61eba127f28983cff33972d5ce26bf3baec7ebe3bf244ee69634db77e21cb1`, private compile log SHA `a7418ebec0b6bc14691d3b01a4a5fd70df01e3bcf0a49cff8568726b5142a249`도 보존했다. tool SHA는 evidence에 있다. 예상 밖 FAIL/재실행0이다.

실행기는 #197의 정리 후 exit code 적용 함수를 그대로 재사용했다. failure면 nonzero, 기록 실패면 raw SHA를 승인하지 않는다. Python AST/JSON/link/diff 정적 확인 외 다른 suite는 실행하지 않았다. JVM/FS/Windows Job/fixture cleanup은 실제지만 서버/DB/S3/렌더링/WorkerApplication/보안·권한·GC/remote Delete/Abort 실행은0이다.

```powershell
python -B scripts/test_protected_source_chain.py --parent <새소유절대부모경로> --run-id <새UUIDhex> --java-home <확인된Temurin21.0.11+10home>
```

이 명령은 실행된 source의 재현 설명이며 추가 실행 승인이나 이번 작업의 재실행 지시가 아니다.

## lifecycle 위험: 같은 handle만으로 끝나지 않는 것

| 경계 | 유지해야 할 책임 / 미입증 위험 |
|---|---|
| renderer/source owner | 렌더러·자식 물리 종료 후 open. 외부 기존 writer/mapping이 있으면 #197처럼 보호 미획득이 정상 실패일 수 있음. 강제로 writer를 닫거나 shared-write 허용으로 통과시키지 않음 |
| 첫 whole SHA/형식검사 | 동일 protected bytes를 기존 PENDING claim과 대조. 실제 parser는 아직 별도 Path open이므로 제품 연결 완성 불가 |
| serial/parallel part | 독립 offset cursor로 정확한 count만 공급. shared channel position은 쓰지 않음. 한 part의 view close가 parent를 닫지 않게 하되, parent 소유자는 모든 소비가 끝날 때까지 보호를 유지해야 함 |
| backpressure/재구독 | [BodyPublishers.ofInputStream 공식 계약](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpRequest.BodyPublishers.html#ofInputStream(java.util.function.Supplier))은 반복 요청을 위한 새 stream supplier를 사용한다. 수동 새 stream 모델만 통과했으므로 실제 subscription/cancel/error/EOF callback과 owner lease 수명은 별도 TEST 필요 |
| interrupt/cancel | [FileChannel.read 공식 계약](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html#read(java.nio.ByteBuffer,long))상 읽는 thread interrupt는 공유 channel 자체를 닫을 수 있음. view.close를 분리했어도 interrupt 전파까지 격리된 것은 아님. 다른 part도 보존/실패 처리해야 하며 묵시 Path reopen 금지 |
| open view가 있는 parent close | 이번 모델은 명시적 revoke 후 모두 실패하는 구조다. 자동 reference counting/드레인 대기/취소 완료를 구현한 것이 아님. “HTTP send가 끝났다”와 stream 소비 종료가 같은 시점인지 먼저 확인 |
| HELD/응답 유실 | 보호 token은 업로드/Complete 성공 증거가 아님. 같은 transfer/uploadId/ordered ETag/exact version 근거와 기존 인증 status만 사용. 새 Create/latest 추측/HTTP fallback 허용 금지 |
| 재시작/권한 상실 | 메모리 session은 무조건 폐기. 새 handle로 기존 size/whole SHA/receipt를 다시 검사. Worker ID/current Attempt/round/fingerprint/secret/Lease/cancel/deletion은 서버에서 현재 상태로 재검사 |
| final ACK/discard | 인증된 동일 Output ACK→기존 영속화/정리 순서 유지. Windows delete 공유를 막은 handle을 닫은 뒤 path가 교체될 틈은 남음. 닫았다는 이유로 임의 path 삭제 허가 금지. 이 경합을 새로 실증하지 않았음 |

ExtendedOpenOption은 jdk.unsupported/vendor/provider 의존이다. 표준 FileLock/read-only 속성이 같은 보장을 제공하지 않는다. 같은 handle도 메모리 매핑·권한/경로 공격·다른OS/네트워크FS를 모두 막는 immutable snapshot 증거가 아니다. 이번은 승인된 관리 Worker의 로컬 일반 파일 모델로만 제한한다. 제품의 기존 full SHA도 모든 TOCTOU/ABA를 완전히 제거하는 것은 아니며, 그 한계를 근거로 검증을 줄이지 않는다.

## 비용 산식: 기존/이상화/이번 실측을 분리

F는 파일 bytes, n은 part 수, V는 형식검사가 실제 읽는 논리 bytes다. V를 무조건 F로 두지 않는다. PNG CRC·EXR 구조검사와 JDK PNG decode는 같은 CPU/읽기 책임이 아니다.

| 경로/범위 | 논리 read 식 | 조건 |
|---|---|---|
| 기존 fresh MultipartSubmission→SERVER_VERIFIED verify |(2n+7)F|source-derived. READY/바깥 recovery/finish 제외 |
| 같은 범위에 part prepare+최초 송신을 합친 부분 경로 |(2n+9)F+V|각 part supplier1회, 재시도/재구독0 가정. READY 포함이면 별도+F |
| 보호 수명 전체가 입증됐다는 가상의 최소 연결 |3F+V|whole1F+part plan1F+payload1F. 기존 verify 전부를 안전 생략할 수 있다는 증명은 아님 |
| #193 관측용 local probe |20F whole+range F+별도 구조 read|실제13MiB TEST이며 추가 load/ACK/recovery 포함. 위 fresh 식과 경로 다름 |
| 이번 모델 |381B|F70B, PNG decoder/3번 whole 및 반복·겹친 range 반례 포함. transfer 성능 실측이 아님 |

기존 F=13,685,571B/n3에 첫 부분 경로를 대입하면15F+V=205,283,565B+V, 가상3F+V는41,056,713B+V다. 이 차이는 **이상화 가정의 산술**이지 안전 절감 S나 실측 개선량이 아니다. 해당 파일을 이번에 열지 않았다.53part/263.25MiB도 미생성 투영일 뿐이며2nF 지배항106F≈27.250GiB를 제거했다고 주장하지 않는다. 실제 hash 호출 감축0, 새로운 CPU/RSS/물리 I/O/속도 개선 수치0이다. #192의host2GiB/S3 tmpfs 증설은 미승인,256MiB calibration BLOCKED를 유지한다.

## 가장 작은 다음 한 단계와 Go/No-Go

추천은 **별도 승인을 받아 형식검사 입력 seam만 검토하는 작은 PR**이다. 기존 parser 로직을 그대로 두고 read-only `length/position/readFully/readInt/readLong/readUnsignedByte/seek` cursor를 입력받을 수 있는지 먼저 설계한다. 기존 Path 진입점/오류 코드/EOF/endian/PNG CRC/EXR chunk·overlap 검사 의미는 유지해야 한다. Path wrapper와 보호 FileChannel cursor를 같은 parser에 통과시켜 작은 유효/손상 PNG·EXR의 결과/예외를 대조하는 것이 수용 기준이다. **제품 source 변경 승인이 필요하며 이번에 시작하지 않았다.** parser를 TEST 쪽에 통째로 복사해 동등성을 주장하는 방법은 권고하지 않는다.

- Go는 입력 seam의 구현·기존 의미 보존 검토/별도 허용된 작은 TEST까지만이다. 여전히 모든 기존 full verify/receipt/auth/fencing/HELD/ACK 동작을 유지한다.
- No-Go/HOLD: parser가 Path를 조용히 재open하거나 검증을 일부 생략, EOF/seek/CRC/chunk 결과 변경, consumer의 close/interrupt가 다른 part를 깨는데 성공으로 처리, 새 프로세스 token 재사용, cleanup TOCTOU 미해결, vendor/provider 미지원이면 제품 연결을 보류한다.
- 이후 publisher 수명/interrupt/종료·재시작의 실제 연동은 별도 gate다. 이 PNG 모델이나 #197의10개 결과만으로 제품 최적화·운영 활성화를 승인하지 않는다.

기존 소유 worktree clean과 main/merge 상태를 확인하고 새 독립 브랜치에서만 작업했다. 비소유 Java/Docker/원시 자료는 읽기 전용 확인 후 보존했으며 실행 자원은 새 UUID의 자기 것만 정리했다. #157/#159 OPEN, 새 Draft PR 하나, no ready/no merge/no issue close/no 다음 자동 착수를 유지한다.
