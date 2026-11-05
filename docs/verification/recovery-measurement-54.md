# #54 운영 초기값의 장애 복구·처리량·자원 측정

## 범위와 읽는 법

이 보고서는 [사용자가 확정한 본 측정](https://github.com/taejeongH/render-grid/issues/54#issuecomment-6645489352)의 결과를 기록한다. 제품 기준은 #55/PR #83이 병합된 main `36cceccb7ca3d100820ae1e002ddf212fc6c51eb`이다. 준비 PR #59의 [측정 정의](recovery-measurement-plan.md)를 실제 로그·예약·자원 수집에 연결했다. 제품 Java/웹 런타임, DB 마이그레이션, 업무 정책과 운영 설정은 변경하지 않았다.

2026-11-05(KST)에 본 측정 40회와 최종 파일 감사를 수행했다. Job 생성부터 완료까지의 중앙값은 정상 31.0초, Worker 종료 99.6초, 통신 단절 99.2초, 서버 재시작 109.6초였다.

장애 조건의 완료시간에는 Lease 만료를 기다리는 시간, Backoff와 다음 할당 대기가 포함된다. 서버 재시작은 보고 전송과 렌더 완료 시점에 따라 기존 권한 유지/만료 후 재할당으로 갈렸다. 이 수치를 순수 렌더링 속도나 운영 최적값으로 해석하지 않는다.

실제 Java Worker 2개와 Blender, 서버/Scheduler, PostgreSQL을 사용했다. 통신 게이트는 실제 요청의 연결만 끊고 성공 렌더 응답을 만들어내지 않는다. 정상·Worker 종료·통신 단절·서버 종료 후 재시작을 각각 10회, 총 40회 순차 실행했다. 프레임 수가 두 개인 고정 작업 하나의 비교이며 대규모 분산 시스템이나 여러 PC의 성능을 대표하지 않는다. 성능 합격선·p99·최적값을 정하거나 설정을 튜닝하지 않는다.

## 재현 환경과 실험 조건

- 전용 Compose 프로젝트는 `rendergrid-issue54`, 서버 포트 18054, 게이트 제어 포트 18057이다. 두 포트는 루프백에만 공개한다. PostgreSQL·서버 저장소·Worker 공간은 전용 named volume이며 기존 개발/검증 컨테이너와 `.env`를 공유하지 않는다.
- Heartbeat 10초, Lease 60초, OFFLINE 60초, 검사 fixed-delay 5초, 후보 배치 100개를 명시했다. 재시도 예산과 Backoff/jitter는 기존 제품 정책이다. #55의 단축 설정을 사용하지 않았다.
- Docker Desktop Linux VM의 12 CPU와 약 30.15 GiB를 같은 호스트의 두 Worker가 공유한다. 별도 Worker CPU/메모리 상한은 지정하지 않았다. 정확한 버전·CPU 정보·이미지 ID·입력 SHA-256은 [environment.json](evidence/recovery-measurement-54/environment.json)에 있다.
- 동일 ZIP의 `measurement.blend`, `선택 Scene`, 프레임 1~2, PNG, 256×256, Cycles CPU 2048 samples, adaptive sampling 비활성화를 모든 본 실행에 사용한다. [input.zip](evidence/recovery-measurement-54/input.zip)을 보관한다. 외부 상대 텍스처를 포함하며 프레임마다 별도 Blender 프로세스로 렌더한다.
- 각 실행 전에 두 Worker를 정지/재기동해 새 등록과 슬롯 준비를 확인한다. 서버는 서버 재시작 조건에서만 종료한다. Worker의 프로젝트 캐시는 없고 Attempt별 새 디렉터리를 사용하지만 호스트 파일 캐시·서버 JIT 상태까지 초기화하지 않는다. 네 조건의 시작 위치를 반복마다 순환하여 시간대/캐시 편향을 줄였고 실제 순서는 아래 개별 결과와 원시 디렉터리명에 기록했다.
- 작업 생성 직전부터 자원 수집을 시작한다. 생성→종료는 서버 DB 시각, 자원 창은 외부 도구의 생성 요청 직전→종료 상태 관찰까지다. 해시 검증과 다음 실행 준비는 자원 집계 창에서 제외한다.

| 조건 | 장애 주입/해제 방식 |
|---|---|
| 정상 | 장애 없음. 두 Worker의 동일 작업 완료를 관찰 |
| Worker 종료 | 프레임 1의 RUNNING 상태와 실제 Blender 프로세스를 확인한 뒤 그 Worker 컨테이너에 SIGKILL. 종료 코드/Running 상태를 확인. 이번 Job 동안 재기동하지 않음 |
| 통신 단절 | 같은 실행 단계에서 해당 Worker ID의 모든 서버 요청을 게이트가 소켓 종료로 차단. 약 90초 후 또는 Job 종료 후 정리 시 해제. 실제 차단 기간과 게이트 해제 시각을 보관. 다른 Worker·서버·DB 연결은 유지 |
| 서버 재시작 | 같은 실행 단계에서 서버 컨테이너만 SIGKILL. 종료 확인 후 10초 대기하고 같은 저장소/DB로 기동. 재기동 명령과 readiness 복귀를 각각 기록 |

장애 대상 프로세스의 PID/명령·이전 Attempt/Worker ID, 명령 시작과 확인은 실행별 `events.json`, 통신 차단/복귀와 실제 HTTP 결과는 `gateway.json`에 있다. `result.json`은 외부 장애 구간과 시계 표본, 완료/오류/제한 도달 상태를 기록한다. Job 생성 후 관찰 루프의 600초 제한은 도구의 중단 기준이며 SLA나 성능 합격 기준이 아니다. 제어 명령·HTTP·readiness·정리에는 별도 타임아웃이 있어 전체 준비/정리까지의 엄격한 600초 벽시계 상한을 뜻하지 않는다. 실패나 제한 도달을 정상 실행으로 바꿔 집계하지 않는다.

## 수집 계약과 불확실성

`measure_recovery.py`는 #55의 HTTP/Compose/DB 조회 보조 함수를 재사용하되 별도 Compose 파일·포트·프로젝트로 제한한다. 컨테이너 label을 확인한 뒤에만 종료한다. DB는 단일 SELECT로 Job/Task/Attempt/Worker/결과를 일관되게 읽고 약 1초마다 원본을 보관한다. 조회 실행 시간 때문에 정확한 1초 간격을 보장하지 않으며 각 요청 전후 시각을 남긴다. Task가 아직 이전 Attempt를 참조하는 PENDING 상태일 때 관찰한 `retry_available_at`만 B로 사용한다. 최종 스냅샷의 null을 정책값으로 채우지 않는다.

서버의 실제 logstash JSON 계약인 `worker_detection`·`attempt_detection`, `observed_at`, `result`, 관련 ID, `last_heartbeat_at`, `lease_expires_at`을 파싱한다. `recovered`는 커밋 후 남긴 기록이고 R은 DB의 EXPIRED `finished_at`이다. 이 구현의 D_attempt와 R은 같은 서버 `now`에서 나와 같은 시점이며 DB 마이크로초/로그 나노초 정밀도 차이가 있다. 그 차이를 별도 처리 비용으로 해석하지 않는다. 실제 Blender 종료와 논리적 권한 회수도 구분한다. 서버 로그의 기동/주기 검사는 별도 phase 필드가 없으므로 시각만으로 새 로그 스키마를 추정하지 않는다.

C도 DB에 보관된 COMPLETED `finished_at`이며 커밋 완료의 외부 실시간 시각과 동일하다고 주장하지 않는다. readiness 복귀는 도구가 health 응답을 확인한 시각이며, 모든 API가 실제로 재개된 최초 순간을 뜻하지 않는다.

외부 F는 명령 시작~확인 구간이다. 각 실행 전후 5회씩 호스트 요청 전후로 컨테이너 `date`를 조회해 시스템 시계의 offset 범위를 얻는다. Linux 컨테이너와 서버 JVM이 같은 시스템 시계를 쓴다는 환경에 한정하며, 조회 왕복시간을 포함한 보수적 offset 범위로 장애→감지/완료의 최솟값·최댓값을 계산한다. 이 범위는 통계적 신뢰구간이 아니다. 실행 중 관찰하지 못한 시계 점프나 Docker 내부 갱신 지연을 배제하지 않는다. 단조 시계 값은 같은 도구 프로세스 안에서만 비교한다.

자원은 `docker stats --no-trunc --format '{{json .}}'` 스트림의 컨테이너별 표본이다. CPU는 논리 CPU 하나를 100%로 보는 [Docker CLI 계산식](https://github.com/docker/cli/blob/v29.1.2/cli/command/container/stats_helpers.go#L159-L175)의 표시값을 사용하고 전체 용량 비교에서는 VM의 논리 CPU 12개로 나눈다. 물리 코어 수를 뜻하지 않는다. 메모리는 Linux Docker CLI가 캐시를 뺀 표시 사용량이며 JVM heap이나 Blender 단독 RSS가 아니다. [Docker 공식 설명](https://docs.docker.com/reference/cli/docker/container/stats/)에 맞춰 범위를 구분했다. 메모리 바이트 환산은 반올림된 CLI 표시값의 근사치이며 VM 총량은 환경 기록의 정확한 `MemTotal`도 제공한다. 같은 PC의 Worker Heartbeat 시스템 자원값은 합산하지 않는다. 스트림 원시 줄·수신 UTC/단조 시각을 보관하며 ANSI 제어문자와 빈 화면 갱신 줄을 처리한다.

자원 평균은 직전 표시값을 유지하는 시간 가중 계산이다. 5초 초과 공백과 정지/재기동 또는 미수신 중의 `0B / 0B` 표시를 보간하거나 실행 표본에 포함하지 않는다. 실행 중 관측된 적분, 전체 관찰 창, 컨테이너별 유효 구간/표시 횟수/미수신 표시 수/최대 간격/공백을 같이 제공한다. 반복 표시된 캐시값은 독립된 새 측정이라고 주장하지 않는다. CPU 비교 그림의 값은 **관측된 Worker core-seconds / 전체 창 / 논리 CPU 12개**이며 공백을 채운 완전한 호스트 활용률이 아니다. 메모리 평균은 실행 표본의 유효 구간 평균이고, 정지한 Worker의 전체 창 평균과 혼동하지 않는다.

## 비교 결과

총 40회 중 40회 완료했다. 유효 자원 수집은 40/40회다. 실패·미완료·수집 오류 실행을 성공으로 대체한 경우는 없다. 아래 수치는 **중앙값 (최솟값~최댓값)**이다. 처리량은 이 고정 2프레임 Job의 생성→종료 구간 기준이며 지속 부하의 최대 처리량이 아니다.

| 조건 | 실행/완료 | 완료시간(s) | 처리량(frame/s) | 관측 Worker CPU / 12 CPU(%) | 관측 Worker RAM / 창(MiB) | RAM / VM 총량(%) |
|---|---|---|---|---|---|---|
| 정상 | 10/10 | 31.030 (28.988~34.823) | 0.06448 (0.05743~0.06899) | 68.03 (65.74~71.88) | 322.57 (313.90~332.23) | 1.045 (1.017~1.076) |
| Worker 종료 | 10/10 | 99.626 (98.358~102.239) | 0.02008 (0.01956~0.02033) | 22.19 (19.59~25.74) | 115.04 (111.50~118.58) | 0.373 (0.361~0.384) |
| 통신 단절 | 10/10 | 99.187 (98.490~101.664) | 0.02016 (0.01967~0.02031) | 33.07 (30.48~38.32) | 228.44 (222.36~238.53) | 0.740 (0.720~0.772) |
| 서버 재시작 | 10/10 | 109.644 (35.318~111.543) | 0.01824 (0.01793~0.05663) | 39.42 (35.61~68.87) | 262.06 (236.63~338.32) | 0.849 (0.766~1.096) |

![실행별 완료시간과 관측 Worker CPU](evidence/recovery-measurement-54/comparison.png)

CPU/RAM 열은 Worker 두 컨테이너에서 **관측된 적분을 전체 외부 관찰 창으로 나눈 값**이다. 정지 표시·수집 공백을 임의로 채우지 않았다. 따라서 완전한 시스템 활용률이나 두 Worker의 예약 용량을 뜻하지 않는다. 컨테이너별 실행 구간 평균·peak·유효 구간과 서버/DB/게이트 값은 `analysis.json`의 `resources.containers`에 있다. 복구를 기다리는 창이 길어지면 CPU 비율이 낮아질 수 있으며, 낮은 비율만으로 렌더 계산 효율이나 운영 설정의 우열을 판정하지 않는다.

조건별 모든 종료 상태와 수집 유효 여부는 `analysis.json`의 실행별 기록에서 확인할 수 있다.

| 조건 | 완료 Attempt 표본 수 | Worker 보고 실행시간(s), 중앙값 (최소~최대) | 전체 Attempt 중 서버 실행시간 미수신 수 |
|---|---|---|---|
| 정상 | 20 | 23.588 (21.472~27.382) | 0 |
| Worker 종료 | 20 | 12.431 (10.869~14.655) | 10 |
| 통신 단절 | 20 | 18.017 (11.038~27.638) | 10 |
| 서버 재시작 | 20 | 22.905 (13.184~29.947) | 13 |

Worker 실행시간은 준비·다운로드·압축 해제부터 프로세스 종료까지다. 같은 Job의 두 Attempt는 독립 실험 두 번이 아니며, 같은 호스트에서의 CPU 경쟁과 재실행 경로가 다르다. 강제 종료나 통신 실패로 서버에 보고되지 않은 값은 null로 유지한다. 로컬 `report.json`은 별도 원본으로 보관하며 서버 보고 성공과 동일하게 취급하지 않는다.


## 복구 구간

다음 표도 중앙값 (최솟값~최댓값)이며 서버 내부 시각 구간이다. n은 **EXPIRED Attempt 수**다. 같은 서버 재시작에 영향을 받은 두 Task를 독립 실행 두 번으로 세지 않는다.

| 조건 | n | L→R(s) | R→B Backoff(s) | B→A 할당 대기(s) | R→A(s) |
|---|---|---|---|---|---|
| 정상 | 0 | 해당 없음 | 해당 없음 | 해당 없음 | 해당 없음 |
| Worker 종료 | 10 | 2.863 (0.368~4.684) | 11.228 (10.151~11.875) | 6.191 (3.814~8.802) | 17.258 (15.402~19.798) |
| 통신 단절 | 10 | 1.908 (0.206~4.697) | 10.999 (10.064~11.877) | 7.118 (3.617~9.509) | 18.200 (15.393~19.973) |
| 서버 재시작 | 13 | 3.784 (1.797~4.867) | 11.400 (10.042~11.949) | 5.155 (3.609~7.684) | 16.296 (15.218~18.334) |

외부 F에서 계산한 지연은 명령 전후와 시계 조회 오차를 포함한 **중앙값의 가능한 구간**이다. 통계적 신뢰구간이 아니다. Worker 감지와 Attempt 감지는 다르며, 권한이 유지돼 만료가 없으면 해당 감지 지연은 해당 없음이다. 개별 최솟값/최댓값은 실행별 `analysis.json`에 보존했다.

| 조건 | F→Worker 감지(s), n | F→Attempt 감지(s), n | F→Job 완료(s), n |
|---|---|---|---|
| 정상 | 해당 없음, 0 | 해당 없음, 0 | 해당 없음, 0 |
| Worker 종료 | 60.466~62.137, 10 | 60.474~62.144, 10 | 89.457~90.882, 10 |
| 통신 단절 | 60.607~61.040, 10 | 60.614~61.047, 10 | 90.884~91.333, 10 |
| 서버 재시작 | 해당 없음, 0 | 61.197~62.794, 13 | 99.116~100.738, 10 |

서버 재시작 10회에서 EXPIRED가 0/1/2개인 실행은 각각 3/1/6회다. 기존 권한으로 완료된 경로와 만료 후 재할당된 경로를 함께 보존했다. 종료 확인→readiness 복귀는 24.821 (21.594~26.312)초였다. 재기동 중 보고 전송의 성공/실패와 렌더 완료 시점이 겹치는 방식에 따라 경로가 달라졌으며, 재시작하면 항상 권한을 잃거나 항상 유지한다고 결론내리지 않는다.

| 서버 재시작 경로 | 실행 수 | 완료시간(s), 중앙값 (최소~최대) |
|---|---|---|
| 두 기존 Attempt 유지 | 3 | 36.403 (35.318~37.648) |
| 하나 만료 후 재할당 | 1 | 100.680 (100.680~100.680) |
| 둘 만료 후 재할당 | 6 | 110.300 (109.439~111.543) |

서버 재시작의 전체 중앙값이 두 경로 사이에 놓일 수 있으므로, 그 중앙값만으로 대표적인 한 실행을 가정하지 않는다.

게이트가 기록한 실제 통신 차단 기간은 90.697 (90.077~91.264)초다. nominal 90초와 실제 제어/종료 정리 시각을 구분한다.

할당 전 예약을 보존하지 못한 EXPIRED Attempt 수: 0. 서버의 R과 D_attempt 차이는 같은 `now`의 저장 정밀도 차이로 해석하며 별도 복구 처리 성능값으로 발표하지 않는다.

시계 조회 표본은 400개다. 실행별 offset 범위를 모두 포함한 범위는 -0.130289~0.416342초다. 실제 오차를 그 중앙값으로 보정하지 않았다. 커밋 후 복구 로그의 error 결과는 0개다.

취소·예산 소진과 제어된 경합은 #55의 기능 검증 근거를 유지한다. 이 40회의 반복 조건에 추가하지 않았다.

실제 분기의 예로, [04번 게이트 기록](evidence/recovery-measurement-54/runs/04-server_restart-01/gateway.json)에는 기존 Attempt 17/18의 로그·실행 보고·출력 업로드가 `ECONNREFUSED`를 받은 기록이 있고 두 Attempt가 만료 후 교체됐다. [13번 기록](evidence/recovery-measurement-54/runs/13-server_restart-04/gateway.json)에는 일시적인 Heartbeat 연결 실패 후 기존 Attempt의 요청이 성공했고 권한을 유지한 채 완료됐다. 수치만으로 재시작이 항상 동일한 복구 경로를 만든다고 설명하지 않는다.

## 결과 정합성과 환경 보존

각 완료 파일은 PNG 식별자·크기·다운로드 SHA-256과 서버 보관 원본 SHA-256을 대조한다. 전 실험 종료 후에는 사전 확인 및 이전 본 실행의 성공 파일 모두를 다시 읽어 해시·크기·확정 Attempt 대응이 유지되는지 검사한다. 스냅샷에서 활성 Attempt 최대 1개, 완료 Task와 단일 확정 결과, 현재 소유권, 공유 재시도 예산과 Job/Task 집계를 검사한다.

이 측정의 정합성 확인은 INV-001/002/003/005/006/007의 관찰 증거를 보강한다. INV-004 취소 금지와 완료/취소/Heartbeat/복구의 양쪽 선행 순서는 [#55의 제어된 PostgreSQL 시험 및 실제 기능 검증](full-recovery-55.md)을 참조한다. 이 40회만으로 모든 경합 순서를 재검증했다고 주장하지 않는다.

최종 감사에서 Task 86개, Attempt 121개, 확정 결과 86개의 상태·소유권과 보관/다운로드 파일을 확인했다. 본 측정 결과는 80개이며 사전 확인 결과 6개를 분리했다. 이전 성공 파일 86개의 해시·크기·확정 Attempt 대응을 전 실험 후 다시 확인했다. [final-audit.json](evidence/recovery-measurement-54/final-audit.json)을 따른다.

기존 컨테이너 28개 중 28개의 기동/종료 상태·시각·재시작 횟수가 동일했다. [보존 비교](evidence/recovery-measurement-54/preservation-check.json)에 RenderGrid 상세와 전체 개수를 기록했다. 기존 개발 DB의 전체 바이트 비교는 수행하지 않았다. 전용 측정 볼륨/파일과 기존 개발·#55 환경은 보존했다.

Worker 강제 종료 10회 중 10회에서 원본 Blender 로그의 렌더 호출 진입 직전 표식과 저장 완료 표식 부재를 확인했다. [진입 확인](evidence/recovery-measurement-54/killed-render-entries.json)과 [원본 파일 목록](evidence/recovery-measurement-54/worker-report-sources.json)을 연결했다. 이는 특정 샘플링 단계에 대한 계측은 아니다.

성공 실행 86개의 원본 `execution.json`에서 CYCLES CPU·256×256·100%·2048 samples·PNG 설정과 프레임 1~2를 확인했다. [실제 렌더 설정](evidence/recovery-measurement-54/verified-render-settings.json)에 Attempt/Task/Job ID와 함께 기록했다.


## 사전 확인과 도구 검증

사전 확인은 본 표본에서 분리했다. 최초 입력 업로드는 서버 readiness 대기 누락으로 연결이 종료됐고, 최초 정상 사전 실행 진입은 Worker 컨테이너 최초 생성 전의 stop 요청으로 중단됐다. 보존된 입력을 재사용하고 readiness/컨테이너 생성 순서를 보완했다. 이후 정상/Worker 종료 사전 렌더는 완료됐지만 초기 Docker 스트림 파서가 ANSI 지시문 또는 빈 갱신 줄을 처리하지 못했다. 이 두 사전 실행의 자원 수집은 유효하지 않으며 본 표본으로 세지 않는다. 파서를 보완한 통신 단절 사전 실행에서 자원·로그·예약 연결을 확인한 뒤 본 측정을 시작했다. 원시 사전 기록과 [pilot-notes.json](evidence/recovery-measurement-54/pilot-notes.json)을 보존한다.

`python -B -m unittest discover -s scripts -p 'test_*measurement.py' -v`에서 17개 통과했다. 기존 스냅샷 분석 테스트 8개에 실제 Docker 스트림 제어문자/빈 줄, 단위, 정지 표시, 시간 가중/공백, 시계 불확실성, 병합된 #55 로그 계약, 예약/같은 Task·실행 주기 연결, 누락·중복 감지, 소유권/예산 감사와 소표본 집계 테스트를 추가했다. 제품 소스 변경이 없어 전체 기능 시험은 재실행하지 않았다. 최신 서버/Worker 이미지 빌드 과정의 `:server:test :worker:test`는 통과했다. matplotlib 3.10.7로 비교 그림을 생성한다.

## 재현 명령과 원시 자료

Docker Desktop, Python 3.11 이상과 기존 게이트용 Node 이미지 `rendergrid-issue55-web`이 필요하다. 게이트 이미지는 #55의 `scripts/compose.recovery.yaml`에서 web을 빌드해 준비할 수 있다. 그림 생성에만 matplotlib가 필요하며 수집/분석은 표준 라이브러리만 사용한다. 아래 준비는 동일 프로젝트의 컨테이너·볼륨·비밀 파일이 있으면 중단하며, 기존 환경을 삭제하지 않는다.

```powershell
python -B scripts/measure_recovery.py --prepare
docker compose -p rendergrid-issue54 --env-file data/measurement54/.env -f scripts/compose.measurement.yaml build server worker-1
docker compose -p rendergrid-issue54 --env-file data/measurement54/.env -f scripts/compose.measurement.yaml up -d --no-build postgres server gateway
docker compose -p rendergrid-issue54 --env-file data/measurement54/.env -f scripts/compose.measurement.yaml create --no-build worker-1 worker-2
python -B scripts/measure_recovery.py --fixture
python -B scripts/measure_recovery.py --pilot normal
python -B scripts/measure_recovery.py --pilot worker_kill
python -B scripts/measure_recovery.py --pilot network
python -B scripts/measure_recovery.py --start-index 0 --count 40
python -B scripts/analyze_recovery_runs.py --root data/measurement54 --output data/measurement54/analysis.json
```

재개 시 prepare/fixture를 반복하지 않고 원시 디렉터리와 마지막 완료 인덱스를 확인해 `--start-index`·`--count`를 지정한다. 기존 실행 디렉터리는 덮어쓰지 않는다. 오류 실행을 숨기거나 다른 성공 실행으로 같은 번호를 대체하지 않는다. 공개 원시 기록의 `.jsonl.gz`/`.log.gz`는 gzip 해제 없이 분석기가 읽을 수 있다.

공개 자료와 **동일한 ZIP 바이트**로 재현하려면 새 환경의 `--fixture` 실행 전에 공개 `input.zip`을 `data/measurement54/project.zip`으로 복사한다. 기존 파일이 있으면 덮어쓰지 않는다. `--fixture`는 이미 있는 ZIP을 업로드하며, ZIP이 없을 때만 Blender 입력을 새로 생성한다. 새로 생성한 blend의 바이트가 달라지면 별도 입력 해시의 실험으로 기록한다.

```powershell
python -B scripts/analyze_recovery_runs.py --root docs/verification/evidence/recovery-measurement-54 --output data/measurement54/reproduced-analysis.json
python -B scripts/plot_recovery_measurement.py data/measurement54/reproduced-analysis.json data/measurement54/reproduced-plot.png
```

공개 자료는 비밀 env를 제외한 입력 ZIP, 실행별 원시 DB/이벤트/게이트/로그/자원과 출력 PNG, 분석, 환경/보존 감사로 구성한다. 압축 전 원본 해시는 `raw-sources.json`, 공개 파일의 바이트 수·SHA-256은 `manifest.json`에 둔다. 실제 저장소와 볼륨·비공개 설정은 로컬 `data/measurement54`와 전용 Compose에 보존하며 자동 삭제하지 않는다.

공개화 도구 `export_measurement_evidence.py`의 입력은 완료된 `runs/`, `summary.json`, `project.zip`, `preserved-before.json`과 원래 전용 환경이다. 추가로 운영자가 기록한 `pilot-notes.json`, 수집 파일 해시를 담은 `collector-sources.json`(`files`는 스크립트 이름→SHA-256), 전체 도구의 `tool-sources.json`(원본/개행 정규화 SHA-256·크기), 실제 테스트 출력 `unit-tests.txt`를 요구한다. 각 구조의 실제 예시는 공개 디렉터리에 있다. 이 메타데이터는 수집 루프가 자동 생성한 것이라고 주장하지 않으며, 새 실험에는 새 기록을 제공해야 한다. 기존 실험의 성공 메모·해시·테스트 출력을 다른 실행의 것으로 복사하지 않는다. 수집/분석 자체는 이 추가 공개화 메타데이터에 의존하지 않는다.

```powershell
python -B scripts/export_measurement_evidence.py --root data/measurement54 --output docs/verification/evidence/recovery-measurement-54
```

위 공개화 명령은 기존 출력 디렉터리가 있으면 중단한다. 비교 그림은 별도로 생성하며, 추가 파일이나 최종 도구 메타데이터를 반영한 뒤 manifest를 다시 계산했다. 공개 파일 871개의 해시·압축 전 원본·실제 렌더 설정·비밀값 미포함을 검사했고, Git 인덱스에 등록된 바이트도 같은 manifest로 확인했다. 준비 단계의 로그 파서 문제와 공개 도구의 콘솔 건수 표시 변수 재사용 문제는 수정 후 검증했다. 후자의 표기 오류는 86개 파일의 실제 감사 기록이나 40회 측정값을 변경하지 않았다.

## 후속 판단과 한계

- 합격 기준·운영값 변경은 이 측정에서 정하지 않는다. #27은 Heartbeat/Lease, #32는 재시도/Backoff, #57은 검사 설정 후보 판단에 같은 원시 근거를 재사용한다. 이 측정만으로 최적 설정이나 성능 SLA를 주장하지 않는다.
- 10회씩의 동일한 작은 작업, 한 Linux VM·한 호스트, 순차 실행이다. 네트워크는 애플리케이션 게이트의 단절 주입이며 실제 장비/인터넷 장애가 아니다. Worker 프로세스는 SIGKILL, 서버는 10초 대기 후 재기동이라는 구체적인 조건이다.
- 입력 선택의 사전 확인·예열과 본 표본을 분리했지만 OS 캐시, JVM 재기동과 JIT, 기존 유휴 검증 컨테이너/호스트의 다른 부하, DB 폴링·게이트·Docker 자원 수집 비용의 영향을 제거하지 않았다. 수집기를 끈 대조 실험을 추가 수행하지 않았다.
- Task 2개이므로 Lease 만료·Backoff·다음 claim을 기다리는 비용이 완료시간을 크게 차지할 수 있다. 자원 비율이 낮다는 사실만으로 Worker 효율이 나쁘거나 배치·주기를 바꿔야 한다고 결론내리지 않는다.
- 장애는 RUNNING과 Blender 프로세스가 확인된 초기 단계에 주입했다. 마지막 Heartbeat의 임의 위상을 고르게 표집하거나 Cycles의 특정 샘플링 단계로 고정하지 않았다. 감지 지연 분포를 자연 장애의 평균이나 최악 시간으로 확대하지 않는다.
- 검사 소요시간·후보 적체·DB 쿼리/잠금 대기·일반 API 지연·OFFLINE 오판의 설정별 비교는 #57의 후속 범위다. 본 실험에서 관찰하지 않은 자연 장애, 장기 안정성, 다중 Scheduler와 대규모 부하는 검증 범위가 아니다.

## 실행별 원시 값

| 실행 | 조건 | Job | 상태 | 완료(s) | frame/s | CPU(%) | RAM(MiB) | EXPIRED |
|---|---|---|---|---|---|---|---|---|
| 01-normal-01 | 정상 | 4 | completed | 30.443 | 0.06570 | 67.46 | 316.34 | 0 |
| 02-worker_kill-01 | Worker 종료 | 5 | completed | 99.109 | 0.02018 | 20.61 | 114.11 | 1 |
| 03-network-01 | 통신 단절 | 6 | completed | 98.969 | 0.02021 | 33.33 | 227.94 | 1 |
| 04-server_restart-01 | 서버 재시작 | 7 | completed | 110.456 | 0.01811 | 38.22 | 258.64 | 2 |
| 05-worker_kill-02 | Worker 종료 | 8 | completed | 99.552 | 0.02009 | 21.81 | 111.71 | 1 |
| 06-network-02 | 통신 단절 | 9 | completed | 99.376 | 0.02013 | 32.81 | 224.56 | 1 |
| 07-server_restart-02 | 서버 재시작 | 10 | completed | 111.543 | 0.01793 | 41.52 | 267.65 | 2 |
| 08-normal-02 | 정상 | 11 | completed | 32.713 | 0.06114 | 70.87 | 324.91 | 0 |
| 09-network-03 | 통신 단절 | 12 | completed | 100.192 | 0.01996 | 35.31 | 232.98 | 1 |
| 10-server_restart-03 | 서버 재시작 | 13 | completed | 100.680 | 0.01986 | 35.61 | 236.63 | 1 |
| 11-normal-03 | 정상 | 14 | completed | 32.464 | 0.06161 | 70.52 | 332.23 | 0 |
| 12-worker_kill-03 | Worker 종료 | 15 | completed | 100.059 | 0.01999 | 23.89 | 116.32 | 1 |
| 13-server_restart-04 | 서버 재시작 | 16 | completed | 36.403 | 0.05494 | 66.49 | 334.80 | 0 |
| 14-normal-04 | 정상 | 17 | completed | 34.823 | 0.05743 | 71.88 | 329.19 | 0 |
| 15-worker_kill-04 | Worker 종료 | 18 | completed | 100.163 | 0.01997 | 23.19 | 114.48 | 1 |
| 16-network-04 | 통신 단절 | 19 | completed | 101.664 | 0.01967 | 35.69 | 230.08 | 1 |
| 17-normal-05 | 정상 | 20 | completed | 32.775 | 0.06102 | 70.69 | 326.91 | 0 |
| 18-worker_kill-05 | Worker 종료 | 21 | completed | 102.239 | 0.01956 | 25.74 | 118.58 | 1 |
| 19-network-05 | 통신 단절 | 22 | completed | 100.649 | 0.01987 | 38.32 | 238.53 | 1 |
| 20-server_restart-05 | 서버 재시작 | 23 | completed | 37.648 | 0.05312 | 68.87 | 338.32 | 0 |
| 21-worker_kill-06 | Worker 종료 | 24 | completed | 99.700 | 0.02006 | 22.58 | 118.15 | 1 |
| 22-network-06 | 통신 단절 | 25 | completed | 101.640 | 0.01968 | 35.55 | 232.48 | 1 |
| 23-server_restart-06 | 서버 재시작 | 26 | completed | 35.318 | 0.05663 | 66.19 | 333.61 | 0 |
| 24-normal-06 | 정상 | 27 | completed | 31.617 | 0.06326 | 68.28 | 325.82 | 0 |
| 25-network-07 | 통신 단절 | 28 | completed | 98.997 | 0.02020 | 31.92 | 228.94 | 1 |
| 26-server_restart-07 | 서버 재시작 | 29 | completed | 109.849 | 0.01821 | 38.46 | 260.16 | 2 |
| 27-normal-07 | 정상 | 30 | completed | 29.753 | 0.06722 | 66.91 | 314.58 | 0 |
| 28-worker_kill-07 | Worker 종료 | 31 | completed | 100.612 | 0.01988 | 23.03 | 116.82 | 1 |
| 29-server_restart-08 | 서버 재시작 | 32 | completed | 110.403 | 0.01812 | 40.38 | 263.95 | 2 |
| 30-normal-08 | 정상 | 33 | completed | 30.086 | 0.06648 | 67.79 | 320.22 | 0 |
| 31-worker_kill-08 | Worker 종료 | 34 | completed | 98.403 | 0.02032 | 19.59 | 111.50 | 1 |
| 32-network-08 | 통신 단절 | 35 | completed | 98.734 | 0.02026 | 30.48 | 222.36 | 1 |
| 33-normal-09 | 정상 | 36 | completed | 29.643 | 0.06747 | 66.81 | 313.90 | 0 |
| 34-worker_kill-09 | Worker 종료 | 37 | completed | 98.358 | 0.02033 | 20.28 | 115.60 | 1 |
| 35-network-09 | 통신 단절 | 38 | completed | 98.490 | 0.02031 | 31.23 | 223.00 | 1 |
| 36-server_restart-09 | 서버 재시작 | 39 | completed | 109.439 | 0.01827 | 36.95 | 253.19 | 2 |
| 37-worker_kill-10 | Worker 종료 | 40 | completed | 98.738 | 0.02026 | 21.01 | 114.19 | 1 |
| 38-network-10 | 통신 단절 | 41 | completed | 98.546 | 0.02030 | 31.80 | 225.55 | 1 |
| 39-server_restart-10 | 서버 재시작 | 42 | completed | 110.198 | 0.01815 | 37.97 | 257.85 | 2 |
| 40-normal-10 | 정상 | 43 | completed | 28.988 | 0.06899 | 65.74 | 315.06 | 0 |
