# 공유 디렉터리 결과 전달 최소 PoC (#141)

## 목적·범위·구현 경계

기준 main `0dac3267be37f2bc1f4e4ec1bb37cefa8314dcf6`, [검토 설계](../shared-result-storage-poc-design.md)의
**신뢰된 Worker(T)·같은 PC 격리 디렉터리** 기능 PoC다. 운영 코드·API·설정·스키마·기존 HTTP 전송은 변경하지 않았다.
NFS/SMB/원격 스토리지·보안 동등성·운영 적용·성능 개선을 입증한 실험이 아니다.

- `server/src/test/.../diagnostics/SharedResultAdapter`가 기존 `ResultCandidateService.check`로 인증·정상/후보 상태를 확인한다.
- 서버가 Attempt별 상대 part/ready key를 발급하고, 그 프로세스에서 발급된 key만 받아들인다. 절대 경로/URL은 받지 않는다.
- Worker 역할의 probe가 기존 `WorkerApiClient`와 `ResultJournal.prepare/ready/verify`를 reflection으로 실제 호출한다.
  로컬 결과와 PENDING 저널을 만든 뒤 공유 part에64KiB 버퍼로 복사하고 force→close→ready rename한다.
- 메타 통지 HTTP만 사용한다. TEST 전용 controller는 최대4KiB JSON을 읽고 큰 본문은 거부한다.
  TEST filter는 원래 output PUT 경로의 호출을 차단하며 시도 횟수를 남긴다. 운영 업로드 정책의 변경이 아니다.
- finalize는 하나의 outer `TransactionTemplate` 안에서 기존 check→파일 검증→`OutputStorage.install`→기존 complete/adopt를 호출한다.
  check의 Job Lock은 REQUIRED 참여 트랜잭션이 끝날 때까지 유지한다. copy 동안에는 이 트랜잭션을 열지 않는다.
  원래 입력/secret/round·취소·기존 결과·currentAttempt/Worker/Lease 검사와 마지막 Lease 재검사는 기존 서비스가 담당한다.
- `SharedResultSmoke`의 특수 flag와 test context에서만 메타 controller를 등록한다. TEST 소스는 운영 JAR에 포함되지 않는다.
  WorkerApplication·자동 복구 루프·슬롯 제어·실제 Blender 실행은 하지 않았다.

새 일반 스토리지 프레임워크·업로드 세션 DB·새 저널 구현은 없다. 정상 설치 뒤 DB 확정 실패 시 파일을 보상 삭제하지 않는다.
adapter의 발급 key 목록은 메모리뿐이므로 **서버 재시작 후 ready 자동 복구는 미지원**이다. local 원본은 남는다.

## 실행 전 안전 계획과 실제 자원

run `510693f69321493f8684c1e7580fc755`, 2026-11-26 08:21:27 UTC에 한 번 실행했다.
E약432GiB/C22.6GiB/free RAM35.9GiB와 Docker29.1.2/로컬 PostgreSQL17 이미지를 사전 확인했다.
새 run 라벨+반환 ID+단일 tmpfs mount를 확인한 전용 컨테이너와 새 loopback DB/HTTP 포트만 사용했다.
기존 컨테이너·볼륨·DB·#132 작업 공간이나 원본은 시작/종료/수정/삭제하지 않았다.

상한900초/추가 생성4GiB, DB512MiB/0.5CPU/tmpfs128MiB, JVM Xmx512MiB/ActiveProcessorCount2,
관측 RSS1.5GiB 초과 중단이다. ActiveProcessorCount는 OS CPU 하드 제한이 아니며50ms RSS 관측도 순간 최대를
보장하는 하드 제한이 아니다. JVM/호스트 CPU 사용시간과 시계열은 미측정이다. CPU 제한·병렬도 설정을 실사용량으로 쓰지 않는다.
입력 복제·로컬 저널 결과·공유 part/final 및 DB를 포함해268,569,992B를 보수적으로 예약했다.
새 디렉터리의 원본/진단/unknown 파일은 자동 정리하지 않고 보존했다. 회수는 자기 컨테이너·직접 자식에만 적용했다.

입력은 #134에서 본인이 생성한 `medium.exr` 하나다. 명시적 입력 경로와 기존 run 표식/크기/커밋된 SHA를 확인한 뒤
새 root로 복제했다. 다른 ignored 자료는 읽지 않았다. Blender5.2.3 이미지 저장/재읽기 EXR이며 Cycles 렌더 산출물은 아니다.

- 크기:16,794,033B(16.016MiB),1024×1024, 단일 part·비압축 scanline RGBA32.
- SHA-256:`478dacf717ab199f08d882b50e298baae5f7f86686b60a2feba2951a3a126f85`.
- 입력 fixture→로컬 저널 파일의 복제는 데이터 준비 비용이다. 로컬 저널 파일→shared part의 실제 바이트 복사를 따로 계수했다.

## 실제 smoke의 상태·프로토콜

Project/Job/Task와 과거 EXPIRED Attempt는 전용 DB의 fixture다. 한 Task·한 프레임이며 과거/새 Attempt가 둘이다.
Project 업로드·metadata 분석·Job 생성 API, 실제 Worker 사망/시간 경과 Lease 만료를 재현한 것은 아니다.

새 Worker 등록·Heartbeat·claim·start는 원래 WorkerApiClient와 실제 Spring HTTP로 실행했다.
이전 fixture Attempt는 started/실제 중단 필드·복구 자격을 갖춘 EXPIRED 이력이다. 새 claim의 Attempt가 current다.
probe는 실제 ResultJournal로 로컬 EXR와 PENDING 저널을 쓰고 실제 stopped API를 호출했다.
이는 테스트 역할에서 실행할 Blender 자식이 없다는 조건이며 실제 Blender 종료 관측 실험은 아니다.

| 순서 | 실제 관측 | 판정 |
| --- | --- | --- |
| prepare | NORMAL 및 서버 계산 part/ready key | PASS |
| part 복사→force/close→ready |16,794,033B를 버퍼로 읽고 쓰고 SHA 확인 | PASS |
| 잘못된 상대 경로 | HTTP400, 최종 설치/DB 확정 없음 | PASS |
| 잘못된 크기·SHA·형식·secret | 각각 HTTP409, RenderOutput0건 확인 | PASS |
| 정상 finalize | 기존 complete로 Task COMPLETED·RenderOutput1건, current Attempt 소유 | PASS |
| 같은 finalize 재통지 | ACCEPTED, ready가 final로 이동한 뒤에도 멱등 | PASS |
| 과거 Attempt의 늦은 prepare | ALREADY_COMPLETED, 새 결과 덮기 없음·과거 EXPIRED 유지 | PASS |
| 개별/ZIP 다운로드 | 입력·shared 최종·두 다운로드의 SHA 일치 | PASS |
| 응답 전후 로컬 보존 | 원본과 실제 submission.json/PENDING verify 유지 | PASS |

HTTP 메타9요청의 본문은 총2,812B, 최대332B였다. large output PUT 시도는0이다.
이는 bounded controller·차단 filter·실제 호출 경로의 관측이며 TCP packet 캡처나 전체 NIC byte 측정이 아니다.
다운로드의 서버→클라이언트 EXR 바이트는 전송됐다. 이를 Worker→서버 EXR 업로드와 혼동하지 않는다.

## 단계 시간과 비용 해석

실행 준비~회수10.437초, 새 파일50,417,303B(48.08MiB), 관측 JVM RSS 최대462.1MiB, exit0이었다.
전용 컨테이너 제거와 DB/HTTP 두 포트 해제를 확인했다. root의 파일 수치는 DB tmpfs 실사용/OS 물리 쓰기량이 아니다.

| 단계 | 단일 관측(ms) |
| --- | ---: |
| local→part 실제 복사, force/close 포함 |318.339|
| 위 단계 안의 force |308.509|
| part→ready rename |0.429|
| 서버 크기·형식·SHA 검증 |21.363|
| ready→기존 최종 경로 install |0.504|
| 기존 complete 호출 |29.348|
| finalize outer TX와 커밋 포함 |68.796|
| 중복 finalize TX/기존 결과 확인 |19.294|

서버 verify/publish/complete는 모두 outer TX 활성 상태였다. Lock 유지·대기 시간을 따로 잰 것은 아니다.
서버는 shared 파일을 형식 검사·SHA로 읽고 complete에서도 재검증한다. HTTP 본문이 없어도 이 I/O는 남는다.
318ms와 #134의407ms를 비교해 성능 개선이라 주장하지 않는다. 다른 probe/시점/캐시, N1이며 동일 조건 A/B가 아니다.
copy 바이트는 파일 API에서 읽고 쓴 논리 데이터이며 장치 media/네트워크 wire byte를 뜻하지 않는다.
rename은 그 앞의 전체 복사와 별개다. 같은 PC/파일시스템의 동작을 원격 NFS/SMB나 전원 장애 내구성으로 일반화하지 않는다.

## 단위·회귀·미검증

- SharedResultAdapterTest9건:8 PASS/1 SKIP. 정상 outer TX·기존 adopt 분기·크기/SHA/형식·발급 key·기존 다른 최종
  바이트 무교체·최종 disposition·확정 실패 대역의 private 파일 보존을 임시 PNG로 검증했다.
- symlink 생성은 Windows 권한 때문에1건 SKIP이다. 실제 junction/reparse/hardlink/TOCTOU 차단을 입증하지 않았다.
- 기존 OutputValidator3·ResultCandidateService10·SubmissionRecovery13,26건 PASS.
- Python 하네스 안전2건 PASS, 서버/Worker 컴파일·Python 구문·diff 검사 통과.
- 실제 candidate UPLOAD/adopt는 NOT TESTED, 단위는 서비스 대역으로 호출 분기만 확인했다.
- 실제 Lease 만료/재할당, 열린 핸들·동시 cancel/delete·중단/슬롯 반환 경합, 서버/Worker 재시작·통지 유실 복구,
  shared 공간 부족·권한 분리, NFS/SMB,256/512MiB·부하 A/B는 NOT TESTED다. 이 단계에서 확대하지 않았다.

Trusted T에서는 같은 OS 신원이 파일을 수정할 수 있고 stat/hash 뒤 교체·열린 쓰기 핸들·ACL 불변성이 해결되지 않았다.
기존 stopped는 Blender 종료일 뿐 공유 copy 핸들의 종료가 아니다. 이 probe는 Worker 슬롯 생명주기에 copy를 통합하지 않는다.
운영 보안·자동 복구 readiness는 BLOCKED/미지원이며 별도 승인된 후속 검증이 필요하다.
정상 완료 후에도 local PENDING을 남긴 것은 **테스트 보존 선택**이다. 제품의 인증된 최종 응답 뒤 정리 계약을 바꾸지 않았다.
ready는 오류 뒤 보존됐다가 정상 publish에서 같은 바이트를 설치했다. 확정 실패 뒤 private 파일 보존은 단위 대역이며
실제 DB 실패를 주입하지 않았다. #133 UNKNOWN 처분 정책은 추가하지 않았다.

## 자료와 후속 판단

[허용 정보 증거](shared-result-141-evidence.json)에 실행 도구 SHA·원시 HTTP/phase 값·회수 결과를 보존했다.
실행 당시 도구 hash는 첫 도구 커밋 `5d2ba56`과 일치한다. 후속으로 클래스패스/Java argfile의 UTF-8을 명시해
Windows 기본 문자셋 의존성을 줄였다. 이 두 줄의 변경은 Python 단위·구문만 확인했고 실제 smoke는 반복하지 않았다.
새 root는 이 worktree의 `data/issue141/510693f69321493f8684c1e7580fc755`다.
실제 저널에는 복구 비밀값이 있으므로 journal 원문·argfile·private log·바이너리는 커밋하지 않는다.

후속 우선순위는 candidate 실제 분기와 cancel/delete/복사 종료·서버 재시작의 정합성 검증이다.
최종 영역의 OS 권한/열린 핸들 보호가 입증되기 전에는 보안 동등성이나 원격 성능 비교로 확대하지 않는다.
제품 구현이나 큰 실험은 별도 결정이며 #141은 OPEN, 결과 PR은 Draft로 둔다.

재실행은 승인된 새 run/예산에서만 가능하다. 입력 원본은 명시적으로 승인된 자기 #134 산출물이어야 한다.

```powershell
./gradlew.bat --offline --no-daemon --max-workers=1 -I scripts/shared_result_classpath.init.gradle :server:compileTestJava :worker:classes :server:issue141Classpath
python -m unittest discover -s scripts -p test_verify_shared_result_smoke.py
python scripts/verify_shared_result_smoke.py --run-id <새32자리hex> --source-input <승인된_medium.exr_경로> --classpath-file data/issue141/classpath.txt
```
