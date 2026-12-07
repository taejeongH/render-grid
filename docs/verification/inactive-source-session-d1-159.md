# D1 비활성 Source Owner API와 capability 계약

## 결론과 구현 범위

**새 제품 타입은 구현했지만 실제 Worker caller는0이다. 보호 opener는 모든 플랫폼에서 UNSUPPORTED이며 C1 제품 활성화 HOLD를 유지한다.** 기존 A 전체 SHA 검사, B 비권고, HTTP_DISK/PULL/S3 TEST OFF와 모든 upload/retry/저널/ACK/discard/fencing 동작은 그대로다.

기반 main은 #203 squash **`e59a12b0e44f481fb39041b3d85b6ad54789b10e`**다. [연결 설계와 전체 D1~D5 의존성](worker-source-session-migration-159.md)을 적용하는 첫 비활성 seam이며, D2 parser/hash/part 연결은 시작하지 않았다. 제품 output-validation core, 기존 Worker 타입, API/DB/schema/config/Gradle/runtime dependency 변경0이다. 추가된 main 타입은 worker package-private `SourceCapability`, `SourceSession`, `SourceView`뿐이다. 서비스 등록·scheduler·feature flag·자동 실행 경로는 없다.

### 새 타입의 책임

| 타입·진입점 | 구현 계약 | 보장하지 않는 것 |
|---|---|---|
| `SourceCapability.tryOpen(Path)` | Path를 저장하거나 검사·open하지 않고 UNSUPPORTED 반환. session을 반환하는 성공 경로가 없음 | Windows/Linux의 보호 획득, fallback/기존 Path 전송 자동 선택 |
| `failedOpen(IOException)` / `acquisitionConflict(IOException)` | typed AccessDenied는 ACCESS_DENIED, 일반 I/O는 OPEN_FAILED. provider가 확인한 충돌은 별도 ACQUISITION_CONFLICT로 분류하고 원인 객체 유지 | 실제 opener 실행, 임의 FileSystemException 메시지를 통한 공유 충돌 추측 |
| `SourceSession.takeUnattestedOwnership(FileChannel)` | caller가 준 parent의 정리 책임을 즉시 인수. 초기 size 조회 실패도 close를 시도하고 원인·suppressed 보존 | read-only/protected 파일 attestation, format/full SHA/신뢰된 원본이라는 판정 |
| `acquireView(offset,length)` | 한 parent의 독립 positional bounded cursor. 음수·범위 초과·overflow 방지. parent position 불변 | 파일 내용 불변·same-size mutation 검출·재open·경로 identity 보증 |
| `SourceView.completion()` / `requireCurrent` | 실제 EOF와 count, 취소 전 EOF 여부, 소유 session·generation·ACTIVE를 확인하는 로컬 ReadCompletion | SHA 검증 token, durable receipt, HTTP/S3 성공·ETag·ACK·lease·권한 |
| `close(Duration)` | 신규 발급을 DRAINING으로 막고 기존 view/read를 제한시간 동안 기다림. timeout은 INVALID+실패, parent 유지 | native parent.close 자체의 종료 시간 상한 |

`SourceSession`과 `SourceView`는 Path 필드를 갖지 않는다. session은 caller의 FileChannel 하나를 소유하고 view는 같은 참조로 `read(buffer,absolutePosition)`만 호출한다. 소유권 전달 뒤 caller는 parent를 직접 읽거나 닫아서는 안 된다. `size/generation/snapshot/firstFailure`는 종료 후에도 진단용으로 조회할 수 있으나 새 view/완료 표식은 사용할 수 없다. 새 session은 새 generation이며 이전 ReadCompletion을 받지 않는다.

**unattested라는 이름은 의도적이다.** 일반 channel 수명 구현과 “C1 보호를 획득했다”는 제품 승인을 분리했다. `protectionAttested()`와 capability `supported()`는 현재 항상false다. 같은 worker package의 미래 코드가 이 타입을 가져다 보호된 것으로 간주해서는 안 된다. 보호 provider 승인·전체 SHA/size 대조·영속 재진입 계약이 먼저다.

## capability·플랫폼 결정표

| 상황 | 현재 결과 / 원인 | 원본·전송 처분 |
|---|---|---|
| Windows11 NTFS Temurin21.0.11+10 | **UNSUPPORTED**, firstCause=null. 제품 보호 opener가 없다는 뜻이며 OS 불가능을 실험으로 판정한 것이 아님 | 이 API는 파일/전송을 시작하지 않음 |
| Linux/다른 JDK/FS/원격 share | **UNSUPPORTED**. FileLock/read-only를 동일한 보호로 대체하지 않음 | 자동 Path 우회 없음 |
| 미래 opener가 AccessDeniedException 보고 | ACCESS_DENIED와 같은 원인 객체 | 분류 계약만 구현. 실제 ACL/권한 시험 안 함 |
| provider가 공유 충돌을 확인해 보고 | ACQUISITION_CONFLICT와 같은 원인 객체 | 일반 error 문자열만 보고 이 분류를 쓰면 안 됨 |
| 그 밖의 open IOException | OPEN_FAILED와 원인 객체 | 원인 은폐·재시도·다른 경로 open 없음 |
| size 초기 조회 실패 | 소유권 인수 실패, 전달 parent close 시도. close 실패는 원래 오류의 suppressed | session 생성 실패, caller가 원본을 확정됐다고 취급할 수 없음 |

제품에는 `com.sun.nio.file.ExtendedOpenOption`, `jdk.unsupported`, JNA, reflection 기반 opener를 도입하지 않았다. #197~#202의 지정 플랫폼 TEST 결과가 생산 배포 이미지의 지원 선언은 아니다. `.worker.lock`, size/mtime/fileKey, read-only 속성, 같은 handle이 immutable snapshot이라는 가정도 없다.

capability의 `Decision.firstCause`와 session의 `firstFailure`는 원본 예외 보존용 내부 값이다. 공개 API에 직렬화하거나 원인 메시지·경로를 그대로 노출해서는 안 된다. 특히 Decision의 기본 record 문자열도 원인을 포함할 수 있으므로 향후 public/logging 연결을 별도로 검토해야 한다. 이번 공개 evidence에는 예외 타입만 있다.

## 상태·동시성·오류 계약

| state | 새 view / completion | 이미 발급된 view | close 처분 |
|---|---|---|---|
| ACTIVE | 범위·소유자·EOF/count 확인 뒤 가능 | view별 single-reader, 서로 다른 view는 독립 동시 읽기 가능 | DRAINING 진입 |
| DRAINING | 모두 거부. 이전 completion도 ACTIVE가 아니므로 거부 | 기존 read를 허용하되 active count와 view 등록 추적 | view/read 모두0이면 parent를 lock 밖에서 close |
| INVALID | 모두 거부. firstFailure는 최초 IOException 객체로 유지 | 이미 입장한 I/O는 늦게 bytes를 반환할 수 있지만 완료 승인은 거부 | 미정리 consumer가 있으면 제한 대기, 실패하면 열린 INVALID 유지 |
| CLOSED | 새 읽기·표식 사용 거부 | 닫힌 수명을 되살리지 않음 | 순차 double close는 noop |

- offset/length는 합산하기 전에 `length <= size-offset`로 검사한다.0B file/0길이 view는 허용하되 실제 EOF 확인 전 completion은 없다. 형식 검증 유효성은 D2의 별도 책임이다.
- view.read는 같은 view의 동시 호출을 IllegalStateException으로 즉시 거부한다. 다른 view cursor는 독립이다. 호출 전 조건 위반은 source bytes의 I/O 오류로 둔갑시키지 않는다.
- child close는 새 read를 막고 자기 등록을 해제한다. 이미 admitted read가 있으면 해당 read의 finally까지 view를 등록 상태로 유지한다. close 전 EOF를 보지 못한 view는 completion을 만들 수 없다. EOF를 정상 확인한 뒤 child close한 view의 로컬 표식은 source가 ACTIVE인 동안만 유효하다.
- data I/O의 IOException/EOFException/ClosedByInterruptException/AsynchronousCloseException/ClosedChannelException은 INVALID로 전환한다. 첫 원인 객체를 후속 invalidate/정리 오류로 덮지 않는다. API상 늦은 접근·범위 오류는 별도의 거부이며 무조건 새로운 원본 손상 원인을 만들지 않는다.
- read admission/종료·view 생성/해제·owner 상태 변경만 짧은 session monitor에서 직렬화한다. 실제 FileChannel.read/close는 그 monitor 밖이다. View.read에는 native read를 감싸는 synchronized monitor를 두지 않았다. 따라서 child.close 자체가 read monitor에 갇히는 문제를 피하되, raw I/O가 실제로 끝났다고 주장하지 않는다.
- owner close 중 다른 동시 owner close는 실패한다. DRAINING을 몰래 INVALID로 바꾸거나 같은 parent close를 중복 수행하지 않는다. 순차 종료 재시도는 consumer가 정리된 후에만 닫힘 확인을 진행한다.
- drain timeout/대기 interrupt는 INVALID와 IOException을 반환하고 parent를 닫지 않는다. 이후 consumer 해제와 read 종료를 확인한 뒤 명시적으로 close를 다시 호출할 수 있다. **기존 active I/O가 실제로 block된 채라면 리소스가 남을 수 있다.** 이를 CLOSED로 표시하거나 claim을 허용하지 않는다.
- `fileChannel.close()` 자체가 지연/실패할 가능성은 남는다. timeout을 전체 native 종료 보장으로 표현하지 않는다. close 실패는 INVALID에 원인을 보존하며 같은 최초 오류가 있었으면 유지한다. 이는 제품 활성화의 hard gate다.

새 `ReadCompletion`은 owner와 generation에 결합되고 다른 session의 view를 이용한 completion 발행도 거부한다. 다만 D1은 아직 whole SHA/format/Entry를 검증하지 않는다. “읽기 끝”과 “업로드/저널/권한 확정”은 분리한다. 새 generation full SHA/size/receipt/auth 재검증과 durable protected-mode 표식은 #203의 후속 gate이며 이번에 DB/JSON 필드를 추가하지 않았다.

## 실제 표적 검증

run **`5fc0a125bb2e467f98b65f5caad404ed`**, clean 실행 source **`cfe097c0925d06a75c055057f6762d0a469b4b1a`**에서 javac1회와 TEST JVM1회를 수행했다. 결과는 **PASS_NARROW_ONLY / exit0 / 1.890초**다. [새 sanitized 원장](inactive-source-session-d1-159-evidence.json)은 private evidence의 원시 바이트 복사본이며 SHA256은 **`12a2112e604c88dcd7af4b5a512ccd16cce404fd08dad7095c4e97b288db9521`**이다. source/tool SHA와 두 PID/start FILETIME은 원장에 있다.

실제 새 제품 타입3개와 자기 계약 test만 컴파일해 직접 호출했다. **15개 PASS_NARROW 시나리오 행+NOT_TESTED1행**이다. JUnit engine/전체 Gradle/CI/기존 Worker 회귀 실행은 하지 않았다. standalone main 기반 test이므로 기본 Gradle test가 이 계약들을 자동 실행한다고 주장하지 않는다. 표준 test 실행과의 연결은 후속 리뷰 대상이다.

| 시나리오 | 실제 관측 | 범위 주의 |
|---|---|---|
| capability/실패 분류 | UNSUPPORTED/ACCESS_DENIED/OPEN_FAILED/ACQUISITION_CONFLICT와 원인 identity. 없는 Path를 만들지 않음 | 실제 protected open·권한/공유 공격 아님. 실패 예외는 주입 |
| 범위·overflow·position | 잘못된6range 거부, interleaved view3B/2B, parent position3 유지 |0·음수·Long.MAX_VALUE 경계 포함 |
|0B |0길이 read0, EOF 전 completion 거부, read=-1 이후 허용 | parser에 유효한 output이라는 뜻 아님 |
| view.close/EOF | partial/정확 count만 읽은 경우 completion 거부, 부모 유지. 정상 EOF 뒤 child close는 로컬 completion 허용 | ACK가 아님 |
| 세대·first cause | 종료 후 사용·새 세대의 옛 completion/다른 view 거부, 최초 IOException 객체 유지 | source full SHA 재검증은 아직 없음 |
| 병렬 view | latch로 통제한 별도3B/3B cursor와 release count0 | 동일 view 병렬 읽기는 거부 계약 |
| 주입 I/O 오류4종 | IOException/AsynchronousCloseException/ClosedChannelException/EOFException마다 INVALID·과거 completion 거부·first cause 유지 | 실제 native I/O 장애 재현 아님 |
| in-flight close·drain timeout | read delegate 전 gate에서 activeReads1. 같은 view 중복 read 거부, child close 후에도 view 등록1. Duration.ZERO의 명시 timeout으로 INVALID/parent open 유지. release 뒤 read2B 반환·계수0, 다시 close하여 CLOSED | **native blocked read가 아닌 controlled wrapper**. timeout 경로 정책만 검증 |
| cooperative drain | DRAINING에서 새 view·동시 owner close 거부. 기존 view1B read/close 뒤 parent CLOSED, firstFailure 없음 | native I/O 무한 block/termination bound 미검증 |
| 실제 pre-interrupted read 진입 | 자기 TEST thread가 interrupt한 상태에서 regular FileChannel read→ClosedByInterruptException, INVALID/parent closed | read가 이미 native에서 block된 중간에 interrupt한 것이 아님 |
| 초기조회/close 주입 실패 | 첫 size 오류에 cleanup 오류 suppressed1개. parent close 실패는 INVALID, 이후 close 재확인에서 CLOSED/원인 보존 | 주입된 예상 실패를 계약대로 처리한 것 |
| 계약 위반 parent 외부 close | 실제 parent를 자기 test가 닫은 뒤 read→ClosedChannelException/INVALID, 새 view 거부 | caller가 직접 닫아도 된다는 지원 선언 아님 |
| 실제 Windows 보호 opener/Linux/native block | **NOT_TESTED** | productionProtectionSupported=false |

시험용 ControlledChannel은 일반 FileChannel에 delegate하며 gate·예외·EOF/close 실패만 주입한다. raw 파일은8B binary와0B 파일이며 기존 evidence/EXR를 재사용·변조하지 않았다. `readAllBytes`의 정상 EOF 경계도 직접 사용했다. 동시 view.close 뒤 이미 시작된 read의2B 반환은 허용될 수 있음을 확인했으나 source INVALID 뒤 completion은 거부했다. 반환된 byte가 없었다거나 원격 저장을 취소했다는 뜻은 아니다.

## 자원·정리·정적 비활성 확인

Windows11 Home build26300/NTFS/Temurin21.0.11+10-LTS x86_64에서 실제 provider/java.home을 확인했다. 첫 spawn 전에 Job512MiB/CPU affinity1/active process1을 설정·재조회했고 compiler PID12052/test PID34384의 image·start·membership을 확인했다. heap각128MiB, 전체120초, 각 handshake≤5초, host/logical budget16MiB를 유지했다. Python controller는 Job RAM 집계 밖이다. python -B와 helper import 전 bytecode 억제, AST/안전 import 확인을 거쳤다.

- peak Job commit **163,086,336B**, sampled RSS **109,748,224B**. compiler/test 순차 실행 합산 범위이며 CPU 성능 결과가 아니다.
- 시험 read counter **25B**는 wrapper 직접 누적과 일반 성공 case의 source-counted 반환 byte를 합친 것이다. JFR/OS 전체 I/O 센서가 아니며 readCounterScope에 명시했다. metadata/EOF 시도/물리 read/CPU/wire 비용으로 바꾸지 않는다.
- Job close/소유 JVM 종료/fixture2개 삭제/pycache0 확인. 자기 root의 class/raw/private logs18파일 **64,275B**는 증거로 보존했다. 이는 정리 후 보존량이며 host peak가 아니다.
- before/final artifact 파일시각은 `2026-12-07T06:27:38.691259Z` / `2026-12-07T06:27:40.583826Z`다. case별 timestamp 센서는 없다.
- 외부/loopback 네트워크 요청0, DB/S3/Blender/WorkerApplication/공유 Gradle/권한·삭제·GC·Abort 실행0. 비소유 Java PID32648과 다른 Docker/워크트리는 제어하지 않았다.

정적 검색 `rg -n 'SourceSession|SourceView|SourceCapability' worker/src/main --glob '*.java'`에서 새 세 파일 외 기존 caller0을 확인했다. 기존 main diff는 새 세 파일을 제외하면0이다. output-validation/server/config/Gradle/이전 #193~#203 문서·원장은 변경하지 않았다. 실행 후 제품/test/runner 변경도0이며 최종 보고서 커밋과 실행 소스 차이는 문서·README·새 evidence뿐이다.

```powershell
python -B scripts/test_source_session_contract.py --parent <자기_절대경로> --java-home <Temurin21_JDK_절대경로> --run-id <새_UUID_hex>
```

재현 명령은 추가 실행 승인이 아니다. runner는 compile/test/정리 실패나 evidence 저장 실패를 nonzero로 보고한다. 이번 실제 결과는 bounded contract 검증이며 모든 OS/provider에서의 수명 보장은 아니다.

## D2 이전 확인 목록과 리뷰 판단

1. **실제 보호 opener 미지원**을 유지할지, 지정 Windows provider/JDK 배포 계약을 별도 승인할지 결정해야 한다. D1 일반 channel을 보호된 것으로 호출부에 넘기면 안 된다.
2. **native 종료 gate**는 해결되지 않았다. drain timeout은 INVALID로 원본/handle을 보존하는 처분이며 정상 close/slot 반환 성공이 아니다. native close의 최악 시간과 supervisor 정책을 별도로 검토해야 한다.
3. D2는 parser·whole·part의 입력 seam만 기계적으로 연결하더라도 **모든 기존 full SHA 호출 위치/횟수**를 유지해야 한다. 이 ReadCompletion을 validation cache로 쓰지 않는다.
4. D4a의 protected-mode 영속 재진입·unknown/torn journal·구형 기록 정책과 D4b의 finalize/ACK/close/discard가 준비되기 전 실제 Worker network activation은 금지다. D1에는 그 marker를 만들지 않았다.
5. SHA/format/attempt/lease·fencing·server exact version/COMPOSITE, HTTP 취소와 late completion, real process restart/동시 discard는 이번에 시험하지 않았다. #203의 REQUIRED gate를 그대로 유지한다.

이번 구현의 가치는 오류·수명 계약을 호출되지 않는 작은 제품 타입으로 고정한 데 있다. C1을 사용 준비 완료로 선언하거나 성능 효과·검증 절감량을 주장하지 않는다. 새 Draft PR로 리뷰를 요청하며 D2/실제 opener/추가 실험/병합을 자동 진행하지 않는다.
