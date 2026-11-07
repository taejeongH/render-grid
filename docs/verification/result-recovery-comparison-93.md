# #93 변경 전후 소규모 실제 비교: 준비 단계 중단

이 문서는 첫 준비 실패의 기록이다. 이후 별도 승인을 받아 완료한 8 Job의 실제 비교는 [재실행 결과](result-recovery-comparison-retry-93.md)를 참조한다. 아래 원본과 해시는 변경하지 않았다.

이번 실행에서는 **실제 Job 0개**를 생성했다. 전용 PostgreSQL 준비 단계에서 실패했으며, 승인된 실패 시 중단 조건에 따라 재시도하지 않았다. 완료시간, 재렌더 회피, 채택 및 전송량의 변경 전후 수치는 없다. 기존 27회 측정과 합산하지 않는다.

## 고정한 비교 계획

[승인된 계획](https://github.com/taejeongH/render-grid/issues/93#issuecomment-6677686431)에 따라 다음 제품과 입력을 준비했다.

| 항목 | 값 |
| --- | --- |
| 변경 전 | `45e63638593734de7276f0be8dfb2d9e1c0506d7` — #94 포함 |
| 변경 후 | `b3151bae66de5f3e7f283ba6401ccff80bd1baaa` — PR #98 병합 제품 |
| 입력 SHA-256 | `2a6f3cffdec40e7d9fcba61f7e1bcf18169a4ab674910a6549d903974eedd64b` |
| 입력 설정 | 기존 불변 ZIP, 2프레임, 128×128, samples 2048, CPU FIXED 3스레드 |
| 도구 | Temurin 21.0.11+10, Blender 5.2.3 LTS |
| 실행 환경 | 같은 Windows 호스트의 네이티브 JVM, Worker 2개. OS CPU 할당량은 설정하지 않음 |
| 양쪽 공통 설정 | Heartbeat 2초, Lease 60초, claim 10초, 감지 주기 500ms |
| 전용 DB 이미지 | PostgreSQL 17.11, 이미지 digest는 증거 파일 참조 |
| 고정 순서 | 변경 전: 예열 → 정상 → 20초 중단 → 80초 중단, 이후 변경 후 동일 순서 |
| 상한 | 예열 2개와 비교 6개, 준비 포함 20분, Job 10분, C: 20GiB 이상, 원자료 5GiB 이하 |

씬과 텍스처는 수정하지 않았다. 두 버전의 서버 JAR와 Worker 배포물을 빌드했다. 제품별 산출물 해시는 [artifacts.json](evidence/result-recovery-93-comparison/artifacts.json)에 보존했다. #95 수집기는 사용하지 않았다.

## 실제 진행과 실패 원인

모든 시각은 UTC이다. 한국 시각은 9시간을 더한다.

1. `2026-11-06 05:26:15`에 준비 시간을 시작했다. 전체 종료 시각은 `05:46:15`로 고정했다.
2. 입력 및 수집기 해시와 순서를 [plan.json](evidence/result-recovery-93-comparison/plan.json)에 기록했다. 전용 DB 컨테이너는 `05:31:15`에 시작했다.
3. 초기 수집기는 컨테이너 내부의 기본 Unix 소켓을 이용해 `pg_isready`를 호출했다. 초기화용 임시 서버가 연결을 받자 준비 완료로 판단했다.
4. `05:31:35`에 초기화용 서버가 정상 종료되는 동안 `CREATE DATABASE after`가 실행됐다. DB 연결이 관리자 종료로 끊겼다. 로그에는 해당 SQL과 종료가 함께 기록되어 있다.
5. 예외 처리에서 측정을 중단했다. `05:31:37`에 전용 컨테이너가 종료됐다. 전체 준비 및 정리에 약 5분 22초가 걸렸다. Java 서버와 Worker를 시작하는 단계에는 도달하지 않았다.

이 실패는 제품의 렌더 결과 복구 실패가 아니라 **측정 준비 도구의 준비 완료 판정 오류**이다. 임시 서버는 Unix 소켓만 열었으며, 로그의 `listening on Unix socket`과 `CREATE DATABASE after` 직전의 종료가 근거다. 원본 [PostgreSQL 로그](evidence/result-recovery-93-comparison/postgres.log)와 [실패 결과](evidence/result-recovery-93-comparison/outcome.json)를 함께 보존했다.

| 검증 항목 | 실제 결과 |
| --- | --- |
| 예열 / 비교 Job | 0 / 0 |
| 실제 서버 20초 / 80초 중단 | 미실행 |
| Lease 만료 / 결과 채택 / 재렌더 | 미검증. DB 시각 조작 없음 |
| 원본과 최종 결과 해시 연결 | 결과 파일이 없어 미검증 |
| 제출 요청 수 / 전송량 | 제품 프로세스 미기동으로 측정 없음 |
| 자원 정리 | 전용 컨테이너 `exited`, 이 실행의 Java 및 Blender 프로세스 없음 |
| 보존 자료 | 약 108MiB. DB 자료, 입력 ZIP, 빌드 산출물, 실패 당시 수집기 원본 보존 |
| C: 여유 공간 | 준비 시작 약 27.58GiB, 중단 후 약 27.00GiB |

기존 개발 DB와 이전 실험 자료는 재사용하거나 삭제하지 않았다. 원자료는 로컬 `data/result-recovery-compare-d8bb25df` 디렉터리에 보존했다. 인증 정보가 있는 context와 DB 환경 파일은 Git에 포함하지 않는다. 컨테이너와 이미지 식별자는 [resource-state.txt](evidence/result-recovery-93-comparison/resource-state.txt), [postgres-image.txt](evidence/result-recovery-93-comparison/postgres-image.txt)에 기록했다.

## 도구 수정과 검증

중단 후 `compare_result_recovery.py`의 DB 준비 판정을 `pg_isready -h 127.0.0.1 -d before`로 수정했다. 초기화용 Unix 소켓 연결과 본 서버의 TCP 연결을 구분한다. 준비 실패가 반복되거나 전체 기한을 넘으면 Job 생성 전에 예외를 발생시킨다. 컨테이너 생성에 성공했을 때만 정리하도록 했다.

공용 게이트웨이는 요청 본문 크기와 응답 본문 크기를 기록한다. 결과 PUT 요청에는 본문 SHA-256도 기록한다. 인증 헤더나 claim 응답 본문은 저장하지 않는다. 바이트 수는 HTTP 본문 기준이며 헤더를 포함한 네트워크 전송량을 뜻하지 않는다.

`python -m unittest scripts.test_compare_result_recovery scripts.test_verify_result_recovery`의 **7개 테스트가 통과**했다. TCP 준비 전 실패 후 성공, 준비 대기 소진, 전체 기한 초과 차단을 검사했다. 로컬 HTTP 전달과 결과 본문 크기 및 해시도 검사했다. Worker 정리가 직접 시작한 프로세스 트리만 대상으로 하는지는 모의 프로세스로 검사했다. 첫 제한 환경 실행에서는 로컬 소켓 연결과 CIM 조회 권한으로 2개가 실패했으며, 필요한 권한으로 테스트를 실행해 통과했다.

**수정한 도구로 실제 DB 또는 렌더 비교를 다시 실행하지 않았다.** 당시 도구는 원자료의 `collector-as-run.py`, `gateway-as-run.py`로 별도 보존했으므로 plan의 해시는 중단 후 수정본과 다르다. 새 측정은 별도 실행 승인을 받은 뒤 새로운 원자료 경로와 해시로 시작해야 한다. 이번 결과로 성능 개선율이나 운영 설정의 적정성을 판단할 수 없다. 향후 계획한 조건별 n=1 비교가 완료되더라도 통계적 개선율이나 p95/p99를 주장할 수 없다.
