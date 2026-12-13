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

## P1 별도 승인 후 실제 단일 JVM 검증 시도 — FAIL, 재시도 0

위 최초 사전 BLOCKED 원장은 보존했다. 이후 사용자가 기존 캐시로 실제 Jupiter discovery를 수행할 수 있는 단일 JVM 경로와 javac 순차 실행을 별도 승인했다. 이번에 추가한 것은 [TEST launcher](../../scripts/c1/SourceSessionJupiterLauncher.java)와 [소유 Job runner](../../scripts/test_source_session_jupiter.py)뿐이다. 기존 JUnit test/standalone/제품 타입/Gradle 설정은 수정하지 않았다.

### 사전 검토와 설계

원격 PR HEAD `eb195dc01babd0295a926b1cab9eeba6bd9c606b`와 main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`이 요청과 일치했다. 지정 Windows build26300/NTFS/Temurin21.0.11+10-LTS를 확인했다. 실행 직전 가용 RAM은 36,516,216,832B, 디스크는 462,460,715,008B였다. 비소유 Java PID32648은 조회만 했고 변경하지 않았다.

캐시에 Jupiter API/engine6.0.3, Platform commons/engine/launcher6.0.3, opentest4j1.3.0, apiguardian1.1.2가 있었다. JAR 총량은 1,325,498B이며 복사·다운로드하지 않고 읽기 전용 classpath로 참조하도록 했다. Gradle/daemon은 실행하지 않는다. 예상 순서는 **javac 1개 종료 → TEST JVM 1개**다. 각 heap128MiB, Job512MiB/affinity1/active1을 유지한다. Python controller는 Job 수치에서 제외한다.

launcher는 실제 `LauncherFactory`와 Jupiter engine으로 `SourceSessionJUnitTest`를 discover한다. 발견된 17개의 고유 uniqueId/MethodSource 이름을 실제 @Test 선언과 대조한 뒤 발견된 TestPlan을 실행하도록 작성했다. 자체 메서드 호출을 discovery로 대체하지 않는다. TestExecutionListener가 시작/성공/실패/스킵/예외 유형을 XML에 남긴다. 첫 실패를 공유 flag에 기록하고 Jupiter ExecutionCondition으로 아직 시작하지 않은 테스트를 차단하도록 했다. 이 설계가 실제 작동했다는 증거는 이번 시도에서 확보하지 못했다.

기존 adapter의 private reflection signature, 원인 예외 재전파, 두 admission 테스트의 CAS 관측·owner monitor 직렬화·5초 deadline·executor finally 정리를 정적으로 대조했다. `SourceSession`/`SourceView` 실제 signature와 일치했고 제품 코드는 고치지 않았다. Python AST와 Git diff 검사는 완료했다. 이는 Java 컴파일이나 Jupiter PASS를 의미하지 않는다.

### 실제 실행과 중단

실행 source는 clean commit **`cf7896c636f737478698aad0d28b2f2ba2c532e7`**다. run **`75af3dbad86c4788b9039c21064abf25`**의 [새 원시 JSON 복사본](source-session-junit-75af3dbad86c4788b9039c21064abf25-evidence.json) SHA256은 **`c60aef894e7486c6dcafb3f5e31a11b597ddb305085fb69b85b3ce26ab7be9e3`**이다. private stack/절대 경로는 공개하지 않았으며 private 로그 hash만 원장에 있다. 원본 JSON과 이 복사본은 동일 바이트다.

| 항목 | 실제 결과 |
|---|---|
| 최종 판정/exit | **FAIL / 1**. 자원 안전 중단, 테스트 계약 실패로 분류하지 않음 |
| 실행 구간 시간 | 0.047초. controller가 finally 정리 시작 직전에 기록한 값이며 전체 정리 포함 wall time 센서는 없음 |
| 첫 spawn 전 Job 한도 | 512MiB/affinity1/active1 설정 및 재조회 성공 |
| javac 소유권 | PID32084, creation FILETIME134411015884949081, 동일 java-home의 javac 실행 파일 및 Job membership 확인 |
| compile | **1회 시작, 완료 NOT_TESTED**. 성공 exit code 없음. 자원 중단 후 자기 Job 정리 |
| 문제 관측 | membership 최초 확인은 PID1개였지만 감시에서 Job PID 목록 길이 최대2 관측. 즉시 RuntimeError로 중단 |
| Job commit/RSS | peak commit 1,757,184B, sampled RSS peak10,076,160B. 짧은 startup 관측이며 완성된 compile/JUnit footprint 아님 |
| 자기 run root 파일 | sampled peak4,768B. repo 도구 소스·문서·Git metadata를 포함하는 전역 디스크 센서는 아님 |
| Jupiter 실행/discovery/XML | **0회 / NOT_TESTED / 생성 없음** |
| 17개 assertion | **모두 NOT_TESTED**, successful/failed/skipped 실제 testcase 수 없음 |
| payload read | 실제 test 실행 센서 없음. 64KiB 상한은 고정 소형 test 코드의 보수적 source-derived 예산이며 실측량 아님 |
| 정리 | Job close, 소유 프로세스 exit, classes/tmp/fixture/permit 제거 모두 확인. raw/log/소유 표식은 보존 |
| 반복 | **0회**. 실패 후 수정·재컴파일·JVM 재실행 없음 |

Job active1 설정과 PID 목록 길이2 관측의 불일치는 **미해결**이다. 두 번째 PID와 실제 동시 JVM 수는 수집되지 않았으므로 “javac가 반드시 child JVM을 만들었다” 또는 “Job 제한이 무효였다”고 단정하지 않는다. 원장이 보장하는 것은 PID 목록 센서가 승인 상한 초과를 보고하여 실행기가 중단했다는 사실이다. `peakObservedActiveProcesses`는 이 목록 길이이며 별도 OS process accounting 센서가 아니다. RESOURCE_CHECK 정리 단계에서도 같은 안전 오류가 보존되어 있지만 cleanup 자체는 성공했다. 다음 승인이 있기 전 membership 센서/실제 process model의 읽기 전용 진단을 넘어선 재실행을 하지 않는다.

시도 명령은 다음과 같으며 경로 값은 소유 root와 명시 JDK로 제공했다.

```powershell
python -B scripts/test_source_session_jupiter.py --parent <existing-owned-parent> --java-home <explicit-Temurin-home> --run-id 75af3dbad86c4788b9039c21064abf25
```

원장의 `kind=ACTUAL_JUPITER_SINGLE_JVM`은 **계획된 실행 경로** 식별자다. 실제 도달 여부는 `junitRuns=0`으로 판단한다. 같은 이름이 이번 Jupiter 성공이나 discovery를 뜻하지 않는다. 15개 기존 adapter와 신규2개가 실제 실행됐다는 근거는 여전히 없고, #204 standalone15 PASS를 가져와 채우지 않는다. GitHub CI PASS도 없다.

최종 보완 commit은 실행 source 뒤 문서·새 evidence를 기록하는 commit이다. 제품 source/worker caller/보호 opener/Path·SHA·ACK·fencing/DB/API/config/runtime dependency 변경0이다. 기존 사전 원장과 #193~#204 증거는 그대로다. PR #205는 **검증 미완료 Draft**로 유지한다. C1 HOLD/A 전체 SHA/B 비권고/D2 보류이며 #157/#159를 닫지 않는다.

후속 사용자 지시의 [Windows Job PID 관측 정적 분석](windows-job-pid-diagnostics-159.md)은 class3와 Accounting의 차이, 반환 길이/identity 수집의 빈틈과 다음 실행용 TEST-only 진단을 정리한다. 이번 후속은 실험0회이며 과거 원인 확정·17개 JUnit PASS를 주장하지 않는다.
