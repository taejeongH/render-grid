# #93 네 조건의 전후 반복 비교 준비

## 현재 상태

첫 실행은 본 Job 16개와 예열 3개 뒤 유휴 대기 도구 오류로 중단했다. 당시 표본과 오류는 [부분 결과 및 중단 기록](paired-measurement-result-93.md)에 남겼다. 도구를 수정한 뒤 1회차부터 새로 측정해 본 Job 40개와 예열 6개를 완료했다. 이번 표본과 판정은 [재측정 결과](paired-measurement-restart-result-93.md)에 기록했다. 아래는 실행 전에 고정한 계획이다.

[승인 계획](https://github.com/taejeongH/render-grid/issues/93#issuecomment-6680157320)의 제품과 원래 #54 환경을 복원했다. 제품 Docker 빌드와 테스트를 완료했다. 사용자가 [Pause 전환을 승인](https://github.com/taejeongH/render-grid/issues/93#issuecomment-6681683056)했으며 아래 조건을 실행 전에 고정한다. 이전 [20초/80초 소규모 비교](result-recovery-comparison-retry-93.md)와 기존 #54의 27회 결과를 새 표본으로 재사용하지 않는다. PR #99는 병합하지 않는다. 실제 진행과 결과는 별도 실행 기록에 남긴다.

사용자가 “원래와 달라질 조건이 있으면 임의 대체하지 말고 먼저 보고”하도록 지시했다. 원래 #54는 한 환경을 세션 내내 유지했다. 이번에는 전후 버전을 짝지어 번갈아 실행하므로 별도 승인을 받아 Pause 전환을 확정했다.

비활성 환경의 컨테이너를 모두 pause해 Worker와 JVM의 예열 상태 및 PID를 유지한다. Docker 포트 바인딩은 유지되므로 변경 전은 기존 18085/18086, 변경 후는 18087/18088을 사용한다. CPU 실행은 멈추지만 RAM은 남아 호스트 메모리 관측에 영향을 줄 수 있다.

한 번에 한 버전만 렌더 및 수집을 수행한다. 원래 자원 한도와 Heartbeat·Lease, 장애 절차는 변경하지 않는다. 초기화 CLI는 Pause 전환의 확정 승인 URL을 필수로 요구한다.

Pause 전에 DB의 활성 Attempt와 실제 중단 미확인이 0개이며 두 Worker가 최신 Heartbeat와 슬롯 1을 보고한 IDLE 상태인지 검사한다. 두 Worker의 Blender 프로세스가 없고, 제출 저널은 없거나 실제 중단 확인을 마친 `STOP_CONFIRMED`뿐이어야 한다. 게이트웨이에도 진행 중 요청이나 남은 통신 차단이 없어야 한다. Worker부터 pause해 새 요청을 막은 뒤 기존 요청을 비우고 게이트웨이, 서버, DB를 pause한다. 실제 Pause 상태와 PID, Docker 메모리 사용량 및 호스트 메모리 관측을 별도 기록한다.

unpause에서는 DB와 서버 및 게이트웨이부터 재개하고 서버 UP을 확인한다. 이때 DB 시각을 경계로 기록한 다음 Worker를 재개한다. 그 경계 이후의 Heartbeat와 슬롯 1을 다시 확인하고 같은 유휴 검사를 통과해야 다음 Job을 시작한다. Pause 중에도 wall clock과 Lease 시간은 흐르며 진행 중 Lease를 보존한다고 가정하지 않는다. 전환 준비가 120초 안에 확인되지 않거나 안전을 판정하지 못하면 실패로 중단한다. 전환 시간은 Job 생성→DB 완료시간과 구분해 기록한다.

## 복원한 조건

원본은 로컬 `data/measurement54-adaptive-20261105/plan.json`과 `session-01/versions.json`이다. 원본 프로필은 [#54 문서](adaptive-small-measurement-54.md)의 완료된 본 측정과 일치한다.

| 항목 | 고정 값 |
| --- | --- |
| 변경 전 | `45e63638593734de7276f0be8dfb2d9e1c0506d7` |
| 변경 후 | `b3151bae66de5f3e7f283ba6401ccff80bd1baaa` |
| 입력 SHA-256 | `2a6f3cffdec40e7d9fcba61f7e1bcf18169a4ab674910a6549d903974eedd64b` |
| 입력 설정 | 불변 ZIP, 1~2프레임, 128×128, samples 2048, CPU FIXED 3스레드. 씬과 텍스처 변경 없음 |
| Worker 각각 | CPU 3개, RAM 6GiB, memory+swap 합계도 6GiB |
| 서버 | CPU 2개, RAM 4GiB, memory+swap 합계도 4GiB |
| PostgreSQL | CPU 1개, RAM 2GiB, memory+swap 합계도 2GiB |
| 게이트웨이 | CPU 0.5개, RAM 0.5GiB, memory+swap 합계도 0.5GiB |
| 런타임 | Docker Temurin JDK/JRE 21.0.13+9, Linux Blender 5.2.3 LTS, PostgreSQL 18.6, Node 22.19.0 |
| Heartbeat / Lease | 10초 / 60초 |
| 감지 / 배치 | 5초 / 100개 |
| claim | 원래 Worker 기본값 10초. 추가 환경 변수로 덮어쓰지 않음 |
| 장애 주입 | Worker 1의 대상 Attempt가 RUNNING이며 원본 로그에서 렌더 진입을 확인한 뒤 2초 대기 |
| 네 조건 | 정상, Worker 1 컨테이너 강제 종료, Worker 1의 75초 통신 단절, 서버 종료 확인 후 5초 대기 및 재기동 |
| 관측 | 자원 2초, DB 상태 1초 목표. 실제 간격과 누락을 별도 보존 |
| 안전 상한 | 세션 60분, Job 10분, 원자료 및 압축본 총 5GiB, 실제 Docker/결과 드라이브 여유 각각 20GiB |

네이티브 JDK/JVM으로 대체하지 않았다. 삭제된 로컬 JDK 경로에 의존하지 않는다. 원래 #54 서버와 Worker 이미지 위에 새 제품 배포물만 올렸다. 빌드는 같은 Temurin 21.0.13 JDK가 있는 기존 verification 이미지에서 수행했다. 각 새 이미지의 RootFS 시작 계층이 원래 이미지의 전체 계층과 일치함을 확인했고 실제 java 및 Blender 버전도 검사했다. 원래 PostgreSQL과 Node 이미지 ID도 그대로 남아 있다. [제품 이미지 목록](evidence/paired-measurement-93-preparation/product-images.json)에 제품 SHA와 원래 런타임 이미지 ID를 기록했다.

## 반복 규칙과 고정 세션

각 조건에서 홀수 회차는 변경 전→후, 짝수 회차는 변경 후→전으로 실행한다. 조건 순서는 원래 #54처럼 정상→Worker 종료→통신 단절→서버 재시작의 시작 위치를 회차마다 한 칸 회전한다. 종료된 조건은 이후 실행하지 않는다.

각 버전·조건의 모든 누적 본 표본으로 4회부터 판정한다. 표본 표준편차를 사용한 CV가 10% 이하이고 직전 누적 평균 대비 변화율이 5% 이하인 상태가 연속 2회여야 한다. **같은 회차에서 양쪽 모두 충족해야** 해당 조건을 종료한다. 한쪽의 과거 충족을 영구 합격으로 고정하지 않는다. 최대 10회에서 미충족이면 상한 도달로 끝낸다. 가장 빠른 종료는 각 조건·버전 5회이며 본 Job은 총 40~80개다.

전후를 한 60분 세션에 넣기 위해 원래 단일 제품의 1~5/6~10회 분할 대신, 승인한 짝 회차 1~2, 3~4, 5~6, 7~8, 9~10을 각 세션에 배정한다. 매 세션 각 버전에 새 DB와 볼륨을 만들고, 각각 유휴 관측 120초와 예열 Job 1개를 수행한다. 예열은 본 표본과 CV에서 제외한다. 세션당 최대 본 Job 16개와 예열 2개다. 정상 종료까지 3~5세션이면 별도 예열은 6~10개다. 앞 세션의 본 표본과 판정 기록을 다음 세션에서도 유지한다. 세션 전환은 성공 파일 및 DB 감사와 압축본 검증을 마친 뒤에만 진행한다.

이 세션 분할과 전환 방식 및 도구 커밋과 파일 해시는 실제 실행 전 plan에 고정한다. 이미지 빌드와 도구 준비는 측정 세션 밖에서 기록한다. 세션 시계에는 환경 기동, 유휴 관측, 예열, 본 실행과 사후 확인을 포함한다. 복원 및 자원 정리 제한은 별도로 둔다. 실패나 주입 불성립 뒤 성공 표본을 추가해 채우지 않는다.

## Metrics Collector 호환 범위

#95는 포함하지 않는다. `measure_local.py`의 자원 관측 루프와 목표 주기, Job 생성→DB 완료 시각, Backoff 및 슬롯 관측의 정의는 유지한다. 두 버전에 같은 Metrics Collector 파일을 사용하고 실행 계획에 각 파일 SHA-256을 기록한다. 다음 호환만 추가했다.

1. #93의 `result-recovery/<Attempt>-*/blender.log`도 기존 `attempt-<Attempt>-*/blender.log`와 같은 렌더 진입 문구로 확인한다.
2. 결과 생성 Attempt가 `current_attempt_id`와 달라도, 같은 Task와 실행 회차의 실제 시작 기록 및 `adopted_at`·파일 SHA-256을 확인해 검증한다. 활성 Attempt가 남은 완료 결과는 통과시키지 않는다.
3. 채택에 따른 `RESULT_SUPERSEDED` 중단은 실제 Lease 만료 후 회수와 구분한다. 해당 시간은 0이나 음수로 넣지 않고 해당 없음으로 남긴다. 먼저 Lease로 EXPIRED가 된 기존 이력은 원래 계산을 유지한다.
4. claim 응답의 작은 식별 정보로 Attempt의 Worker를 기억해, Worker 헤더가 없는 복구 API도 같은 통신 차단을 적용한다. claim의 복구 비밀값과 인증 헤더 및 파일 본문은 증거에 저장하지 않는다. DB 증거에서도 `recovery_secret_hash`를 제외한다.
5. 완료 후 실제 중단 확인 시각이 처음 기록되는 경우만 별도 허용한다. 기존 Job, Task, 결과 및 Attempt 이력의 다른 변경은 최종 감사에서 실패 처리한다.

지표가 없는 경우 0으로 대체하지 않는다. 최적 설정, 통계적 성능 합격이나 p95/p99를 판정하지 않는다. 실제 자원 관측 간격, 누락 및 시계 오차를 결과와 함께 공개해야 한다.

## 준비 검증과 남은 작업

두 제품의 Docker 빌드 중 `server:test`와 `worker:test`가 모두 통과했다. Pause 안전 검사 추가 후 Python 측정 회귀는 65개 실행 중 64개 통과와 1개 건너뜀이며, 건너뛴 항목은 Linux TIME_WAIT 전용 검사다. Node 게이트웨이 테스트는 8개가 통과했다. 전후 동시 충족, 과거 충족 뒤 규칙 이탈, 최대 10회, 복구 API 차단, 비밀값 비노출, 채택 결과 참조 및 실제 Lease 만료와 채택 중단 구분을 검증했다. 미완료 작업과 오래된 Heartbeat를 유휴 상태로 통과시키지 않는 검사도 포함했다.

이번 새 경로는 로컬 `data/measurement93-paired-20261106`이다. 입력, 두 제품 소스 압축본, Docker 빌드 로그, 런타임 및 이미지 해시를 보존했다. 실제 세션과 `execution-started.json`은 아직 만들지 않았다. C:는 준비 시작 약 26.59GiB였고 Docker 빌드 후 약 26.17GiB로 20GiB 이상이다. 실제 시작 시 다시 확인해야 한다. 기존 환경과 이전 결과는 유지했다.

도구는 [measure_paired93.py](../../scripts/measure_paired93.py)이며 `initialize`와 `run`을 분리했다. 도구 커밋과 깨끗한 작업 트리를 검사하고 전환 방식 및 예열과 세션 순서를 새 plan에 기록한 다음 한 번만 실행한다. 준비 테스트는 실제 Docker Job을 대신하지 않으며, 실제 전환과 전체 세션 수명 주기의 검증 결과는 실행 기록을 따른다.
