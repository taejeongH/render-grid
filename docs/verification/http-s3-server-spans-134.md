# HTTP/S3 서버 경계와 본문 byte TEST 관측 (#134)

## 결과와 범위

main `dced93bb69555611d48d94baede397a2f81b24f7`,실행 코드 `2ae6bf1334e85fde9dce11911e3359ea0feeb973` 기준이다. 이전 실제 Cycles EXR **13,685,571B**,SHA `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c`를 읽기 전용 확인 후 사용했다. 512²/FLOAT/NONE/13채널·5parts·Energy AOV는 [이전 입력 생성 보고서](http-s3-medium-134.md)의 조건이다. 새 Blender·큰 파일을 만들지 않았다.

새 run `5fc0ed0979fa4da296e674e893bd3ccc`에서 **HTTP→S3 각1회 PASS**,전체30.656초였다. 두 Job/Task/Attempt COMPLETED,backend/크기/S3 exact version과 Reader200/전체 SHA가 같음을 확인했다. collector116행/용량2048/누락0이다. 실제 관측은 [JSON](http-s3-server-spans-134-evidence.json)과 [서버 span CSV](http-s3-server-spans-134.csv)에 보존한다. 이전 N3와 합치거나 개선율을 계산하지 않았다.

제품 소스/API/DB/정책/Lock·TX 순서/신뢰·Lease/timeout 변경0이다. TEST profile에만 Primary OutputStorage,BeanPostProcessor 관측 proxy,Servlet byte counter를 추가했다. 별도 ServerApplication JVM PID27148과 실제 WorkerApiClient 호출용 Client JVM32140/8196을 사용했다. WorkerApplication·실제 렌더 중단·저널 내구성 검증은 아니다. 초기 SQL fixture/in-memory Entry·receipt와 이후 실제 제품 API를 구분한다.

## 측정 지점과 의미

- Servlet wrapper는 실제 InputStream read와 OutputStream write가 반환한 byte만 센다. 본문/헤더/URI 원문/secret/서명URL은 저장하지 않는다. Reader/Writer 우회 또는 출력 stream이 확인되지 않으면 null이다. EOF·read(byte[]) 중복·skip·부분실패를 단위로 검증했다. 비동기 dispatch는 이 동기 계측에서 제외한다.
- storage.stage는 원래 `Files.copy + force(true)` 호출을 그대로 감싼다. copy와force를 분리하지 않는다. validate/install/inspect도 원래 메서드를 한 번 호출한다. install은 이번 최초 파일의 atomic move 경로이며 duplicate mismatch를 실제 실행하지 않았다.
- TEST proxy는 기존 service/repository/SDK gateway의 실행과 원래 TX advice를 유지한다. self-invocation이 proxy를 지나지 않는 곳은 잡지 못한다. `OutputStorage.inspect`가 virtual validate를 부르는 경우는 하위 override가 함께 관측된다.
- elapsedMs는 inclusive wall,threadCpuMs는 현재 요청 thread CPU다. 지원되지 않으면 null이고0은 실제 시간 분해능 안의 관측값이다. thread CPU는 Server 프로세스 전체/JIT·GC·네트워크 thread CPU와 다르다.
- 같은 requestId의 구간은 중첩된다. monotonic 시작/끝을 남겼다. **parent+child,inspect+validate,Project+Job 구간을 합산하지 않는다.**
- FOR UPDATE call은 실제 repository 호출 전체(SQL·대기·매핑 포함)이다. 순수 Lock 대기시간은 아니다. 조회 성공 후→beforeCompletion은 이미 획득한 Lock 안의 작업구간 하한이다. 획득 이전/commit 부분은 빠진다. afterCompletion까지의 별도 span은 commit 통지까지 포함하므로 정확한 Lock 보유시간이라고 부르지 않는다. 새 잠금이나대기 latch를 추가하지 않았다.

collector는 ThreadLocal request context와 동기화된 유한 목록을 사용한다. 비활성일 때 센서 인자 평가를 하지 않고 용량 초과는 droppedRows로 남긴다. 실제 실행에서는0이었다. HTTP thread에서 파일에 쌓지 않고 각 Client 종료 후 서버가 별도 명령파일을 확인해 snapshot을 원자 교체한다. 새 운영 endpoint는 없다. failure에서도 snapshot flush를 시도하고 컨텍스트·자기 자원을 정리한다.

## HTTP 서버 관측 — N1,단위ms

| operation/span | wall | 현재 thread CPU | 진입TX | byte 관측 |
|---|---:|---:|---|---|
|upload Servlet 전체|531.833|46.875|바깥|read13,685,571|
|OutputService.upload proxy 전체|517.487|46.875|false|별도 없음|
|stage(copy+force 포함)|434.963|15.625|false|소비한 input13,685,571|
|업로드 후 validate|42.959|31.250|false|NO_SENSOR|
|install(move/mismatch 합 경계)|0.834|0.000|true|물리 write NO_SENSOR|
|complete Servlet 전체|71.377|31.250|바깥|request20/response33|
|OutputService.complete proxy 전체|65.499|31.250|false|별도 없음|
|complete inspect(validate 포함)|36.691|31.250|true|NO_SENSOR|
|그 안의 validate|35.736|31.250|true|NO_SENSOR|
|Reader Servlet 전체|120.474|31.250|바깥|response13,685,571|

upload의 Job FOR UPDATE 호출2회는2.553/2.136ms였다. 그 뒤 locked-work 하한은9.720/7.845ms이며,큰 stage434.963ms와 첫 검증42.959ms는 TX 밖이었다. 따라서 업로드 전체동안 Job Lock을 계속 잡았다는 해석은 틀리다.

complete에서는 Job locked-work 하한57.381ms 안에 **inspect36.691ms가 있고 그 안에 validate35.736ms가 있다.** 이 세 값을 더하지 않는다. 확정 TX 안의 실제 EXR 재검증 비용이 관측됐지만 동시 요청의 대기 피해를 측정한 것은 아니다. stage의 wall와 thread CPU 차이를 force/디스크/네트워크 중 하나의 원인으로 단정하지 않는다.

## S3 서버 관측 — N1,단위ms

| operation/span | wall | 현재 thread CPU | 진입TX | byte 관측 |
|---|---:|---:|---|---|
|authorize Servlet 전체|323.613|62.500|바깥|request240/response782|
|issue proxy 전체|297.451|46.875|false|별도 없음|
|requireVersioning(SDK 요청)|33.724|31.250|false|SDK body NO_SENSOR|
|presign(로컬 서명)|23.509|15.625|true|network 없음(소스 근거)|
|verify Servlet 전체|114.091|62.500|바깥|request48/response139|
|verify proxy 전체|107.830|62.500|false|별도 없음|
|verify exact-version HEAD|34.482|15.625|false|SDK body/wire NO_SENSOR|
|finalize Servlet 전체|31.933|0.000|바깥|request0/response33|
|finalizeNormal proxy 전체|29.364|0.000|false|별도 없음|
|Reader exact-version HEAD|4.128|0.000|false|SDK body/wire NO_SENSOR|
|Reader GET 응답 열기|25.694|0.000|false|이 span에 GET 본문 소비는 없음|
|Reader Servlet 전체|182.422|0.000|바깥|response13,685,571|

authorize는 첫 Project locked-work 하한20.584ms,후속214.584ms였다. 후속 Job 하한212.673ms는 같은 TX의 중첩 구간이다. 기존 presign은그 안의23.509ms다. 입력 저장/flush·ORM 초기화·재검사와 나머지 구간을 따로 계측하지 않았으므로 **214ms를 서명이나DB쓰기만의 원인으로 귀속하지 않는다.** 첫 실행/JIT/cache 가능성 역시 미확정이다.

verify는 Project 작업 하한12.626/36.886ms,Job11.754/35.587ms였다. 가운데 HEAD34.482ms는TXfalse였고 전후 자격 재검사는TX 안에서 관측됐다. finalize Project/Job 하한21.012/19.053ms를 확인했다. 원래 TX/소유권/Project→Job 순서를 그대로 따르며 원격 HEAD/GET을 TX 안으로 옮기지 않았다.

## 본문 경로를 구분해서 읽기

| 구간 | 실제 이번 관측 | 한계 |
|---|---|---|
|Worker 역할 Client→Server DISK output|Servlet read와storage input 각각13,685,571B|같은 바이트의 서로 다른 관측점이므로 합산 금지|
|Worker 역할 Client→S3 PUT|성공 payload13,685,571B와exact version|제품 호출 성공/파일 길이이며 wire byte 센서는 아님|
|S3 표본에서 Server의 DISK output 요청|0건|관측누락0인 이번 전용 정상흐름 범위|
|Server authorize/verify/finalize 요청본문|240/48/0B|이3endpoint만이다. register/claim/Heartbeat/check 등 전체제어트래픽과 합치지 않음|
|Server→Storage control/HEAD|gateway wall/threadCPU 경계|SDK HTTP header/body·NIC·NAT byte NO_SENSOR|
|Storage→Server Reader GET|연결/응답 열기25.694ms만 별도|본문 read 전용센서 없음|
|Server→Reader 응답|DISK/S3 각각13,685,571B|container 압축/TLS/프로토콜 처리 전 app write,사용자까지 전달된 wire 아님|

S3가 업로드 원본을 서버 output endpoint로 보내지 않은 것은 확인했다. 그러나 Reader에서는 두 방식 모두 서버가 원본 크기의 응답을 썼다. **원본 서버 유입 경로와 전체 시스템 네트워크·서버 egress 감소를 혼동하지 않는다.** Response 일부 write가 IOException을 내면 그 호출에서 부분 전송된 양은 알 수 없다. 성공 반환한 write만 합산한다. 입력 read와응답 write는 실제 애플리케이션경계이며 Files.size/물리디스크/socket통계와 다르다.

## 외부 Client/프로세스 지표와 한계

Client HTTP upload553.611ms/complete78.261ms/Reader130.401ms,S3 authorize412.827ms/PUT280.253ms/verify126.130ms/finalize39.327ms/Reader195.523ms였다. Server span과 Client timer는 다른 경계이며 스트리밍·클라이언트 hash가 겹친다. 두 시간을 더하거나 차이를 곧바로 네트워크 비용이라고 하지 않는다.

각 Client 전체구간은3679.119/3675.666ms,그 동안 별도 Server CPU 증가는0.6875/0.59375초였다. Server RSS표본477,745,152/484,016,128B,Client CPU2.484375/2.578125초·RSS192,794,624/202,592,256B다. 이 값은JVM기동/초기fixture·다른서버작업을 포함한다. Server threadCPU와 합산하지 않는다. Client heap은 단계종료used값만 있어peak가 아니다. Server heap·Storage CPU/RSS는 이번에 미측정이다.

N1·HTTP먼저·동일PC/loopback·Docker tmpfs,관측기ON만 실행했다. ON/OFF overhead 비교와cache flush는없다. 이전 N3와 도구·조건이 달라 표본을합치지 않는다. upload5초/connect5초는변경하지 않았고실제timeout은없었다. pure Lock wait/정확한 전체hold,force분리,RandomAccessFile read bytes,SDK body/NIC/wire,물리 I/O,self-invocation의 누락 구간은 **NO_SENSOR/null**이다. CPU0은분해능 안의현재thread 관측이며 CPU가필요없다는 뜻이 아니다.

## 검증과 자원

TEST Java10 PASS:비활성센서평가0/원래예외보존/유한동시목록/EOF·중복·skip·Reader bypass/부분실패byte·컨텍스트정리/async제외/기존proxy advice 유지/고정route label. 기존Python v2·소유권12 PASS,공통validator JAR·TEST진단·Worker준비build PASS다. 실제한쌍2경로PASS,예상밖실패·재실행0이다. 실제실행에 없는 장애를단위대역으로 검증한 것과구분한다.

실행전running0·C약25.65GB/E463.46GB 여유·RAM gate를확인했다. 새UUID loopback/버킷/자격,PG17 CPU1/RAM512MiB/tmpfs192MiB,S34.55 CPU1/RAM768MiB/tmpfs256+16MiB,Server512/Client256MiB heap·WindowsJob3GiB/분리CPU·호스트파일128MiB·전체900초상한을유지했다. 자기컨테이너2개/WindowsJob/임시credentials 회수성공,오류0. 기존 DB/파일/volume/과거raw/다른Draft변경0이다.

사후 자기 루트 파일 길이 합은27,701,223B로128MiB 관측 예산 안이다. 전체 peak/물리할당/장치쓰기나회수한S3 tmpfs 사용량은아니다.

private 로그/원본복사본은새ignored 소유루트에보존한다. 공개span에는고정operation/sample명·시각·byte·실패class만있고 인자·본문·HTTPheader·URL·개인절대경로가없다. 서버span은별도 `rendergrid.test.server-spans` version1이며 기존fixture schema v1/process schema v2를재해석하지않는다. 정상필터의전체HTTP상태를span에기록하지않으므로도메인오류응답과예외전파는구분해야한다. 이번성공은Client상태검사·DB·Reader로확인했다.

## 다음 판단과 Multipart 체크리스트(실행하지 않음)

HTTP의 큰stage시간은TX밖이고 complete의format재검증은Job Lock안이었다. S3의원격HEAD는TX밖인반면authorize후속TX에서추가시간이보였다. **계측할다음경계는좁혀졌지만 최적화/Lock재설계 근거가완성된것은아니다.** stage의copy/force,authorize의saveAndFlush/초기ORM/재검사를추가로구분할지가후속결정이다. 지금제품코드를옮기거나정책을바꾸지않았다.

Multipart 후속연구에서확인할항목은다음과같다. 이번에는구현·API호출0이다.

1. Create/Complete/Abort는서버,Worker는checksum-bound UploadPart URL만사용한다. partNumber/크기/SHA/ETag 순서와uploadId를Attempt/round/fingerprint에묶는다.
2. part검증·storage COMPOSITE와Worker whole-file SHA는별개다. ListParts checksum null의기존실측과Complete+정확한version HEAD 대안을재사용하되 제품완료로포장하지않는다.
3. uploadId/part 영수증·재시작·part재전송·Complete응답유실을영속저널과결합한다. exact version이없으면HELD이고latest를추측하지않는다.
4. network I/O는짧은DBTX밖,전후자격검사·취소삭제·cleanup소유권인계를유지한다. 살아있는Output의version은보호한다. 기존BLOCKED 권한/version삭제 공격은요청0/우회금지다.
5.13MiB 파일도5MiB기준여러part실험이가능하지만 지금자동착수하지않는다. Multipart가현재병목을해결하거나비용을줄인다고가정하지않고 별도작은승인범위부터비교한다. 대형256MiB/1GiB·GC/운영활성화는별도다.
