# 실제 Blender Worker 장애 복구 검증 (#128)

## 결론과 범위

실제 서버, PostgreSQL, 독립 Java Worker 2개, Blender **5.2.3 LTS**를 연결했다. 최종 실행 D에서 정상 렌더·출력 이름·다운로드 바이트와 한 번의 Worker Java 종료 이후 자동 재할당을 확인했다. 운영 서버와 Worker 소스, PULL 기본값, Lease 및 재시도 정책은 바꾸지 않았다. 아래 수치는 1회 정확성 검증의 관측값이며 성능 개선·초기값 최적성이나 장애 복구 SLA를 입증하지 않는다.

[공개 검증 근거 JSON](evidence/128-blender-recovery.json)은 허용한 상태·시각·해시만 포함한다. 인증 토큰, 복구 비밀값, 원본 저널, 로컬 실행 명령과 개인 경로는 포함하지 않는다. 원본 로그/저널/생성 `.blend`/렌더 결과/DB 스키마는 Git 제외 실행 경로에 보존한다.

## 실제 환경과 제한

- Windows, Temurin 21.0.11, PostgreSQL 18.6. 실제 Blender 버전은 fixture 프로세스 로그로 확인했다.
- 서버와 Worker 2개를 각각 서로 다른 논리 CPU 1개에 Windows affinity로 제한했다. Worker의 `ActiveProcessorCount=1` 보고와 Blender 자식의 실제 단일 CPU mask를 별도로 확인했다. PostgreSQL은 CPU 1개 제한이다. 이 합계는 검증 서비스 CPU 배정이며 Python 관측·OS·Docker VM의 전체 CPU 사용량을 물리적으로 4개에 격리했다는 뜻은 아니다.
- Java는 각각 `-Xmx384m`. 익명 Windows Job Object의 전체 commit 상한은 3GiB, PostgreSQL 컨테이너는 메모리 512MiB다. 프로세스 working set 합계가 2.5GiB를 넘으면 전용 검증 프로세스를 중단하도록 했다. commit과 working set은 서로 다른 값이며 호스트 전체 RAM 상한으로 해석하면 안 된다.
- 실행 경로 저장량은 384MiB에서 감시 중단한다. 이는 물리 디스크 quota가 아니며 512MiB 이하 유지 목표를 둔 soft guard다. DB tmpfs 384MiB와 Docker 로그 10MiB는 실행 경로 밖의 별도 제한이다.
- 최종 실행은 180초 상한, 정리는 별도 최대 20초다. 앞선 차단 실행을 포함한 실제 실행 관측 합계는 **225.375초**, Gradle 산출물 준비는 별도 **5초**였다.
- 실행 프로세스는 CREATE_SUSPENDED로 만든 뒤 전용 Job·CPU에 연결하고 재개했다. 실패 시 무제한 실행으로 전환하지 않는다. 자식은 Job을 상속하고 breakaway/핸들 상속은 허용하지 않았다. PID·시작 시각·실행 이미지·실제 명령의 실행 경로·Job 소속을 확인한 본인 Worker만 종료했다. 정리는 전용 Job만 종료하고 모든 직접 프로세스와 자식 종료를 확인한 뒤 핸들을 닫는다.

Windows Job Object의 [자식 및 자원 제한](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)과 [정지 상태 프로세스 연결 계약](https://learn.microsoft.com/en-us/windows/win32/api/jobapi2/nf-jobapi2-assignprocesstojobobject)을 사용한다. 실제 E2E 전에 지휘자가 Python으로 기동한 전용 Job의 하위 멤버(conhost)를 대상으로 소속·CPU·시작 정보·종료 정리를 사전 확인했다. 해당 사전 확인은 Python 자식 자체의 동일성을 별도로 입증한 자료는 아니며 Worker/Blender 장애 실험 횟수에도 포함하지 않는다. 실제 D의 Blender 자식 소속·동일성·종료 확인은 이 사전 확인과 별개의 증거다.

## 입력과 관측 방법

하나의 `.blend`에 Fast PNG, Fast EXR, Slow PNG Scene이 있다. 정상 입력은 32×24, 4 samples다. 중단 관측용 입력은 128×128, 1,000,000 samples, Cycles time limit 8초다. 모두 CPU 1 thread이며 adaptive sampling을 끈다. 이 8초는 준비·저장까지 포함한 프로세스 전체 제한이 아니므로 실제 시작 보고→완료는 더 길 수 있다. 텍스처·외부 링크가 없는 합성 입력이며 대표 대형 작업은 아니다.

복사한 Scene은 `use_fake_user=True`로 저장에 유지하고 저장 후 다시 열어 3개 Scene을 검사한다. 실제 서버가 저장한 분석 결과도 같은 목록인지 Worker 시작 전에 확인한다. [Blender 5.2의 ID.use_fake_user](https://docs.blender.org/api/5.2/bpy.types.ID.html#bpy.types.ID.use_fake_user)는 사용자가 없는 데이터의 저장을 보존한다.

Blender 기본 로그에는 Sample 진행행이 없었다. 최종 D는 Worker TEST 환경에서만 기존 `RENDERGRID_TEST_PERFORMANCE=true`를 켰다. 기존 render.py의 `render_begin`은 `bpy.ops.render.render()` 직전, `render_end`는 반환 직후다. 서버 계측 기본값은 그대로다. render_begin 첫 관측 뒤 retained Blender HANDLE의 CPU 증가 **1.140625초**, wall 증가 **1.141초**, render_end 부재, DB RUNNING을 확인했다. CPU 기동 누적값을 사용하지 않았다. 이는 렌더 호출 구간에서 CPU가 진행했다는 근거이며 순수 Path Tracing의 특정 샘플 진행률을 입증하지 않는다.

Blender FILETIME와 Worker 저널 시작 시각의 차이는 **0.341ms**였다. 100ns FILETIME와 Windows/JDK의 밀리초 시작 정보 차이를 고려한 2ms 허용 범위 안이다. CIM 확인을 끝낸 뒤에도 같은 retained HANDLE이 살아 있고 render_end가 없는지 다시 확인한 후 Worker만 종료했다.

저널과 렌더 로그는 `FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE`로 읽는다. 관측기 읽기가 Worker의 저널 교체·삭제를 막지 않도록 했으며 공유 읽기 핸들이 열린 상태의 삭제를 Windows 회귀 테스트로 확인했다.

## 최종 D 결과

| 항목 | 판정 | 실제 관측 |
|---|---|---|
| 정상 2프레임 | PASS | Worker 1·2에 각각 배정, Job 1 생성→완료 4.735초 |
| 출력 접두사 | PASS | `EJD_001.0001.png`, `.0002.png`, `EJD_001.-0001.exr` 개별/ZIP 이름 일치 |
| 기존 이름 | PASS | 접두사 없는 음수는 `frame--1.png` 유지 |
| 원본 보존 | PASS | 저장된 원본·개별 응답·ZIP 바이트/해시 일치 |
| Worker 종료 및 복구 | PASS | Worker Java 1대만 의도적으로 종료, 원본 Blender는 별도 자연 종료, Lease 만료 후 다른 Worker 완료 |
| 늦은 일반 제출 | PASS | 이전 Attempt upload/complete는 409, 새 성공 해시 유지 |
| 현재 Attempt 중복 제출 | PASS | 같은 바이트 upload/complete 재요청 수락, 결과 해시 유지 |
| 이전 결과 후보 | PASS | 실제 중단 보고 전 409. 하네스의 물리 중단 보고 뒤 check/adopt는 ALREADY_COMPLETED이며 새 결과 유지 |
| 작은 취소 | PASS | 별도 Job 5가 CANCELLED. 장애 복구와 취소를 동시에 경합시킨 실험은 아님 |
| 렌더 오류 분류·서버/네트워크 장애·OOM | NOT TESTED | 이번 제한된 실행 범위 밖 |

최종 D는 Job 5개, Task 6개다. Task 5개가 완료되고 1개는 취소됐다. Attempt는 COMPLETED 5개, EXPIRED 1개, CANCELLED 1개다. 정상 두 프레임은 두 Worker가 처리했지만 FIFO Pull이 항상 이렇게 분산한다는 정책으로 일반화하지 않는다.

ZIP 검증은 실제 응답을 메모리에서 읽어 이름·바이트를 assert로 비교했다. Python -O는 실행 전에 거부한다. 저장 원본 해시는 별도로 대조했지만 ZIP 응답 자체를 별도 파일로 보존하여 독립 재해석한 검증은 아니다.

## 장애 이후 상태와 복구 흐름

1. D 경과 **42.172초**에 Worker-b Java를 종료했다. Blender는 종료하지 않았으며 retained HANDLE로 **50.781초**의 실제 종료를 확인했다. Lease 만료를 물리 종료 증거로 쓰지 않았다.
2. 원래 Attempt 5의 마지막 Lease 만료 시각은 16:29:36.450(KST)이었다. Scheduler는 **2.566초 뒤** EXPIRED로 바꾸고 retry_count를 1로 증가시켰다. SQL로 Lease나 재시도 시각을 당기지 않았다.
3. EXPIRED 확정 **11.730초 뒤** 생존 Worker-a가 새 Attempt 6을 받았다. 원래 Worker와 다르며 같은 Task의 current_attempt_id는 6이다.
4. 새 배정부터 완료까지 **13.021초**였다. Job 완료 관측은 D 경과 **129.563초**, Worker 종료부터 약 **87.391초**였다.
5. 원래 Blender가 만든 파일은 죽은 Worker의 로컬 디렉터리에 남았다. Worker를 다시 시작하지 않았으므로 이를 자동 제출하거나 재사용한 실험이 아니다. 여기서는 Lease 기반 재렌더 fallback의 정합성을 확인했다.
6. 새 성공 뒤 이전 Attempt 일반 업로드/완료를 거부했고 현재 Attempt의 동일 중복 제출은 수락했다. 새 `Crash.0001.png` 해시는 유지됐다.
7. 이전 후보는 `execution_stopped_at` 보고 전 409였다. 실제 retained HANDLE 종료를 확인한 **하네스가** 경과 130.344초에 candidate/stopped를 보고했다. 이후 check/adopt ALREADY_COMPLETED와 해시 보존을 확인했다. 이 하네스 보고를 Worker 자동 재시작 복구로 해석하면 안 된다.

취소 Job의 마지막 event는 **134.938초**다. 최종 summary의 elapsedSeconds **135.828초**는 후속 상태 수집과 관측 스레드 종료까지 포함한다. 앞서 전달한 134.94초는 마지막 시나리오 event 기준이며 최종 전체 실행시간은 summary 값을 사용한다.

D의 관측 최대 commit은 **1,316,515,840 bytes**, working set 최대는 **955,838,464 bytes**, 실행 경로 저장량 최대는 **900,297 bytes**였다. DB·OS·관측 Python의 메모리를 합산한 수치는 아니다. 정리는 OWNED JOB TERMINATED, cleanupErrors는 빈 배열이었다. 마지막 Job Object 핸들을 닫기 전 활성 자식이 없는지 검사했다.

취소 중에는 Worker 로그에 InterruptedException과 이후 상태 보고의 suppressed HTTP 409가 SEVERE 및 실패 문구로 기록됐다. DB 취소·원격 중단 확인은 완료됐으며 기존 취소 계약과 일치하므로 새 결함으로 판정하지 않았다. 로그 수준만으로 렌더 실패와 정상 취소를 구분하기 어렵다는 관측 한계는 남는다.

## 앞선 차단 실행을 숨기지 않는다

| 실행 | 관측 시간 | 판정과 원인 |
|---|---:|---|
| A | 0.281초 | SETUP BLOCKED. 이벤트 함수 인자 `name`과 payload `name` 충돌. Worker/Blender 시작 전, 전용 서버만 정리 |
| B | 28.625초 | PNG 정상 2프레임은 통과. 복사한 Scene이 저장되지 않아 Fast EXR 요청이 정상 422. 원본 summary의 FAIL은 그대로 보존하며 조사상 fixture 전제 BLOCKED로 분리 |
| C | 60.641초 | PNG/EXR/legacy 정상 통과. 기본 로그에 없는 Sample 행을 기다려 실제 Worker 종료를 주입하지 못함. FAULT_GATE BLOCKED |
| D | 135.828초 | 최종 관측 기법 보완 뒤 위 시나리오 통과. 의도적 Worker 종료는 전체 실행에서 정확히 1회 |

C에서는 서버 결과 확정 뒤 submission.json 삭제의 Windows 공유 오류가 Worker 로그에 있었다. Python 일반 파일 읽기 관측이 삭제를 방해했을 가능성이 있으므로 운영 결함으로 단정하지 않았다. D는 공유 DELETE 읽기로 변경했고 같은 삭제 오류는 관측되지 않았다. 입력 부하·운영 정책을 유리하게 바꿔 결과를 만든 것이 아니라 저장 전제와 관측 방법을 수정했다. 따라서 A/B/C를 성능 반복 표본으로 합산하지 않는다.

전용 DB의 전체 4개 스키마는 지휘자가 저장소 루트 `data/issue128-management/database.sql`에 덤프했고 완료 표시와 해시를 확인했다. `postgres.log`와 덤프는 비공개 원본으로 보존한다. 지휘자가 같은 컨테이너 ID를 다시 확인한 후 정지했고 상태는 exited다. 컨테이너와 공유 이미지는 보존했다. tmpfs DB 데이터는 정지 시 소실되므로 검증된 덤프를 복구 근거로 사용한다.

## 재현 명령과 남은 범위

전용 DB에는 `io.rendergrid.issue=128`, `com.docker.compose.project=rendergrid-issue-128` 라벨, localhost 전용 포트, CPU·메모리 제한이 필요하다. 스크립트는 컨테이너 ID와 포트 바인딩을 확인하고 해당 ID로만 SQL을 실행한다. TEST_DB_PASSWORD는 환경에만 전달한다. 이미 존재하는 실행 경로는 거부하여 같은 주입을 자동 반복하지 않는다.

```powershell
./gradlew.bat :server:bootJar :worker:installDist
python -m unittest discover -s scripts -p test_verify_blender_recovery_e2e.py
# 기본은 dry-run이며 프로세스를 기동하지 않는다.
python scripts/verify_blender_recovery_e2e.py --root data/issue128/new-run --java "$env:JAVA_HOME/bin/java.exe" --blender "$env:BLENDER_EXECUTABLE" --db-port 15128 --budget-seconds 180
# 별도 승인된 실제 실행에서만 --execute-approved를 추가한다.
```

순수/안전 회귀 6개가 통과했다. 운영 기본값 변경, 실제 중앙 모드 비교, Worker 재기동에 의한 보관 결과 자동 복구, 취소와 재할당의 동시 경합, 대용량/장시간·통계 반복 검증, 실패 분류 전체 매트릭스는 수행하지 않았다. 기능 수정이 필요하면 별도 근거와 이슈로 검토하며 #32/#40/#24는 착수하지 않는다.

이 변경은 #128의 제한된 첫 실제 검증이다. 미검증 매트릭스가 남아 있으므로 PR은 `Refs #128`로 연결하고 이슈를 자동 종료하지 않는다.

실행 이후 driver의 행 끝 공백만 제거했다. 공개 근거에는 실행 당시 도구 해시(`executionToolSha256`)와 리뷰 대상 소스 해시(`toolSha256`)를 구분했고 실행 시점 원본 도구도 비공개 경로에 보존했다. 동작·입력·정책 변경이나 추가 실행은 없다.
