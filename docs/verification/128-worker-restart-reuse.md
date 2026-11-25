# Worker 재시작 후 기존 렌더 결과 재사용 검증 (#128)

## 결론

실제 Blender가 만든 기존 파일을 Worker 재시작 후 **재렌더 없이 자동 제출·채택한 사례를 확인했다(PASS)**. 2026-11-24 KST에 실제 서버, PostgreSQL, Windows Java Worker 2개, Blender 5.2.3 LTS로 한 번 실행했다. PR #130의 [Lease 만료 후 재렌더 검증](128-blender-recovery.md)과 다른 경로다.

이번에는 원래 Attempt 1이 EXPIRED인 상태로 남았고, 재시작 Worker가 그 Attempt의 파일을 후보 API로 제출했다. Task는 COMPLETED가 됐으며 RenderOutput의 attempt_id는 1, adopted_at은 실제 채택 시각이다. 새 Attempt나 새 렌더 시작 요청은 없었다. 기본 PULL, Lease 60초, Heartbeat 10초, claim 2초 및 재시도 정책은 바꾸지 않았다. 서버·Worker 운영 코드도 수정하지 않았다.

[공개 검증 근거 JSON](evidence/128-worker-restart-reuse.json)은 실행 중 저장한 SQL 조회 결과, 요청 경로·상태, 시각 및 해시의 허용 필드만 포함한다. 원본 저널의 복구 비밀값, 인증 토큰, 환경과 개인 절대 경로는 공개하지 않는다.

## 먼저 확인한 현재 계약

- `WorkerApplication`은 기동마다 등록한다. 같은 이름·작업 경로라도 서버 Worker ID를 승계하지 않는다. 이번에는 **1 → 3**이었다. 저널에는 원래 Worker ID와 복구 자격이 남는다.
- `SubmissionRecovery.recover()`는 새 claim 전에 로컬 저널을 검사한다. RENDERING 기록은 이전 PID·시작 시각으로 종료를 확인하고, `ResultJournal.recoverReady()`가 성공 `execution.json`과 파일을 읽어 PENDING 제출 기록을 복원한다.
- 이전 Blender가 살아 있는 상태에서 재시작하면 `ensureStopped()`가 먼저 종료를 시도한다. 따라서 이번에는 Blender의 자연 종료와 완성 파일·성공 진단을 확인한 뒤 재시작했다. 중간 렌더를 이어서 실행한 실험이 아니다.
- 복구 중 첫 Heartbeat는 슬롯 0을 보고한다. 복구 완료 뒤 슬롯 1을 보고하고 새 claim으로 진행한다.
- 유효 Lease이면 NORMAL 심사 후 저널의 원래 Worker ID로 일반 제출할 수 있다. 이번 실측은 자연 만료 뒤의 **stopped → check(UPLOAD) → candidate/output → adopt(ACCEPTED)** 경로를 선택했다.
- 후보 채택은 Lease나 이전 실행 권한을 복원하지 않는다. 재할당된 Attempt가 있다면 결과 생성 Attempt와 current_attempt_id가 달라도 되는 기존 계약을 유지한다. 이번에는 재할당 전에 채택돼 Attempt가 하나뿐이었다.

책임과 불변식은 [상태 모델](../state-model.md#결과-제출-복구와-이전-결과-채택-93), [아키텍처](../architecture.md), [ERD](../erd.md)를 따른다. 이 보고서는 정책을 추가하지 않는다.

## 실제 입력·환경·예산

기준 main은 `aef6bc04da1b00416eef84a7aab55aa99bebd557`이다. 기존 #128 fixture의 Slow PNG 한 프레임만 Job으로 만들었다. 128×128, CPU 1 thread, Cycles 1,000,000 samples와 time limit 8초, adaptive sampling 비활성화 조건이다. time limit은 준비·파일 저장을 포함한 프로세스 전체 시간 제한이 아니다. 외부 에셋 없는 합성 입력이며 대형 씬을 대표하지 않는다.

- Windows / Temurin 21.0.11 / PostgreSQL 18.6 / Blender 5.2.3 LTS.
- 서버·Worker를 각각 논리 CPU 1개에 affinity로 제한했다. DB는 CPU 1개다. OS·Docker VM·Python 관측기를 포함한 물리 CPU 전체 격리는 아니다.
- native 전용 Windows Job Object의 commit 상한은 3GiB, working set 합계 2.5GiB는 감시 중단 기준이다. 각 Java는 Xmx384m이다. DB는 512MiB와 tmpfs 384MiB, 로그 10MiB 제한이다.
- 실행 파일 영역은 384MiB에서 감시 중단하는 soft guard다. 물리 디스크 quota는 아니다.
- 실제 실행 상한 180초, 소유 자원 정리는 별도 공통 20초다. **장애 주입용 Worker Java 종료 1회, 재시작 1회**이며 마지막 자원 정리의 Job Object 종료는 별도다.
- DB 컨테이너는 `rendergrid-issue-128-restart-postgres`, 프로젝트 라벨은 `rendergrid-issue-128-restart`, localhost 포트는 15129다. 기존 #128 DB와 다른 컨테이너·스키마·실행 경로를 사용했다. DB ID와 라벨·바인딩·제한은 실행 시 검사했다.

생성 입력 SHA-256과 실행 도구 해시는 공개 JSON에 있다. 실행 후 도구 해시가 사전 기록과 일치하는지도 확인했다. `toolSha256`은 실행한 Windows 작업 파일의 바이트 기준이다. Git의 LF 정규화 때문에 원격 소스 바이트와 다를 수 있어 리뷰용 Git blob의 SHA-256도 `reviewBlobSha256`로 구분했다.

## 실제 타임라인

아래 시각은 모두 **2026-11-24 KST**다. 경과 시간은 하네스 monotonic clock이고 절대 시각은 이벤트의 UTC를 KST로 변환했다. 서로 다른 시계의 차이를 같은 정밀도의 값으로 해석하지 않는다.

| 사건 | 시각 | 실행 경과 |
|---|---|---:|
| 원래 Worker-a 기동 | 23:48:01.509 | 24.141초 |
| Job 제출 | 23:48:04.061 | 26.688초 |
| 렌더 호출 구간·CPU 진행 확인 | 23:48:09.746 | 32.375초 |
| Worker Java 종료 요청 | 23:48:09.845 | 32.469초 |
| 원래 Java PID 33204 종료 확인 | **23:48:10.585** | **33.203초** |
| Blender 자연 종료 및 기존 파일 준비 확인 | 23:48:19.580 | 42.203초 |
| 원래 Lease 만료(DB 값) | 23:49:05.796 | 별도 DB 시각 |
| 서버 EXPIRED 처리 관측 | 23:49:08.191 | 90.813초 |
| 같은 이름·경로의 새 Java PID 34632 기동 | **23:49:08.204** | **90.828초** |
| 서버 기존 결과 채택(DB 값) | **23:49:09.971** | 별도 DB 시각 |
| Job 완료 관측 | 23:49:10.045 | 92.672초 |

재시작부터 Job 완료 관측까지 **1.844초**, Worker 종료부터 완료 관측까지 **59.469초**였다. Lease 만료부터 채택까지는 DB 시각 기준 **4.174초**다. 대체 배정이 가능해지는 retry_available_at은 23:49:18.771이었고 채택은 그보다 **8.801초 먼저**였다. 다른 Worker는 계속 Heartbeat·claim을 보냈지만 대체 Attempt를 받기 전에 복구됐다. 이를 동시 재할당 경합을 이겼다는 근거로 확대하지 않는다.

최종 summary의 **93.359초**는 본 실행과 마지막 상태 수집·관측 종료까지의 값이며 자원 정리 전체 완료 시각은 별도로 기록하지 않았다. 재개 후 이전 실행 세션을 조회할 수 없어 프로세스 최종 exit code도 별도 확보하지 못했다. 완료된 summary·프로토콜·파일·정리 판정을 근거로 삼는다. 반복 실험이나 성능 SLA 검증이 아니다.

## 재사용과 안전성 판정

| 항목 | 판정 | 근거 |
|---|---|---|
| 실제 렌더 중 장애 주입 | PASS | render_begin 뒤 CPU·wall 각각 1.125초 증가, render_end 부재와 원래 PID 소유권 확인 후 Java만 종료 |
| 원래 결과 보존 | PASS | Blender 종료 뒤 성공 진단·원본 PNG·RENDERING 저널을 복사해 보존. 이때 DB는 RUNNING, Lease 유효 |
| 자동 기동 복구 | PASS | 새 Worker ID 3 등록 후 실제 Worker가 stopped 204 → check UPLOAD → output 201 → adopt ACCEPTED 요청 |
| 하네스의 제출 대행 차단 | PASS | 하네스 API에서 candidate 경로를 명시 거부. 실제 실행의 차단 시도 0, Worker 프록시만 해당 요청 전달 |
| DB 상태 | PASS | 원래 Attempt 1 EXPIRED 유지, Task COMPLETED, current_attempt_id 1, retry_count 1, adopted_at·sha256 존재 |
| 결과 바이트 보존 | PASS | 기존 PNG·서버 확정 파일·개별 다운로드·ZIP 내부가 모두 11,068바이트이고 SHA-256 일치 |
| 새 렌더 부재 | PASS(이번 실행 범위) | Attempt 총 1개, 재시작 뒤 /start 0, 새 작업 수신·준비 로그 0, 12개 이미지 표본에서 Blender 없음 |
| 저널 정리 | PASS | 인증된 채택 뒤 원래 복구 디렉터리 삭제. 독립 검토에서도 원본 보존 사본과 삭제된 작업 경로를 구분 |
| native·관측기 정리 | PASS | OWNED JOB TERMINATED, cleanupErrors 없음, proxy CLOSED·정리 오류 없음. 재개 시 해당 경로 Java/Blender/Python 잔존 없음 |
| 재개 후 DB 재조회·덤프 | BLOCKED | 재개 시 Docker daemon 미실행. 중단 전에 DB 덤프를 확보하지 못함 |
| 유효 Lease 내 NORMAL 제출 | NOT TESTED(실측) | 코드 조사와 기존 테스트만 확인. 실제 재시작은 만료 뒤 한 번 수행 |
| 대체 Attempt 확정 후 채택 경합 | NOT TESTED | 이번에는 재시도 대기 중 채택됐고 새 Attempt가 없었음 |
| 추가 중복·지연 제출 및 다른 장애 | NOT TESTED | 이번 실행에서 반복 주입하지 않음. 이전 #128 결과와 혼동하지 않음 |

해시 일치만으로 재사용을 판정하지 않았다. 같은 입력 재렌더도 같은 해시일 수 있으므로 DB·실제 요청·준비 로그·프로세스 관측을 함께 사용했다. 200ms 이미지 표본만으로 모든 짧은 프로세스의 부재를 증명하지는 않는다. 이미지 표본 원자료는 메모리에만 있었고 summary에는 집계만 남아 사후 재계산할 수 없다. 실제 HTTP 프록시는 Worker의 요청을 그대로 전달하며 인증·본문은 저장하지 않는다. 전체 요청을 미래에 재생하는 도구는 아니다.

재시작 Worker는 기존 RENDERING 기록을 성공 진단으로 복원했다. 미리 PENDING 기록을 만들어 넣거나 Worker ID·저널 phase를 바꾸지 않았다. `candidate/stopped`를 하네스가 대신 호출했던 이전 #128 실행과 구분된다.

## 비용·테스트·보존 한계

관측 native 최대 commit은 **1,025,875,968 bytes**, 최대 working set 합계는 **780,529,664 bytes**였다. 실행 경로 저장량 관측 최대는 **726,760 bytes**다. DB·OS·Python 관측기의 메모리는 포함하지 않으며 1초 저장량 표본 사이의 순간 사용량 전체를 보장하지 않는다. 누적 CPU·코어 시간은 측정하지 않았다. 다운로드 ZIP은 11,060바이트다. 새 준비 빌드는 10초, 기존 Java 복구 테스트 실행은 Gradle 전체 7초였다.

다음 관련 검증을 수행했다. 실제 E2E와 단위 테스트를 합쳐 반복 횟수로 세지 않는다.

- 기존 `SubmissionRecoveryTest`: **13개**, 실패·오류·skip 0. 실제 Blender 대신 테스트 HTTP 서버를 사용하는 기존 Worker 테스트다.
- 기존 하네스 회귀: **6개 통과**.
- 새 하네스 회귀: **6개 통과**, 8.644초. 후보 대행 차단, 예산, 기존 프로젝트 라벨 보존, 프록시 비밀값 미기록, 불완전 본문·헤더의 timeout과 소켓 종료를 검사했다. 최초 sandbox localhost 접근 거부 후 승인된 로컬 테스트 권한에서 통과했다.
- Python 구문·행 끝 공백 검사 및 도구 해시 대조 통과. 운영 코드 변경이 없으므로 서버·웹 전체 회귀를 다시 실행하지 않았다.

실제 실행은 중단 전에 끝났지만 작업자 사용 한도로 후처리가 끊겼다. 재개 시 실행을 반복하지 않고 기존 원본을 검토했다. 현재 Docker named pipe가 없어 DB 재조회·덤프와 컨테이너 상태 재검사는 불가했다. **실행 중 저장한 SQL 조회 결과는 있으나 독립 재조회나 복원 가능한 DB 덤프가 있다는 뜻은 아니다.** tmpfs DB 데이터의 잔존 여부도 확인하지 못했다. Docker를 자동 기동하거나 다른 프로젝트 자원을 변경하지 않았다. 전용 컨테이너·이미지는 삭제하지 않았다.

Git 제외 `data/issue128/restart-20261124-a`에 summary, timeline, 원본 파일·진단·비공개 저널 사본, 개별·ZIP 응답, Worker·서버 로그를 보존한다. 저장소 루트 `data/issue128-restart-management/status.json`은 작업 ID `rendergrid-128-restart-aef6bc0`와 완료 상태를 기록한다. 민감 원본은 커밋하지 않는다. 원래 인증 토큰은 사후 문자열 대조가 불가능하므로 필드 허용 목록과 보존된 복구 비밀값 대조의 범위를 구분한다.

## 재현과 후속 범위

```powershell
./gradlew.bat :server:bootJar :worker:installDist
python -m unittest discover -s scripts -p test_verify_worker_restart_reuse.py
# 기본은 dry-run이다. 실행 경로가 이미 있으면 거부한다.
python scripts/verify_worker_restart_reuse.py --root data/issue128/new-restart-run --java "$env:JAVA_HOME/bin/java.exe" --blender "$env:BLENDER_EXECUTABLE" --db-port 15129 --budget-seconds 180
# 별도로 승인된 실제 실행에서만 --execute-approved를 추가한다.
```

실제 실행에는 전용 DB 프로젝트 라벨과 제한, TEST_DB_PASSWORD 환경 전달이 필요하다. 기존 데이터 경로를 재사용해 재주입하지 않는다. 재실행은 자동화하지 않는다. 이번 변경은 검증 도구·테스트·보고서만 포함하며 #128은 `Refs`로 연결해 열린 상태를 유지한다. 정상 경로의 한 사례를 근거로 모든 Lease 경계·재할당 경쟁·저널 손상에서 재사용을 보장하지 않는다. 새로운 복구 정책과 #32/#40/#24 구현은 진행하지 않았다.
