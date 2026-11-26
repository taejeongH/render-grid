# 실제 HTTP·PostgreSQL 결과 전송 측정 (#134 후속)

## 범위와 실행 전 안전 계획

기준 main은 `f33b3a7`이다. [1차 파일 연산 보고서](result-transfer-134.md)는 과거 기록으로 보존한다.
Docker 엔진 가용 확인 후 새 run `768d16cde3574e3eba82b9352a631018`에서 한 번 실행했다.
새 라벨·반환 컨테이너 ID·단일 tmpfs mount를 확인한 PostgreSQL17.11만 사용했다.
DB512MiB/0.5CPU/tmpfs256MiB, 새 loopback 포트이며 서버도 loopback 임의 포트다.
기존 컨테이너·볼륨·DB는 시작·중지·삭제하지 않았다. E약432GiB/C22.9GiB/free RAM37.9GiB를 사전 확인했다.

전체900초/생성4GiB 예산에서 입력 복제·staging·결과·DB tmpfs를 보수적으로 포함해813,492,032B를 예약했다.
검증 준비부터 회수까지28.390초, 실제 새 파일235,474,139B(224.6MiB)였다. 다른 run으로 예산을 리셋하거나
규모를 확대하지 않았다. 기존 자기 입력4개의 run 표식과 커밋된 SHA를 확인해 새 루트에 복제했다.
입력 PNG0.21/10.26MiB, EXR1.00/16.02MiB는 앞서 Blender 이미지 저장/재읽기로 만든 것이며
Cycles/Worker 렌더 산출물이 아니다. EXR는 단일 part·비압축 scanline RGBA32뿐이다. 이번에는 Blender를 기동하지 않았다.

서버와 클라이언트는 같은 JVM 안에서 실제 HTTP로 통신한다. 원래 WorkerApiClient를 reflection으로 호출해
운영 모듈 의존성을 바꾸지 않았다. WorkerApplication·Blender·ResultJournal 전체 실행은 아니다.
JVM Xmx768MiB/ActiveProcessorCount2, 관측 RSS1.5GiB 초과 시 직접 자식만 중단하도록 했다.
ActiveProcessorCount는 OS CPU affinity/하드 제한이 아니며 RSS 감시도 OS 하드 제한이 아니다.
60초 Lease·5초 Worker HTTP timeout·PULL 기본값과 운영 코드는 그대로다.

## 실제 경로와 fixture의 구분

Project/Job/Task는 새 DB의 SQL fixture다. Project ZIP 업로드·metadata 분석·Job API 준비를 실행하지 않았다.
정상 경로는 실제 register→Heartbeat→claim→start→stopped→check(NORMAL)→PUT→동일바이트PUT→complete
→중복complete다. candidate는 started_at·EXPIRED 상태·같은 round·올바른 secret hash/fingerprint fixture에서
실제 stopped→check(UPLOAD)→candidate PUT→adopt→중복adopt를 거쳤다.
실제 Lease 시간 경과나 Worker 종료를 주입한 것은 아니다. 채택 뒤 이전 Attempt가 EXPIRED로 남음을 확인했다.
기존 Lease/실행 권한을 복원하거나 완료 결과를 덮지 않았다. 입력·서버 원본·개별 HTTP·ZIP 다운로드의
SHA와 DB RenderOutput의 Attempt 소유권이 모두 같았다. 로컬 입력과 서버 결과는 함께 보존했다.

4입력에서 정상/후보 각3회, 마지막 EXR 정상2개 동시 wave1회로26개 결과가 확정됐다.
요청 경로 코드 계수는307건이며 응답·해시 검증이 모두 통과했다. 실제 access-log/TCP 전수 캡처로 센 값은 아니다.
성공40개 PUT의 파일 크기로 계산한 본문 합계는326,584,536B이며 wire byte가 아니다.
중복 PUT14건은 테스트가 명시 호출했다. 관측 호출은5초 안에 성공했고 timeout/예외에 따른 재전송은 실행하지 않았다.
앞선32KiB 응답 지연 대역 테스트나 SubmissionRecovery의 실제 재시도 루프와 혼동하지 않는다.

## 비용 결과

단위ms, 중앙값[최소–최대]다. 기본 N3, 다운로드는 정상·후보를 합친 N6이다.
411행은 HTTP와 하위 파일 연산의 관측 행 수이며411개의 독립 실험 표본이 아니다. P95/유의성은 주장하지 않는다.

| 경로 | PNG10.26MiB | EXR16.02MiB |
| --- | ---: | ---: |
| 최초 PUT |341.30[339.26–358.44]|407.33[404.44–438.17]|
| 같은 바이트 PUT |345.98[333.18–371.03]|428.56[415.79–459.99]|
| complete |25.76[24.74–31.22]|23.13[20.31–27.97]|
| 중복complete |21.76[19.49–23.57]|16.10[16.02–19.61]|
| candidate PUT |323.41[320.23–346.28]|495.68[404.52–525.05]|
| adopt |48.44[48.05–50.23]|42.83[41.93–44.19]|
| 중복adopt |8.39[7.90–9.27]|7.27[7.17–7.41]|
| 개별 다운로드 N6 |34.97[33.07–42.45]|50.34[47.81–53.15]|
| ZIP 다운로드 N6 |242.57[227.58–259.03]|416.83[393.40–442.04]|

동시 두 독립 Job/Worker의 EXR 최초 PUT은600.09/804.26ms, 중복PUT은541.80/638.39ms였다.
동일 Job Lock 경합이나 지속 부하가 아니다. 중복adopt는 최초 채택 때 저장한 SHA를 재사용하는
기존 경로이므로 정상 중복complete와 동작이 다르다.

## 단계·자원 관측과 한계

운영 코드 대신 측정 context의 Primary OutputStorage subclass가 super 연산을 한 번씩 호출했다.
stage40번은 트랜잭션 비활성, 최초검증40번도 비활성, complete/adopt의 검증52번과 install40번은 활성이다.
이는 트랜잭션 상태 관측이며 Job Lock 획득/대기/유지 시간을 직접 잰 것이 아니다. candidate hash만의 시간과
디스크 장치 물리 쓰기량은 분리하지 않았다. 계측 overhead A/B도 하지 않아 Map/MXBean 기록이 Lock 안
시간을 조금 늘릴 수 있다. 원시 단계 시간·TX 플래그는 아래 증거에 보존했다.

같은 JVM의 서버·클라이언트·기동 전체 CPU는30.703 CPU초, 관측 RSS 최대487.7MiB,
연산 종료 시 heap 최대180.6MiB다. 서버 단독 peak나 EXR 일반 메모리 상한이 아니다.
장비는 Windows/Ryzen5 9600X 6코어12스레드/메모리61.6GiB다. OS 파일 캐시와 다른 호스트 프로세스는 통제하지 않았다.

Heartbeat는 정상 경로의 업로드 사이에 순차 호출했다. EXR 그룹 N9 중앙11.19ms[7.82–15.86]로,
동시 업로드 중 지연을 측정한 것은 아니다. 점유 Worker claim204와 대기 Job 취소→CANCELLED도 확인했다.
취소는1건28.07ms이며 claim 계산 시간·취소 경합·부하 중 지연은 미측정이다.

## 검증·보존·다음 판단

- 새 HTTP 안전2건을 포함한 Python 안전/집계10건 PASS.
- 기존 OutputValidator3건·ResultCandidateService10건·SubmissionRecovery13건, Java26건 PASS.
- 서버 test probe 컴파일·Worker classes 준비 성공. 앞선 timeout2건은 불필요하게 반복하지 않았다.
- 직접 JVM 정상 종료, 새 DB 컨테이너 제거, 자기 DB/HTTP 두 포트 해제 확인. 기존 자원 미변경.
- 입력·실행 도구 hash·411행 원시값은 [후속 증거](result-transfer-134-http-evidence.json)에 보존했다.
- 새 약225MiB는 worktree의 `data/issue134/768d16cde3574e3eba82b9352a631018`에 검토용으로 남겼다.
  기존 자기 약274MiB와 구별하며 자동 처분하지 않았다. 비밀값·개인 경로·원문 로그는 커밋하지 않았다.

이번 로컬 크기·낮은 동시성에서는 PUT이5초보다 짧았다. 큰 결과/느린 네트워크에서도 안전하다고 일반화하지 않는다.
stage/force·ZIP 비용은 후보지만 전체 서비스 병목으로 확정하지 않는다. Lock 안 I/O는 실제 경로에서 확인했으나
다른 API에 주는 피해는 미측정이다. 다음 후보는 **Lock 대기/유지와 업로드 중 Heartbeat의 제한된 계측**이다.
근거 없이 검증을 Lock 밖으로 옮기거나 timeout·보안·업로드/처분 정책을 바꾸지 않았다. 운영 개선 코드는 없다.

64/128/512MiB·다양한 EXR 구조·실제 렌더 산출물·WAN/속도 제한·timeout 복구·디스크 full·Lease 만료 경합·
지속 부하·서버/클라이언트 자원 분리는 NOT TESTED다. #134 OPEN과 PR Draft를 유지한다.

재실행은 새 소유 자원·예산 확인 뒤에만 한다. 원래 소유 입력 run의 표식·커밋 hash가 없으면 중단한다.

```powershell
./gradlew.bat --offline --no-daemon --max-workers=1 -I scripts/result_transfer_classpath.init.gradle :server:compileTestJava :worker:classes :server:issue134Classpath
python -m unittest discover -s scripts -p 'test_measure_result*.py'
python scripts/measure_result_http.py --run-id <새32자리hex> --source-run 0608926cd2f249caba9976841f7bc29b --classpath-file data/issue134/classpath.txt
```
