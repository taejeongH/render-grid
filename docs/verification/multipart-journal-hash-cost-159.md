# Multipart receipt 저장과 원본 hash 재검증 비용

> 이 문서는 초기 실패 시점의 기록이다. 별도 승인 후의 센서 진단2회와13MiB probe1회 결과는 [후속 관측](multipart-journal-hash-cost-followup-159.md)에 추가했다. 아래 실패 내역과 기존 evidence JSON은 보존한다.

## 현재 검증 상태

기준 main은 PR #192 병합 `ec063d842cd1308a310ee5c6515281ad314df389`다.256MiB 파일 생성이나 전송 최적화가 아니라 기존13,685,571B Cycles EXR의 로컬 저널 비용을 좁게 관측하는 TEST 도구다. 제품 코드/정책/검증 횟수/cache/내구성 계약은 변경하지 않는다.

**계측 gate FAIL로 중단했으며13MiB 파일 비용은 BLOCKED/NOT TESTED다.** 작은 사전 단위2건 중 소유 파일 교체 거부는 PASS, JFR 센서는 in-memory recording을 stop한 뒤 dump해 IOException으로 처음 FAIL했다. 원본 메시지는 `Recording "1" (id=1) is an in memory recording. No data to copy after it has been stopped.`다. 이는 TEST snapshot 순서 오류이며 제품 hash/저널 결함을 재현한 것이 아니다.

dump→stop 최소 수정 뒤 동일 단위검사 재실행 요청은 자동 승인 검토에서 **첫 예상 밖 테스트 실패 뒤 재실행 금지** 조건으로 거절됐다. 거절된 명령은 실행되지 않았으며 우회하지 않았다. 이후 사용자가 이번에 한정해 센서 단위 재실행1회와 PASS일 때만13MiB probe1회를 명시 승인했다.

clean 소스 **`98a5b41588d61a88a9365e525c183b040e8e3d97`**와 도구 SHA를 먼저 고정하고 승인된 단위 suite를 **정확히1회** 실행했다.0.988초,2case 중1PASS/1FAIL이다. snapshot IOException은 지나갔지만 실제3B 파일의 JOURNAL_HASH 집계 assertion이 **expected3B/actual0B**로 실패했다. 현재 센서의 경로/stack/시각 필터 또는 JFR 이벤트 수집 중 어느 경계 때문인지는 확정하지 않았다. Java 전체에 FileRead가 미지원이라고 단정하지 않는다.

이후 수정·컴파일·테스트·대안 계측·probe를 추가 실행하지 않았다.13MiB probe는 **0회**다. 센서가0으로 집계한3B 단위 결과를 ‘원본 재읽기 비용0’으로 인용하지 않는다. 아래 호출 횟수/바이트는 소스 유도 계획값이며13MiB 실측이 아니다. [Sanitized 실패·승인·상태 원장](multipart-journal-hash-cost-159-evidence.json)에 서로 다른 최초 실패와 한정 재검증을 구분했다.

첫 단위 실패 XML은 별도 소유 raw에 보존했다. SHA256은 `63429346f0313ca11f6cc57d452b8ca82874851e4f1c5604334f3c3f8e2db380`이며 불변이다. 한정 재검증 XML은 `834bf2dd6e133355b9b1ca1f4d8e69ba4fb823479d15f1d2c67af92576c45d8a`다. 제품 설정/DB/API/스토리지 변경0, 네트워크/PG/S3/WorkerApplication/Blender 기동0이다. 기존 #191/#192 원시 자료는 변경하지 않는다.

## 실제 제품 호출graph

| 경계 | 실제 코드 동작 | 해석 |
|---|---|---|
| [MultipartReceiptStore.save](../../worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java) | PENDING/entry binding 검사 뒤 `load`를 먼저 호출한다. | 입력 결합이 틀리면 verify 전 거부할 수 있다. |
| 같은 `load` | `ResultJournal.verify` 뒤 파일 존재/형식/receipt binding을 확인한다. | 영수증이 없을 때도 먼저 원본을 검증한다. |
| [ResultJournal.verify/hash](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java) | 크기/링크 조건을 통과하면 원본을 `Files.newInputStream`으로 열고65,536B buffer로 SHA256을 끝까지 다시 읽는다. | size mismatch는 hash 없이 실패할 수 있다. 성공 verify를 일반 O(1) metadata 검사로 볼 수 없다. |
| `save`의 동일 receipt 분기 | `load`가 끝난 뒤 prior.equals이면 반환한다. | 문서 bytes/mtime이 멱등이어도 원본 hash 읽기까지 생략하는 것은 아니다. |
| `writeMultipartReceipt/writeDocument` | JSON을 임시 파일에 쓰고 force→원자 rename. 지원 OS에서 디렉터리 force도 수행한다. | 전체 save 시간에서 verify 시간을 뺀 나머지를 fsync 단독 비용이라고 부를 수 없다. JSON/load/경로 검사/스케줄링 등도 있다. |
| [MultipartSubmission.transfer](../../worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java) | 초기 verify/형식검사/receipt load, PREPARED/AUTHORIZED/UPLOADING save, 각part 전 verify와 성공 save, COMPLETE_STARTED/SERVER_VERIFIED save를 수행한다. | 전체 Worker 제출의 바깥쪽 검증과 혼동하지 않는다. |
| [MultipartReceipt.prepare](../../worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java) |65,536B FileChannel buffer로 각part SHA를 계산한다. | 전체 파일 크기 합만큼의 range hash이며 whole SHA나 Storage 검증값과 별개다. |
| 같은 `expectedComposite` | 저장한 각part SHA의32B를 순서대로 결합해 다시 hash한다. | 원본 F바이트를 다시 읽는 작업이 아니다. COMPOSITE에서 whole SHA가 도출되는 것도 아니다. |
| SERVER_VERIFIED 재진입 | `MultipartSubmission.transfer`는 초기 verify/형식검사/load 후 기존 영수증을 반환한다. | 이 경로에서도 원본 재검증이 있고 API 호출은 필요하지 않다. 일반 HELD 재개는 아니다. |
| [SubmissionRecovery.finishMultipart](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java) | FINISH_STARTED를 영속화하고 인증된 finalize 응답 뒤 FINAL_ACKNOWLEDGED를 save한다. | 정상 응답/멱등 Output 확인 전 원본을 지우거나 복구 결합을 바꾸는 최적화를 하지 않는다. |

## 최소 TEST 계측 수단과 한계

- 기존 server TEST Mockito를 사용해 실제 ResultJournal/MultipartReceiptStore를 spy한다. 실제 메서드 실행을 보존하며 verify/save/receipt write 호출과 포함 시간을 센다. Worker main은 TEST init-script에서만 컴파일/실행 클래스패스에 연결한다. 제품 Gradle 모듈 의존성은 바꾸지 않는다.
- JDK JFR `jdk.FileRead` threshold0/stack을 사용해 **자기 출력 파일 경로만** 필터링한다. 스택의 실제 `ResultJournal.hash`, `MultipartReceipt.prepare`, 형식 검사 경로를 고정 라벨로 분리한다. private hash 알고리즘을 복제해 실제 hash라고 보고하지 않는다.
- JFR FileRead bytes는 OS page cache를 포함할 수 있는 **논리 read**다. 물리 디스크 I/O/NIC/wire/Storage checksum 검증값이 아니다. stream open 횟수 센서는 없으므로 NO_SENSOR다. EOF event도 open 호출과 같은 의미라고 단정하지 않는다.
- 원시 JFR은 절대 경로와 전체 스택을 포함하므로 공개하지 않는다. 자기 private raw로 보존하고 SHA와 집계 고정 라벨만 공개한다. URL/credential/recovery secret/개인 경로는 JSON/보고서에 넣지 않는다.
- 테스트의 transfer/upload/version/ETag/Complete proof는 fixture 값이다. 실제 S3 API/DB 완료/ResultTransfer VERIFIED를 검증하는 실험이 아니다. 실제 WorkerApplication 자동 복구/OS restart도 아니다.

## 사전 고정할13MiB 계획

예상 입력은 기존 소유 fixture의13,685,571B, SHA256 `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`다. 이 문서 작성 단계에서 새13MiB probe는 실행하지 않았으며 이전 #191의 출처와 현재 실측을 구분한다. 성공 part3개 계획은5,242,880/5,242,880/3,199,811B다.

실제 저널 파일을 준비해 READY→초기 검증/load→range prepare→준비/허가/전송중/각part 성공/Complete시작/서버검증 모의근거/finish시작/ACK save를 각각 구분할 예정이다. SERVER_VERIFIED short circuit만 실제 MultipartSubmission에 mock API를 넣어 재진입한다. 최종 동일 ACK save의 receipt bytes/mtime 불변도 확인하되 진짜 서버 인증 ACK로 표현하거나 로컬 파일을 폐기하지 않는다.

직접 단계 계획상 save11회(중복ACK1회 포함), receipt write10회, verify19회, READY whole hash1회, range prepare1회다. **아직 측정한 횟수가 아니다.** 예상 성공 whole hash20F+range hash F=21F다. 각 verify 전에 보수적으로 F를 예약하고 추적 read budget32F(437,938,272B)를 넘기면 중단한다. preflight 원본 hash/복사/헤더 검사 여유를 포함해 전체 계획 논리 읽기 상한512MiB를 검토한다. 매 read의 실측이 없는데 파일 크기×예상 호출수를 actual read bytes로 채우지 않는다.

시간15분/host생성128MiB/Windows Job3GiB/CPU1의 기존 작은 예산을 유지한다.13MiB 자기 복사본과 소형 receipt/JSON/private JFR의 누적을 감시해야 한다. JFR/Mockito 오버헤드는 별도이며 제품의 비계측 시간으로 일반화하지 않는다. 서버/DB/S3/Blender 프로세스를 시작할 필요가 없다. 파일 교체 음성 단위는 원본이 아니라 자기 작은 임시 파일만 바꾼다. 실패/상한 초과 시 남은 단계와 재실행을 중단하고 원인/마지막 metric을 보존한다.

## 최적화 제안의 책임 경계

재검증이 중복처럼 보여도 현재 안전한 원본 결합을 확인하는 경계다. 검증 제거/cache는 파일 교체·동시 쓰기·중단 뒤 재개·타 stage 영수증 결합·완료 응답 유실 때 어떤 증거가 유지되는지 별도로 검토해야 한다. 이번에는 구현하지 않는다. save 비용과 hash 비용을 구분한 작은 실제 측정이 먼저이며256MiB/53part의 논리 투영을 실제 대용량 성능으로 포장하지 않는다.

## 재현 위치와 남은 gate

도구 위치는 [TEST classpath init-script](../../scripts/journal_hash_cost_classpath.init.gradle), [bounded launcher](../../scripts/measure_multipart_journal_hash.py), [probe](../../server/src/test/java/io/rendergrid/worker/MultipartJournalHashCostProbe.java), [JFR sensor](../../server/src/test/java/io/rendergrid/worker/JournalHashReadSensor.java), [작은 음성/센서 단위](../../server/src/test/java/io/rendergrid/worker/JournalHashReadSensorTest.java)다. 현재 launcher/probe는 한 번도 실행하지 않았고 정상 계측 도구로 검증 완료한 상태가 아니다.

승인된 재검증 명령은 `gradlew :server:test --tests io.rendergrid.worker.JournalHashReadSensorTest -I scripts/journal_hash_cost_classpath.init.gradle :server:journalHashCostClasspath`였다. 테스트가 FAIL하여 뒤 classpath task와 실제probe는 실행하지 않았다. 이 문서에 적힌 명령은 재실행 승인이나 자동 fallback 지시가 아니다. 새 승인 전 실행을 멈춘다.

센서 gate를 통과하지 못했으므로13MiB count/elapsed/bytes/process CPU/RSS는 null/NOT TESTED다. 단위검사 JVM의 CPU/RSS도 별도 수집하지 않았다. 작은 음성 단위의3B 파일은 EXR 형식 검증 fixture가 아니라 저널 hash/binding 경계만 검사한다. 종료된 test JVM과 닫힌 단위 executor 외13MiB용 Windows Job/컨테이너/credential을 만들지 않았으며 회수 대상은 없다. 자기 작은 단위 임시 파일은 JUnit lifecycle에 맡겼고 실제 임시디렉터리 삭제 여부는 추가 실사하지 않았다. 실패 XML 사본/원장은5120B로 보존했다. 이를 실제 probe의 자원 회수 성공으로 표현하지 않는다.

후속은 JFR 필터/이벤트를 작은 파일에서 분해해 신뢰 가능한 byte 센서를 확보할지, 현재 소스 분석과 부분 Draft로 끝낼지에 대한 별도 결정이다. 현재 원시 JFR/전체 스택/개인 경로를 공개하거나 검증을 생략하는 방식으로 gate를 통과시키지 않는다. 기존 실패 기록을 보존하고 이 도구를 정상 계측 완료로 제출하지 않는다. #159/#157은 OPEN, PR은 Draft 검토 대기하며 병합하지 않는다.
