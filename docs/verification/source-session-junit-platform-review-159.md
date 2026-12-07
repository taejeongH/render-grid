# D1 JUnit 등록과 보호 opener 플랫폼 계약 검토

## 결론

#204 main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`에 기존 15개 계약을 호출하는 **JUnit adapter와 admission 경계 2개**를 추가했다. 제품 코드, 기존 standalone test/runner, Gradle 설정·의존성은 변경하지 않았다. **컴파일·JUnit discovery·실행은 NOT_TESTED이며, Gradle 실행은 자원 gate에서 BLOCKED다.** 선언된 17개 메서드를 17 PASS 또는 실제 discovery 결과로 표현하지 않는다.

보호 opener는 모든 플랫폼에서 UNSUPPORTED, `supported()`와 `protectionAttested()`는 false다. 기존 Worker의 새 타입 caller는 0이며 D2를 시작하지 않았다. A 전체 SHA 유지, B 비권고, C1 제품 적용 HOLD, #157/#159 OPEN을 유지한다.

## 자동 등록 변경과 범위

[SourceSessionJUnitTest](../../worker/src/test/java/io/rendergrid/worker/SourceSessionJUnitTest.java)는 기존 JUnit Jupiter dependency와 `worker:test`의 `useJUnitPlatform`을 사용한다. `@Test` 17개, 테스트별 `@TempDir`/8B 입력, 같은 스레드 실행 선언을 둔다. 기존 [SourceSessionContractTest](../../worker/src/test/java/io/rendergrid/worker/SourceSessionContractTest.java)의 private static 계약을 reflection으로 호출한다. 기존 원본을 보존하면서 assertion 중복을 피하기 위한 TEST 내부 adapter다. JDK/provider reflection이나 add-opens는 쓰지 않는다. 원본 메서드 이름·signature 변경은 adapter를 명시적으로 실패시킨다. InvocationTargetException의 Exception/Error 원인을 다시 던져 실패를 성공으로 삼키지 않는다.

| 등록한 계약 | 수 | 실행 여부 |
|---|---:|---|
| capability/open 오류, 범위·position, zero-length EOF, child close, generation/first cause, 병렬 view | 6 | NOT_TESTED |
| 주입 IOException/AsynchronousClose/ClosedChannel/EOF | 4 | NOT_TESTED. 실제 OS 경합과 구분 |
| 통제된 read/drain timeout, DRAINING, pre-interrupted entry, 인수/close 오류, 외부 parent close | 5 | NOT_TESTED |
| close가 첫 데이터 read admission보다 앞서는 경계 | 1 | NOT_TESTED |
| 마지막 payload 뒤 close가 EOF admission보다 앞서는 경계 | 1 | NOT_TESTED |

추가 두 테스트는 owner monitor를 자기 테스트 스레드가 보유하고, peer의 view read CAS 획득을 `isReadInProgress()`로 관측한다. activeReads=0인 admission 직전에서 close한 후 peer가 IOException으로 거부되는지 확인하도록 작성했다. 추가 bytes/EOF completion이 없고 parent는 ACTIVE/open, 등록 수는 0, 새 view는 정상인지를 검사한다. latch·대기는 각각 5초 이하다. **native blocked read를 재현하는 테스트가 아니다.** 기존 원본의 미검증 플랫폼/native 행은 JUnit PASS 항목으로 만들지 않았다.

## 실행 전 자원 판정

[읽기 전용 사전 원장](source-session-junit-platform-review-159-evidence.json)은 실행 원장이 아니다. 코드 source는 `6796c3177dc1e966653fd82dc0a52ada2253269d`이며 이후 변경은 이 문서·JSON·README뿐이다.

승인된 실험 Job은 전체 active process **1**, 512MiB/CPU1, 각 compiler/test heap128MiB, host/read16MiB, 120초다. `worker:test`는 build JVM과 forked test JVM을 동시에 요구한다. 가장 유리하게 single-use daemon을 피하더라도 최소 2개다. `--max-workers=1`은 테스트 fork를 build JVM 안으로 합치지 않는다. `--no-daemon`도 JVM 인자가 다르면 single-use daemon을 사용할 수 있다. 따라서 **첫 JVM spawn 전에 중단**했다. Gradle을 Job 밖에 두거나 기존 daemon을 사용하는 우회는 하지 않았다. [Gradle Test 실행 설명](https://docs.gradle.org/current/userguide/java_testing.html), [daemon 설명](https://docs.gradle.org/current/userguide/gradle_daemon.html).

로컬 wrapper는 Gradle9.8.2다. 캐시의 해당 배포 JAR에서 ForkingTestDefinitionProcessor/TestWorker class entry를 읽기 전용으로 확인했다. 공식 링크는 current 문서이며 9.8.2 실제 process tree를 측정한 것은 아니다. 배포 폴더 크기 170,459,028B를 새 home에 통째 복제하면 host16MiB도 초과한다. 읽기 전용 배포 재사용 가능성은 별도지만 active1 충돌을 해결하지 않는다. 기존 test 설정에는 heap128MiB 제한이 없으므로 향후 허용된 실행에서도 invocation 한정 설정과 실제 membership 검증이 필요하다.

이번 JVM/javac/Gradle/JUnit/standalone 실행은 **모두 0회**다. Job/fixture/helper/socket/container도 만들지 않았다. 따라서 memory/CPU/elapsed/실제 read량은 null이며 테스트 보고서 XML도 없다. Git diff 검사와 annotation/signature 정적 대조만 했다. GitHub CI 성공도 주장하지 않는다. #204의 이전 15 PASS/1 NOT_TESTED는 [기존 원장](inactive-source-session-d1-159-evidence.json)의 과거 standalone 결과이며 이번 JUnit 결과가 아니다.

향후 별도 자원 승인·격리 조건이 충족된 경우의 명령 예시는 다음과 같다. **이번에는 실행하지 않았다.**

```powershell
.\gradlew.bat --no-daemon --offline --max-workers=1 --project-cache-dir <owned-cache> -g <owned-home> :worker:test --tests io.rendergrid.worker.SourceSessionJUnitTest --fail-fast
```

실제 허용 시 사전 heap/Job 설정을 더하고 discovery XML의 17 testcase 이름·failures·skips를 확인해야 한다. 필터가 비어도 성공인 상태를 허용하지 않는다. 현재 PR은 자동 등록 소스만 제공하며 실행 승인/사용 준비 완료를 의미하지 않는다.

## 수명·오류 hard gate 정적 검토

근거는 [SourceSession](../../worker/src/main/java/io/rendergrid/worker/SourceSession.java), [SourceView](../../worker/src/main/java/io/rendergrid/worker/SourceView.java), [SourceCapability](../../worker/src/main/java/io/rendergrid/worker/SourceCapability.java)다. 실제 추가 테스트 실행을 대체하는 증명은 아니다.

변하지 않은 baseline의 핵심 위치는 [beginRead/releaseView L78~99](https://github.com/taejeongH/render-grid/blob/e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1/worker/src/main/java/io/rendergrid/worker/SourceSession.java#L78-L99), [completion/requireCurrent/firstFailure L101~118](https://github.com/taejeongH/render-grid/blob/e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1/worker/src/main/java/io/rendergrid/worker/SourceSession.java#L101-L118), [read/close L36~77](https://github.com/taejeongH/render-grid/blob/e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1/worker/src/main/java/io/rendergrid/worker/SourceView.java#L36-L77), [tryOpen L25](https://github.com/taejeongH/render-grid/blob/e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1/worker/src/main/java/io/rendergrid/worker/SourceCapability.java#L25)이다.

| 경계 | 현재 계약과 검토 결과 | 남는 한계 |
|---|---|---|
| read/close admission | view CAS 후 owner monitor의 beginRead가 등록·closed·state 확인 및 activeReads 증가. close가 먼저면 admission 거부 | 이번 새 결정적 테스트는 미실행. 모든 interleaving 입증 아님 |
| admitted I/O 중 view.close | soft cancel과 closed를 표시하나 이미 진입한 I/O는 나중에 bytes를 반환할 수 있음. activeReads가 parent 조기 close를 막음 | view.close가 물리 I/O 종료를 뜻하지 않음 |
| read finally와 release | reading=false 이후 view가 제거돼도 activeReads는 finishRead까지 남음 | native I/O 종료 시간은 미보장 |
| completion | 읽는 중 아님, 취소 전 EOF, exact count, failure 없음 필요. requireCurrent는 owner 참조/generation/ACTIVE 및 parent open 재확인 | local EOF 표식이지 SHA/receipt/권한/ACK 아님 |
| firstFailure | synchronized 최초 원인 저장, 후속 invalidate로 덮지 않음 | 공개 로그에 원인 메시지/경로를 그대로 출력하면 안 됨 |
| close(Duration) | DRAINING은 새 view/claim 차단. drain 실패는 INVALID+parent 보존. drain 완료 후 parent close는 monitor 밖 | duration은 native parent.close 종료 상한이 아님. BLOCKED gate 유지 |
| EOF·범위 | zero-length도 관측 EOF 필요. 합산 대신 size-offset 비교로 overflow 거부 | 미실행 새 JUnit 결과와 혼동 금지 |

정적 검토만으로 재현된 제품 결함은 없으므로 main 코드는 변경하지 않았다. `takeUnattestedOwnership`은 일반 FileChannel 정리 책임만 인수한다. 보호 획득 성공 타입과 분리되어 있으며, 이 session을 보호 attestation으로 취급하면 안 된다. 미래 opener에는 검증된 성공 결과·환경 증거 타입이 필요하지만 이번에는 성공 factory나 가짜 supported 상태를 추가하지 않는다.

## Windows/JDK/provider 계약

설치된 Temurin21.0.11+10의 src.zip을 읽기 전용으로 검토했다. 원장에 archive SHA를 기록했다. Java/javac 실행·feature probe·파일 보호 실험은 하지 않았다.

* `ExtendedOpenOption`은 Java SE java.base가 아닌 JDK-specific **jdk.unsupported**의 `com.sun.nio.file` API다. 해당 모듈은 package를 export하지만 플랫폼/provider 지원을 보장하지 않는다. full JDK의 classpath 사용에서 항상 add-modules가 필요하다고 단정하지 않는다. named module·jlink 이미지·배포 JDK graph는 별도 검토가 필요하다. 존재하지 않는 모듈을 add-modules로 생성할 수는 없다.
* WindowsChannelFactory 소스는 NOSHARE_WRITE/DELETE를 shareWrite/shareDelete=false로 처리해 CreateFile share mode에 반영한다. 이는 기존 access/share 조합과의 호환성 검사다. 기존 writer/mapping에 모든 보호가 소급된다는 의미가 아니다. [Windows CreateFile 계약](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilea).
* 보호 open이 실패했을 때 AccessDeniedException은 분류할 수 있지만 sharing violation이 모든 provider에서 같은 Java 예외로 나온다고 가정하지 않는다. 일반 FileSystemException의 번역된 reason을 parsing해 acquisitionConflict를 추측하지 않는다. 현재 helper는 provider가 확인한 사실의 분류 계약만 있고 실제 opener는 없다.
* Linux/WSL/네트워크 FS는 별도 runtime/provider/backing FS다. Windows용 source archive에는 UnixChannelFactory가 없어 이번 Linux 구현 검토는 UNVERIFIED다. FileLock/read-only로 대체하지 않는다. FileLock은 플랫폼에 따라 advisory일 수 있고 JVM 내 스레드 조정 수단도 아니다. [Java21 FileLock](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileLock.html).
* positional read는 channel position을 바꾸지 않지만 실제 병렬성은 구현 의존이다. FileChannel은 interruptible이고 interrupt/비동기 close는 공유 parent와 peer에 영향을 줄 수 있다. 같은 handle은 snapshot 보증이 아니다. [Java21 FileChannel](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html).

모듈 존재 → provider의 옵션 지원 → 실제 FS의 보호 획득 → 제한된 threat model → 내용 불변 보증은 서로 다른 판단이다. 이번에는 어느 플랫폼도 production supported로 선언하지 않는다. jdk.unsupported/JNA/native opener·runtime dependency 추가는 0이다.

## 다음 승인 gate

먼저 Gradle build/test JVM 동시 수명과 자원 한도를 충족하는 실행 계획을 별도로 정해야 한다. 그 뒤 이 adapter의 compile/discovery/17개 assertion을 1회 실행하고 원시 결과를 별도 보존한다. native blocked read/close의 termination bound, 플랫폼 보호 opener와 배포 module 검증은 계속 REQUIRED/NOT_TESTED다. 기존 Path/저널/전송·SHA/ACK/fencing은 그대로이며 이 PR에서 D2·제품 활성화·검증 감축을 진행하지 않는다.
