# OutputFileValidator 입력 seam: 실제 PNG/EXR parser의 Path·FileChannel 회귀

## 이번에 구현한 것과 결론

기준 main은 PR [#198](https://github.com/taejeongH/render-grid/pull/198) 병합 **`702aad98843b1d9611f360224b7577bb27572716`**다. 이번에는 TEST decoder만 만든 것이 아니라 **output-validation 제품 모듈에 입력 seam을 구현했다.** 기존 `validate(Path)`는 유지하고, 새 `validateChannel(FileChannel)`이 이미 열린 channel을 같은 PNG/EXR parser로 검사한다. Worker/서버 호출부를 새 API로 전환하지 않았다.

**소형 표적 회귀는 PASS_NARROW_ONLY다.**36개 입력에서 변경 전 Path, 변경 후 Path, 보호 channel의 형식 판정·예외 클래스·cause 클래스·공개 형식 오류 메시지가 같았다. cursor/수명3항목과 기존 서버4/Worker2 테스트 메서드도 통과해 총45개의 관측 행을 기록했다. 이는45개의 독립 JUnit 실행이라는 뜻이 아니다. 새4개 `@Test`와 기존6개 `@Test` 메서드를 제한 JVM에서 직접 호출했고 **Gradle/JUnit engine 전체 실행은 하지 않았다.**

제품 C1 전송 통합/검증 감소는 여전히 HOLD다. 현재 A의 full SHA, B 비권고/S_proven=0, HTTP_DISK/PULL/S3 TEST 기본값은 유지한다. schema/API endpoint/설정/Gradle runtime 의존성/ResultJournal/receipt/fencing/Worker 전송 코드는 변경0이다. 기존 [#197](windows-read-handle-preflight-159.md)/[#198](protected-source-chain-159.md)의 실측과 raw를 수정하거나 새 결과로 재분류하지 않는다.

## 입력 구조와 소유권

| 진입점 | 입력과 수명 | 기존 의미와의 관계 |
|---|---|---|
| `validate(Path)` | 기존처럼 RandomAccessFile을 열고 try-with-resources로 닫음. RandomAccessFileCursor가 모든 읽기를 위임 | public signature/파일 open·close 책임 유지. missing file 등 물리 I/O와 형식 오류를 구분 |
| `validateChannel(FileChannel)` | 매 호출 독립 FileChannelCursor를 만들고 논리 위치0에서 positional read. caller의 channel.position은 사용/수정하지 않음 | 새 library API. validator는 channel을 명시적으로 닫지 않음. 성공/형식 실패 후에도 caller가 계속 소유 |
| `ReadOnlyCursor` | length/getFilePointer/seek/readFully/unsignedByte/int/long의 작은 package-private 계약. write/close API 없음 | PNG/EXR parser 하나가 이 계약만 사용. 다른 형식 규칙이나 복제 parser 없음 |

`validateChannel`이라는 별도 이름을 택해 기존 `validate(null)`의 overload 모호성을 만들지 않았다. 기존 Path API를 제거하거나 FileChannel을 다시 Path로 바꾸지 않는다. 제품 코어는 `java.base`의 FileChannel만 사용한다. `ExtendedOpenOption`/jdk.unsupported는 TEST가 channel을 보호해서 여는 데만 쓰고 코어에 의존을 추가하지 않았다.

[OutputFileValidator](../../output-validation/src/main/java/io/rendergrid/validation/OutputFileValidator.java)는 입력 타입만 바꿨다. PNG/EXR private parser tail과 magic 분기 본문을 기준 main source와 문자열 대조하여 **입력 타입 이외 동일함**을 실행 전에 확인했다. 변경 전 원문은 임시 baseline classes로 별도 컴파일해 platform parent classloader에서 로드했다. 새 제품 parser로 우회하는 기준선이 아니며, 이 원문 복사본은 제품/테스트 소스로 커밋하지 않았다. 장기 유지되는 제품 parser 구현은 하나다.

### cursor 연산의 세부 계약

| 연산 | RandomAccessFile 경로 | FileChannel 경로 |
|---|---|---|
| length | 기존 length 위임 | size 조회. 내용 snapshot을 뜻하지 않음 |
| getFilePointer/seek | 기존 RAF pointer/seek 위임 | cursor 전용 long 위치. 음수는 IOException, EOF 뒤 양수 위치는 허용 |
| readFully | 기존 RAF 연산 위임 | positional read를 끝까지 반복. 부분 데이터 뒤 EOF는 EOFException이며 읽은 만큼 논리 위치 전진 |
| unsignedByte | 기존 unsigned 해석 |1B를 읽고255 mask |
| readInt/readLong | 기존 big-endian primitive | 기본 big-endian ByteBuffer 해석. EXR은 기존 littleInt/reverseBytes를 그대로 적용 |
| 진행0/closed/interrupt | 기존 RAF의 I/O 의미 | 진행 없는 read는 IOException으로 중단. closed/interrupt 등 channel I/O 예외는 형식 오류로 일괄 변환하지 않음 |

EOFException만 기존처럼 `InvalidOutputFormatException(cause)`로 변환한다. 다른 구조 거부는 기존의 cause 없는 InvalidOutputFormatException이다. 서버 Path wrapper의 `OUTPUT_INVALID`/422 및 Worker wrapper의 IOException/cause 계약은 그대로다. 새 HTTP channel endpoint를 만든 것은 아니다.

cursor의8B primitive buffer는 읽기 scratch일 뿐 검증 결과 cache가 아니다. channel이 mutable하면 다음 호출은 바뀐 bytes를 다시 검사한다. 같은 size/mtime/fileKey를 verified token으로 쓰지 않는다. FileChannelCursor는 한 validate 호출의 cursor이며 별도 호출은 별도 위치/버퍼를 갖지만 실제 동시 validation/cancellation의 모든 interleaving을 검증한 것은 아니다.

## 실제 parser 판정 matrix

기존 `OutputValidatorTest.png/exr` fixture를 재사용했다. PNG는 기존 ImageIO 작성68B, 합성 scanline EXR134B, multipart EXR191B다. 실제 Blender 렌더/픽셀 EXR decode가 아니다. 두 chunk/물리 순서/겹침/빈틈 사례는 기존 작은 EXR header/chunk를 최소 변형했다. 새 대형 입력/패딩/렌더는 없다. 모든 새 비교 fixture에1KiB 상한을 걸었으며 실제 최대191B,36입력 size 합4,654B였다. 이 합을 누적 read량으로 취급하지 않는다.

| 구분 | 입력/조건 | 변경 전 Path / 변경 후 Path / 보호 channel |
|---|---|---|
| 정상5 | PNG, scanline EXR, multipart EXR,2chunk EXR, 물리 chunk 순서를 바꾸고 table은 맞춘 EXR | 모두 기존과 같은 PNG/EXR. 단순 offset 오름차순을 새 규칙으로 추가하지 않음 |
| PNG 거부9 | empty, signature only, 잘린 primitive, truncation, CRC, IEND 누락, tail 추가, length overflow, 잘못된 bit depth | 모두 InvalidOutputFormatException.9B primitive truncation은 세 경로 모두 EOFException cause |
| EXR 기본 거부18 | scanline/multipart 각각 truncation, magic/version, 파일 밖 offset, Long.MAX_VALUE offset, 음수 chunk size, compression, attribute size overflow, 잘못된 y | 세 경로의 예외/메시지/cause가 모두 일치 |
| EXR 배치 거부4 | 틀린 table 순서, chunk overlap, gap, 극단 height가 가리키는 table 범위 | 모두 동일 거부. huge loop/새 허용 정책 없음 |

총36행 중5행 허용/31행 거부다. 각 행에서 **실제 제품 API를 호출**했다. 유효 byte는 보존했고, 거부된 입력의 실제 서버 Path wrapper도 `OUTPUT_INVALID`와422를 반환하는 ErrorCode임을 확인했다. HTTP 서버를 띄운 것은 아니다. parser는 원래 PNG CRC/IEND와 EXR attribute/table/chunk 범위를 검사하며 픽셀 전체 decode/렌더 품질은 검사하지 않는다는 범위도 유지한다.

추가로 다음을 실제 확인했다.

- `readUnsignedByte/readInt/readLong`, 부분 EOF 뒤 pointer, offset을 둔 readFully, 음수 seek와 EOF 뒤 seek를 직접 RandomAccessFile과 대조했다. 외부 channel.position=7은 유지됐다.
- 성공/형식 실패 후 channel이 열려 있고 기존 위치5/4가 유지됐다. caller close 뒤 validateChannel은 ClosedChannelException으로 거부했다.
- **보호하지 않은 일반 READ channel**에서 same-size 변조+mtime 복원 뒤 재검증이 거부됐다. 검증 cache가 생기지 않았음을 확인한 것이며 보호 handle을 뚫었다는 실험이 아니다.
- 변경 없는 `OutputValidatorTest`4개 메서드: PNG/EXR, 오류코드/EOF cause/물리 IOException, 중단 staging 원인 보존과 자기 partial 정리.
- 변경 없는 `LocalResultValidatorTest`2개 메서드: PNG/scanline/multipart EXR 및 원본 불변, 형식 불일치/원인 보존.

새 테스트의 `@Test`4개는 일반 server test discovery에서도 사용할 수 있다. 이번 제한 실행에서는 TempDir를 자기 하위 디렉터리로 지정하고 메서드를 직접 순차 호출했다. 첫 assertion 실패면 다음 메서드로 진행하지 않는 구조다. 표본 전체와 source hash는 [sanitized evidence](output-validator-cursor-159-evidence.json)에 있다.

## 실행과 자원 원장

- clean source **`d6f0af38176a2fb4dbc7fe6bc40df715b43e46c9`**, run **`3a6f21167e7f42f6a5a626664ba2dd39`**. 이후는 문서/JSON/README만 추가한다. 실패/자동 재실행0이다.
- Windows11 build26300/NTFS, Eclipse Adoptium Temurin21.0.11+10-LTS/x86_64, provider `sun.nio.fs.WindowsFileSystemProvider`, 명시한 JDK home과 실제 runtime 일치를 확인했다.
- 원래 parser 컴파일1회, 변경 후 제품+표적 테스트 컴파일1회, 회귀 JVM1회. 모두 exit0, 전체6.390초. JVM PID3264/creationFileTime을 기록하고 소유 Job 확인 뒤 permit했다. baseline/current compiler도 소유 Job에 넣었으며 동시에 최대1개 process다.
- 첫 spawn 전 **Windows Job512MiB/CPU affinity1/active1** 설정·재조회. compiler/test 각각heap128MiB, compile 포함 peak Job commit **170,790,912B**, sampled RSS peak **144,044,032B**. Python controller는 그 값에 포함되지 않으며 peak는 미측정이다.
- Gradle daemon/build 실행0, 공유 캐시 변경/다운로드0. 기존 캐시의 JUnit API6.0.3/commons6.0.3, OpenTest4j1.3.0, API Guardian1.1.2, Spring7.0.10/Boot4.1.2 등 고정 jar를 읽기 전용으로 참조했다. 정확한 jar 이름/SHA는 evidence에 있다. 가짜 Spring/예외/validator stub을 쓰지 않았다.
- host 신규 임시 데이터는 baseline source/classes, 현재 classes, 로그/원장을 포함해 종료 후 **134,088B**다. 자기 fixture root7개 제거/소유 process 종료/Job close=true, 사후 JVM PID 부재를 확인했다. 원장/컴파일 결과는 증거로 보존했다. 파일 상한16MiB/시간120초/Job512MiB를 늘리지 않았다. source checkout/Git와 읽기 전용 jar 자체를 새 실험 파일로 합산한 값은 아니다.
- 누적 payload read의 실제 센서는 **NO_SENSOR**다. 논리 read16MiB 예산은 고정 소형 fixture/호출 수와 parser의 범위 검사로 검토했다. 이번 최대F191B의 EXR header는 전진하며 table loop는 file잔여/8로 제한된다. 입력당 보수적인 검토식8F+512B와 parser 호출 상한256회를 적용해도 약0.5MiB 범위다. 이는 source-derived 안전 검토 상한이지 JFR/물리 I/O 실측값이 아니다. 기존6메서드의 작은 fixture 및 보조 binary 읽기를 포함해1MiB 이내로 검토했고16MiB를 물리 read량으로 주장하지 않는다.
- 전체 raw evidence SHA **`d21503ef60c101f6245ec9e6ee801779f419913d4ea7fe0992e79bb8ce8c0990`**. parity projection SHA `e06e317d6d4afc42ad051387c6e7d80edc0529af49607af78dbbbe82e6b963cd`, 실행 전 원장 SHA `b9fc744dfbf50b4ca88606c212b6a6baf11d0b2d3a16c71683f0134e7c7921c6`다. private compile/test log3개는 빈 파일이다. 공개 JSON은 개인 경로/stack/서명URL/credential을 포함하지 않는다.

기존 #197/#198 Git evidence 및 private run 원장은 변경하지 않았다. 새 checkout의 자동 줄바꿈으로 파일 SHA가 달라질 수 있어 기존 원장과의 동일성은 Git blob 기준도 대조했다. #198 기준 blob SHA는 기존 `9439ee80d02a9a46851a256fcee503df25874b7f598ac414fedec48a2142bd28` 그대로다. 원장을 맞추려고 기존 파일을 재작성하지 않았다.

재현 명령은 다음과 같다. 현재 승인 실행은 종료했으며 새 실행 승인이나 자동 재시도를 뜻하지 않는다.

```powershell
python -B scripts/test_validator_cursor.py --parent <새소유절대부모경로> --java-home <확인된Temurin21.0.11+10home> --run-id <새UUIDhex>
```

## 미검증과 다음 최소 gate

**Gradle 전체 build/test, JUnit engine 실행, 실제 Blender/대형 EXR/서비스/DB/S3/WorkerApplication/네트워크/HTTP 경합은 NOT_TESTED다.** 이번 source는 표적 메서드를 실제 호출했지만 전체 프로젝트 검증을 통과했다고 쓰지 않는다. 기존 모든 PNG/EXR 변종/외부 디코더/다른OS/파일시스템에 대한 완전한 동등성 증명도 아니다.

새 core seam은 channel 보호 옵션을 설정하지 않는다. 이미 열린 writer/매핑/경로 교체에 대한 획득 실패는 #197의 보수적 경계다. channel 내용 불변성을 validator가 보장하지 않으며, caller close/interrupt가 다른 소비자를 깨뜨릴 수 있다는 위험은 남는다. ordinary mutable channel 재검증 PASS도 전체 TOCTOU/ABA 배제를 뜻하지 않는다.

다음 추천은 **Worker 연결 전에 같은 FileChannel을 사용하는 parser+bounded consumer의 TEST-only 수명 검증 하나**다. interrupted read의 channel 전체 close, publisher의 재구독/stream close/cancel/consumer 종료와 parent 종료 순서를 작은 자기 파일에서 제어해야 한다. 독립 cursor가 있어도 channel 공유 취소까지 격리되는 것은 아니다. unexpected EOF/Close/interrupt를 성공/ACK/HELD 해제로 처리하지 않고 source를 보존하는 것이 Go 조건이다. parent 종료 전에 consumer 완료가 확정되지 않거나 재시작 token을 승계하면 No-Go/HOLD다. 이 후속 작업을 이번에 시작하지 않았다.

ResultJournal.ready/verify, MultipartReceipt.prepare, WorkerApiClient.partStream, MultipartSubmission, recovery/receipt/ACK/discard/fencing을 새 seam에 연결하는 것은 별도 단계다. 현재 검증 횟수 감축0, 동결 token/원본 삭제 정책 변경0, 성능 개선 주장0이다. #157/#159 OPEN, 새 Draft 하나, no ready/no merge/no issue close/no 다음 자동 착수로 리뷰를 기다린다.
