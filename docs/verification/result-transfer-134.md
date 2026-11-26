# 결과 전송 비용 조사와 제한된 측정 (#134)

이 문서는 최초 저장 연산 측정 당시의 계획·차단 기록이다. Docker 가용 이후 승인된 실제 HTTP/DB
후속 결과는 [별도 보고서](result-transfer-134-http.md)에 있다. 초기 BLOCKED를 현재 전체 상태로 해석하지 않는다.

## 실행 전 계획

기준 main은 `f33b3a7`이다. #133의 읽기 전용 소유권 진단과 #136의 보존 우선 보상 삭제를 유지한다.
새 worktree와 새 `data/issue134/<run-id>`만 사용하며 기존 DB·결과·저널·연구 입력은 읽지 않는다.
모든 실제 입력 생성과 측정을 합해 900초, 새 파일 누적 생성 4GiB 이하로 제한한다.
최초 범위는 작은 입력과 약16MiB급 입력, 순차 3회와 독립 Attempt 동시2개다.
128/512MiB 확대와 운영 코드 개선은 결과에서 필요성이 확인될 때만 검토한다.

1. 경로·계약 조사: Worker `ofFile`, 서버 `InputStream` stage/force/validate/install,
   complete/candidate의 Job Lock과 파일 검사, 다운로드 스트림을 구분한다.
2. 작은 테스트: 하네스의 새 루트·예산·소유 프로세스 제약, 제품 storage의 실제 바이트 보존,
   실제 WorkerApiClient의 5초 요청 제한을 loopback HTTP 대역에서 확인한다.
3. 자원 사전검사 후 입력 생성: 유효 PNG와 EXR를 새로 만들고 크기·SHA-256·생성 종류를 기록한다.
   Blender 이미지 저장/재읽기는 실제 Cycles 렌더와 다르며 이를 렌더 결과로 표현하지 않는다.
4. 각 stage/형식검증/최초 atomic install/동일파일 비교 install/inspect/독립 hash/개별·ZIP
   스트림의 경과·CPU·heap 표본을 측정한다. 진짜 API/DB 경로와 단독 물리 연산을 구분한다.
5. 전용 PostgreSQL이 가능하면 실제 HTTP/complete/candidate/DB Lock·Heartbeat·취소를 측정한다.
   불가능하면 관련 경로는 BLOCKED로 남기고 운영 환경이나 Docker Desktop을 임의로 시작하지 않는다.

## 사전 확인과 범위 축소

2026-11-26 Docker Linux engine pipe가 없어 새 PostgreSQL을 만들 수 없었다.
Docker Desktop 시작은 기존 컨테이너 자동 시작 가능성이 있어 수행하지 않았다.
따라서 실제 PostgreSQL·서버 HTTP·complete·candidate 채택·DB Lock/트랜잭션·claim/Heartbeat/취소
지연 측정은 이번 실행에서 BLOCKED다. 단독 `inspect`는 complete 전체, 독립 SHA는 candidate 전체가 아니다.
원래 제품 코드와 설정은 변경하지 않는다.

호스트는 메모리 약61.6GiB 중41.4GiB가 비어 있었고 E 약432GiB/C약23.5GiB 여유를 확인했다.
Java 측정 JVM은 `-Xmx512m -XX:ActiveProcessorCount=2`, Blender 입력 프로세스는 threads2와
시간·관측 RSS 제한을 적용한다. 샘플링 RSS 제한은 OS의 하드 메모리 제한이 아니다.
입력 파일과 새 Attempt 파일을 함께 보존하며 기존 #93 로컬 저널 정리 계약은 바꾸지 않는다.

## 원래 코드 경계

- `WorkerApiClient.uploadOutput/uploadCandidate`: ofFile, 공통 request timeout5초.
- `OutputService.upload`: 전/후 짧은 Job Lock 트랜잭션; stage와 첫 검증은 Lock 밖.
- `OutputStorage.stage`: 한 번 스트림 쓰기와 force(true); install은 ATOMIC_MOVE.
- 같은 target은 Files.mismatch로 비교하며 이것은 install 트랜잭션 안의 I/O다.
- complete는 Job Lock 안에서 inspect/형식검증과 DB 결과 확정, 마지막 Lease 재검사.
- candidate는 크기/형식/SHA·복구 비밀값·fingerprint/round/실제 중단을 검증하고 DB 단일 결과를 확정한다.
  이전 Lease나 실행 권한을 되살리지 않으며 이미 성공한 결과를 덮지 않는다.
- PNG 검증은 64KiB 버퍼로 전체 CRC, EXR는 chunk 범위 TreeMap 등 파일 구조에 따른 메모리를 쓴다.
- 개별/ZIP 다운로드는 스트리밍이다. 전체 heap 적재·두 번 전체 복사를 가정하지 않는다.

## 아직 검증하지 않는 것

전체 서버 RSS/디스크 장치 물리 쓰기량/네트워크 대역폭/DB Lock 대기와 유지 시간은 단독 probe로 알 수 없다.
stage가 소비한 바이트는 논리 수신량이지 OS 물리 디스크 쓰기량이 아니다.
독립 hash 시간은 candidate 내부 hash 시간의 직접 계측이 아니다.
5초 대역 테스트는 느린 응답에서 클라이언트 timeout을 확인하며 실제 느린 업로드·SubmissionRecovery의
재전송을 재현하는 성능 실험이 아니다. 재시도 주체와 요청 횟수를 구분한다.
디스크 full·Lease 만료·응답 유실·기존 결과와 경쟁은 이번에 주입하지 않는다.

## 보존·정리

입력·측정 경로는 실행 때 새로 만든 루트로 고정한다. 입력 및 결과 hash는 공개 증거에 보존하되
원본 파일·개인 경로·토큰·비밀값·원문 로그는 커밋하지 않는다. 새 파일은 자동 삭제하지 않는다.
실험은 소유한 직접 자식 프로세스만 timeout/RSS 초과 시 종료하고 종료 결과를 기록한다.
원본 run 증거와 입력은 검토를 위해 남기며 후속 정리는 사용자 승인 범위에서만 한다.

## 실제 실행과 입력

run `0608926cd2f249caba9976841f7bc29b`, 2026-11-26 03:52:13 UTC에 한 번 실행했다.
입력 생성6.813초와 Java probe9.250초를 포함해16.094초였다. 두 직접 자식은 exit0으로 종료했다.
별도 Worker timeout 대역 테스트는 수정 전 기대 예외 타입을 바로잡은 실행을 포함해 요청 제한 대기를
약20초 사용했다. 전체 실제 관측은900초 예산보다 작다. 기존 서버·DB·컨테이너는 시작하지 않았다.

장비는 Windows, Ryzen5 9600X 6코어/12스레드, 메모리 약61.6GiB다.
실행 중 다른 호스트 프로세스를 통제하지 않았고 OS 파일 캐시를 비우지 않았다.
테스트 경로 저장 장치의 실제 쓰기량이나 캐시 flush의 전원 장애 내구성은 측정하지 않았다.

| 입력 | 바이트 | 크기(MiB) | 구조 |
| --- | ---: | ---: | --- |
| small.png |216,890|0.207|256×256, RGBA8 |
| small.exr |1,053,105|1.004|256×256, RGBA32, 압축 NONE |
| medium.png |10,759,128|10.261|2048×2048, RGBA8, 보간된 noise |
| medium.exr |16,794,033|16.016|1024×1024, RGBA32, 압축 NONE |

Blender5.2.3 LTS의 새 이미지 저장 및 픽셀 재읽기를 통과했다. 이 입력은 Cycles로 렌더한 프레임이 아니다.
임의 padding은 없다. EXR는 단일 part·scanline·단순 채널 구조뿐이며 다중 part/패스·타일·압축·많은
chunk의 일반적인 비용을 대표하지 않는다. 원본 SHA-256 네 개와200개 연산 원시 표본은
[증거 JSON](result-transfer-134-evidence.json)에 들어 있다.
제품 OutputValidator가 네 입력을 통과시켰고 원본·개별 Resource 읽기·ZIP 재읽기의 SHA가 모두 같았다.

최종 새 파일은287,188,474B(약273.9MiB)다. 정상 upload와 같은 finally에서 이미 제거한
중복 staging을 더한 논리 누적 생성량 하한은431,304,254B다. 이는 물리 디스크 쓰기량이 아니다.
도구는4개 입력·각20MiB 이하·5개 sequence·제한된 ZIP만 생성하므로 논리 생성량도4GiB보다 작다.
파일은 입력·원본·검토용 ZIP으로 해당 run 안에만 보존했다. 원본 run 로그·입력·argfile은 커밋하지 않았다.
JVM RSS 최대 관측100.8MiB, Blender452.2MiB였다. JVM heap 최대 관측25MiB는10ms 표본이며
실제 순간 최대나 EXR 일반 메모리 상한을 뜻하지 않는다. 동시 실행 때 heap·CPU는 프로세스 공유값이다.

## 비용 결과와 해석

각 입력에서 순차3회와 독립 Attempt2개를 동시에 실행한 wave1회다. 아래 단위는ms다.
첫 입력·첫 반복의 JIT/캐시 준비 효과를 숨기지 않고 모든 표본을 보존했다.
표본이3개뿐이므로 P95나 통계적 유의성을 주장하지 않는다.

| 연산 | PNG10.26MiB 순차 중앙값 [최소–최대] | EXR16.02MiB 순차 중앙값 [최소–최대] |
| --- | ---: | ---: |
| 최초 stage+force |116.38 [112.06–127.79]|161.73 [154.97–209.56]|
| 최초 형식 검증 |16.24 [15.80–18.10]|11.13 [10.63–12.17]|
| 최초 atomic install |0.78 [0.73–0.99]|0.92 [0.72–2.91]|
| 중복 stage+force |101.83 [95.22–114.30]|138.52 [133.99–319.92]|
| 같은 파일 mismatch/install |8.57 [8.38–8.63]|13.49 [13.38–16.35]|
| inspect/형식 검증 |12.53 [12.26–14.92]|8.89 [8.80–8.92]|
| 독립 SHA-256 |5.56 [5.55–5.76]|8.88 [8.87–11.16]|
| 개별 Resource 읽기+hash |6.69 [6.59–6.90]|10.01 [9.58–14.51]|
| ZIP 생성 |290.85 [290.78–294.32]|454.20 [445.13–477.30]|

독립 Attempt2개 동시 stage는 PNG각262.91/281.91ms, EXR각343.44/361.24ms였다.
한 wave의 경합 관측이며 반복 분포가 아니고 DB Lock과는 무관하다.
이 입력의 로컬 연산에서는 stage/force와 ZIP 비용이 크고 최초 rename 비용은 작았다.
특히 ZIP CPU가 발생하지만 이 결과로 서비스 전체 병목이나 네트워크 전송 개선을 입증할 수 없다.
원본 포맷·압축 여부·파일 캐시·다운로드 클라이언트의 속도가 바뀌면 결과도 달라진다.

### 실제 Worker 요청 제한 대역 검증

원래 WorkerApiClient를 사용했다. 32KiB 본문은 loopback HTTP 대역이 모두 받고 응답만 보류했다.
normal은5.016초, candidate는5.010초에 WorkerTransportException(cause HttpTimeoutException)을 받았다.
각 첫 호출 요청은1건이었으며 자동 재전송은 없었다. 테스트 호출자가 한 번 더 명시 호출하자
각2건/총65,536B가 수신됐다. 로컬 파일은 남았다. 작은 응답 유실의 재전송 비용이지 느린 네트워크
대용량 전송의 실측이 아니다. SubmissionRecovery의 retry/backoff나 candidate 채택까지 실행하지 않았다.
첫 테스트 실패는 원본 timeout이 WorkerTransportException으로 감싸진 계약을 테스트가 놓친 것이며
제품 결함이 아니었다. 기대 타입과 cause 검사를 고친 뒤 두 테스트가 통과했다.

## 검증 및 다음 단계

- Python 안전·집계8건 PASS, 기존 OutputValidator3건 PASS, Worker HTTP timeout2건 PASS.
- 서버·Worker 테스트 컴파일 성공, Python4파일 구문 검사와 diff 검사 통과.
- 운영 코드·설정·#93 제출/중단/결과 소유권·파일 처분 계약 변경 없음.
- 실제 서버 HTTP·PG·complete·candidate 채택·DB Lock/트랜잭션·claim/Heartbeat·취소 지연은 BLOCKED.
- 128/512MiB·압축/다중 pass EXR·대용량 동시 HTTP·디스크 full·Lease·연결 단절은 NOT TESTED.

다음은 Docker 사용 가능 여부를 사용자가 확인한 뒤 새 전용 PostgreSQL에서 같은 입력으로 실제 HTTP와
트랜잭션·Lock 영향을 확인하는 것이다. 기존 컨테이너가 자동 시작될 수 있는 Docker Desktop을 도구가
임의로 기동하지 않는다. 현재 결과만으로 timeout을 늘리거나 검증을 빼거나 공유 저장소를 도입하지 않는다.
ZIP 압축 CPU와 중복 파일 검사 비용은 후속 후보지만 네트워크 절약/불변 파일 검증과의 교환이 있어
아직 운영 A/B 개선을 구현하지 않았다. #134는 부분 검증 상태로 OPEN을 유지한다.

재실행 준비(실제 측정은 승인된 자원/총 예산 안에서만 실행):

```powershell
./gradlew.bat --offline --no-daemon --max-workers=1 -I scripts/result_transfer_classpath.init.gradle :server:compileTestJava :server:issue134Classpath
python -m unittest discover -s scripts -p test_measure_result_storage.py
python scripts/measure_result_storage.py --run-id <새32자리hex> --blender <blender.exe> --classpath-file data/issue134/classpath.txt
```

실행 당시 하네스·입력 생성기·Java probe hash를 JSON에 보존했다. 이후 추가한 집계 도구는 원시 표본만
읽으며 측정 코드는 바꾸지 않았다. 지휘자가 동일 테스트를 중복 실행하거나 별도 리뷰 agent를 추가하지 않았다.
