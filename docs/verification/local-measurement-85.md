# #85 공통 도구 구현과 공간 사전 차단 검증

## 현재 결과

2026-11-05(KST) [기본안 승인](https://github.com/taejeongH/render-grid/issues/85#issuecomment-6649628558)에 따라 도구를 구현했다. 기준 제품 코드는 main `36cceccb7ca3d100820ae1e002ddf212fc6c51eb`이며 기존 PR #87 브랜치에 이어 작업한다. 선택 근거와 비교 설계는 [계획 문서](../proposals/85-local-measurement.md), 지표 정의와 한계는 [측정 준비 문서](recovery-measurement-plan.md)를 참조한다.

**실제 동일 버전 사전 실험은 공간 부족으로 시작하지 않았다.** Docker의 `wsl/disk/docker_data.vhdx`와 `wsl/main/ext4.vhdx`가 C:에 있음을 확인했다. 해당 드라이브와 이번 workspace 결과 경로의 실제 여유는 약 8.1GiB이며 최소 20GiB 조건을 충족하지 못했다. 컨테이너 내부의 약 930G 여유와 혼동하지 않았다.

실제 `pilot` 진입점은 종료 코드 2로 차단됐다. `.env`, 실행 잠금, 이미지 빌드, 새 컨테이너, 입력 생성, Job을 만들지 않았다. 기존 컨테이너 33개의 ID/실행 상태/시작·종료 시각/재시작 횟수가 전후 동일했다. Compose label로 확인한 실행 중 이전 시험 컨테이너 9개도 중지하지 않았다. 따라서 복원할 상태 변경은 없었다. 기존 파일/이미지/볼륨 삭제, prune, VHDX 이동, 임계값 완화는 수행하지 않았다. 공개 가능한 작은 결과는 [사전 확인 요약](evidence/local-measurement-85.json)에 있고, 개인 경로와 전체 컨테이너 목록은 ignored `data/issue85/`에만 남겼다.

## 도구와 실행 흐름

Python 3.11 이상 표준 라이브러리, Docker Compose가 필요하다. 게이트 계약 테스트에는 Node 22 이상이 필요하다. Python/Node 패키지를 추가하지 않았다. 제품 Java/웹/DB 마이그레이션과 기존 개발 Compose는 변경하지 않았다.

| 파일 | 역할 |
|---|---|
| `scripts/measurement85.json` | 승인 링크, 자원/입력, 고정 7 Job 순서, 수집 간격과 상한. 이번 pilot은 이 프로필만 허용 |
| `scripts/compose.measurement.yaml` | Worker별 CPU 3/6GiB, 서버 2/4GiB, DB 1/2GiB, 게이트 0.5/512MiB. 메모리와 memory+swap 한도를 같게 설정. 전용 DB/저장/Worker 볼륨, 루프백 포트 사용 |
| `scripts/measurement_fixture.py` | 고정 PNG 입력 생성기. FIXED 3스레드 등 설정을 저장 후 다시 읽어 진단. 실제 생성은 미실행 |
| `scripts/measurement_gateway.mjs` | 파일 요청/응답 스트리밍, 요청 경계/상태/Worker·Attempt 식별자만 기록. 차단 시 대상의 진행 중 연결도 종료. 인증 헤더와 원본 본문 미기록 |
| `scripts/measure_local.py` | 공간 사전 확인, 단일 세션 준비/수집/장애/정리, 오프라인 요약과 압축본/해시. 같은 세션 자동 재개·성공 표본 채우기 없음 |
| `scripts/test_measure_local.py`, `scripts/test_measurement_gateway.mjs` | 공간 차단, 예산, 이력 보존, 복원 실패, 스트리밍/단절 계약 검증 |

`pilot`은 먼저 결과 드라이브와 실제 Docker 저장 위치의 여유를 모두 확인한다. 통과하면 깨끗한 Git 작업 트리, Docker CPU/메모리, 프로젝트/포트 중복을 검사하고 기존 컨테이너 상태를 저장한다. `rendergrid-issue17`, `rendergrid-issue54`, `rendergrid-issue55`라는 정확한 Compose project label을 가진 실행 중 컨테이너만 ID로 중지한다. 개발 프로젝트 `render-grid`와 타 프로젝트는 대상이 아니다. 오류가 나도 중지를 시도한 ID를 복원하고 나머지 컨테이너 상태 변화도 검사한다.

고유 프로젝트명으로 이미지를 빌드하고 5개 서비스를 기동한다. 빌드는 측정 창 밖에서 수행한다. 이미지 ID/RepoDigests, Java/Blender/PostgreSQL/Node 버전, 호스트/전원/WSL 정보와 실제 자원 한도를 기록한다. 제품 런타임은 기존 설정을 사용하며 스레드 수는 측정 입력에만 저장한다. 입력 ZIP은 한 번 생성하고 파일 순서/ZIP 메타데이터를 고정해 해시를 보존한다. 동일 생성물의 ZIP 재포장 바이트 일치는 검증했지만 Blender가 생성한 `.blend` 자체의 반복 생성 바이트 동일성을 주장하지 않는다.

유휴 2분 관찰 뒤 예열 1회 → 정상 3회 → Worker 종료/75초 통신 차단/서버 5초 종료 후 재기동을 각 1회 수행하도록 고정했다. 정상 반복 사이에는 프로세스를 재시작하지 않는다. Worker 종료 뒤에는 해당 Worker를 복귀시킨 뒤 다음 실행의 새 ID/유효 Heartbeat/슬롯을 기다린다. 렌더 진입은 시작 API 상태가 아닌 해당 Attempt 원본 로그로 확인한다. 주입 전 종료/수집 실패/시간 초과 시 추가 Job을 실행하지 않는다.

Job 10분, 주입/복귀 확인 2분, 세션 60분, 원시 자료 5GiB, 여유 20GiB 조건을 검사한다. 긴 외부 명령은 제한 시간과 자료 증가량을 확인하며 종료한다. 수집은 자원 2초/상태 1초를 목표로 하되 Docker/CIM 조회 시간이 포함되므로 정확한 주기를 보장하지 않는다. 실제 요청/수신 시각과 공백을 남긴다. 상한 도달 뒤에는 새 작업 없이 해제/중지/복원을 별도 정리 제한 안에서 시도한다. 정리 오류는 `cleanup.json`과 세션 실패로 남긴다. 볼륨과 실패 자료는 자동 삭제하지 않는다.

## 재현 명령

저장소 루트에서 실행한다. 아래 경로는 예시이며 이미 시작한 세션 경로를 재사용하지 않는다. 현재 PC에서는 공간 조건을 해결하기 전 `pilot`이 차단되는 것이 정상이다.

```powershell
$measurementRoot85 = Join-Path (Get-Location) 'data/measurement85-session-001'
python -B scripts/measure_local.py preflight --root $measurementRoot85
python -B scripts/measure_local.py pilot --root $measurementRoot85
```

Windows 기본 Docker WSL 디렉터리의 VHDX를 탐색한다. 저장 위치를 이동했거나 자동 탐색 범위 밖이면 **실제 위치를 확인한 뒤** `--docker-storage-path`로 전달한다. 여러 저장 파일시스템이면 옵션을 반복한다. Linux는 `docker info`의 DockerRootDir을 사용한다. 원격 Docker context의 저장 경로를 로컬 드라이브 여유로 대체해서는 안 된다. 자동 탐색이 불가능하면 실행을 차단한다.

`pilot`은 빌드/시험 컨테이너 일시 중지/전용 장애 주입까지 포함한다. `preflight`는 작은 결과 파일과 읽기 전용 목록만 남긴다. 같은 세션의 두 번째 `pilot`은 거부된다. 실행 규모를 늘리거나 임계값을 낮춘 프로필도 거부한다. #86의 작은 runner 프로필/워크플로는 별도 승인/구현 범위다.

완료 또는 실패 후 분석/압축 명령은 다음과 같다. `pilot`도 정리 후 이 처리를 시도한다. 기존 압축본은 덮어쓰지 않으므로 자동 생성됐다면 `archive`를 반복하지 않는다.

```powershell
python -B scripts/measure_local.py analyze --root $measurementRoot85
python -B scripts/measure_local.py archive --root $measurementRoot85
```

`raw.tar.gz`에 비공개 원본과 파일별 manifest를 보관한다. `.env` 계열과 실행 잠금은 제외한다. `archive.json`은 압축본 SHA-256/크기/논리 위치와 30일 뒤 검토일을 담는다. 재분석 뒤에는 기존 압축본을 변경하지 말고 새 결과와 원본 해시의 연결을 따로 보존한다. 원본이나 압축본을 자동 삭제하지 않는다. 공개할 요약에서는 개인 경로/오류 내용을 확인해 제거해야 하며 원시 로그/DB/이미지 전체를 Git에 추가하지 않는다.

## 수집과 해석 범위

DB는 Job 범위의 한 SELECT로 일관 읽기한다. run마다 Job/Task/Attempt/Worker 대응을 유지하며 예약 B는 할당 전에 관찰한 값만 사용한다. B가 없으면 Backoff 분해는 null이다. 서버 구조화 감지 로그의 D와 최종 DB의 R/L/A를 대조할 수 있게 보존한다. 호스트/서버/Worker/DB의 전후 시계 경계를 기록하고 외부 장애와 서버 감지 차이는 오차 구간으로 계산한다. 시계 수집 실패는 기록하고 정확한 지연으로 바꾸지 않는다.

게이트는 API별 왕복 응답 분포를 만들며 준비/전송/확정 요청을 경로별로 구분한다. 빈 슬롯은 준비 Task의 DB 관찰과 슬롯 1/활성 실행 없음 Heartbeat 뒤 claim 응답 사이의 **관측 구간**만 제공한다. 내부 슬롯 반환 시각은 여전히 없다. Worker의 프로젝트 GET에는 Worker ID 헤더가 없으므로 해당 요청의 Worker별 귀속/선택적 차단은 보장하지 않는다. 렌더 중 주입에서는 이미 준비가 끝났다는 조건을 기록한다.

컨테이너 CPU는 1논리 CPU=100%와 quota 기준 비율을 구분한다. 실제 관측 간격으로 시간 가중하고 6초 초과 공백은 보간하지 않는다. 유효 커버리지/오류/빠진 서비스를 함께 보고한다. 호스트 CPU/메모리/디스크와 cgroup 원본도 보관하지만 현재 자동 요약은 컨테이너 자원 중심이며 호스트/cgroup은 원시 자료 확인이 필요하다. 관측 비용 보조 실험은 이번 승인 7 Job에 추가하지 않았다.

순수 렌더 시간, 정확한 압축 해제 시간, 자원 부족 전용 큐 시간, 내부 DB 잠금 대기는 미측정으로 유지한다. 준비 포함 Worker 실행시간으로 대체하지 않는다. Task/활성 Attempt/결과 참조와 파일 SHA-256 감사 코드를 추가했으나 실제 Docker/Blender 결과의 검증은 아직 실행하지 않았다. #55의 전체 기능/경합 검증을 이 오프라인 테스트가 대신하지 않는다.

## 검증 결과와 남은 범위

| 검증 | 결과 |
|---|---|
| `python -B -m unittest discover -s scripts -p test_measure_local.py -v` | 22개 통과. 공간 경계/결과와 Docker 저장소 분리/변경 전 차단/고정 규모/재실행 금지/실패 시 중단·압축/복원 오류/예산/시계/예약/null/자원 분모·공백/이전 idle 재사용 방지 |
| `node --test --test-timeout=10000 scripts/test_measurement_gateway.mjs` | 7개 통과. 로컬 루프백의 스트리밍 바이트 보존/완료 전 전달/새 요청·진행 중 요청 차단/해제/식별 정보/수집 공백/오류 보존. 실제 Worker 종단 실험 아님 |
| 기존 `test_analyze_measurement.py` | 8개 통과 |
| Compose `config --format json`과 승인 JSON 대조 | 서비스 5개 CPU/메모리/memory+swap 일치. 실제 cgroup 적용은 미검증 |
| 실제 호스트 자원 조회 | Windows CIM의 CPU/가용 메모리/디스크 지표 수신. 장시간 관측 비용/공백은 미측정 |
| 실제 `pilot`의 공간 사전 차단 | 코드 2, 0 Job, 빌드/상태 변경 없음, 기존 컨테이너 33개 전후 동일 |
| 실제 7 Job/Blender 입력/장애/복원 | 공간 부족으로 미실행. 편차 결과 없음 |

초기 Python 테스트 2개는 테스트 픽스처의 임시 파일 순서/가상 결과 디렉터리 조건이 잘못돼 실패했고 수정 후 통과했다. 최초 게이트 테스트는 샌드박스 루프백 제한으로 실패해 중단했으며 권한 확장 후 로컬 HTTP만 사용해 통과했다. 첫 Compose 대조에서는 CLI가 메모리 값을 숫자 문자열로 반환하는 점을 반영하지 못했으며 정수 변환 후 일치를 확인했다. 이 실패를 실제 제품 장애로 집계하지 않는다.

공간 조건을 충족한 뒤 **이미 승인된 소규모 사전 검증**을 실행하고 같은 버전의 편차/실패/미완료/수집 공백/환경 복원 결과를 보고해야 한다. C:와 실제 결과 저장소에 최소 20GiB 이상 여유가 필요하다. 현재 C:는 약 11.9GiB 이상이 부족하며 실제 실행 중에도 여유를 유지해야 한다. 기존 자료 정리나 Docker 저장소 이동은 별도 사용자 조치/요청이 필요하다. 이번 작업에서 삭제하거나 이동하지 않았다. 허용 편차/검출 목표/본 비교 횟수는 그 결과를 본 뒤 결정한다. #85는 열어 두고 #54 본 측정/#86 workflow/제품 튜닝/유료 실행은 시작하지 않는다.
