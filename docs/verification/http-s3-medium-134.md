# 중간 EXR의 HTTP_DISK / S3_PUT 교차 비교 (#134)

## 결론과 범위

main `c35464d98137ad3a039f7e44e92f07b7edddcd40`에서 도구 commit `0c1dbb3d2f695140218ddc55e8798340769189d6`을 고정하고 **입력 생성1회와3대응블록/6경로 비교1회**를 실행했다. 실제6경로 모두 정상 확정과 Reader SHA 검사를 통과했다. 재실행·실패 표본 제외0,제품 코드/API/DB 스키마/timeout/업무 정책 변경0이다.

로컬13.05MiB 입력에서 S3 PUT 호출은 매 블록 HTTP upload보다 짧았다. 그러나 **첫 S3의 허가+PUT+verify+finalize 호출 합은 HTTP보다95.622ms 길었고 서버 CPU는 세 블록 모두 조금 더 사용했다.** 전송 호출만 보고 전체 비용이 줄었다고 결론내리지 않는다. N3,하나의 Scene·파일·호스트 결과이며 원격 운영 성능·통계 유의성·P95를 주장하지 않는다.

자료는 [허용 정보 JSON](http-s3-medium-134-evidence.json)과 [전체 측정 CSV](http-s3-medium-134-measurements.csv)에 있다. 이전 #172/#173의 실패와 tiny 결과는 그대로 보존한다. 특히 #173의 누락 JAR,Blender media_type/pixels,깊은 경로 문제의 기존 사전검사를 재사용했다.

## 입력을 먼저 고정한 이유와 실제 생성

압축 ZIP은 내용에 따라512²의 단순 Scene이1MiB 미만이 될 수 있다. **실제 생성 전에** medium만512×512/32bit FLOAT/NONE 무압축으로 정했다. tiny 기본32²/HALF+FLOAT/ZIP은 유지했다.13채널×4바이트×512²=13,631,488B는 비압축 픽셀량 추정이며 목표 파일 크기를 보장하는 일반 공식은 아니다. 생성 후 설정 변경·padding·랜덤 byte append·목표에 맞추는 재렌더0이다.

- 실제 Blender5.2.3 LTS,empty Scene의 cube/camera/light,Value AOV Energy,CPU1thread/1sample/adaptive OFF,frame1이다. 외부 에셋/GPU0,실제 Cycles 렌더이며 synthetic image 저장이 아니다.
- 실제 EXR **13,685,571B(약13.05MiB)**,SHA `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`다. 고정1~16MiB 검사에 통과했다. 미달/초과였다면 자동 확대 없이 중단하도록 했다.
- 실제 모든 헤더는512²/압축코드0(NONE)/FLOAT,5parts·13channels였다. Combined4,Depth1,Normal3,Noisy Image4,Energy1이다. EXR image multipart와 S3 Multipart 전송은 다르다. S3 Multipart는 실행0이다.
- Blender가 EXR을 다시 연 뒤 Combined를 별도PNG로 저장·재읽기했다. 공통 Java `OutputFileValidator`가 실제 chunk/구조를 검사했다. 모든 AOV의 모든 픽셀 정답을 검사한 것은 아니다.
- 생성 run `7548686ca6304a0084e5d5a7d7a4a6b8`: BlenderPID30600/Java검증PID22480,각exit0·Job회수. generation7297ms/CPU3.828125초/RSS표본493,240,320B,Java preflight735ms/CPU0.65625초/RSS95,666,176B다. 프로세스 기동·저장·Combined 재읽기를 포함하며 순수 Path Tracing/검증 함수만의 시간이 아니다. Python hash15ms를 별도 기록했다.

## 실행 계약과 사전 순서

비교 run은 `8d7f1a00d8f14fb4ac0548fd9247317a`다. 동일 파일·manifest·SHA를 복사 후 모든 경로에서 같은 공통 형식검사/whole SHA를 수행했다. 실행 순서는 사전 고정 **AB / BA / AB**이며 A=HTTP_DISK,B=S3_PUT다. AB2개/BA1개이고 완전한 순서 균형·무작위화는 아니다. warmup=false,첫 표본도 포함했다. 같은 Server/PG/S3를 유지하고 각 호출용 Client JVM만 새로 기동했다. OS cache를 비우지 않았다.

| 순서 | 표본 | Client PID | Job/Attempt | backend | 실제 결과 |
|---:|---|---:|---:|---|---|
|1|b1-HTTP_DISK|32584|1|DISK|COMPLETED/Reader200·원본SHA|
|2|b1-S3_PUT|22480|2|S3|COMPLETED/Reader200·원본SHA|
|3|b2-S3_PUT|11204|3|S3|COMPLETED/Reader200·원본SHA|
|4|b2-HTTP_DISK|20472|4|DISK|COMPLETED/Reader200·원본SHA|
|5|b3-HTTP_DISK|31236|5|DISK|COMPLETED/Reader200·원본SHA|
|6|b3-S3_PUT|32304|6|S3|COMPLETED/Reader200·원본SHA|

서버는 별도 실제 ServerApplication JVM PID32748이다. Client는 reflection helper로 **실제 WorkerApiClient**를 호출한다. WorkerApplication 전체·ResultJournal 자동 재시작·Blender 동시 실행은 아니다. 초기 Project/Job/PENDING Task만 SQL fixture이며 이후 register/claim/start/stopped/check와 NORMAL 제출은 제품 경로다. in-memory Entry/receipt를 사용하고 실제 렌더 프로세스를 새로 만들지 않았으므로 `stopped`를 실제 물리 중단 증명으로 설명하지 않는다. Lease/round/currentAttempt 상태를 SQL로 바꾸지 않았다.

HTTP는 실제 uploadOutput→complete,S3는 authorizeS3→checksum-bound presigned PUT→정확한 응답 version→verifyS3→finishS3를 실행했다. Job/Task/Attempt COMPLETED,backend·크기·S3 exact version을 DB에서 검사했고 Reader200의 전체 SHA가 모두 원본과 같았다. DISK SHA 컬럼 null은 기존 complete 계약이며 Reader SHA로 바이트를 검사했다. S3 세 exact version은 JSON에 보존한다. latest 추측·ETag의 SHA 대체0이다. 서버가 신뢰 Worker에 EXR 검사를 위임하는 기존 S3 계약과 HTTP 서버 재검증 계약을 같은 내부 작업이라고 취급하지 않는다.

## 단계 시간

단위ms,**중앙값[최소~최대],각N3**다. Raw와 `paired-summary.json`은 반올림 전 값을 보존한다.

| Client 단계 | HTTP_DISK | S3_PUT |
|---|---:|---:|
|local_validation|48.790[48.020~49.498]|47.097[47.097~55.345]|
|hash|30.265[29.432~31.515]|29.402[29.053~31.110]|
|preparation|775.660[754.400~980.255]|749.624[706.594~752.826]|
|authorize|해당 없음|150.041[130.083~232.582]|
|upload|609.001[533.935~784.593]|145.872[126.998~276.421]|
|verify|해당 없음|74.749[70.724~403.853]|
|finalize_adopt(NORMAL)|64.817[50.401~66.776]|34.133[33.746~42.333]|
|Reader+본문SHA|127.870[106.201~142.717]|169.280[155.293~280.847]|

preparation은 register/초기 SQL/첫 Heartbeat다. claim/start/stopped/check·Entry 생성 시 추가 hash와 JVM 기동은 표의 timer 밖에 있어 **단계 합≠route_total**이다. HTTP upload는 서버 stage/force/형식검사/install을 포함한다. S3 PUT은 Worker→Storage이고 verify는 서버 HEAD와 전후 TX를 포함한다. 이들을 동일한 내부 작업/Lock 비용으로 분해하지 않았다.

| 집계 | HTTP_DISK | S3_PUT | 블록별 S3−HTTP 값 / 중앙값 |
|---|---:|---:|---|
|upload ms|609.001[533.935~784.593]|145.872[126.998~276.421]|−508.171,−463.129,−406.937 / **−463.129**|
|제출 call 합 ms|673.817[584.336~851.368]|400.383[374.163~946.990]|+95.622,−273.435,−210.173 / **−210.173**|
|route_total ms|3199.811[3030.344~3687.012]|2911.569[2823.935~3580.888]|−106.124,−288.242,−206.408 / **−206.408**|
|Server CPU 초|0.265625[0.218750~0.750000]|0.312500[0.234375~0.765625]|+0.015625,+0.046875,+0.015625 / **+0.015625**|
|Client CPU 초|2.312500[2.234375~2.390625]|2.406250[2.390625~2.437500]|+0.078125,+0.046875,+0.171875 / **+0.078125**|

제출 call 합은 HTTP(upload+complete),S3(authorize+upload+verify+finalize)의 **측정 호출시간 합**이다. 연속된 완전한 제출 구간/순수네트워크 시간은 아니다. 대응차 중앙값은 블록마다 차이를 구한 뒤 계산하며 두 중앙값의 단순 차이와 다르다. 단위에서 이 구분을 검증했다. 첫 S3 제출 합의 악화를 제외하지 않았다. 첫 verify403.853ms의 원인을 cache/JIT/Storage 내부 대기 중 하나로 확정할 별도 계측은 없다.

## 자원 지표와 미측정

Server CPU는 각 Client 기동 직전부터 종료 후까지 **서로 다른 Server OS process handle**의 CPU 증가다. 정확한 시작·종료UTC를 각 v2 sample metadata에 기록했다. 백그라운드 작업을 포함하므로 upload CPU만이 아니다. Client CPU는 해당 JVM 전체여서 기동/JIT/fixture를 포함한다. 작은 Windows CPU 시간 분해능도 고려해야 한다. 서버 CPU/메모리가 감소했다고 주장하지 않는다.

| 실제 관측 | HTTP_DISK 중앙값[최소~최대] | S3_PUT 중앙값[최소~최대] |
|---|---:|---:|
|Server RSS 표본 peak B|481,316,864[479,305,728~482,697,216]|500,391,936[481,316,864~500,850,688]|
|Client RSS 표본 peak B|193,871,872[193,658,880~194,945,024]|202,571,776[201,601,024~202,809,344]|
|Storage container CPU 증가 초|0.028156[0.023870~0.029840]|0.172197[0.163501~0.246854]|
|Storage memory.current 종료 B|339,402,752[182,870,016~356,413,440]|356,130,816[322,736,128~393,891,840]|

Storage는 자기 SeaweedFS Docker cgroup v2의 cpu.stat usage_usec과 memory.current를 각 경로 전후 읽었다. **mini 전체 역할·백그라운드·docker exec 관측 자체**가 포함되고 S3 frontend만의 CPU/RSS가 아니다. memory.current는 프로세스 RSS가 아니며 cache/tmpfs 등을 포함한다. HTTP 동안 Storage가 완전히 쉬었다고 가정하지 않는다. 요청 시각은 읽기 명령 시작UTC이므로 OS counter의 정확한 sampling instant와 차이가 있다. 모든 정상 객체 버전을 끝까지 보존해 시간에 따라 retained data도 증가한다. 메모리 표본은 독립된 깨끗한 Storage의 반복값이 아니다.

RSS는50ms 표본 peak이며 OS peak가 아니다. Client heap은 단계 종료 used값만 JSON에 있다. Server heap/Storage RSS/heap peak,DB Lock wait/hold,동시 Heartbeat/취소 지연,관측 overhead는 미측정이다. wire/NIC/물리디스크 I/O는 null이다. 성공 upload payload는각13,685,571B,6회 합82,113,426B이며 실제 wire bytes가 아니다. Reader도 같은 양의 결과를 읽었지만 프로토콜 overhead/재전송을 합산하지 않았다. 하네스 application retry0은 HTTP 라이브러리 모든 재전송0을 뜻하지 않는다.

## 안전 예산·보존·검증

실행 전 C약25.75GB/E463.55GB 여유·RAM gate·running0을 확인했다. 입력 생성은 파일16MiB/Blender120초/Java45초,비교는호스트파일128MiB/600초로 제한했다. Windows Job3GiB/CPU affinity,서버512MiB·Client256MiB heap,새 PG17 CPU1/RAM512MiB/tmpfs192MiB,SeaweedFS4.55 CPU1/RAM768MiB/tmpfs256+16MiB,고유 loopback 포트·버킷·자격을 사용했다. 소형 생성과 비교·회수를 합해900초 승인 예산 안에서 완료했다. 실제 비교 전체40.922초,렌더/구조검사는별도다.

사후 자기 루트 파일 길이 합은 입력13,793,576B/비교55,493,728B다. receipt의 생성종료13,771,952B는 최종 JSON 작성 전 계수여서 이후 전체 파일 관측과 구분한다. 이 값은 물리 할당/장치 쓰기/전체 peak가 아니며 회수한 S3 tmpfs를 포함하지 않는다. 경로를 바꿔 예산을 리셋하거나 원본·기존 volume을 지우지 않았다.

생성의 Blender/Java와 비교의 server/Client는 자기 Job에서 종료됐다. 비교 컨테이너2개·임시 credentials·Windows Job 회수 성공,cleanup 오류0이다. 이전 raw/원본/다른 worktree·Draft·DB·volume을 수정하지 않았다. private log/원본EXR/decodedPNG는 새 ignored 소유 루트에 보존한다. 공개 JSON은 raw hash·논리 이름·시각·PID·안전한 설정/검증 근거만 포함한다. secret/서명URL/개인 절대경로는 없다.

새 중간 단위6+기존 v2·자원12+v1 단위12=**30 PASS**,공통 validator JAR·TEST 진단·Worker classes 준비 build PASS다. 실제 고정 입력1 PASS,실제6경로 모두 PASS,실패·SKIP0이다. 테스트 도구만 바뀌었으므로 기존 전체 제품 회귀를 불필요하게 반복하지 않았다. 제품 정책/HTTP_DISK/PULL/S3기본OFF,요청PUT5초/connect5초는 그대로다. GC/객체 DELETE/권한·version DELETE 공격/대형256MiB·1GiB/실제 WorkerApplication/Multipart는0회다.

## 해석과 다음 단계

이 로컬 파일의 upload 호출은 S3가 짧았지만 전체 제출 call 합 첫 표본은 악화됐고 Server/Client CPU는 세 대응 블록에서 증가했다. **확인된 사실은 조건별 지연·비용이 다르다는 것**이다. HTTP stage/검증/install 중 무엇이 지배적인지,첫 S3 verify 지연 원인이 무엇인지는 현재 분해하지 못했다. Reader도 S3 쪽 중앙값이 더 길었다. 어떤 부분을 최적화해야 한다는 운영 변경 결론은 아직 없다.

후속은 같은 구조에서 서버 stage/검증/Lock 비용과 S3 허가/HEAD/Reader 비용을 좁게 계측하거나,실제 지속 Worker 프로세스로 JVM기동 영향을 분리하는 설계 검토다. 자동으로 새 실험/구현을 시작하지 않는다. 원격 저장소·WAN·큰 EXR 구조·대형 전송·권한/보존 gate는 별도 승인과 자원 계획이 필요하다. N3에서 P95/통계 유의성/일반적 개선율을 쓰지 않는다.

포트폴리오에 쓸 수 있는 사실은 “실제 렌더 EXR를 두 제품 전송 경로로 제출하고 최종 DB/다운로드 무결성까지 확인했다”,“호출 지연과 독립 프로세스/컨테이너 비용을 분리했다”,“불리한 첫 표본과 CPU 증가도 남겼다”다. “대용량 전송 최적화 완료”,“운영 비용 절감 보장”,“네트워크/디스크 I/O 절감 실증”으로 확대하면 안 된다.
