# 공유 FileChannel의 parser·range consumer 수명 검증 준비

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
