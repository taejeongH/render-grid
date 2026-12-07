# 실제 HTTP BodyPublisher와 보호 channel 수명 TEST

## 결론

**PASS_NARROW_ONLY. 실제 HttpClient의 loopback 요청 4개를 1회 suite에서 관측했다. C1 제품 통합과 SHA 검증 감축은 여전히 HOLD다.** 제품 Worker, parser, ResultJournal, MultipartReceipt, 인증·ACK·fencing, DB/API/config/Gradle 의존성은 변경하지 않았다. A 전체 SHA 검증 유지, B 제품 비권고 판단도 그대로다.

가장 중요한 결과는 **future/구독 취소와 stream/parent close가 같지 않았다**는 것이다. `CompletableFuture.cancel(true)` 뒤 실제 구독 cancel callback 1회를 관측했다. 그러나 500ms 관측창 동안 stream close는 없었고 parent channel은 열려 있었다. caller가 부분 view를 명시적으로 닫은 뒤 같은 보호 Source와 같은 publisher의 새 구독으로 같은 범위를 보내 HTTP200과 SHA 일치를 확인했다. 이를 JDK 자동 재시도나 제품 Multipart 복구 성공이라고 부르지 않는다.

## 실행 원장과 환경

| 항목 | 실제 값 |
|---|---|
| 기반 main | #200 squash `73d18b3621d1aed564bcf821234a7956b16ae5ac` |
| 실행 clean source | `0d51f2e05520f4bc5f196fcd538b52c064be38e6` |
| runId | `b42615a80ce6471c8d063484f9493fc5` |
| 결과 | PASS_NARROW_ONLY / exit0 |
| 컴파일·시험 | javac1회 + TEST JVM1회, 재실행0, Gradle0 |
| controller wall time | 3.156초, compiler/시험/정리 포함 |
| Java 내부 wall time | 1272.0029ms, 성능 개선 근거가 아님 |
| 환경 | Windows11 Home build26300 / NTFS / Eclipse Adoptium Temurin21.0.11+10-LTS x86_64 |
| 실제 provider | `sun.nio.fs.WindowsFileSystemProvider` |
| listener | 동일 시험 JVM의 `127.0.0.1:6877`, OS가 port0 요청에 배정 |
| 원시 원장 | [새 sanitized JSON](http-protected-source-lifetime-159-evidence.json) |
| 원시 SHA256 | `ac8eb4220baeaa927110aae3da6f510a11bfb703dccd95eef311a54a60ababc0` |
| Java TEST SHA256 | `f1bf5d66d2b4b40a94a64fe0b611186e9e11a87a3433d3add8f6850186754ed1` |
| runner SHA256 | `ab560ec0b7311718c2cdbbbd6b35b976b0e4a38717f209dcdfcd125b2e2158bf` |

원장은 private 실행 root의 `evidence.json`을 그대로 복사했다. native OS path/credential/서명 URL/stack은 공개 JSON에 없다. 최종 문서 커밋과 실행 소스 차이는 README·보고서·새 증거 JSON뿐이다. #193~#200의 기존 문서와 원장은 수정하지 않는다. before/final 원장 파일시각은 각각 `2026-12-07T02:51:17.416470Z`, `2026-12-07T02:51:20.576225Z`이며 case별 wall timestamp 센서는 없다. callback 순서는 sequence counter로만 기록했다.

## 실제 제품 경로와 이번 TEST 경계

| 현재 main 코드 | 읽기 전용 분석 결과 | 이번 시험과의 관계 |
|---|---|---|
| `worker/.../WorkerApiClient.java:292–316`의 `uploadMultipartPart/partStream` | 5초 요청 timeout, `fromPublisher(ofInputStream(supplier), part.size)`를 사용한다. supplier는 **Path를 다시 여는** bounded InputStream을 만든다. 자식 stream close는 그 stream의 파일을 닫는다. | 동일 JDK publisher 조합을 실제 HttpClient에 넣었지만 supplier만 TEST 보호 Source view다. WorkerApiClient 자체를 호출한 것이 아니다. |
| `worker/.../MultipartReceipt.java:49`의 `prepare` | Path로 별도 FileChannel을 열어 part 범위 SHA를 만들고 닫는다. | 호출/수정 안 함. 실제 제품 receipt binding 증거 아님. |
| `worker/.../MultipartSubmission.java:17–58` | 기존 whole SHA/형식 검사, part 전 검증과 요청 예산, ETag 영속화, Complete 불명 HELD 보존을 수행한다. 최종 finish는 SubmissionRecovery가 연결한다. | 단계·검증 횟수 그대로 유지. TEST retry는 이 복구 프로토콜과 다르다. |
| `worker/.../SubmissionRecovery.java:176–225` | finish intent와 인증된 finalize·ACK, 요청 전 취소/interrupt 검사를 담당한다. | TEST `claim`/`HELD_MODEL`을 이 로직에 연결하지 않았다. |
| `worker/.../BlenderExecution.java:351–355` | 취소 시 execution thread interrupt 및 active project download close를 수행한다. | 별도의 자기 TEST thread만 interrupt했다. 제품 취소 경로 실증 아님. |

`...`는 `src/main/java/io/rendergrid/worker`다. 실제 제품의 Path reopen을 바꾸거나 implicit fallback을 추가하지 않았다. 기존 #200의 실제 parser 근거는 [이전 보고서](shared-channel-lifetime-159.md)에 남아 있다. 이번엔 parser를 다시 컴파일·시험하지 않고 HTTP 수명에 집중했다.

지정 JDK의 `lib/src.zip`도 읽기 전용으로 확인했다. `java.net.http/jdk/internal/net/http/RequestPublishers.java`의 InputStreamPublisher는 subscribe마다 supplier를 호출한다. StreamIterator는 EOF/read 오류의 finally에서 stream을 닫는다. `PullPublisher.java`의 cancel은 cancelled flag를 설정하는 구조다. 이는 **지정 JDK 구현 근거**이며 모든 JDK의 영구 계약으로 일반화하지 않는다. 실제 동작은 다음 별도 실측으로 판단했다. 내부 JDK 코드를 제품 dependency로 도입하지 않았다.

## 시험 설계와 실제 관측

자기 synthetic binary 파일65,536B만 만들었다. EXR/PNG·Blender 결과·렌더 파일이 아니다. SHA는 `ef4636928161808e87035fa51983821677527ccd9661991c5d0126a778b2268a`다. 전송 범위는 offset37/count32,768이며 기대 SHA는 `dd021628afed7f899b62c7e03d9985a4daedd676596bbdb87b562d45b81e3a73`다.

정상 Source와 취소 Source는 독립 operation owner이며 같은 파일의 보호 read handle을 각각 한 번 열었다. 각 publisher는 자기 Source를 유지한다. 시험 중 Source open은 총2회이고, invalidation 실패 분기에서는0회다. 여러 operation의 전역 단일 handle을 구현한 것이 아니다.

### 1. 정상 요청과 동일 publisher의 명시적 재구독 — PASS_NARROW

실제 `HttpClient.send`를 같은 publisher로 두 번 호출했다. 각 subscribe가 서로 다른 view를 supplier에서 얻었다. 각각 offset37부터32,768B를 보내 서버가 실제 request body를 읽고 SHA를 응답했다. HTTP200 두 번과 expected SHA 일치를 확인했다. view는 각각 정확 count와 EOF를 확인했고 stream close가 관측됐다. 부모 channel은 열린 상태를 유지했다.

각 구독은 onNext64회/32,768B, onComplete=true, cancel0이었다. 요청2개는 테스트가 **명시적으로 보낸 별도 요청**이다. HttpClient의 redirect/auth challenge/connection retry/자동 resend 실증이 아니다.

### 2. 실제 부분 HTTP 취소와 소유자 정리·재구독 — PASS_NARROW

순서는 다음 두 경계를 latch로 확인해 고정했다.

1. 첫 view가512B를 반환하고 다음 positional FileChannel.read **이전** gate에 도착했다.
2. loopback 서버가 실제 request body512B를 읽었다.
3. caller가 future.cancel(true)를 호출했다. 결과는 true, future의 실제 예외는 CancellationException이었다. 실제 upstream Flow.Subscription.cancel callback1회를 기록했다.
4. gate와 서버 close 허가를 release했다. 서버는 성공 응답을 보내지 않고 exchange를 닫았다. 이 요청의 status는 **NOT_SENT**이며 가짜 HTTP499/200을 부여하지 않는다.
5. release 뒤500ms 동안 stream close latch를 기다렸다. **close=false**, parent open=true, source valid=true, view EOF=false였다.
6. caller가 view.close를 호출해 자기 view를 정리했다. 부분 완료 claim은 IOException으로 거부됐다. 이 TEST view는 read와 close를 동기화하므로 진행 중 read가 있다면 close가 그 read 종료를 기다린다. native blocked read에 대한 drain 상한은 입증하지 않았다.
7. source가 여전히 유효함을 확인한 뒤 같은 publisher를 **명시적인 새 HTTP 요청**에 사용했다. supplier는 새 view를 만들었고 동일 offset/count/SHA의 HTTP200을 확인했다. 새 Source나 Path reopen은 없었다.

이 한 번의 관측에서 취소 직후 이미 진행 중이던 read/버퍼가 존재했다. 취소와 동시에 모든 바이트 흐름이0이 된다고 가정하면 안 된다.

| 경계 | 정상1 | 정상2 | 취소된 요청 | 명시적 재구독 |
|---|---:|---:|---:|---:|
| 보호 파일에서 view에 반환한 byte | 32,768 | 32,768 | **1,536** | 32,768 |
| publisher onNext에서 downstream에 전달한 byte | 32,768 | 32,768 | **1,024** | 32,768 |
| 서버 애플리케이션이 read한 body byte | 32,768 | 32,768 | **512** | 32,768 |
| 서버 응답 | 200 | 200 | NOT_SENT | 200 |
| view EOF | true | true | false | true |
| transport에서 관측한 stream close | true | true | 500ms 관측창 내 false | true |

view/read 합계는 **99,840B**, onNext 합계는 **99,328B**, 서버 read 합계는 **98,816B**다. 서로 다른 경계이므로 합산하지 않는다. onNext bytes가 socket write 완료 또는 wire 전송량이라는 의미도 아니다. 취소 view의 remaining은31,232B였고 onComplete=false/onError 없음이었다. close 미관측은 이500ms 창의 결과이며 무한히 닫히지 않는다는 보장이 아니다. caller close 이후 transport가 나중에 close했을 가능성은 첫 close만 기록하는 센서로 구분하지 않는다.

이번에 제어한 것은 client future cancel과 그 뒤 fixture 서버의 응답 없는 종료다. **서버 단독 조기 응답/connection abort**, 요청 timeout, 동시 parent close, 실제 blocked read 중 interrupt는 각각 별도 scenario로 시험하지 않았다. cancel과 server close 중 단독 원인별 byte 영향을 분리한 실험도 아니다.

### 3. 이전 HTTP 완료 claim의 source invalidation — PASS_NARROW

앞서 HTTP를 완료한 정상 Source에서 새 자기 TEST thread의 interrupt flag를 설정한 후 실제 FileChannel.read에 진입시켰다. ClosedByInterruptException과 parent channel 닫힘을 확인했다. 이미 EOF/count/SHA를 만족한 HTTP view의 이전 claim도 ClosedChannelException으로 거부됐다. 아직 열려 있던 peer view와 새 view 생성 역시 거부됐다.

Source는 AtomicReference.compareAndSet으로 **최초 원인 ClosedByInterruptException을 보존**한다. 후속 ClosedChannelException이나 owner close가 그 원인을 덮어쓰지 않았다. #200 모델의 마지막 reason 덮어쓰기를 TEST-only로 개선한 부분이다. invalidation 뒤 새로운 Source/Path reopen0이며 HELD 모델로만 남는다.

이 interrupt는 HttpClient가 일으킨 것이 아니라 **별도 자기 thread에서 인위적으로 제어한 실제 read-entry 시험**이다. 앞의 future 취소가 parent를 닫았다고 결론 내리지 않는다. 서버가 받은 이전 body가 사라지는 것도 아니며, 로컬 TEST claim 폐기는 원격 ACK 취소가 아니다.

### 4. native blocked read 경합 — NOT_REPRODUCED

파일 read가 네이티브 I/O에서 실제 block됐다는 증거는 없다. latch는 read delegate 전이며 interrupt 시험은 이미 interrupt된 thread의 read 진입이다. AsynchronousCloseException을 관측하지 않았다. 이를 통과 항목으로 세거나 sleep 기반 native 경합 재현으로 설명하지 않는다.

## 수명 정책과 아직 입증되지 않은 것

TEST 소유권은 다음과 같다.

- caller가 protected Source/channel의 최종 close를 소유한다. 자식 view.close는 parent를 닫지 않는다.
- transport가 body를 소비하거나 cancel했다고 해서 caller의 parent-close 책임이 끝나지 않는다. EOF/close/cancel/future 완료는 서로 다른 사건이다.
- request 취소 뒤 active view는 caller가 drain/close하거나 source 전체를 무효화해야 한다. 이번은 작은 로컬 read에 대한 동기화 close 모델뿐이며 비동기 생산자 전반의 안전한 drain 구현을 증명하지 않았다.
- 실제 I/O 오류·interrupt에는 first cause를 남기고 source를 무효화한다. 이전에 완료한 모든 로컬 claim도 source validity를 다시 확인해야 한다.
- completion claim은 EOF+정확 count+digest+유효 source에만 근거한다. server ETag/ACK나 Lease 권한은 이 모델에 없다. 재시작 시 메모리 token을 폐기하고 기존 전체 SHA 검증을 유지한다.
- Source/reader는 Path를 보관하지 않고 실패 시 재open하지 않는다. open counter는 이 TEST Source constructor 범위의 증거다. OS 전체 file-open 추적 센서는 없다.

same handle은 immutable snapshot이 아니다. 이번에 기존 writer·mapping·hardlink·symlink 보호를 다시 시험하지 않았다. 이전 #197~#200의 한정 보호 결과를 확대하지 않는다. plain binary에 대한 실제 HTTP 경로이지 RenderGrid 서버·WorkerApplication·S3·ResultJournal 복구 E2E가 아니다. 기존 production partStream은 계속 Path 기반이다. 안전한 per-source active subscription/drain 수명을 정하기 전 **C1 제품 통합 HOLD**, SHA 검증 감축0을 유지한다.

## 자원·정리·재현

Python `-B`와 helper import 전 dont_write_bytecode를 함께 사용했다. AST 순서와 main 미호출 안전 import를 확인했고 pycache0/소스 상태 불변을 확인했다. compile/test는 clean commit에서만 허용했다. 기존 공유 Java PID19796은 비소유로 보고 제어하지 않았다. 기존 Docker container·DB·worktree에 쓰지 않았다.

첫 spawn 전에 Job memory512MiB/affinity1/active process1을 설정·재조회했다. compiler와 시험 JVM은 순차 실행하고 PID/image/creation time과 Job membership을 확인했다. heap 각128MiB, 전체120초, handshake≤5초, host16MiB, logical read16MiB 상한이었다. compiler PID11544와 시험 PID12944의 생성 FILETIME은 원장에 있다. 두 actor는 같은 OS process로 동시에 실행된 것이 아니다. server/client/thread는 시험 JVM 내부에 있다. 외부 proxy/redirect는 사용하지 않고 URI를127.0.0.1 및 배정 port로 제한했다.

- Job peak commit **179,781,632B**, sampled aggregate RSS peak **108,023,808B**. compiler/test Job 값이며 Python controller는 제외한다. affinity1은 CPU시간 측정이 아니다.
- body source의 실제 channel read 반환량99,840B를 직접 누적했다. fixture 생성 메모리→파일 쓰기와 해시 oracle의 메모리 읽기는 이 수치가 아니다. metadata/kernel/wire/physical disk I/O는 NO_SENSOR다.
- 실제 listener1개/요청4개, 최대 range32KiB였다. 외부 서비스·S3/PG/Blender/WorkerApplication0, 권한·버전삭제·GC·Abort0이다.
- server.stop/executor 종료/Job close/소유 JVM 종료/fixture1개 삭제를 확인했다. 종료 후 해당 port의 LISTEN 조회에도 결과가 없었다. native handle 전수 검사 센서는 없지만 자기 fixture 삭제가 성공했다.
- 자기 root에 private log/class/raw 등17파일 **63,797B**를 증거로 남겼다. 이는 정리 후 보존량이며 host peak 값이 아니다. 자기 fixture/pycache 잔존0, 비소유 파일·프로세스 정리0이다.

```powershell
python -B scripts/test_http_channel_lifetime.py --parent <소유_절대경로> --java-home <Temurin21.0.11_JDK_절대경로> --run-id <새_UUID_hex>
```

이 명령은 재현법이며 추가 실행 승인이 아니다. runner는 실행 오류·cleanup 실패·최종 evidence write 실패를 nonzero로 처리하는 기존 finalizer를 사용한다. JUnit 전체 suite나 Gradle build 검증은 하지 않았다. 다음 최소 단계는 실제 제품을 바꾸기 전에 **단일 owner의 명시적 cancel/drain/invalidation 정책을 parser·hash·publisher의 동시 수명과 연결하는 좁은 TEST 설계**를 리뷰하는 것이다. native blocked I/O/timeout/자동 retry/멀티 subscriber 동시성까지 안전성이 확인되기 전 제품 연결을 시작하지 않는다. #157/#159는 OPEN으로 유지하고 이번 Draft 리뷰를 기다린다.
