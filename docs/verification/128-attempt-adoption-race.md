# 재할당 Attempt와 이전 결과 채택 경합 검증 (#128)

## 결론

**A 전체는 BLOCKED, B는 NOT TESTED다.** 실제 실행은 한 번만 했다. 재할당된 Attempt 2가 실제 Blender로 렌더 중인 상태에서, 재시작 Worker가 이전 Attempt 1의 완성 파일을 자동 제출해 채택받는 것까지는 관측했다. 이후 새 실행의 종료를 확인하는 대기 중 하네스의 프로세스 이미지 관측에서 `WinError 5: AccessDenied`가 발생했다. 하네스가 안전하게 중단했으므로 남은 검증을 통과로 바꾸지 않았다.

실행 중·사후에 확보한 근거는 다음과 같다.

- 이전 Worker의 자동 요청은 `stopped 204 → check UPLOAD → output 201 → adopt ACCEPTED`였다.
- DB 덤프에서 Job·Task는 COMPLETED, current_attempt_id는 **2**, RenderOutput.attempt_id는 **1**이다. 이전 Attempt 1의 EXPIRED 이력은 유지됐다.
- 대체 Attempt 2는 RESULT_SUPERSEDED로 EXPIRED가 됐다. 종료 정리 구간에 실제 Worker의 `candidate/stopped 204`와 `check ALREADY_COMPLETED`가 관측됐고, 덤프에도 stop_confirmed_at과 execution_stopped_at이 있다.
- 원래 완성 파일과 서버 확정 파일은 **10,973바이트**, 같은 SHA-256이다.
- retained Blender HANDLE로 대체 프로세스의 종료를 확인하는 본 실행 루프는 완주하지 못했다. 개별·ZIP 다운로드, 추가 중복·지연 진단 요청, B는 수행하지 않았다.

이는 제품 정합성 결함을 확인한 결과가 아니다. 동시에 전체 장애 복구·멱등성 검증을 완료했다는 의미도 아니다. 특정 OS 오류를 무시하도록 바꾸거나 같은 실험을 반복하지 않았다. 운영 코드·PULL·Lease·재시도·스케줄링 기본값 변경은 없다.

[공개 근거 JSON](evidence/128-attempt-adoption-race.json)은 허용된 시각·상태·해시만 담는다. 원본 저널·복구 자격·DB 덤프·SQL 로그·이미지 표본은 Git 제외 경로에 보존한다.

PR #132 리뷰 후 관리 경로·실패 시 정리·관측 진단만 수정했다. **이번 수정에서 실제 E2E·Worker 종료·DB 기동은 모두 0회**다. 원래 실험의 A BLOCKED/B NOT TESTED와 실행 증거 JSON·덤프·도구 해시는 그대로 유지했다. 현재 소스와 단위 검증 기록은 [리뷰 수정 근거](evidence/128-attempt-adoption-race-review-fixes.json)로 별도 구분한다.

## 기존 검증과 이번 범위의 차이

| 검증 | 확인한 상황 |
|---|---|
| [#130](128-blender-recovery.md) | 이전 Worker가 복귀하지 않아 Lease 만료 후 다른 Worker가 재렌더로 완료 |
| [#131](128-worker-restart-reuse.md) | Lease 만료 뒤 새 Attempt가 생기기 전에 원래 Worker를 재시작해 기존 파일 채택 |
| 이번 A | 새 Attempt가 RUNNING이고 실제 Blender가 실행 중일 때 원래 Worker를 재시작해 이전 파일 채택 시도 |
| 이번 B 계획 | 새 Attempt가 이미 COMPLETED인 뒤 원래 Worker를 재시작하고 이전 후보의 check/adopt가 기존 성공을 보존하는지 확인 |

담당 작업자 한 명이 조사·하네스·필수 테스트·실제 실행·결과 정리를 맡았다. 지휘자의 중복 코드 리뷰나 같은 테스트 재실행, 추가 리뷰 에이전트는 사용하지 않았다. 최종 PR 리뷰는 별도로 받는다.

## 기대 판정의 근거

기준 main은 `df68e9c5ba8fa1e0b05a7fdcefadb940483c0549`다. [상태 모델의 #93 계약](../state-model.md#결과-제출-복구와-이전-결과-채택-93), [API 명세](../api-spec.md#6-결과-후보-복구-api-93), [ERD](../erd.md)를 먼저 확인했다.

`ResultCandidateService`는 Job Lock 아래 복구 자격·입력·실행 회차·실제 중단 보고를 확인한다. 사전 check는 채택 예약이 아니다. 같은 회차의 미완료 Task이면 후보를 채택할 수 있고, 이미 다른 Attempt의 확정 결과가 있으면 ALREADY_COMPLETED다. 채택 시 다른 실행에 RESULT_SUPERSEDED와 중단 요청을 기록하며 current_attempt_id를 결과 생성 Attempt로 되돌리지 않는다. 중단 요청과 실제 종료 확인은 별개다.

| 시나리오 | 확인할 계약 |
|---|---|
| A | 원래 파일의 UPLOAD/ACCEPTED, Task 완료, current=new/output=old, 새 실행 권한 회수와 실제 종료 확인, 원본 바이트 보존 |
| B | 원래 후보의 ALREADY_COMPLETED, 기존 winner의 소유·바이트 보존, 불필요한 후보 업로드 거부 |
| 완료 후 명시적 진단 계획 | 같은 후보 check/adopt·stopped 재요청, 불필요한 후보 output의 OUTPUT_CONFLICT, 오래된 일반 제출의 TASK_OWNERSHIP_INVALID, 현재 성공의 같은 일반 제출 멱등성 |

Worker 기동은 같은 이름·작업 경로여도 새 Worker ID를 발급한다. 기존 복구 비밀값은 저널에서 읽으며 과거 실행 권한을 승계하지 않는다. 자동 Worker 요청과 하네스의 명시적 진단 재요청은 코드·기록에서 분리했다. 이번에는 자동 요청만 진행됐고 진단 재요청 단계에는 도달하지 못했다.

## 환경·예산·실행 안전

- 실제 Windows 서버·Worker 2개, PostgreSQL 18.6, Temurin 21.0.11, Blender 5.2.3 LTS를 사용했다.
- 기존 #128 fixture의 Slow PNG: 128×128, CPU 1 thread, 1,000,000 samples, Cycles time limit 8초, adaptive sampling 비활성화. 소형 합성 입력 한 프레임이며 대형 씬을 대표하지 않는다.
- 기본 Lease 60초, Heartbeat 10초, claim 2초, 감지 주기 5초와 재시도 대기를 그대로 사용했다. DB 상태나 시각을 직접 바꾸지 않았다.
- 승인 예산은 A/B 순차 한 번, 실제 실행 최대 300초와 공통 정리 20초였다. Job당 장애 주입용 Java 종료·재시작을 각 1회, 총 최대 2회로 제한했다. **실제 사용은 A의 종료 1회·재시작 1회**다. 최종 소유 자원 정리는 별도다.
- native 서버·Worker 각각 논리 CPU 1개, 전용 Job Object commit 3GiB, working set 합계 2.5GiB soft guard, JVM별 Xmx384m이다. DB CPU는 1개, RAM 512MiB, tmpfs 384MiB, 로그 10MiB다. OS·Docker VM·관측 Python 전체를 포함한 물리 격리는 아니다.
- 실행 영역 저장량 384MiB는 감시 중단 기준이며 물리 quota가 아니다.
- 전용 DB는 `rendergrid-issue-128-race-postgres`, 프로젝트 라벨 `rendergrid-issue-128-race`, localhost 포트 15130이다. 기존 중지 자원은 유지했고 기동 후 기존 실행 컨테이너가 없는지 확인했다. 다른 컨테이너·설정·프로세스는 조작하지 않았다.
- 생성 입력·당시 도구 해시는 원래 공개 JSON에 있다. toolSha256은 실제 실행한 작업 파일의 바이트 기준이며, Git LF 정규화 뒤의 reviewBlobSha256과 구분한다. 최초 결과 기록 시점까지 실행 도구를 수정하지 않았고, 아래 리뷰 수정 이후에도 WinError 5를 무시하는 처리는 추가하지 않았다.

## 실제 타임라인

아래 절대 시각은 **2026-11-25 KST**다. 실행 경과는 하네스 monotonic clock이며 DB·HTTP·관측 시각을 섞어 같은 정밀도의 값으로 취급하지 않는다.

| 사건 | 시각 | 실행 경과 |
|---|---|---:|
| A Job 제출 | 10:03:41.025 | 25.218초 |
| 이전 Blender PID 15388 렌더 진행 확인 | 10:03:46.234 | 30.421초 |
| 원래 Worker-a Java PID 5580 종료 | **10:03:46.742** | **30.921초** |
| Blender 자연 종료·완성 원본 보존 | 10:03:53.762 | 37.953초 |
| 원래 Lease 만료(DB 값) | 10:04:42.757 | 별도 DB 시각 |
| 이전 Attempt EXPIRED(DB 값) | 10:04:44.757 | 별도 DB 시각 |
| 새 Attempt 2 배정(DB 값) | 10:04:58.248 | 별도 DB 시각 |
| 새 Blender PID 3356 렌더 진행 확인 | 10:05:01.768 | 105.953초 |
| 같은 작업 경로의 Java PID 10608 재시작 | **10:05:01.948** | **106.140초** |
| 이전 파일 채택(DB 값) | **10:05:03.731** | HTTP ACCEPTED 관측 108.015초 |
| Job 완료 관측 | 10:05:04.044 | 108.234초 |
| 대체 Blender의 마지막 성공 이미지 표본 | 경과 기준 | 115.203초 |
| 하네스 정리 구간 시작 | 경과 기준 | 115.656초 |
| 대체 Worker 실제 중단 보고(DB 값) | 10:05:11.484 | HTTP 204 관측 115.671초, cleanup 구간 |

원래 Worker-a의 서버 ID는 2, 대체 Worker-b는 1, 재기동 Worker-a는 3이었다. 프로세스 이름과 등록 순서가 같은 숫자를 뜻하지 않는다.

실제 기존 파일 채택은 새 실행이 RUNNING인 상태에서 진행됐다. 원래 파일 채택과 동시에 Attempt 2의 finished_at·stop_requested_at이 설정됐고, 그 Lease는 아직 유효했다. 이후 대체 Blender는 채택 뒤에도 약 7.19초까지 이미지 표본에서 관측됐다. 즉 채택 커밋이 원격 프로세스의 즉시 종료를 뜻하지 않는다. 이 Worker는 정리 구간에 stopped 204와 ALREADY_COMPLETED를 자동 보고했다. 이번 근거만으로 특정 신호가 Blender를 중단시켰는지, 자연 종료와 어떤 순서로 경합했는지 단정하지 않는다.

## 중단 원인과 사후에 확인한 것

기존 `RestartRun.observe_images()`가 Job 멤버를 조회·식별하는 동안 WinError 5를 받아 abort를 기록했고, 본 실행의 대기 루프가 다음 guard에서 GateBlocked로 중단됐다. **실패한 PID와 정확한 Win32 API는 기록되지 않았다.** 대체 Blender 종료 시점과 가까웠지만 그것이 원인이라고 확정하지 않는다. 운영 Worker나 서버에서 결과 정합성 예외가 발생한 것과 구분한다.

본 실행은 retained HANDLE의 최종 종료 확인과 다운로드·중복 진단을 수행하기 전에 중단됐다. 오류를 무시해 A를 PASS로 만들지 않았으며 B도 새로 시작하지 않았다.

중단 처리 중 29,043바이트 DB 덤프를 완료 표시까지 검증해 보존했다. 이 덤프에는 다음 상태가 있다.

| 대상 | 보존된 값 |
|---|---|
| Job / Task | COMPLETED / COMPLETED |
| Task.current_attempt_id / retry_count | 2 / 1 |
| 이전 Attempt 1 | EXPIRED, execution_stopped_at 존재 |
| 대체 Attempt 2 | EXPIRED, RESULT_SUPERSEDED, stop_requested_at·stop_confirmed_at·execution_stopped_at 존재 |
| RenderOutput | attempt_id=1, adopted_at=10:05:03.731326, 원래 파일 SHA-256과 일치 |

DB 덤프의 중단 확인 시각은 cleanup 구간의 Worker 자동 HTTP 보고와 일치한다. 이를 중단 전에 대기 루프가 모두 통과했다고 표현하지 않는다. 서버 원본과 이전 로컬 파일은 10,973바이트이며 SHA-256 `9a812c4066917f1ece81651d3eb49fa0124c86952b3fd81ebd87118ebab8da3d`로 일치한다. 이번 실행의 개별·ZIP 다운로드는 없으므로 다운로드까지 검증했다고 주장하지 않는다.

대체 Worker 로그의 로그·실행 보고 HTTP 409는 이미 회수된 권한에 대한 요청이다. 뒤이어 후보 심사는 ALREADY_COMPLETED였다. 이 로그만으로 제품 버그를 단정하지 않는다. 새 성공이 먼저 확정된 B 상황과도 다르다.

## 결과·비용·보존

| 항목 | 판정 |
|---|---|
| A 전체 | **BLOCKED — 프로세스 이미지 관측 오류로 필수 종료·다운로드·진단 단계 미완료** |
| A 이전 파일 자동 채택·DB 소유·서버 바이트 | **관측 성공** — 저장된 HTTP·덤프·파일 근거 |
| A 새 실행의 중단 보고 | **관측됨** — cleanup 구간 자동 보고 및 덤프; retained HANDLE 루프 완료 아님 |
| A 추가 중복·지연 진단, 개별·ZIP | **NOT TESTED** |
| B 전체 | **NOT TESTED** |
| 자원 정리 | **PASS** — native Job·proxy 정리 오류 없음, 전용 DB STOPPED 재확인 |
| 새 하네스 단위 테스트 | **7개 PASS**, 0.204초 |

하네스 프로세스 exit code는 1이다. 본 실행의 마지막 summary elapsed는 115.875초, DB 로그 보관·중지까지 포함한 전체는 **116.468초**다. 준비 빌드는 별도 15초였다. CPU·코어 시간 합계는 측정하지 않았다.

native Job의 관측 최대 commit은 1,058,545,664바이트, 최대 working set 합계는 793,968,640바이트다. 실행 중 저장량 관측 최대는 928,092바이트이며 사후 덤프·로그·표본 내보내기를 모두 포함한 디스크 상한 측정은 아니다. DB·OS·Python 메모리는 이 수치에 포함하지 않는다.

새 테스트는 current/output 소유 분리, 대체 실행 종료 확인 누락의 거부, 기존 winner 변경 거부, 진단 요청의 자격 비기록·오류 코드 검증, dry-run 무기동을 검사했다. 운영·공통 하네스 코드가 바뀌지 않아 #130/#131의 관련 테스트 근거를 재사용했고 같은 Java·공통 하네스 테스트를 다시 돌리지 않았다. 이 테스트를 실제 A/B 통과 횟수에 포함하지 않는다.

Git 제외 `data/issue128/race-20261125-a`에 원본 summary·timeline·저널/진단 사본·서버 파일·DB 덤프·SQL 로그·프로세스 이미지 표본 **542개**를 보존한다. 대체 Blender가 포함된 표본은 59개다. 이미지 파일은 332,518바이트, SQL 로그는 621,974바이트다. 표본은 200ms 간격으로 시도했으므로 순간적인 모든 상태를 보장하지 않는다. 덤프는 실제 결과 데이터이며 복구 테스트까지 수행한 것은 아니다.

전용 native 프로세스와 관측기만 정리했고 DB는 보존 후 중지했다. 컨테이너·공유 이미지는 삭제하지 않았다. Docker Desktop 자체나 다른 프로젝트 자원도 종료하지 않았다. 원래 실행의 관리 ID는 `rendergrid-128-race-df68e9c`이며 저장소 루트 `data/issue128-race-management/status.json`에 진행 상태를 기록했다. 이 기록 자체는 프로세스 간 배타 Lock이 아니다.

## 재현과 남은 결정

```powershell
./gradlew.bat :server:bootJar :worker:installDist
python -m unittest discover -s scripts -p test_verify_attempt_adoption_race.py
# 기본은 dry-run. 기존 실행 디렉터리를 덮어쓰지 않는다.
python scripts/verify_attempt_adoption_race.py --root data/issue128/new-race-run --java "$env:JAVA_HOME/bin/java.exe" --blender "$env:BLENDER_EXECUTABLE" --budget-seconds 300
# 별도 승인된 실제 실행에서만 --execute-approved 추가
```

실제 실행에는 전용 DB 라벨·자원 제한과 TEST_DB_PASSWORD 환경 전달이 필요하다. 리뷰 수정 후 기본 관리 파일은 **현재 체크아웃**의 `data/issue128-race-management/status.json`이다. main 체크아웃과 별도 worktree가 서로의 상위 경로를 추측하거나 공유하지 않는다. `--management-file`을 지정하더라도 같은 체크아웃의 전용 관리 디렉터리 안 JSON만 허용한다. 기존 형식의 중앙 관리 기록 등 용도가 확인되지 않는 파일은 덮어쓰지 않으므로 필요하면 전용 디렉터리 안의 새 파일명을 선택한다. 현재 A/B를 재실행하지 않는다. 다음 실제 검증은 별도 승인 뒤 수행하며 오류를 무조건 무시하거나 Lease·retry 값을 바꾸지 않는다.

현재 근거에서는 별도 제품 버그 이슈를 제안할 정도의 정합성 결함을 확인하지 못했다. 운영 기능이나 #24/#32/#40은 착수하지 않았고 #128은 열린 상태를 유지한다. 이 PR은 실패·미검증 범위를 숨기지 않는 검증 도구와 기록이며 자동 병합하지 않는다.

## PR #132 리뷰 수정 — 실제 재실행 없음

관리 경로가 checkout 밖으로 계산되는 문제와, 객체 생성 후 관리 쓰기 실패 때 close가 호출되지 않는 문제를 **수정 전 테스트 2개의 실패**로 재현했다. 재현에는 Run 대역만 사용했다.

- main/worktree 모두 해당 체크아웃 내부의 전용 data 디렉터리를 사용한다. 외부 경로·심볼릭 링크·junction과 용도가 다른 기존 JSON은 거부한다.
- Job·스레드·proxy 생성 전에 관리 기록의 소유·읽기·쓰기 및 진행 중 실행 여부를 검사한다. 업데이트는 임시 파일 동기화 후 원자 교체하며 실패하면 기존 기록을 보존한다.
- 생성 후 관리 읽기·쓰기 실패와 최종 기록 실패도 finally를 거쳐 정리한다. 실행·정리·최종 기록 오류가 함께 나면 예외 그룹으로 원인을 모두 보존한다. 최종 기록이 실패하면 자원은 정리돼도 관리 파일의 이전 상태가 남을 수 있으므로, 이를 근거 없이 유휴 상태로 덮어쓰지 않는다.
- Windows 관측 오류에는 PID, API, 단계, Win32 code만 추가한다. OpenProcess, GetProcessTimes, QueryFullProcessImageNameW, GetProcessAffinityMask와 Job 멤버 조회를 구분한다. Job 전체 조회 실패라 PID가 없으면 null이다.
- 이미지 경로·예외 본문·자격 정보는 진단에 넣지 않는다. AccessDenied는 여전히 abort를 기록하고 fail-closed하며 원래 예외도 cause로 보존한다. 이 변경으로 과거 실패 PID/API가 소급 복원되는 것은 아니다.

최종 관련 테스트는 **32개 PASS, 실패·오류·skip 0**이다. 새 실패 경계 17개, 기존 채택 하네스 7개, #130 순수 회귀 5개, #131 순수 회귀 3개다. 실제 하위 프로세스·소켓·WinDLL·Job 생성을 금지하는 대역 guard를 적용했다. 전체 guard가 테스트의 free_port 대역 누락 1건을 찾아 보완한 뒤 통과했다. dry-run 검사도 별도 Python 프로세스 대신 같은 프로세스에서 수행한다.

Win32 파일 공유 삭제 1개와 로컬 HTTP 소켓 3개는 해당 구현이 바뀌지 않았고 이번에는 대역 사용만 승인돼 실행하지 않았다. 실제 Blender·Worker·PostgreSQL 통합 검증으로 이 결과를 확대하지 않는다. 구문·공백·원래 증거 무결성과 공개 필드 검사는 별도로 수행했다.

## PR #132 추가 리뷰 — 생성자 실패와 남은 실행 배타성 위험

`execute()`의 `run` 변수는 `AdoptionRaceRun(args)`가 반환된 뒤에만 대입된다. 따라서 생성자 안에서 실패하면 기존 finally의 정상 `close()` 호출만으로는 이미 생성한 Job·스레드·proxy를 정리할 수 없었다. 수정 전에는 monitor 시작 실패, proxy 생성 실패, 부모 초기화 후 자식 필드 실패를 대역 테스트 3개의 실패로 먼저 재현했다.

`Run` → `RestartRun` → `AdoptionRaceRun`은 가장 바깥 생성자의 성공까지 초기화 정리 목록을 공유한다. Job·로그 핸들·monitor·이미지 관측기·proxy를 획득하면 그 자원만 정리하는 함수를 등록한다. 실패하면 역순으로 모두 시도하므로 아직 생성되지 않은 필드에 의존하지 않는다. 한 정리 실패가 나머지 정리를 중단시키지 않으며 원래 오류와 각 정리 오류는 예외 그룹에 보존한다. 정상 생성 뒤에는 목록을 비우고 기존 `close()`가 수명을 관리한다.

proxy는 소켓을 만든 뒤 bind/listen 전에 정리 책임을 확보한다. 스레드는 생성 후 시작 전에 정리 함수를 등록한다. 시작되지 않은 스레드에 join을 호출하지 않으며, 시작된 스레드는 stop/shutdown 및 종료 확인을 수행한다. Windows Job은 생성 직후 핸들 정리를 등록해 제한 설정 실패와 CloseHandle 실패를 함께 보존한다. 실제 OS가 종료·정리를 거부하면 이를 성공으로 처리하지 않는다.

최종 관련 테스트는 **49개 PASS, 실패·오류·skip 0**이다. 새 생성자 경계 17개, 앞선 관리·관측 경계 17개, 채택 하네스 7개, #130 순수 회귀 5개, #131 순수 회귀 3개다. 실제 subprocess·소켓·WinDLL·WindowsScope 생성을 금지하는 guard를 적용하고 각 경계에는 대역만 사용했다. 정상 `close()`와 원래 오류+복수 정리 오류 보존도 검사했다. 구문·공백·원본 근거 해시를 별도 확인했다. 실제 Win32·소켓 종료 동작이나 스레드 스케줄링을 재검증한 것은 아니다.

**공유 DB 실행 배타성은 해결하지 않았다.** checkout별 관리 JSON은 상태 기록과 사전 거부를 위한 것으로, 다른 worktree가 동일 전용 DB를 사용하지 못하게 하는 전역 Lock이 아니다. 컨테이너 ID·라벨 확인도 소유 대상 확인일 뿐 Lock이 아니다. 동일 checkout의 동시 사전 검사까지 원자적 배타성으로 보장하지 않는다. 현재는 추가 실제 실행이 금지돼 있으므로 외부 공유 Lock이나 오래된 실행의 강제 해제를 새로 구현하지 않았다. 다음 실제 실행 전에는 지휘자 한 명이 모든 관련 worktree의 진행 상태를 확인하고 DB 준비부터 사용·덤프·정리까지 동일 DB 사용자가 한 실행뿐임을 조율해야 한다. 향후 자동화하려면 DB 식별자 기준 공유 Lock의 수명, 오래된 Lock 처리, 기존 하네스 적용 범위를 별도로 설계해야 한다.

이번 추가 수정의 실제 E2E·Worker 종료·신규 장애 주입·DB 기동은 **모두 0회**다. 원래 A 전체 **BLOCKED**, B·다운로드·추가 멱등 진단 **NOT TESTED**를 유지한다. 원본 evidence JSON·덤프·이미지 표본·실행 당시 도구 해시는 변경하지 않았다. 이번 소스와 검사 기록은 [별도 수정 근거](evidence/128-attempt-adoption-race-constructor-fixes.json)에 분리했다. Draft PR은 코드 리뷰 대상으로 유지하며 공유 DB 배타성 확보 없이 실제 재실행할 준비가 완료됐다고 해석하지 않는다.
