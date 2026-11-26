# TEST 공유 결과 전달의 복구·경합 검증 (#143)

## 범위와 결론

2026-11-26, #142의 TEST `SharedResultAdapter`를 변경하지 않고 기존 #93 복구 프로토콜에 연결했다. 전용 PostgreSQL과 실제 Spring HTTP에서 만료된 결과의 `UPLOAD → adopt`를 확인했다. 운영 소스, DB 스키마, Lease와 파일 처분 정책은 변경하지 않았다. 운영 적용 또는 #143 전체 완료를 뜻하지 않는다.

기준 커밋은 `6065a43455b7c6325f22b203893ef6f9c7425b9b`다. [설계](../shared-result-storage-poc-design.md)의 같은 PC, 신뢰 가능한 Worker(T) 가정을 유지한다. [이전 정상 smoke](shared-result-141.md)와 별개의 새 run이다. 원격 파일시스템, 악의적인 Worker, 실제 Blender/Worker 프로세스 장애는 검증하지 않았다.

원시 수치는 [허용 필드 증거](shared-result-143-evidence.json)에 보존한다. 실제 DB 행·비밀값·저널 원문·개인 경로는 첨부하지 않는다.

## 구현과 실제 실행의 구분

- `SharedResultRecoveryProbe`: SQL fixture로 Project/Job/Task와 과거 EXPIRED Attempt를 준비한다. 신규 Worker 등록, Heartbeat, claim/start, stopped, 취소 확인과 결과 API는 기존 `WorkerApiClient` 및 실제 HTTP를 사용한다. SQL fixture는 실제 렌더/Lease 만료를 기다린 결과가 아니다.
- 기존 `ResultJournal`로 임시 로컬 PENDING 기록을 만들고 재읽기·파일 검증한다. 새 저널을 구현하지 않았다. 최종 판정 후에도 테스트 원본과 저널을 보존한다. 이는 새 처분 정책이 아니다.
- 기존 TEST 메타데이터 Controller와 실제 OutputService/ResultCandidateService를 사용한다. 큰 파일 HTTP PUT은 차단하고, 공유 디렉터리로 실제 바이트를 복사한다.
- `SharedFileThreatTest`는 작은 PNG와 완료 서비스 mock을 사용한다. DB 확정이 가능한지 검증하는 테스트가 아니다.

## 검증 결과

| 항목 | 실제 관측 | 판정·한계 |
|---|---|---|
| 만료 후보 채택 | stopped 이전 prepare409, 실제 stopped 이후 UPLOAD, EXR 16,794,033바이트 복사 후 adopt·중복 ACCEPTED | PASS. 새 currentAttemptId=2를 유지하고 RenderOutput은 oldAttempt1 소유, 출력1개. old EXPIRED·기존 Lease 불변. 새 Attempt 중단 확인도 실제 API 호출; Blender 중단은 아님 |
| 부분 복사 재시도 | 16바이트 이후 InputStream 예외, part 보존·finish409·출력0, 새 prepare/copy 이후 성공 | PASS 대역. 실제 프로세스 강제 종료 아님 |
| 통지 응답 기록 실패 | 실제 HTTP200 수신 후 로컬 ACK 기록만 생략, PENDING 보존, 중복 finish 성공·추가 복사 없음 | PASS_DOUBLE_ONLY. TCP 응답 유실 NOT TESTED |
| 새 성공 결과 우선 | 서로 다른 PNG로 신규 Attempt 완료 후, 이전 결과 prepare는 ALREADY_COMPLETED | PASS. 신규 소유권·SHA 보존 |
| 메모리 준비 키 유실 | Spring context 종료/재생성, 이전 키400·출력0, 새 ResultJournal 인스턴스에서 디스크 기록 재구성 후 reprepare/recopy/adopt | PASS_CONTEXT_ONLY. 같은 JVM이며 프로세스 재시작 아님. 이전 ready는 UNKNOWN으로 보존 |
| 복사 중 취소·삭제 | 열린 writer를 latch로 멈춤, cancel202·중단 확인 전 DELETE409, finish CANCELLED, writer 종료 후 실제 취소 ACK·DELETE204 | PASS_LATCH. 운영 Worker의 복사 중단·슬롯 연결을 구현/입증한 것은 아님 |
| 검증/설치 중 경합 | 외부 TX의 install latch에서 Job Lock 유지, 실제 DB blocker110/waiter111의 transactionid Lock 관측 | PASS_WITH_BLOCKER_OBSERVATION. gate 하한1136.951ms, 관측 대기 하한108.114ms. 전체 Lock 시간 아님 |
| 이미 열린 writer의 검증 전 변경 | SHA/형식 검증 거부, 최종 파일 없음 | 단위 PASS |
| 검증 후 ready 교체 | mock 완료 경로에서 최종 SHA가 달라짐 | T 밖 불변성 FAIL 재현. 실제 DB 허용 증거 아님 |
| hardlink alias | mock 완료 후 별도 alias 쓰기가 최종 바이트를 변경 | T 밖 불변성 FAIL 재현. 실제 DB 허용 증거 아님 |
| symlink/reparse | 기존 adapter 회귀의 symlink 생성이 Windows 권한으로 SKIP | 실제 심볼릭 링크 차단은 이 환경에서 미검증 |

EXR SHA256은 `478dacf717ab199f08d882b50e298baae5f7f86686b60a2feba2951a3a126f85`다. #134에서 자기 소유로 생성한 유효 EXR 한 개만 표식·크기·SHA 확인 후 새 루트로 복제했다. 이번에 새 Blender 렌더는 하지 않았다. 나머지는 작은 유효 PNG다.

확정된 여섯 출력은 각각 DB 소유권/개수/currentAttemptId와 예상 SHA를 확인했다. 마지막에 기존 확정 파일을 다시 해시 비교했다. 오확정0, 다른 확정 바이트 변경0, 공유 루트 밖의 **전용 sentinel** 손상0, 큰 PUT 시도0이다. 이는 모든 시스템 파일의 전수 검사나 악의적인 경로 공격 안전성 증명이 아니다.

Lock 경합의 HTTP 총 시간은 Heartbeat1161.771ms, cancel1153.321ms, busy claim12.788ms였다. TEST latch로 지연시킨 1회 결과다. 자연 부하 지연/정상 성능/Lock 총 유지 시간으로 일반화하지 않는다. DB wait 표본은 다른 요청 중 하나가 실제 차단됐음을 보여 주며 각 HTTP 요청과 DB PID를 모두 일대일 연결한 것은 아니다.

## 안전 범위와 실행 비용

새 run `d1cfc1533ddd4fd98835948b6e78cf58`의 전용 loopback 포트, UUID DB/container, 임시 저장 루트만 사용했다. PostgreSQL17은 CPU0.5·메모리512MiB·tmpfs128MiB, JVM은 Xmx512MiB·ActiveProcessorCount2로 실행했다. 후자는 OS CPU quota가 아니다. RSS는 50ms 관측이며 순간 피크/물리 메모리 상한 보장이 아니다. 기존 컨테이너·볼륨·DB와 연구 원본은 사용/변경하지 않았다.

실제 run은14.046초, 서버·클라이언트가 함께 있는 JVM CPU17.125초, 표본 RSS 최고561,172,480바이트였다. 잔여 파일50,435,474바이트다. N=1 기능 검증이므로 처리량/성능 개선을 주장하지 않는다. 초기 실패까지 누적14.749초로 900초 이내다. 첫 run의 파일과 DB 예약분151,011,793바이트를 다음 run 예산에서 차감했다. 다음 run 보수적 논리 생성 상한268,569,992바이트와 합쳐 약400.1MiB로4GiB보다 작다. 이는 물리 SSD 쓰기량/CoW/tmpfs 실사용 계측이 아니다.

전용 JVM은 정상 종료됐고 전용 컨테이너는 ID·run·issue·disposable·단일 tmpfs 검사 후 회수됐다. 임시 파일/저널/로그는 `data/issue143/<run>`에 보존하며 자동 정리 기능을 추가하지 않았다. 이후 정리가 필요하면 해당 자기 생성 루트만 별도 확인한다. 공개 evidence는 비밀값 없는 최소 필드만 포함한다.

### 첫 실행의 하네스 오류

run `e24ad06231cf44d7b02af7a7085ad7ca`는 컨테이너 생성 라벨141과 검사143 불일치로0.703초 만에 **JVM 시작 전** 중단됐다. 안전 검사가 자동 정리도 거부했으며 원본 오류와 정리 오류를 함께 보존했다. 제품 정합성 실패가 아니다. 생성 ID·이름·run·생성 시각·disposable·tmpfs를 별도로 대조한 해당 컨테이너 한 개만 수동 회수했다. 최초 evidence의 `containerRemoved:false`는 수정하지 않았다.

생성과 검사가 공통 `ISSUE`/라벨 함수로 일치하도록 수정하고 Python 회귀를 추가했다. 수정 후 딱 한 번 재실행했으며 이전 비용도 합산했다. 이전 실패 당시 runner 사본과 비공개 로그는 해당 전용 run 아래에 보존한다.

## 테스트와 재실행

새 위협 단위3개 PASS. 기존 adapter/validator/candidate/SubmissionRecovery 회귀35개 중34 PASS·1 SKIP. 합계 Java38개 중37 PASS·1 SKIP·실패0, Python 안전3개 PASS다. `compileTestJava`, `worker:classes` 성공. 기존 #141/#134의 실제 하네스는 재실행하지 않았다.

```powershell
./gradlew.bat -I scripts/shared_recovery_classpath.init.gradle :server:issue143Classpath
python scripts/test_verify_shared_result_recovery.py
./gradlew.bat :server:test --tests '*SharedFileThreatTest'
./gradlew.bat :server:test --tests '*SharedResultAdapterTest' --tests '*OutputValidatorTest' --tests '*ResultCandidateServiceTest' :worker:test --tests '*SubmissionRecoveryTest'
# 실제 실행은 자원·소유권 확인 및 승인 후 새 run ID와 승인된 소유 입력 경로로만 수행한다.
python scripts/verify_shared_result_recovery.py --run-id <새32자리ID> --source-input <승인된자기EXR> --classpath-file data/issue143/classpath.txt
```

남은 미검증은 실제 TCP 손실, OS 프로세스 crash, Worker/Blender 중단과 공유 복사의 통합, 원격 FS 내구성, 악의적 열린 handle/alias로부터의 불변성 보장, 자연 부하 Lock 시간, 대량 동시성이다. T 밖 위협을 해결하려면 별도 권한/서버 소유 게시 경계 설계가 필요하며 이번에 정책이나 보안 기능을 추가하지 않았다.
