# 동일 Cycles EXR의 HTTP_DISK·S3 PUT·NORMAL Multipart 비교

## 결과와 적용 범위

main `63a146421805b8b2569f5001cd9de9c82916b0d0`에서 새 TEST 하네스를 준비한 clean 코드 **`2b1d3e0a2137178ab8225287bd0203827f037cd4`**로 한 번 실행했다. run **`8b7a24dac01245afba0d74aee07af6bd`**, 총 **72.047초 PASS**다. A=HTTP_DISK, B=S3 단일 PUT, C=S3 NORMAL Multipart다. 사전 warmup3회는 제외하고 ABC/BCA/CAB의9회만 통계에 썼다. 실패·재실행·표본 대체는0이다.

**이 파일 크기에서는 단일 PUT 전송 호출이 가장 짧았고 Multipart의 제출 호출 합은 더 길었다.** 전체 클라이언트 프로세스 구간은 A보다 B/C 모두 길었다. 서버 CPU는 이번 세 블록에서 B/C가 A보다 작았지만 클라이언트와 Storage CPU는 더 컸다. 서버의 원본 본문 우회와 시스템 전체 비용 감소는 다른 주장이다. 운영 경로 전환이나 Multipart threshold 조정을 권고할 일반 성능 근거로 확대하지 않는다.

이는 실제 ServerApplication JVM, PostgreSQL17, SeaweedFS4.55와 **제품 WorkerApiClient·ResultJournal·receipt 모델을 호출하는 API fixture**다. WorkerApplication 루프, Blender 신규 렌더, OS 재시작, 웹 Project 업로드는 실행하지 않았다. 원래 Cycles로 생성한 동일 EXR을 읽기 전용 재사용했다. 기존 [#174 N3](http-s3-medium-134.md), [#175 N1](http-s3-server-spans-134.md), [실제 Worker MP E2E](worker-multipart-e2e-followup-159.md)와 새 표본을 합치지 않는다.

- [Sanitized 원시값·원장·span JSON](http-s3-multipart-three-arm-159-evidence.json)
- [warmup 포함12표본의 공통 v2 metric CSV](http-s3-multipart-three-arm-159-measurements.csv)
- 기존 raw는 새 전용 실행 루트에 보존했다. JSON의 `rawSha256`은 원본 파일 해시이며 원문 signed URL/credential/secret/개인 절대 경로는 공개하지 않는다. private 로그는 해시만 공개했다.

## 입력·순서·환경을 고정한 방법

| 항목 | 조건 |
|---|---|
| 원본 | **13,685,571B**, SHA256 **`b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`** |
| 생성 출처 | 기존 소유 fixture run `7548686ca6304a0084e5d5a7d7a4a6b8`. Blender5.2.3/Cycles CPU1thread/512²/1sample/FLOAT/NONE. 외부 asset·GPU·padding 없음. 이번에는 생성하지 않았다. |
| 실제 검사 | 소유 표식/크기/SHA 재확인, 실제 EXR5 image part/13FLOAT채널/NONE/dataWindow512² 검사. 생성 당시 Combined 재읽기+Java 구조 검사. 모든 AOV 픽셀 개별 검증은 아님. EXR image part와 S3 Multipart part는 다른 개념이다. |
| MP 전송 | 5,242,880 + 5,242,880 + 3,199,811B의3part. 제품 part SHA/순서/ETag/COMPOSITE/exact version 검사 사용. API fixture가 C를 명시적으로 선택하고 part5MiB를 전달한다. Worker 자동 threshold 분기는 호출하지 않으며 운영 threshold를 정하지 않음. |
| 순서 | warmup A/B/C 각각1회 → block1 ABC → block2 BCA → block3 CAB. 각 위치에 각 모드가 한 번 오지만6개 순열 전체의 순서/잔류 효과를 균형화한 설계는 아님. |
| JVM | 지속 서버 JVM1개, 각route 새 클라이언트 JVM1개. `route_total`은 프로세스 spawn 전부터 exit 관측까지다. client JVM 시작/JIT/클래스 로딩/진단 준비/저널 작업도 포함한다. warmup이 다음 새 client JVM의 JIT를 제거하지 않는다. |
| 저장소 | 새 loopback 포트의 전용 PG17/Seaweed4.55. 공식 이미지 digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`. 기존 이미지 캐시만 재사용. PG/S3 데이터는 tmpfs, DISK 결과는 호스트 파일시스템. |
| 동시성/정책 | route 순차 실행, 파일1개/새 Job·Task1개씩. PULL/기존60초 Lease/5초 connectTimeout와5초 upload 요청 제한 유지. S3 TEST opt-in. 운영 API·정책·DB migration·잠금·신뢰 모델 변경0. |

초기 Project/Job/Task/archive 경로만 SQL fixture로 만든다. register→idle heartbeat→claim→start→정상 권한 확인→업로드→검증/최종 확정→Reader는 제품 API다. 렌더 프로세스가 없는 결과 fixture의 stopped 보고를 실제 Blender 중단 실증으로 표현하지 않는다. 각route는 서로 다른 Job의 frame1이며 같은 Task에 여러 결과를 넣는 실험이 아니다.

## 측정 경계와 동등하지 않은 책임

공통 `local_validation`, `hash`, register/초기 fixture/heartbeat인 `preparation`, 새 저널 디렉터리/원본 복사/`ResultJournal.ready`인 `journal`을 각각 기록했다. 추가 hash/claim/start/check 및 receipt 저장 일부는 개별 stage timer 밖이지만 `route_total` 안에 있다. **stage 합≠route_total**이다.

- A upload에는 서버 InputStream stage/copy/force/형식검사/install이 포함된다. complete에도 서버 파일 검사 비용이 있다.
- B upload는 제품 `putS3` 한 호출이다. 허가·정확한 version HEAD 검증·finalize는 별도다. 영속 PUT receipt를 AUTHORIZED→PUT_STARTED→UPLOADED→SERVER_VERIFIED→FINAL_ACKNOWLEDGED로 저장한다. 이 저장/재검사 비용 일부는 제출 호출 합에서 빠지며 전체 route에는 포함된다.
- C는 제품 `MultipartReceipt.prepare`의 part hash를 `part_plan`으로 기록한다. upload는 제품 범위 스트림 UploadPart3회와 **각 성공 ETag를 제품 store에 영속화하는 작업**을 포함한다. verify는 별도 단일 PUT HEAD 호출이 아니라 **서버 Complete API 전체**다. ListParts/Complete/exact HEAD와 전후 DB 검사 비용이 포함된다. COMPLETE_STARTED/SERVER_VERIFIED/FINISH_STARTED/FINAL_ACKNOWLEDGED를 제품 store에 보존한다.
- `submissionCallSumMs`는 authorize+upload+verify+finalize timer의 합이다. 이름과 달리 모든 네트워크 요청/저널 fsync/part plan/claim 등을 합친 제출 전체가 아니다. A와 B/C가 같은 검증 작업을 수행하는 것으로 해석하지 않는다. S3는 관리 Worker의 EXR/whole SHA 검사를 신뢰한다.
- API fixture는 자동 제출/재시도 루프를 대신한다. 특히 Multipart 전송 단계는 `MultipartSubmission` 루프 전체가 아니라 같은 제품 API/receipt store를 진단 코드가 순서대로 호출한다. 자동 복구와 비교하는 벤치마크가 아니다. 원본은 인증된 finalize/complete 성공 전 삭제하지 않았으며 성공 응답 뒤 자기 저널만 정리했다.

## 시간 결과

단위 ms, **중앙값[min,max]**, 각모드 N3다. 원시값과 warmup은 JSON/CSV에 전부 남긴다. p95/통계 유의성/일반 개선율은 산출하지 않았다.

| 구간 | A HTTP_DISK | B S3 PUT | C S3 Multipart |
|---|---:|---:|---:|
| local validation | 48.735[48.400,52.834] | 46.618[46.610,47.939] | 46.641[46.171,51.358] |
| whole hash | 32.656[29.363,33.833] | 30.498[30.183,32.031] | 29.896[29.146,35.452] |
| preparation | 720.998[709.599,765.542] | 700.742[700.245,792.379] | 737.159[709.020,740.197] |
| 공통 journal 준비 | 148.242[137.581,165.092] | 138.476[133.908,155.856] | 171.162[138.332,174.750] |
| part plan | 해당 없음 | 해당 없음 | 10.971[10.795,11.199] |
| authorize | 해당 없음 | 121.097[116.400,156.576] | 224.585[212.901,234.594] |
| upload | **422.243[384.408,441.381]** | **159.637[132.929,187.037]** | **451.041[345.460,528.649]** |
| verify/MP Complete | 해당 없음 | 63.315[59.675,98.302] | 100.688[97.602,121.716] |
| finalize/HTTP complete | 58.430[56.352,76.240] | 31.635[29.883,41.955] | 31.096[30.894,42.679] |
| 제출 timer 합 | **480.673[460.648,497.733]** | **381.307[345.336,471.798]** | **816.552[701.829,903.524]** |
| Reader | 140.587[119.522,144.908] | 216.365[200.011,247.300] | 149.064[142.585,183.600] |
| route_total | **3163.396[3134.259,3227.897]** | **3651.118[3554.283,3729.863]** | **3967.646[3816.454,4264.730]** |

같은 블록 안의 모드별 차이를 계산한다.

| 지표(ms) | B−A block1/2/3 →중앙값 | C−A block1/2/3 →중앙값 | C−B block1/2/3 →중앙값 |
|---|---|---|---|
| upload | −262.606/−251.479/−254.344 → **−254.344** | +28.797/−38.948/+87.268 → **+28.797** | +291.404/+212.531/+341.612 → **+291.404** |
| 제출 timer 합 | −99.366/−115.312/−25.935 → **−99.366** | +335.879/+241.181/+405.791 → **+335.879** | +435.245/+356.493/+431.726 → **+431.726** |
| route_total | +326.386/+595.604/+487.722 → **+487.722** | +739.749/+682.195/+1101.334 → **+739.749** | +413.363/+86.590/+613.612 → **+413.363** |

중앙값끼리 뺀 값과 대응 차이의 중앙값은 다르다. C의 upload에는3회 전송+성공 영수증 저장이 포함되므로 B의 단일 request latency와 동일한 내부 작업으로 비교하지 않는다. Multipart 저널/제어가 기여할 수 있는 비용은 소스에서 확인되지만 fsync/hash/HTTP/스토리지별 정량 원인 분해는 하지 않았다. route_total의 순위 역전 전부를 저널이나 JIT 탓으로 확정하지 않는다.

## CPU·메모리와 원본 본문 우회

| 관측값 중앙값[min,max] | A | B | C |
|---|---:|---:|---:|
| 서버 process CPU(s) | 0.328125[0.312500,0.343750] | 0.250000[0.218750,0.312500] | 0.281250[0.234375,0.312500] |
| client process CPU(s) | 2.453125[2.453125,2.515625] | 2.656250[2.640625,2.796875] | 2.796875[2.734375,2.984375] |
| 서버 RSS 표본 최대(B) | 493,064,192[485,027,840~499,367,936] | 495,157,248[485,335,040~501,952,512] | 495,308,800[483,971,072~499,441,664] |
| client RSS 표본 최대(B) | 203,485,184[203,169,792~204,312,576] | 208,154,624[206,897,152~209,080,320] | 206,331,904[206,135,296~206,864,384] |
| Storage cgroup CPU(s) | 0.025847[0.024006,0.027769] | 0.179112[0.174575,0.213241] | 0.194574[0.182721,0.220509] |
| Storage memory.current 종료(B) | 500,224,000[385,196,032~564,408,320] | 461,877,248[416,169,984~637,255,680] | 500,449,280[426,893,312~563,687,424] |

서버 CPU의 paired B−A는−0.093750/−0.093750/−0.015625초, C−A는−0.031250/−0.031250/−0.093750초다. 반면 C−B는+0.062500/+0.062500/−0.078125초로 일관되지 않다. client CPU paired 중앙값은 B−A+0.203125초, C−A+0.281250초, C−B+0.156250초다. 불리한 결과도 제외하지 않았다.

서버 CPU 구간은 client spawn→exit이며 서버 background 작업도 포함한다. client CPU는 새 JVM 전체다. RSS는50ms 표본 최대이며 OS peak가 아니다. cgroup CPU는 Docker exec로 읽은 컨테이너 전체 누적 counter 차이이고 메모리는 tmpfs/cache/기존 version까지 포함하는 `memory.current`다. **Storage memory.current는 RSS도 모드별 추가 할당량도 아니다.** 컨테이너는 표본마다 재기동하지 않는다. Server/Storage heap peak, wire/NIC, 물리디스크 I/O, 정확한 lock wait/hold, 계측 ON/OFF 오버헤드는 null/NO_SENSOR다. client heap은 각stage 종료 snapshot만 있다.

서버 span은 **856행/상한4096/overflow0**다. wall/thread CPU는 중첩 inclusive이며 합산하지 않는다. `storage.stage`에는 copy+force가 함께 들어가며 `inspect` 안의 validate도 중복 합산하지 않는다. 기존 #175 센서를 재사용했으며 미관측 내부 self-invocation을0비용이라고 해석하지 않는다.

| 각 측정 route의 app 경계 | A | B | C |
|---|---:|---:|---:|
| DISK 업로드 Servlet body read | 13,685,571B | 요청0 | 요청0 |
| 관측한 S3 authorize 요청 body | 해당 없음 | 240B | 587B |
| verify/MP Complete 요청 body | 해당 없음 | 48B | 461B |
| finalize 요청 body | HTTP complete20B | 0B | 0B |
| Reader app response write | 13,685,571B | 13,685,571B | 13,685,571B |
| gateway Create/List/Complete | 0/0/0 | 0/0/0 | 1/1/1 |
| gateway exact HEAD/GET | 0/0 | 2/1 | 2/1 |

각 S3 route의 HEAD2는 검증과 Reader, GET1은 Reader다. 관측한 `getVersion`의 endpoint label은 전부 READER_DOWNLOAD로 **확정 검증 full GET0**이다. Create/List/Complete/HEAD/GET span 진입 시 TX=false를 관측했다. gateway wrapper 호출수는 SDK 내부 재시도나 wire 요청수를 완전히 세는 센서가 아니다. local part URL 서명은 기존 센서 이름과 실제 `partUrl` 메서드가 달라 개별 span을 수집하지 못했으며0회라고 보고하지 않는다.

서버 control body는 위 endpoint만의 크기다. register/claim/start/stopped/check 등 전체 제어 트래픽으로 확대하지 않는다. 성공 upload payload는 모든route13,685,571B, 측정9회 합123,170,139B다. warmup까지12회는164,226,852B이고 Reader도 같은 논리 바이트를 반환했다. Servlet read와 Storage input 계수는 같은 body의 다른 경계여서 합산하지 않는다. signed URL 발급 응답의 내용은 기록하지 않고 app write byte 수만 관측했다. 프로토콜 헤더/NAT/재전송/암호화 overhead와 물리 저장량을 계산한 값이 아니다.

## 완료 상태와 보존·무결성

12route 모두 Job/Task/현재 Attempt가 COMPLETED, 자기 Task의 Output1, backend/size가 맞고 Reader200 SHA가 원본과 같았다. S3는 응답 exact version과 Output DB version이 일치했다. DISK의 기존 nullable `sha256`을 임의 backfill하지 않았으며 Reader 전체 hash로 대조했다. 새 공통 저널은 인증된 완료 응답 뒤 정리했다.

- B DB proof는 `AUTHORIZED_SINGLE_PUT`, 반환 checksum type은null, checksum은 `sPtExtT30elIrOgLSk54DsUoisaNMu4HjNp0NujKVHw=`다. 기존 단일 PUT provenance 호환 규칙을 그대로 사용한다.
- C DB proof는 `TRUSTED_WORKER_MULTIPART`, storage type은 **COMPOSITE**, 값은 **`UtVjpHZ09dNSOAzfUmvydZwHrd62aCjX3dyYunMnHOA=-3`**다. 각3part SHA/ETag와 whole SHA는 JSON에 별도로 있다. COMPOSITE에서 whole SHA를 추론하지 않는다.
- C API 응답은 제품 WorkerApiClient가 VERIFIED/COMPLETED/exact version/COMPOSITE를 검사한 뒤 사용했다. 이번 probe는 `result_transfer` 행의 모든 상태/rowVersion을 별도 SQL snapshot으로 수집하지 않았다. 직접 DB 근거는 Output proof/locator와 Job·Task·Attempt 상태다. 이를 전체 transfer 상태 감사로 포장하지 않는다.
- reader exact version GET은 제품 Server Reader다. 최신 HEAD, 서버 EXR full GET 검증, 권한·버전 삭제 공격, GC/Abort, CANDIDATE Multipart, 실제 프로세스 재시작/통신 단절은 이번 실험에서 수행하지 않았다.

## 자원 예산과 회수

실행 전 가용 RAM42,551,234,560B, C여유19,058,647,040B, E여유462,789,779,456B, 실행container0을 확인했다. 기존 컨테이너/볼륨을 시작·삭제하지 않았다. 새 UUID 라벨/컨테이너ID/loopback 포트/bucket/임시credential과 전용 root만 사용했다.

상한은15분, host추가128MiB, Windows Job3GiB, PG512MiB/tmpfs192MiB, S3768MiB/tmpfs256MiB, server heap512MiB/client256MiB/각CPU1이다. warmup 포함4DISK 결과+입력+진행 중 저널을 산정했고, 정상 완료 뒤 자기 저널 정리로 host누적을 제한했다. S3는8final version의 논리 payload104.4MiB와 part/메타데이터의 미확정 내부 증폭을 구분했다. 각route 직전 실제 tmpfs free를 조회해 입력2벌+16MiB 미만이면 중단하도록 사전 고정했다. 최소 관측 free는207,560,704B다. 이 숫자에서 물리 증폭 비율이나 압축 원인을 추정하지 않는다.

종료 후 host생성 파일70,576,762B, 컨테이너2개/Windows Job/credential 회수, cleanup오류0을 기록했다. raw/manifest/metric은 보존하고 private 로그는 공개하지 않는다. 도메인 S3 Delete/GC/Abort를 호출한 것은 아니며, 실험 종료 후 자기 disposable 컨테이너의 tmpfs가 회수된 것과 구분한다. permission/version DELETE 공격 요청은0/BLOCKED 유지다.

## 재현과 검증 기록

실행은 Windows의 새 소유 root와 전용 Docker Linux Engine에서만 한다. 기존 fixture가 없거나 해시/헤더가 다르면 중단한다. 임의 다른 파일로 바꾸거나 큰 fixture를 생성하지 않는다.

```powershell
.\gradlew.bat :server:compileTestJava :worker:classes :output-validation:jar -I scripts/result_transfer_classpath.init.gradle :server:issue134Classpath
$env:PYTHONDONTWRITEBYTECODE='1'
python scripts/compare_transfer_tiny.py --run-id <새32자리UUID> --parent <새실험루트의부모> --source-root <기존소유mediumfixture루트> --classpath-file data/issue134/classpath.txt --three-arm --server-spans
```

첫 예상 밖 실패/timeout/예산 초과 시 raw를 보존하고 나머지를 실행하지 않는다. secret·URL·개인 경로 원문을 보고서에 복사하지 않는다. 서비스 source를 바꾸지 않고 TEST 클래스/도구만 확장했다. v2에 새 route와 stage를 추가했고 기존2경로 shape/CSV 읽기를 유지했다. warmup과 block0 불일치는 입력 검증에서 거부한다.

| 로컬 검사 | 결과 |
|---|---|
| Python 신규3경로 순서/paired 요약/warmup·null metric | 3개 PASS |
| 기존 medium/measurement/tiny 클래스패스·소유권 회귀 | 6+6+6=18개 PASS |
| Java TEST body/span/MP label 회귀 | 11개 PASS |
| server TEST 컴파일/worker main/validator JAR/classpath | PASS |
| 실제 bounded 실험 | 1run, warmup3+측정9 PASS, 재실행0 |

전체 제품 테스트와 기존 WorkerApplication 복구 suite를 다시 실행하지 않았다. 이번 변경은 측정 도구에 한정된다. 실제 실행 코드2b1d3e0 이후에는 보고서·JSON/CSV·README만 추가하며 최종 문서 commit과 실행 코드를 구분한다.

## 다음 큰 실험 판단

**운영 전환과 곧바로256/512MiB 반복 벤치마크는 보류한다.** 이 크기에서는 MP 제출 timer 합이 A/B보다 길고 client/Storage CPU도 증가했다. 반면 원본 body 우회와 서버 CPU 감소는 이번 로컬 표본에서 관측됐다. 작은 입력의 고정 비용을 더 큰 파일에서 상쇄하는지는 아직 모른다. tmpfs/loopback·새 JVM·동일파일 cache·진단 오버헤드가 섞인 결과를 일반 개선율로 쓰지 않는다.

다음 승인이 필요하다면 범위를 **유효256MiB EXR1개 생성·검증과 각경로1회 calibration**으로 먼저 좁히는 것이 적절하다. 실제 물리 크기/생성 RAM·시간·스토리지 증폭과 기존5초 timeout을 확인한 뒤 반복 비교 예산을 결정한다. 별도 승인 전 생성/전송하지 않는다.512MiB/다중Worker/원격 환경은 그 뒤의 별도 질문이다. 이번 결과를 이유로 timeout/threshold/검증 책임을 임의 변경하지 않는다. 추가 GC 방어 개발이나 권한 공격을 이 성능 과제의 선행 작업으로 확대하지 않는다. #159/#157은 OPEN 유지하고 PR은 Draft 검토 대기한다.
