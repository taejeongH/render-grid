# 공유 FileChannel의 parser·range consumer 수명 검증 준비

> **후속 승인 실행 결과:** 아래 최초 사전검사 FAIL은 보존한다. 별도 run `9e82f857a21d49b6b6accdfd0fe87c68`에서 focused 시험 1회를 수행했고 PASS_NARROW_ONLY였다. [후속 실측 절](#후속-승인-실행-2026-12-07)과 [새 원장](shared-channel-lifetime-159-followup-evidence.json)을 구분해 읽는다. C1 제품 통합은 여전히 HOLD다.

## 결론과 실제 실행 경계

**C1 제품 통합 HOLD. 이번 Windows 시험은 사전검사 FAIL이며, Java 컴파일과 channel 시험은 미실행이다.** 시험 코드가 존재하는 것과 관측이 완료된 것을 구분한다. 기존 A 전체 SHA 검증을 유지하고 B 비권고 판단도 바꾸지 않는다. 제품 코드, parser 규칙, Worker 연결, 검증 횟수, 설정, 의존성 변경은 없다.

기반은 #199 squash `c68125ea7f3b5cf76811eca56306d7a8cac38019`이다. #199의 실제 parser cursor 근거는 [이전 보고서](output-validator-cursor-159.md)에 그대로 보존한다. 이번 시도는 실행 소스 `f0bbe0ea8bb9f06a8505c8f12586743a19b11782`, run `60cb59f7b48d4732b2e8c599a5fc54e4`이다. [별도 증거 JSON](shared-channel-lifetime-159-evidence.json)은 도구가 반환한 실패 stdout 텍스트와 그 UTF-8/CRLF 표현의 SHA(원 OS pipe byte 캡처는 아님), 종료 코드 1, 사후 읽기 전용 원인 확인, 자기 생성 파일 정리 내역을 기록한다. 기존 원장은 수정하지 않았다.

### 예상과 실제

| 항목 | 구현된 시험 계획 | 실제 결과 |
|---|---|---|
| 환경 | Windows11 NTFS / Temurin21.0.11+10-LTS / provider와 java.home 일치 검사 | 사전 release/NTFS/여유 메모리 게이트 뒤 clean 검사에서 중단. 시험 JVM의 provider 확인은 NOT_TESTED |
| 실제 parser | 정상 PNG, 손상 PNG CRC, 기존 작은 scanline/multipart EXR fixture 4개 | NOT_TESTED |
| range 수명 | interleaved/parallel cursor, view close, EOF·digest, fresh view | NOT_TESTED |
| parent close | outstanding view/new view/실제 parser 거부 | NOT_TESTED |
| close 경계 | FileChannel.read **직전** latch에서 close | NOT_TESTED. 설계상 native blocked read 검증이 아님 |
| interrupt 경계 | 자기 스레드의 interrupt flag 설정 후 실제 read 진입 | NOT_TESTED. ClosedByInterruptException은 기대값이며 관측값이 아님 |
| native read 도중 interrupt/async close | 실제 block 상태를 확인할 센서 없음 | NOT_TESTED. 다음 시험도 재현되지 않으면 NOT_REPRODUCED 유지 |
| 실제 HTTP publisher cancel/ACK | 네트워크 실행 범위 밖 | NOT_TESTED |
| 컴파일/표적 실행 | javac 1회 + Java 1회 계획 | **둘 다 0회**, Gradle 0회 |

실행기는 helper를 import한 뒤 clean 여부를 검사한다. Python이 이때 `scripts/__pycache__`에 helper 3개의 bytecode를 만들었다. clean 검사는 그 미추적 파일을 거부하여 ValueError로 종료했다. 이는 하네스 격리 결함이며, 파일 무결성이나 JDK channel 보호의 실패가 아니다. 실패 뒤 **재실행하지 않았다**.

사후 최소 수정은 helper import 전에 `sys.dont_write_bytecode=True`를 설정한 것이다. 이 수정으로 시험을 다시 실행하지 않았으며, 성공을 주장하지 않는다. 실행 시 SHA와 최종 PR SHA 사이에는 이 TEST runner 수정 및 보고서·README·증거 추가가 있다. 문서만의 차이라고 표현하면 안 된다. 초기 사전검사 오류는 runner 최종 원장 작성 전 발생했으므로, JSON은 runner가 완주하여 만든 원장이 아니라 stdout과 사후 조사로 작성한 별도 실패 기록이다.

## 실제 제품의 호출부와 소유권

다음은 기반 main 소스에서 확인한 사실이며 실행 결과가 아니다.

| 코드 위치 | 현재 책임과 공유 channel 전환 시 위험 |
|---|---|
| `output-validation/.../OutputFileValidator.java:validateChannel` | 외부 caller가 준 channel로 실제 PNG/EXR parser를 호출한다. channel 소유권이나 전송 권한을 제공하지 않는다. 형식 검사 성공은 ACK가 아니다. |
| `output-validation/.../FileChannelCursor.java` | 별도 논리 position으로 `channel.read(ByteBuffer, position)`한다. parser cursor가 부모 channel을 close하지 않고 Path로 reopen하지 않는다. read 자체의 interrupt 영향은 별개다. |
| `worker/.../WorkerApiClient.java:297–328` | `ofInputStream` supplier가 매번 Path 기반 `partStream`을 만든다. 현재는 자기 InputStream을 닫는 구조이다. 이번 TEST view와 제품 partStream은 동일 구현이 아니다. |
| `worker/.../BlenderExecution.java:351–355` | 취소는 execution thread를 interrupt하고 active project download를 close한다. 미래 공유 channel에서 같은 interrupt가 어떤 consumer에 전달되는지 별도 통합 검증이 필요하다. 현재 Worker 결함이 재현됐다는 뜻은 아니다. |
| `worker/.../SubmissionRecovery.java:176–194,216–225` | finish intent·인증된 finalize·ACK와 요청 전 취소/interrupt 검사가 존재한다. 이 정책은 그대로 유지한다. TEST 모델의 completionClaim은 여기에 연결하지 않는다. |
| `worker/.../WorkerApiClient.java:448` | client close는 HttpClient의 수명 종료이다. 단순 stream close와 동일하지 않으며 실제 HTTP 취소는 이번 범위 밖이다. |

경로의 `...`는 각각 `src/main/java/io/rendergrid/validation` 또는 `src/main/java/io/rendergrid/worker`를 뜻한다. Worker 통합 전에는 취소를 발생시키는 thread, publisher 재구독, parent 소유자, parser 호출자가 같은 source 수명을 공유하는지 명시해야 한다.

## TEST-only oracle 설계

`scripts/c1/ChannelLifetimeTest.java`의 Source만 Path를 열고 READ+NOSHARE_WRITE+NOSHARE_DELETE로 channel을 획득한다. Source는 Path를 보관하지 않는다. View는 고정 offset/count의 positional read를 사용한다. View close는 view만 닫고 parent는 닫지 않는다. parent close와 I/O 오류는 source를 무효화한다. 정상 EOF를 실제로 확인하고 count와 digest를 충족한 view만 TEST completionClaim을 만들 수 있다. count만 읽고 EOF를 보지 않은 경우, 부분 읽기 취소, 오류, source 무효화 뒤에는 claim을 거부하도록 작성했다. 이 정책은 **미검증 모델**이며 제품 ACK·Lease·서버 권한이 아니다.

두 view의 병렬 읽기는 latch와 별도 offset으로 통제한다. close gate는 real read 전에 도착했음을 `delegateCalls=0`으로 확인한 후 부모를 닫는다. 이 경우 ClosedChannelException을 기대하며 AsynchronousCloseException 관측으로 포장하지 않는다. interrupt 시험도 이미 interrupt된 자기 thread에서 real read에 진입하는 것이며, OS read가 block된 중간에 interrupt한 것이 아니다.

premature EOF 시험은 자기 파일을 변경하지 않고 TEST 생성자에만 기대 길이 F+1을 주입한다. 정상 range factory는 파일 범위를 넘는 길이를 거부한다. EOF 뒤 source model은 HELD_MODEL이지만, 같은 channel의 형식 parser만 직접 호출하면 여전히 유효 PNG라고 판단할 수 있도록 대조한다. 이 차이는 **형식 검사와 원본·전송 소유권 guard를 분리해야 한다**는 설계 설명이다. 아직 실행해 확인한 현상이 아니다.

Path reopen 부재 확인도 모델의 Source open counter와 실패 분기의 코드 구조에 한정한다. OS 전체의 모든 open을 센싱하지 않는다. same handle은 snapshot이 아니며 #197의 공유 제한 결과를 모든 mapping·writer에 대한 보장으로 확대하지 않는다.

## 자원과 정리

계획은 새 파일 ≤16MiB, logical payload ≤16MiB, JVM heap 각각128MiB, compiler와 test를 순차 실행하는 Windows Job ≤512MiB/CPU1/active process1, 전체120초, latch≤5초이다. Python 제어기는 Job 밖이며 이 한도를 제어기 RSS까지 포함하는 것으로 설명하지 않는다. Gradle·캐시 라이브러리·DB·S3·Blender·WorkerApplication·네트워크 서비스는 필요 없다.

실제로는 Job 생성 이전에 종료했다. Job 한도 적용과 child membership은 **이번 실행에서 NOT_TESTED**이다. run root, fixture, Java 프로세스, 서비스 생성 모두0이다. helper import가 만든 자기 worktree bytecode 3개만 정확한 이름과 부모 경로를 확인해 제거했고 빈 cache directory도 제거했다. 다른 프로세스·파일·Docker 자원은 정리하지 않았다. 파일별 크기와 SHA는 증거에 남겼다. controller 실패 이전 wall time, RSS, parser read byte sensor는 없으므로 null/NO_SENSOR다. payload read는 시험 미시작으로0이다.

## 다음 최소 단계와 Go/No-Go

다음 실행은 별도 사용자 승인 뒤 **수정된 runner의 같은 focused compile/test 1회**만 제안한다. 이번에는 자동 실행하지 않는다. 실행 전 clean source SHA와 tool SHA를 고정하고 bytecode 생성 방지, Job 재조회·membership, fixture와 논리 read 예산을 확인해야 한다. 컴파일 FAIL도 최초 실패로 보존하고 재실행하지 않는다.

통과하더라도 공유 channel 제품 통합은 HOLD다. 필요한 최소 수명 정책은 source 단일 owner, view.close와 parent.close 분리, interrupt/close 발생 시 모든 consumer와 과거 completion token 무효화, 부분 read/EOF 실패를 성공으로 취급하지 않기, silent Path reopen 금지다. 재시작은 새 handle과 기존 full SHA 검증을 요구해야 한다. 실제 HTTP publisher cancellation, native blocked I/O 경합, Worker 취소·ACK·원본 삭제 수명은 후속 gate이며 이번 PR에서 제품에 적용하지 않는다. #157/#159는 열린 상태로 유지한다.

## 후속 승인 실행 — 2026-12-07

### 소스와 원장

사용자 별도 승인으로 기존 #200 코드를 한 번 실행했다. 코드 변경 없이 clean HEAD `4b83bb49ce86fb9647d0506b67e583edfdb38d6e`에서 실행했으며, 이번 보완의 최종 커밋에는 문서·README·새 JSON만 추가된다. 최초 실행 `f0bbe0e…`와 이번 실행을 혼합하지 않는다.

- run: `9e82f857a21d49b6b6accdfd0fe87c68`
- controller 최종 판정: **PASS_NARROW_ONLY**, exit code **0**
- javac **1회**, 시험 JVM **1회**, 재실행 **0회**, Gradle **0회**
- 실행·컴파일·정리 포함 controller wall time: **4.641초**. 성능 개선 측정이 아니다.
- before 원장 생성 시각: `2026-12-07T02:03:59.737265Z`, 최종 원장 파일 시각: `2026-12-07T02:04:04.382310Z`. 파일시스템 메타데이터 기준이며 개별 case timestamp 센서는 없다.
- [공개 JSON](shared-channel-lifetime-159-followup-evidence.json)은 private `evidence.json` 원시 바이트의 그대로 복사본이다. SHA-256: `4ff17eb1c44faee3dfa6c54e2bd06b02ba71426dee5671c792f853839b317738`.
- runner SHA: `5cac250233e324a96fa30fe6df880224caf8c258bf6c5a63f95ced5c981e210f`, Java TEST SHA: `cb820da60aacf4ecd3f1cb2fff1a6de9cf5d25b2426663ac0d6baa1c63e79a80`.

최초 FAIL JSON은 수정하지 않았다. Git blob SHA는 `aba0b19ffaecbaa3bb60bda53d190b96c70ed691c8437ce364b8e7db00a0791a`이다. 보존 확인용 사후 스크립트에서 checkout 물리 바이트와 Git blob의 직접 비교는 CRLF/LF 차이로 실패했다. 이는 Java 시험 결과가 아니라 원장 비교 도구의 조건 오류다. 읽기 전용 진단으로 차이가 줄바꿈뿐임을 확인했고, 최초 파일 변경 없이 `git diff`가 없음을 확인했다. 이 진단 때문에 focused 시험을 다시 실행하지 않았다. 과거 FAIL을 PASS로 바꾸지도 않았다.

### bytecode와 플랫폼 사전 게이트

Python AST로 `sys.dont_write_bytecode=True`가 helper import보다 먼저 실행됨을 확인했다. `python -B`로 runner를 module로 import하되 `main()`은 호출하지 않는 안전 확인도 했다. helper import 이후 `sys.dont_write_bytecode=true`, `scripts/__pycache__` 없음, git clean 전후 동일을 확인했다. 실제 시험도 **`python -B`**로 실행하여 interpreter 시작부터 bytecode 쓰기를 막았다. clean 검사 완화·무시·git clean은 하지 않았다.

OS는 Windows11 Home build26300, 파일시스템 NTFS, 실제 시험 JVM은 Eclipse Adoptium **21.0.11+10-LTS**, x86_64였다. provider는 `sun.nio.fs.WindowsFileSystemProvider`이며 실행 JVM의 `java.home`이 지정 JDK와 일치했다. javac/java는 같은 지정 JDK의 실행 파일이고 spawn 후 실제 image identity가 요청 경로와 같은지 검사했다. 최초 spawn 전 Job 제한을 설정·재조회했고 각 PID가 Job membership에 속하는지 확인한 뒤 시험 permit을 전달했다. compiler PID13496, 시험 PID9048 및 각 생성 FILETIME은 새 JSON에 기록돼 있다.

비소유 Java/Blender 프로세스와 실행 중 Docker container는 사전 조회에서 표시되지 않았다. 별도 담당 agent도 없었다. 기존 root와 다른 worktree는 수정하지 않았다. 실험 전 호스트 여유 메모리는 약41.9GiB였으며 가용 리소스를 할당·소모해 시험하지 않았다.

### 실제 관측 matrix

10개 `PASS_NARROW`는 **기대된 거부 포함 10개 시나리오 행**이다. JUnit test method 10개 또는 전체 Worker E2E가 아니다. 새 결과 JSON 12행 중 나머지2행은 아래 미재현·미검증이다.

| case | 실제 관측 | 판정 |
|---|---|---|
| 실제 parser 4입력 | PNG68B 정상→PNG, CRC 손상68B→InvalidOutputFormatException, 기존 합성 scanline EXR134B·multipart EXR191B→EXR. 모두 caller channel 열림/position2 유지 | 4 PASS_NARROW |
| interleaved/parallel | 범위별 cursor 독립, EOF/digest 일치, 외부 channel position1 유지. view 합계10B 반환 | PASS_NARROW |
| view soft close·fresh stream | 부분 view1B/remaining2에서 close 후 읽기·claim 거부. 정확히3B만 읽고 EOF 미관측인 view도 claim 거부. 새 view3B와 재구독 모델은 EOF·digest 일치. 부모 열림/유효 유지 | PASS_NARROW |
| parent close | 기존 view는1B 읽은 뒤 remaining2. 이후 read/new view/실제 parser와 완료 claim 거부. ClosedChannelException, 부모 닫힘 | PASS_NARROW |
| read delegate 직전 close | latch에서 real read 호출 전임을 확인하고 parent close. 실제 시도는0B 반환/remaining3, ClosedChannelException | PASS_NARROW. **native in-progress 경합 아님** |
| pre-interrupted read entry | 자기 thread의 interrupt flag가 true인 채 실제 read 진입→ClosedByInterruptException, interrupt flag 유지,0B 반환, 공유 channel 닫힘 | PASS_NARROW. **이미 block된 read의 interrupt 아님** |
| 위 interrupt 뒤 peer·claim | 먼저3B+EOF/digest를 완료한 peer도 read/기존 claim/새 view/실제 parser 재시도 모두 ClosedChannelException. 실패 분기 새 Source open0 | 같은 interrupt case의 assertion |
| premature EOF | TEST 기대 길이 F+1 fault에서68B 반환/remaining1, EOFException. 부모는 열렸으나 modelValid=false, claim/new view/guarded parser 거부 | PASS_NARROW |
| native blocked read 중 interrupt/async close | block 상태 입증 없음. AsynchronousCloseException 관측 없음 | **NOT_REPRODUCED** |
| 실제 HTTP BodyPublisher 취소/재구독 | 네트워크/HttpClient 실행 안 함 | **NOT_TESTED** |

PNG는 ImageIO로 생성했지만 검사는 **실제 제품 OutputFileValidator.validateChannel**을 호출했다. EXR은 기존 작은 합성 구조 fixture이며 새 Blender 렌더가 아니다. soft close의 부모 유지와 I/O 실패에 따른 source invalidation은 구분한다. EOF 모델의 부모 channel은 여전히 열려 있어 raw format-only parser를 직접 호출하면 PNG가 반환됐다. 따라서 parser 성공만으로 전송 완료·원본 소유권·ACK를 승인하면 안 된다는 경계를 확인했다.

pre-interrupt 뒤 source의 마지막 invalidationReason은 후속 peer 읽기의 `ClosedChannelException`으로 덮인다. 최초 원인은 해당 view.failureType 및 thread.exceptionType의 `ClosedByInterruptException`에 남아 있다. 이 TEST 모델의 reason 필드는 최초 장애를 영구 보존하는 audit log가 아니다.

### byte·자원·정리 해석

Windows Job peak commit **165,699,584B**, sampled aggregate RSS peak **118,345,728B**였다. compiler와 시험을 순차 실행한 같은 Job의 값이며 Python controller RAM은 포함하지 않는다. Job memory512MiB/CPU affinity1/active1 제한을 시작 전에 재조회했다. 각 JVM heap128MiB, 전체120초·handshake5초 제한을 유지했다. CPU affinity는 1개 논리 CPU 고정이며 별도 CPU 사용시간 센서는 없다.

여섯 range case가 기록한 반환 byte 합은 **92B**다. 이는 parser read와 read 실패·EOF syscall을 포함한 총 논리 I/O가 아니다. 실제 parser read byte 센서는 `NO_SENSOR`이고 OS physical I/O·wire byte 센서도 없다. 입력 최대191B와 고정된 작은 parser/범위 호출로 예산 내 수행했으며 총16MiB를 실제 측정해 읽었다는 의미가 아니다. 물리 I/O 절감·성능 향상을 주장하지 않는다.

Job close, 두 소유 프로세스 종료, fixture5개 삭제를 확인했다. 자기 root에 원장·private log·class 등19파일 총 **60,549B**를 보존했다. fixture 잔존0, bytecode cache0이다. 파일 생성 상한16MiB는 실행 중 매 poll에 검사했다. 별도 host peak byte 센서는 없으므로60,549B는 정리 뒤 보존량이다. 서비스/DB/S3/Blender/WorkerApplication 실행0, 권한·삭제·GC 요청0이다. 기존 사용자 cache나 다른 worktree 자료는 정리하지 않았다.

### 재현 명령과 후속 판단

아래는 재현법일 뿐 추가 실행 승인이 아니다. 절대경로는 환경별 소유 root/JDK 인자로 전달한다.

```powershell
python -B scripts/test_channel_lifetime.py --parent <소유_절대경로> --java-home <Temurin21.0.11_JDK_절대경로> --run-id <새_UUID_hex>
```

**제품 C1 통합 HOLD**를 유지한다. actual pre-interrupt가 공유 channel 전체를 닫는 위험은 확인했지만, native blocked read와 실제 HTTP publisher 취소 수명은 아직 입증하지 않았다. 다음 최소 gate는 source owner 한 곳에서 invalidation을 전파하고 모든 consumer/기존 completion token을 폐기하는 정책을 실제 publisher 수명과 연결할 수 있는지 별도 승인된 좁은 TEST로 확인하는 것이다. silent Path reopen·자동 fallback 금지와 재시작 전량 검증은 유지한다. 이번에는 Worker 연결·검증 감축·다음 시험을 시작하지 않고 리뷰를 기다린다.
