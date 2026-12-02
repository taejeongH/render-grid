# HTTP_DISK와 S3 단일 PUT 계측 연결 준비 (#134 P0-2)

## 승인 후속: tiny 실제 두 경로 PASS, 성능 비교는 미완료

사용자 별도 승인 후 동일 브랜치 `ecb9a12acd02923c55af078f4d2b2a52ad7a9055`에서 후속 **한 쌍만** 실행했다. run `2bb1416079534ccca231d685f05b5354`, 실제 준비·정리 전체27.172초다. 수정된 JAR/classpath preflight 후 독립 Server JVM PID12096,HTTP Client JVM29904,S3 Client JVM7232와 전용 PostgreSQL17/SeaweedFS4.55를 사용했다. 원래20.672초 실패·raw·evidence·CSV는 변경하지 않았다. [후속 JSON](http-s3-tiny-134-followup-evidence.json)과 [후속 CSV](http-s3-tiny-134-followup-measurements.csv)는 별도다.

실제 동일13,251B EXR SHA `6e865623c196d67d8582b4b0994cfe31300df91f49a29fddbcf274a6d571607d`를 두 경로로 제출했다. 제품 WorkerApiClient의 register/claim/start/stopped/check와 NORMAL upload/complete 또는 S3 authorize/PUT/verify/finalize,제품 Reader HTTP200을 모두 거쳤다. 두 결과 모두 Reader SHA가 입력과 같고 DB Job/Task/Attempt가 COMPLETED였다. DISK1행과 S3 1행이 생겼으며 S3의 exact version은 `6712b11dd4cf83736650b328be2cbb1c`였다. DISK complete는 SHA를 DB에 저장하지 않는 기존 계약이므로 해당 sha256 null을 S3와 같다고 바꾸지 않았다. DISK 바이트는 Reader SHA로 검증했다.

공통 검증기의 실제 multilayer EXR 구조 검사와 whole SHA 계산도 두 Client에서 수행했다. 새 WorkerApplication/Blender 실행,ResultJournal 내구성·재시작·CANDIDATE 검증은 아니다. 기존 Cycles EXR 파일을 읽기 전용 hash 확인 후 복사한 것이며 초기 SQL fixture와 in-memory Entry/receipt의 한계를 유지한다. lease/회차/currentAttempt를 SQL로 바꾸지 않았다.

| 실제 Client 단계(ms) | HTTP_DISK N1 | S3_PUT N1 |
|---|---:|---:|
| local_validation |6.9972|6.6717|
| hash |1.3157|1.2976|
| preparation |1004.2293|778.6197|
| authorize |해당 없음|265.6593|
| upload |114.3333|215.3853|
| verify |해당 없음|232.1472|
| finalize_adopt(NORMAL) |43.7522|34.5158|
| reader(본문 SHA 포함) |44.0935|55.0463|

preparation은 register와 초기 DB fixture·첫 Heartbeat 범위다. claim/start/stopped/check와 Entry 생성의 추가 hash는 별도 단계 timer 밖에 있으므로 표를 합산해 전송 전체 시간이라고 하지 않는다. HTTP의 형식검증·stage/force·install은 upload/complete 안에 포함되며 S3 authorize/verify와 동등한 내부 단계로 분해 측정하지 않았다. 원격 HEAD와 DB TX의 내부 비용/Lock 대기는 미측정이다.

| 실제 route_total 관측 | HTTP_DISK | S3_PUT |
|---|---:|---:|
| Client 프로세스 실행 구간(ms) |2948.4839|3159.9450|
| Server CPU 증가(초) |0.546875|0.375000|
| Server RSS 표본 peak(B) |487,534,592|488,431,616|
| Client 전체 프로세스 CPU(초) |2.140625|2.250000|
| Client RSS 표본 peak(B) |193,695,744|194,043,904|

Server CPU는 **각 Client JVM 기동 직전부터 종료 후까지 서버 process handle의 CPU 증가**다. 이 구간의 백그라운드 작업과 idle을 포함하며 upload만의 CPU가 아니다. Client CPU는 각 독립 JVM의 전체 CPU여서 JVM 기동/JIT/클래스 로딩/fixture를 포함한다. RSS는50ms 표본이며 OS peak가 아니다. Client heap은 단계 종료 시 used 값(원시 JSON)으로,peak나 서버 heap이 아니다. Server/Storage는 같은 JVM으로 합산하지 않았다.

각 upload 성공 payload13,251B를 기록했지만 실제 NIC wire bytes·SDK 재전송·물리 디스크 I/O는 여전히 null이다. 하네스의 application retry0은 네트워크 모든 재전송0을 뜻하지 않는다. Storage CPU/RSS,Server heap,DB Lock wait/hold,동시 Heartbeat/취소 지연,관측 overhead도 미측정이다. 두 경로 모두 실제 timeout은 없었다. 요청 PUT5초와 connect5초를 변경하지 않았다.

HTTP→S3 고정 순서 N1에 cache/JIT/서버 기동 편향이 있어 **성능 우열·개선율·통계 결론을 내리지 않는다.** warmup=false이며 AB/BA 반복은0이다. tiny가 정상 연결됐다는 기능/계측 범위의 PASS다. 중간1~16MiB와 대형256MiB/1GiB,Multipart·GC·권한/버전 삭제 공격은0회다. 결과에 따라 조건을 바꾸거나 추가 반복하지 않았다.

후속 실행 전 running 컨테이너0,C약25.83GB/E463.55GB 여유·RAM gate를 확인했다. 동일900초/호스트파일128MiB/Job3GiB·PG512MiB·S3768MiB·Server512MiB·Client256MiB·loopback 예산을 유지했다. 자기 컨테이너2개,Windows Job,임시 credentials 회수 성공·cleanup 오류0이다. 과거 자료/사용자 DB/볼륨/다른 Draft는 변경하지 않았다. 제품 코드·정책 수정0,추가 실제 실행0이다. 이번에는 문서·후속 evidence/CSV만 갱신했으며 이미 통과한 관련 단위를 중복 실행하지 않았다.

이후 최소 단계는 대표 EXR1~16MiB를 별도 승인된 예산으로 준비하고 동일 파일·같은 조건·AB/BA3~5개 대응 블록을 구성하는 것이다. 현재 N1 값으로 큰 파일 시간이나 병목을 외삽하지 않는다. 아래는 **최초 실패 실행 당시 기록**으로 보존한다.

## 결론: 계측 기반 Draft, 실제 비교 BLOCKED

main `043da0ffeb814e13507abe7499f3a0364a679d7c`에서 독립 도구만 추가했다. **실제 tiny 실행1회는 서버 bootstrap에서 FAIL(20.672초)**했다. WorkerApiClient 요청·HTTP 결과 업로드·S3 결과 PUT·finalize·Reader는0회다. HTTP/S3 성능 비교, 성공한 EXR E2E 또는 병목 발견을 주장하지 않는다. 첫 예상 밖 실패 뒤 추가 서비스 기동·실측을 하지 않았다.

서버 로그의 원인은 `NoClassDefFoundError: io/rendergrid/validation/InvalidOutputFormatException`이다. 새 worktree에서 준비 명령이 classes를 컴파일했지만 runtimeClasspath가 가리키는 `output-validation` JAR는 만들지 않았다. 제품 저장소/체크섬/EXR 결함이 아닌 **새 TEST 하네스 준비 오류**다. 첫 raw와 도구 hash는 보존했다. 이후 명시한 `:output-validation:jar` 빌드와 JAR 내부 클래스 사전검사를 추가해 단위·정적 검사만 통과했다. **수정 후 실제 재실행은 NOT TESTED**다.

## 구현한 연결과 아직 검증하지 않은 부분

| 단계 | 구현 | 이번 실제 실행 |
|---|---|---|
| 입력 | #172의 소유 run·표식·크기·SHA를 확인하고 원본을 수정하지 않고 복사 | 실제13,251B 복사·SHA 확인 |
| PostgreSQL/SeaweedFS | UUID 라벨·loopback·tmpfs·전용 자격, 기존 자원 미사용 | 실제 전용2컨테이너 기동·회수 |
| Server JVM | 실제 Spring ServerApplication+TEST S3 flags. Client와 독립 JVM | PID30032 기동, context 초기화 실패 |
| 준비·validate/hash | 실제 WorkerApiClient 호출용 별도 Client JVM, 공통 EXR 검증기·SHA | Client 미기동 |
| HTTP_DISK | 실제 register/claim/start/stopped/check→uploadOutput→complete | NOT TESTED |
| S3_PUT | 실제 authorizeS3→checksum-bound putS3→exact version→verifyS3→finishS3 | NOT TESTED |
| DB/Reader | 완료 상태·backend·S3 version 검사, 실제 Reader SHA 대조 | NOT TESTED |
| 중간1~16MiB·AB/BA | 이번 tiny 성공 뒤에만 검토하도록 범위 제한 | SKIP,실행0 |

`TransferComparisonProbe`는 `server/src/test`의 진단 클래스다. 같은 모듈의 #134 `HttpResultTransferProbe.Worker` reflection helper를 재사용해 운영 WorkerApiClient를 호출하도록 작성했다. 운영 Gradle 의존성이나 서비스 코드를 바꾸지 않았다. 전체 WorkerApplication/ResultJournal 자동 제출·재시작·Blender를 실행하는 실험은 아니다. 입력은 앞선 실제 Cycles 결과이며 이번에 새 Blender를 실행하지 않았다. 저널 Entry/receipt는 이 진단의 메모리 fixture다. `stopped`는 렌더 프로세스를 새로 만들지 않은 파일 제출 준비이며 실제 Blender 중단을 입증하는 호출로 설명하지 않는다.

초기 Project/Job/PENDING Task만 새 DB에 SQL fixture로 만들도록 했다. 그 뒤 Attempt/Lease/상태는 제품 API가 관리한다. 실제 실행은 그 client 단계에도 도달하지 않았다. DB 삭제·정리 API·GC는 호출하지 않는다. 성공 채택이나 DB 상태 snapshot을 이번 실행에서 확인했다고 주장하지 않는다. bootstrap 실패 전에 DB snapshot을 수집하지 못했다는 한계도 evidence에 남겼다.

## 입력과 공정성

입력은 #172의 `fixture-32.exr`,13,251B,SHA `6e865623c196d67d8582b4b0994cfe31300df91f49a29fddbcf274a6d571607d`다. 실제 Cycles CPU1thread/1sample,32×32,ZIP,5 EXR image parts/13 FLOAT channels,Energy AOV를 포함한다. Blender 재읽기와 Java 구조 검증은 **#172의 이전 실제 결과**다. 이번 복사는 SHA 확인이며 새 validator 실행 성공으로 대체하지 않는다. 이 EXR multipart 구조는 S3 Multipart 전송과 다르다.

한 input.exr의 동일 바이트를 두 경로가 공유하고 config/file/manifest/tool hash를 묶는다. 계획한 tiny 순서는 HTTP_DISK→S3_PUT 각1회,warmup 제외/포함을 가공하지 않고 false로 기록한다. 이는 AB/BA 대응 실험이 아니고 순서·JIT/cache 편향을 통제하지 못한다. 이번에는 비교 경로 자체가 실행되지 않았다. 향후3~5 대응 블록을 승인받기 전에는 중앙값·P95·개선율을 만들지 않는다.

## v2 측정 스키마와 관측 범위

`transfer_measurement.py`는 기존 `exr_measurement.py` schemaVersion1을 변경하지 않고 별도 schemaVersion2를 추가한다. v1 고정 FIXTURE_ONLY 환경 기록을 실서비스 측정으로 재해석하지 않는다. v2는 route/run/commit/configSHA/manifestSHA/warmup/environment/outcome/lastStage/failureType와 actor·stage·metric·unit·status·value·reason 행을 사용한다. 자유형식 secret/URL 필드,오류 원문,잘못된단위/NaN/중복행을 거부한다. JSON과 CSV를 같은 행에서 작성한다.

- actor는 CLIENT/SERVER/STORAGE/HOST다. Client는 WorkerApiClient를 호출하는 진단 JVM이지 WorkerApplication이 아니다.
- 단계는 preparation/local_validation/hash/authorize/upload/verify/finalize_adopt/reader,집계는 route_total이다.
- elapsed_ms/process_cpu_seconds/sampled_rss_peak_bytes/heap_used_bytes/wire_bytes/physical_disk_bytes/successful_payload_bytes/application_retries의 단위를 명시한다.
- Java 단계 wrapper는 성공·실패 모두 finally에서 elapsed/CPU/heapUsedAtEnd와 failureType을 남기도록 했다. Python 관측기는 Client/Server의 **서로 다른 OS handle**에서 CPU와50ms RSS 표본을 얻도록 했다. 서버 heap·Storage CPU/RSS·NIC/장치 I/O·Lock 대기/보유 센서는 연결하지 않았다.
- 성공 upload의 payload 크기와 실제 wire bytes는 다르다. 실패 시 실제 body 전달량을 추측하지 않는다. 직접 호출 하네스의 application retry0은 라이브러리/네트워크의 모든 재전송이0이라는 뜻이 아니다.
- Python 실패/관측 실패 동시 발생은 원인을 함께 보존한다. cleanup만 실패해도 PASS로 기록하지 않고 로그 close 오류가 컨테이너 회수를 건너뛰지 않도록 보완했다.

위 런타임 단계 관측은 이번 실제 실행에서 미진입했다. **이번 실제 수치는 자원 준비부터 회수까지20.672초뿐**이며 서버 처리시간·업로드시간으로 분해하지 않는다. 공개 CSV의 첫 HOST 행은 이 전체 수명 주기다. 나머지 두 route 행은 실패 후 만든 NOT_EXECUTED projection으로 모두 null이다. 이를 런타임 단계 로그로 포장하지 않는다. 서버/Client CPU·RSS·heap,throughput,wire bytes,DB 비용은 이번에 **미측정**이다. Python 대역의5001ms나CPU/RSS값은 단위용 값이며 실제 결과에 합치지 않았다.

기존 connect timeout5초와 요청별 PUT timeout5초는 의미가 다른 설정이며 둘 다 그대로다. TCP 연결이5초 안에 됐다고 전체 업로드가5초를 넘겨도 된다는 뜻이 아니다. 실제 timeout은 이번에 발생하지 않았으며 느린 업로드/응답 유실 검증도 없다. 단계 client timer/관측 polling과 OS cache 영향은 이후 측정에서 분리해야 한다.

## 안전 자원과 보존

실행 전 기존 Docker 컨테이너는 모두 Exited였고 volumes는 조회만 했다. C약21.56GB/E463.56GB 여유를 확인하고 RAM5GiB/신규 디스크2GiB gate를 적용했다. 기존 파일·원본·DB·volume·다른 worktree를 수정하지 않았다.

새 PG17 CPU1/RAM512MiB/tmpfs192MiB,SeaweedFS4.55 CPU1/RAM768MiB/tmpfs256+16MiB를 사용했다. 고정 이미지 digest는 기존 공식 `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`다. 서버512MiB/Client256MiB heap,소유 Windows Job3GiB/별도 CPU affinity,전체900초/호스트파일128MiB 예산이다. 파일 제한은 표본 관측이며 모든 Docker 물리 저장량의 hard quota가 아니다. 이번에는 자기 tmpfs·loopback 포트만 사용했다.

실제 자기 컨테이너2개와 임시 자격 파일·Windows Job을 회수했고 오류0이었다. 결과 업로드/GC/version DELETE/권한 공격0이다. 정상 준비의 자기 버킷 생성·versioning 설정과 권한 공격을 구분한다. Server는 이 S3 준비를 지나 Spring 초기화에서 실패했다. raw response의 모든 S3 제어 요청 status를 수집한 것은 아니다.

private-server.log·private argfile·새 tiny 복사본은 자기 ignored 루트에 보존했다. 공개 JSON은 원시 파일 hash·PID·실패 유형·안전한 설정·입력 manifest만 포함한다. 자격/서명 URL/개인 절대경로는 없다. 기존 #172 raw도 그대로다. 공개 [evidence](http-s3-tiny-134-evidence.json)와 [측정 CSV](http-s3-tiny-134-measurements.csv)를 구분한다.

## 검증·재현·남은 단계

- 새 Python12 PASS: schema6,소유권·projection·JAR 누락·정리 결과6.
- 기존 #172 Python12 PASS 재확인으로 v1 호환 회귀. 합계24개이며 실서비스24회가 아니다.
- TEST Java 진단/Worker classes compile PASS. 명시한 공통 validator JAR 생성 및 JAR 내부 클래스 preflight PASS.
- 실제 tiny1 FAIL/비교BLOCKED. 수정 뒤 실제 실행0. 중간파일·3~5반복·256MiB/1GiB·Multipart·GPU·외부네트워크·GC는 NOT TESTED/SKIP.
- 제품 변경이 없어 기존 전체 DB/HTTP 회귀를 다시 실행하지 않았다. main의 기존 근거와 이번 도구 검증을 구분한다.

```powershell
./gradlew.bat --no-daemon --max-workers=1 -I scripts/result_transfer_classpath.init.gradle :output-validation:jar :server:compileTestJava :server:processTestResources :worker:classes :server:issue134Classpath
python -m unittest discover -s scripts -p test_transfer_measurement.py
python -m unittest discover -s scripts -p test_compare_transfer_tiny.py
# 다음 실제 실행은 별도 검토 후 새 UUID와 소유 자원 예산을 다시 확인한다.
python scripts/compare_transfer_tiny.py --parent '<기존 자기 입력이 있는 전용 부모>' --classpath-file data/issue134/classpath.txt --run-id '<새 소문자32hexUUID>'
```

다음은 수정된 준비 단계로 **tiny 한 쌍 연결 자체를 먼저** 확인해야 한다. 성공 전에는 MiB 확대나 timeout/검증·권한 정책 변경을 하지 않는다. tiny 성공도 성능 개선을 뜻하지 않는다. 이후 실제1~16MiB EXR와 공정 AB/BA를 별도 예산으로 검토하고 입력 구조·실제 크기·원본SHA를 고정해야 한다. 현재 자료로256MiB/1GiB 시간이나 최적화 우열을 추정하지 않는다. 이번 Draft는 기능/계측 인프라 부분 결과이며 P0-2 실비교 완료가 아니다.
