# Multipart 저널 hash 비용: 센서 원인 분리와13MiB 로컬 후속 관측

## 결론과 이전 실패 보존

사용자가 별도 승인한 **센서 통제 실행 최대2회→PASS일 때13MiB probe1회**를 수행했다. 첫 진단에서 실제3B FileRead가 경로 필터까지는 남고 Instant phase 필터에서 제외됨을 확인했다. TEST의 phase를 같은 JFR 시간축/thread로 묶은 뒤 두 번째 센서2case가 PASS했다. 이후 허용된 로컬 probe1회는 **10.718초 PASS**다. 제품 코드/검증 횟수/cache/저널 내구성/API/DB/timeout 정책 변경0이다.

실제 관측은 save11회, verify19회, receipt write10회다. JFR은 READY1회+verify19회에서 **20F=273,711,420B**의 whole-hash read를 관측했다. range prepare는 별도로 F=13,685,571B다. **멱등 duplicate ACK save도 write0이지만 verify1회/F를 읽었다.** 원본 SHA는 전후 같고 로컬 복사본과 영수증을 보존했다. 이것은 네트워크/S3/전체 Worker E2E가 아니라 실제 제품 메서드의 로컬 파일 fixture다.

[이전 실패 보고서](multipart-journal-hash-cost-159.md)와 [기존 실패 JSON](multipart-journal-hash-cost-159-evidence.json)은 별도 역사다. 최초 stop→dump IOException, 한정 재검증의 expected3/actual0, 자동 승인 검토 거절과 이후 한정 예외 승인을 지우거나 PASS로 바꾸지 않는다. 새 자료는 [후속 JSON](multipart-journal-hash-cost-followup-159-evidence.json)/[CSV](multipart-journal-hash-cost-followup-159-measurements.csv)다.

## 센서의0 집계가 생긴 경계

| 이번 통제 실행 | source/결과 | FileRead 전체 →자기 경로 →phase →hash stack |
|---|---|---|
| 진단1 `9703c1d6ac2e4f83b64e0a28d132bf15` | clean `02e42acd4f69653098dc8d31ad0aa8db6ba97fc7`;2case 중1PASS/1FAIL | 전체5건/2344B →경로2건/3B →**Instant phase0건** →0건 |
| 최소 수정 뒤 검증2 `85308dd783fe475b8de387e98b57bf43` | clean **`90209c67832cf1bb2a539815d781dc05bded7d8b`**;2case PASS/1.051초 | 전체5건/2612B →경로2건/3B →**JFR phase2건/3B** →hash2건/3B/EOF1 |

두 실행 모두 enabled=true/threshold0ns/stack=true/in-memory recording이었다. 진단1에서 같은 파일 basename/path와 ResultJournal type stack은2건이었으므로 event 자체나 경로가 없는 문제가 아니었다. TEST에서 `rendergrid.HashCostPhase` begin/end 이벤트를 기록하고 FileRead와 같은 JFR 시간축 및 Java thread ID로 결합했다. bytes를 파일 크기로 대체하거나 시간 허용 오차를 넓히지 않았다.

**정확한 OS/JFR clock drift의 크기·원인은 확정하지 않았다.** 검증2에서는 기존 Instant 조건도2건을 포함했다. 따라서 특정 Windows/JDK 버그를 완전히 재현·해결했다고 주장하지 않는다. 확인한 것은 진단1의 탈락 위치와 같은 JFR 이벤트 경계를 사용한 후속 관측의 성공이다. 향후 누락된/중복 phase는 fail-closed한다.

원래 실패 XML SHA `63429346f0313ca11f6cc57d452b8ca82874851e4f1c5604334f3c3f8e2db380`, `834bf2dd6e133355b9b1ca1f4d8e69ba4fb823479d15f1d2c67af92576c45d8a`는 불변이다. 이번 진단1 XML은 `c26f135df3471806a70df246e7eed2a4fe0e8bdf89f53a944dd39d3851c9eeb4`, 검증2 XML은 `c3a7ac6a172c5ed5ca48644a901fddf784b745e0a5e1b5770dc8596d5a8058ab`다. 누적 실행 수를 고유 테스트 개수나 반복 PASS 수로 합산하지 않는다.

## 실제13MiB probe의 입력과 범위

run **`3b9d6b6bd7724745aba9b948d36e6505`**, 실행 source는 위 **90209c6 clean**이다. 기존 자기 소유 Cycles EXR **13,685,571B**, SHA256 **`b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`**를 읽기 전용으로 확인했다.13채널/FLOAT/NONE/512² 입력의 새 렌더는 하지 않았다. 자기 임시 저널에만 복사했다.

- 실제 제품 `ResultJournal`, `MultipartReceiptStore`, `MultipartReceipt.prepare`, 형식검사와 기존 SERVER_VERIFIED 재진입 메서드를 실행했다. spy는 실제 메서드를 호출하면서 카운트/시간만 관측했다. private hash를 재구현하거나 검증을 생략하지 않았다.
- 정상 전송의 receipt stage sequence를 로컬 fixture가 구동했다. uploadId/version/ETag/완료 근거는 **모의값**이다. 실제 API/Storage proof/DB VERIFIED를 생성한 것이 아니다. 자동 MultipartSubmission 전체 전송 루프도 아니다.
- SERVER_VERIFIED short circuit만 실제 MultipartSubmission에 mock API를 넣어 재진입했고 API 상호작용0을 확인했다. 현재 권한/Lease를 원격 검사한 E2E라는 뜻은 아니다.
- 전체 WorkerApplication/Blender/PG/S3/Server/네트워크 실행0이다. FINAL_ACKNOWLEDGED도 모의 stage 검사이므로 원본을 실제 서버 인증 완료로 오인해 폐기하지 않았다.

## stage별 카운트와 시간

단위ms, 한 번의 instrumented 관측이다. save/verify 시간은 중첩 inclusive라 더해서 총시간으로 만들지 않는다. 각 행의 F는13,685,571B다. 시간의 소수3자리 표시와 원시 JSON 값은 구분한다.

| phase | save/verify/write | phase wall | 내부 verify wall | JFR whole-hash bytes |
|---|---:|---:|---:|---:|
| READY |0/0/0|92.292|0|F|
| ENTRY_VERIFY |0/1/0|17.501|14.884|F|
| LOCAL_FORMAT |0/0/0|226.579|0|0|
| INITIAL_LOAD |0/1/0|64.756|49.511|F|
| PREPARE_RANGE_HASH |0/0/0|103.185|0|0(별도 range F)|
| SAVE_PREPARED |1/1/1|121.963|34.848|F|
| SAVE_AUTHORIZED |1/1/1|485.866|11.540|F|
| SAVE_UPLOADING |1/1/1|61.956|16.366|F|
| BEFORE_PART1 |0/1/0|15.735|15.291|F|
| SAVE_PART1 |1/1/1|136.870|40.045|F|
| BEFORE_PART2 |0/1/0|83.982|82.430|F|
| SAVE_PART2 |1/1/1|159.210|79.637|F|
| BEFORE_PART3 |0/1/0|18.315|17.776|F|
| SAVE_PART3 |1/1/1|61.374|19.669|F|
| SAVE_COMPLETE_STARTED |1/1/1|42.359|9.873|F|
| SAVE_SERVER_VERIFIED |1/1/1|56.728|11.684|F|
| RECOVERY_VERIFIED_SHORT_CIRCUIT |0/2/0|515.667|63.230|2F|
| SAVE_FINISH_STARTED |1/1/1|38.506|9.406|F|
| SAVE_FINAL_ACKNOWLEDGED |1/1/1|57.582|11.205|F|
| SAVE_DUPLICATE_ACK |1/1/0|36.409|26.391|F|
| FINAL_LOAD |0/1/0|68.569|53.243|F|

save행의 phase wall 합은1258.824ms이고 그 안의 verify 합은270.663ms다. 전체 phase wall 합은2465.404ms, 전체 verify wall 합은567.027ms다. 차이에는 JSON 읽기/쓰기, force/rename, spy/JFR/class loading/스케줄링 등이 포함되므로 fsync 단독 또는 hash CPU만의 비용으로 분해하지 않는다.

| 자기 출력 파일의 JFR scope | read events | read bytes | read event duration 합(ms) | EOF events |
|---|---:|---:|---:|---:|
| JOURNAL_HASH |4200|**273,711,420=20F**|155.488|20|
| PART_RANGE_HASH |209|**13,685,571=F**|27.272|0|
| FORMAT_STRUCTURE |24404|107,322|294.382|0|
| OTHER |0|0|0|0|

위 표는 실제 FileRead 이벤트를 자기 파일과 stack/phase로 필터링한 값이다. EOF20은 stream open API20회 실측이 아니며 **file open은NO_SENSOR**다. format은 일반 검사와 재진입에서2회 실행한 구조/offset/chunk 검사이고 전체 pixel decode가 아니다. receipt JSON read는 다른 path여서 이 표에 넣지 않는다. OTHER0을 metadata I/O0으로 해석하지 않는다.

## 실측과 투영의 구분

이번 JFR payload read 합은287,504,313B다. whole-hash20F와 range F, 구조 검사107,322B를 구분한다. OS page cache가 개입할 수 있는 **논리 read**이며 physical disk/NIC/wire/Storage checksum이 아니다. scope별 read duration 합과 verify wall의 차이를 그대로 순수 SHA CPU라고 부르지 않는다.

이 fixture는 part 수 n=3일 때 save=n+8, write=n+7, verify=2n+13, READY를 포함한 whole hash=2n+14, range prepare=1회였다. recovery short circuit, duplicate ACK, final load라는 관측용 경로도 포함한다. 제품의 모든 NORMAL 전송이 반드시 이 상수 항을 가진다는 공식은 아니다.

별도 계획이었던2304²/FLOAT13channel의 원시 데이터263.25MiB와53part라면 성공 save53회만으로53F=13.625GiB, 각part 전 verify까지 더하면106F=27.250GiB라는 **소스 유도 투영**이 된다. 실제 EXR 물리 크기/part 수는 생성하지 않았고 그 시간을 이번 값에서 선형 외삽하지 않는다.256MiB 생성/전송은0이며 기존 capacity gate의 새 상한을 승인한 것도 아니다.

## CPU/RSS와 안전 예산·보존

- 자기 Windows process는 PID30480, creationFileTime134408322397042642, exit0이다. 전체 실행10.718초, 전체 process CPU7.718750초,50ms sampled RSS 최대293,994,496B다. probe 내부의 다른 CPU 구간은7.468750초이며 전체 process 값과 더하지 않는다.
- 단독 TEST JVM의 Mockito 초기화, JFR 기록/dump/후처리와 JSON 비용을 포함한다. Server/Worker/Storage CPU가 아니다. JFR을 phase마다 재탐색하는 후처리도 포함하므로 hash 검사만의 CPU/RSS나 비계측 제품 비용으로 해석하지 않는다. observer ON/OFF overhead는 미측정이다.
- 900초/host128MiB/Windows Job3GiB/heap512MiB/CPU1, payload 논리 read512MiB의 사전 예산으로 실행했다. 추적 reserve는287,396,991B였다. 원본 preflight/hash/복사는 JFR 대상 자기 출력 path 밖에 있으며 위 표에 중복 가산하지 않는다. private JFR 후처리의 파일 읽기/쓰기도 payload scope와 별개다.
- 최종 host생성14,462,989B, Windows Job close, cleanup error0이다. private JFR721,544B/로그/args/원본JSON은 자기 raw에 보관하고 절대 path/stack 원문은 공개하지 않는다. 공개 resource에는 image 절대path를 제외한 PID/start identity만 남겼다. 컨테이너/credential은 만들지 않았다.
- 원본 EXR의 전후 SHA와 마지막 로컬 verify가 일치하고 duplicate receipt bytes/mtime도 불변이었다. inode/fileKey 등 물리 파일 identity metadata는 미수집이므로 NO_SENSOR다. 자기3B 파일을 verify 전에 교체하는 음성 단위는PASS지만 모든 동시 쓰기 시점을 증명한 것은 아니다.

## 재현과 다음 판단

source90209c6에 [TEST init-script](../../scripts/journal_hash_cost_classpath.init.gradle), [launcher](../../scripts/measure_multipart_journal_hash.py), [probe](../../server/src/test/java/io/rendergrid/worker/MultipartJournalHashCostProbe.java), [sensor](../../server/src/test/java/io/rendergrid/worker/JournalHashReadSensor.java)가 있다. 기존 작은 fixture의 소유 표식/고정 SHA/clean source를 확인하고 다른 UUID의 자기 Windows Job만 제어한다. 기존 raw를 재사용해 실행하거나 자동 재시도하지 않는다.

재현 명령의 형태는 아래와 같다. 현재 작업은 끝났으며 이 명령을 자동 재실행하지 않는다.

```powershell
.\gradlew.bat :server:test --tests io.rendergrid.worker.JournalHashReadSensorTest -I scripts/journal_hash_cost_classpath.init.gradle :server:journalHashCostClasspath
$env:PYTHONDONTWRITEBYTECODE='1'
python scripts/measure_multipart_journal_hash.py --run-id <새UUID> --parent <새소유실험부모> --source-root <기존소유mediumfixture> --classpath-file data/issue159-hash/classpath.txt
```

이번 추가 승인 내 실행은 **센서2회와 probe1회로 종료**했다. 무관한 제품 테스트 suite를 재실행하지 않았다. 최종 docs HEAD는 실행 source90209c6과 다르지만 실행 후에는 문서/JSON/CSV/README만 바꾼다. 기존 실패와 원본 SHA는 불변이다.

소스로 예상한 재읽기와 동일 ACK save의 재검증은 확인했다. 그러나 cache 도입/검증 축소의 안전성·성능은 측정하지 않았다. 검증 직후 원본 변경, restart/part 재전송, 완료 불명/취소/재할당의 결합, 원자 저장과 내구성을 약화하는 최적화는 구현하지 않는다. N1에서 운영 threshold나 timeout을 정하지 않는다. PR193을 Draft로 갱신하고 #159/#157은 OPEN 유지하며 추가 phase는 시작하지 않는다.
