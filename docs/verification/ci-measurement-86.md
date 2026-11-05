# GitHub Actions 측정 사전 검증 (#86)

## 현재 상태

2026-11-05에 최신 main `cbc0045`와 병합된 #87의 공통 도구를 기준으로 구현했다. #54 본 측정이나 성능 개선 완료를 뜻하지 않는다. 기준 버전과 비교 버전의 제품 소스를 각각 빌드하되 수집기, 입력 생성기, 분석기와 Compose 정의는 workflow를 실행한 커밋의 것을 함께 사용한다.

**최초 실행의 2/8 실패를 보존했고, 포트 검사 수정 후 사용자 승인으로 실행한 동일 SHA 사전 검증은 8/8 완료했다.** [2026-11-05 승인 댓글](https://github.com/taejeongH/render-grid/issues/86#issuecomment-6652771017)에 따라 `scripts/measurement86.json`의 `status`를 `approved`로 변경하고 `approval`에 승인 근거를 기록했다. 첫 사전 검증은 A와 B에 같은 전체 SHA를 지정한다. 프로필 승인 자체는 비용 확인이나 실제 실행 승인을 대신하지 않는다. PR #88/#89 병합과 각 실제 실행은 관리 채팅의 별도 사용자 요청에 따른다. #54 본 측정은 여전히 범위 밖이다.

## runner와 비용 확인

[GitHub 공식 runner 사양](https://docs.github.com/en/actions/reference/runners/github-hosted-runners)을 2026-11-05 확인했다. 비공개 저장소의 일반 `ubuntu-24.04` x64 runner는 2 CPU, 메모리 8 GB, SSD 14 GB로 안내되어 있다. SSD 전체가 여유 공간이라는 뜻은 아니다. 실제 OS 이미지 버전, CPU, 메모리, Docker 저장 위치의 여유, 도구와 이미지 식별자는 실행 자료에 기록한다. GitHub-hosted runner의 작업 제한은 [6시간](https://docs.github.com/en/actions/reference/limits)이며 이 workflow의 상한은 45분이다. 물리 서버를 독점한다고 가정하지 않는다.

[공식 요금 문서](https://docs.github.com/en/billing/concepts/product-billing/github-actions)는 포함 연산 사용량을 월별 금액으로 안내한다. Free는 월 $12와 artifact 500 MB, Pro는 월 $18와 1 GB다. 표준 Linux 2 CPU의 안내 요율은 분당 $0.006이다. 계정의 실제 플랜이나 잔여량을 이 표로 추정하지 않는다. 저장소 공개 범위는 비공개로 확인했다. 초기 CLI 조사에서는 계정 plan이 null이고 사용량/예산 조회는 404 및 `user` scope 부족으로 실패했다. 인증 scope나 계정 설정을 변경하지 않았다.

사용자는 이번 달 Actions를 사용하지 않았다고 밝혔다. 이후 사용자 제공 GitHub 화면에서 Actions 예산 $0.00 / $0.00와 `Usage blocked`가 확인되었고, [최초 실제 실행 승인](https://github.com/taejeongH/render-grid/issues/86#issuecomment-6653586616)에 따라 병합 SHA `c15200d5f84e46ced0dcf1d3ad8453b82d36bfeb`를 A/B에 동일하게 지정해 한 번 실행했다. 최초 실행과 PR #89 병합 후 사용자가 별도로 요청한 실행 `42001475487`의 `cost_checked=true`는 이 지출 차단 증거와 명시적 승인에 근거한다. 두 번째 실행은 관리 채팅에서 이미 dispatch한 대상을 추적했으며 이 채팅에서는 추가 dispatch하지 않았다. 정확한 잔여 포함량과 기존 artifact 저장량을 조회했다는 뜻이 아니며 무료 실행을 보장하지 않는다. 예산/권한/공개 범위는 변경하지 않았다. 사용량 부족으로 거부되면 예산을 늘리지 않는 조건을 유지한다.

추가 실행 전 비용 확인에서 구분할 최소 항목은 다음과 같다.

- 추가 지출이 실제로 차단되는 계정 설정. 알림만 보내는 예산은 지출 차단 확인을 대신하지 않는다.
- 남은 포함 연산 사용량과 artifact/Packages 공유 저장 여유. 이번 최대 45분 실행과 최대 512 MiB의 3일 보관이 그 안에 들어가는지 확인한다. 이미 누적된 저장 비용도 구분한다.

`cost_checked`는 확인 기록을 요구하는 입력이며 GitHub의 결제 설정을 자동 검사하거나 변경하지 않는다. 기본값 false이면 runner 작업 자체를 시작하지 않는다. 유료 runner, 저장소 공개 전환, 유료 서비스, 원격 캐시는 사용하지 않는다.

45분 실행 시 안내 요율 기준 연산 사용량은 최대 약 $0.27이다. artifact 512 MiB를 3일 보관하면 최대 36 GiB-hour 수준이며 다른 저장량과 합산된다. 저장 비용은 시간별 누적이므로 삭제가 이미 발생한 비용을 취소하지 않는다. 이 계산은 무료 실행 보장이나 지출 승인이 아니다.

## 승인된 사전 검증 조건

| 항목 | 승인 조건 | 선택 이유와 남은 한계 |
|---|---|---|
| runner | 표준 ubuntu-24.04 x64 | self-hosted는 로컬 환경 영향과 별도 운영 책임이 있어 이번 초기안에서 제외 |
| Worker 2개 | 각각 0.5 CPU / 1 GiB | 각각 1 CPU면 서버와 DB가 추가로 경쟁하므로 작은 초기안 우선 |
| 서버 / DB / 게이트 | 0.5 CPU·2 GiB / 0.25 CPU·0.5 GiB / 0.25 CPU·0.25 GiB | 실제 부족/OOM은 실패로 기록하고 임의로 상향하지 않음 |
| 입력 | PNG, 64×64, 64 samples, 2프레임, CPU 1스레드 | #85의 256px·2048 samples·8프레임은 초기 CI에는 큼 |
| 순서 | A → B → A → B, 매번 예열 1 Job + 정상 1 Job | 각 버전 정상 표본 2개. 성능 합격/꼬리 분포 판단에는 부족 |
| 초기 버전 | A와 B에 동일한 전체 SHA | 다른 SHA 비교는 동일 버전 실행 가능성 확인 뒤에 진행 |
| 보관 | 3일, 전체 결과 디렉터리 512 MiB 상한 검사 | 1일은 검토 시간이 짧고 7일은 저장 사용량 증가 |
| 장기 보관 | 자동 외부 전송 없음 | 필요 자료는 만료 전 소유자가 내려받고 이슈에 위치/해시 연결. 장기 위치는 미확정 |

수집 중에는 전체 512 MiB의 절반인 256 MiB에서 중단해 압축본을 추가할 여유를 남긴다. 압축 후 전체 크기를 다시 검사한다. 압축/디스크 장애나 상한 초과로 원본 보관 자체가 실패하면 원본 보관 실패 이름의 요약 artifact만 남기고 workflow는 실패한다. 이 경우 전체 원본이 보관됐다고 주장하지 않는다.

메모리와 memory+swap 한도를 같게 둔다. Docker CPU 최소 2, 메모리 최소 6 GiB, 결과/Docker 저장소의 여유 최소 4 GiB를 검사한다. 자원 부족이나 공간 부족은 실행 실패이며 성능 표본에서 숨기지 않는다. Job 180초, 버전별 실행 600초, 빌드 단계 25분, 측정 단계 15분으로 제한한다. 예열을 포함한 전체 계획은 8 Job이고 장애 주입은 없다. 장애 성능 측정과 제품 설정 튜닝은 별도 범위다.

## 실행 흐름과 재현

1. 수동 `workflow_dispatch`만 제공한다. push/PR에는 실행하지 않는다. 고정 concurrency group으로 이 workflow의 중복 실행을 막는다.
2. 기준과 비교에 저장소의 전체 40자리 소문자 SHA를 지정한다. 브랜치명과 임의 shell 입력은 거부한다. 소스 두 개와 측정 도구를 별도로 체크아웃하고 저장소 인증을 빌드에 남기지 않는다.
3. 각 버전의 기존 Dockerfile로 서버와 Worker 이미지를 먼저 빌드한다. 이 시간은 Job 측정 창 밖이다. Git SHA와 이미지 ID를 저장하고 실행 직전 동일 ID인지 확인한다.
4. 각 순서마다 새 전용 DB/서버/Worker 볼륨으로 기동한다. 같은 프로필의 자원 한도를 실제 컨테이너에서 대조한다. 입력은 A의 첫 실행에서 한 번 생성하고 나머지 순서는 **같은 ZIP 바이트**를 복사해 사용한다.
5. 같은 공통 수집기로 예열과 정상 Job을 각각 실행한다. 예열은 편차 집계에서 제외한다. 실제 수집 시각과 간격, 6초 초과 공백, 빠진 서비스와 수집 오류를 기록한다. 자원 2초/상태 1초는 목표이며 보장 주기가 아니다. #85에서 관측된 약 4.7초 간격을 CI 수치로 대입하지 않는다.
6. 실패하면 다음 순서를 진행하지 않는다. 공통 정리 뒤 전용 Compose 컨테이너/볼륨/네트워크를 제거한다. workflow의 `always()` 후속 단계도 세션에 기록된 정확한 전용 project label만 정리한다. 기본 개발 환경과 #85 자료는 건드리지 않는다. SIGKILL/runner 소실에는 finally나 artifact 업로드를 보장할 수 없으며 GitHub의 일회성 VM 폐기에 의존한다.
7. 성공/실패 요약, 그래프, 압축 원본을 한 artifact로 제공한다. 기본 `.env` 파일, 토큰, 인증 헤더와 원본 HTTP 본문은 수집하지 않는다. 이미지/DB/로그/요청/자원/해시 manifest를 보관하며 원본 압축본을 Git에 추가하지 않는다.

workflow는 기본 브랜치에 등록되어야 Actions의 일반 수동 실행 목록에서 선택할 수 있다. PR #88은 관리 채팅에서 사용자 요청에 따라 병합되었으며 최초 수동 실행도 수행했다. 아래 명령은 재현 형식이며 추가 실행 승인으로 간주하지 않는다.

```powershell
gh workflow run measurement.yml --repo taejeongH/render-grid --ref main -f base_sha=<전체-SHA> -f candidate_sha=<같은-전체-SHA> -F cost_checked=true
gh run list --repo taejeongH/render-grid --workflow measurement.yml
gh run download <실행-ID> --repo taejeongH/render-grid --name measurement86-<실행-ID>-1 --dir <새-다운로드-폴더>
```

다운로드 결과에서 `report.md`, `summary.json`, `job-seconds.svg`, `archive.json`을 확인한다. `raw.tar.gz`를 풀면 빌드 로그, 계획, 입력 ZIP, 각 순서의 DB/로그/시간 경계/실제 자원/분석/다운로드 PNG와 manifest가 있다. `archive.json`은 압축 크기와 SHA-256, 3일 보관 정책을 담는다. 각 run의 `analysis.json`과 `sampling.json`에서 유효 커버리지와 실제 간격을 확인한다. 로컬과 CI의 절대 완료시간으로 성능 우열을 판단하지 않는다.

## 검증 기록

- Python 3.11.9: `python -B -m unittest discover -s scripts -p 'test_*measure*.py' -q` — 44개 통과. 공통 #85 분석/보존 회귀와 CI 순서, 전체 SHA 검증, 자원 매핑, 같은 입력 재사용, 수집 간격, 비용 차단, 실패 자료 압축과 정리 범위를 확인했다.
- Node 게이트 테스트: `node --test scripts/test_measurement_gateway.mjs` — 7개 통과. 최초 샌드박스 실행은 루프백 통신 제한으로 실패했으며 로컬 통신을 허용해 재검증했다.
- actionlint 1.7.12: `.github/workflows/measurement.yml` 문법 통과. 최초 검사에서 job env의 `runner` context 사용 오류를 발견해 step의 `GITHUB_ENV` 설정으로 수정했다.
- 실제 Docker Compose `config --format json`: 서비스 5개의 CPU/메모리/swap과 사전 빌드 이미지 override가 프로필과 일치했다. 컨테이너는 기동하지 않았다.
- 최초 실패와 수정 후 승인된 동일 SHA 8 Job 성공을 각각 아래에 기록했다. 성공/실패 artifact의 다운로드와 해시 검증을 완료했다. 제품 Java/웹 코드와 상태 정책은 변경하지 않았다.

승인 반영 후 Python 테스트 44개와 actionlint 검증을 다시 통과했다. 비용 미확인 차단 테스트는 승인된 실제 프로필을 읽고도 Docker 조회 전에 중단되는지 확인한다. workflow의 `cost_checked` 기본값 false와 작업 실행 조건은 유지했다. 이는 최초 실제 실행 전의 검증 기록이다.

#86의 실제 동일 버전 반복 실행과 artifact 수신은 아래 성공 기록으로 확인했다. 이번 결과는 작은 CI 실행 기반의 검증이며 #54 본 측정과 성능 합격 기준은 여전히 미확정이다.


## 최초 실제 실행과 후속 수정 (2026-11-05)

[실행 41996454309, attempt 1](https://github.com/taejeongH/render-grid/actions/runs/41996454309)은 한국 시각 17:41에 수동 시작했으며 runner 작업은 4분 22초 뒤 실패했다. 입력 도구 검증과 두 버전의 빌드는 성공했다. A 예열 1 Job과 정상 1 Job이 완료되고 B 준비 중 포트 검사에서 `OSError: [Errno 98] Address already in use`가 발생했다. 이후 6 Job은 시작하지 않았다. 정상 표본은 A 1개/B 0개이므로 반복 편차나 버전 간 성능 차이를 판단할 수 없다. 이 실패를 성공한 사전 검증으로 취급하지 않는다.

A의 예열 완료시간은 18.424821초, 정상 완료시간은 4.602241초다. 자원 수집 실제 간격은 예열 2.018~3.478초, 정상 3.039~3.638초였다. 빠진 서비스와 수집 오류 및 6초 초과 공백은 없었지만 관측 창 커버리지는 각각 87.5%와 57.4%였다. 짧은 정상 작업의 렌더 구간 CPU 사용률을 충분히 대표한다고 주장하지 않는다. A와 공유 입력 ZIP의 바이트 일치는 확인했으며 B는 입력 준비 전에 중단되어 버전 간 재사용까지 검증한 것은 아니다.

전용 A 컨테이너/볼륨 정리와 workflow 후속 정리는 오류 0건이었다. B는 컨테이너 기동 전에 중단됐다. 실패 artifact `measurement86-41996454309-1`을 업로드했고 새 ignored 경로 `data/measurement86-actions-41996454309-attempt1`에 다운로드했다. 원본 ZIP과 펼친 artifact, workflow 로그, 승인 근거, 오프라인 감사 결과를 로컬에 보존했다. Git에는 [식별자와 검증 요약](evidence/ci-measurement-86-first-run.json)만 추가했다. 원격 artifact 만료는 2026-11-08 17:46 KST이며 별도 장기 외부 전송은 하지 않았다.

| 검증 대상 | 크기 | 확인한 SHA-256 |
|---|---|---|
| GitHub artifact ZIP | 449,225 bytes | `aff2edfb8bfe305bca4a25a70535d3edfa5d226f805a5718fe6188cba7109a14` |
| 내부 raw.tar.gz | 432,972 bytes | `91aca7690b41fcf1bf6c45dc7d4335938242b1f1a5052d44e1bc91cade44c3df` |

GitHub의 ZIP digest와 압축본 메타데이터를 각각 실제 다운로드 파일에 대조했다. manifest 72개 파일의 해시와 크기가 모두 일치했고 `.env` 계열 파일은 없었다. 완료된 DB의 소유권/결과 정합성을 다시 감사했으며 PNG 4개의 형식/크기/해시가 실행 결과와 일치했다.

후속 수정은 공통 포트 검사에서 단순 `socket.bind()` 대신 `socket.create_server()`로 실제 수신 소켓을 잠시 열고 닫는다. [Python 공식 동작](https://docs.python.org/3/library/socket.html#socket.create_server)에 따라 POSIX에서는 종료된 연결의 TIME_WAIT 포트를 재사용하고 실제 활성 리스너와 충돌하면 계속 실패한다. Windows에 POSIX의 재사용 옵션을 직접 적용하지 않는다. 로컬 Linux에서 기존 검사가 TIME_WAIT만으로 같은 오류를 내는 것, 수정한 검사는 통과하는 것, 활성 리스너 충돌은 계속 거부하는 것을 재현했다. CI 당시 충돌 포트 번호와 TCP 상태는 수집하지 않았으므로 당시 원인을 직접 관측했다고 주장하지 않는다.

수정 후 기존 로컬 Linux 이미지의 외부 네트워크를 끈 임시 컨테이너에서 Python 46개 테스트가 모두 통과했다. Windows Python 3.11.9에서는 45개 통과/리눅스 전용 1개 건너뜀이다. actionlint 1.7.12와 diff 공백 검사도 통과했다. 이 검증은 포트 검사 회귀 테스트이며 실제 렌더 Job이나 추가 Actions 실행이 아니다. 이 후속 수정 시점에는 실제 8 Job workflow를 재실행하지 않았다. 이후 PR #89 병합과 사용자 승인 실행 결과는 다음 절에서 구분한다. #54 본 측정은 수행하지 않았다.


## 수정 후 승인된 동일 SHA 실행 (2026-11-05)

사용자는 PR #89 병합 후 CI 재실행을 명시 요청했다. 관리 채팅에서 병합 SHA `adfe0a125105f3cb632413158050e347222ff14c`를 A/B에 동일하게 지정해 [실행 42001475487, attempt 1](https://github.com/taejeongH/render-grid/actions/runs/42001475487)을 요청했다. 이 채팅에서는 중복 dispatch하지 않고 이 실행만 추적했다. runner 작업은 한국 시각 18:19:54~18:29:12, 9분 18초 동안 수행되어 성공했다. 추가 실행이나 제품 튜닝, 비용/권한/공개 범위 변경은 하지 않았다.

A→B→A→B 네 순서에서 예열 1 Job과 정상 1 Job이 각각 완료되어 총 8/8 Job, PNG 16개를 확인했다. A와 B는 같은 버전이므로 표의 차이는 버전 개선 효과가 아니다. 예열은 정상 편차 집계에서 제외했다.

| 순서 | 예열 Job 완료시간 | 정상 Job 완료시간 | 정상 자원 표본 수 | 정상 관측 창 커버리지 |
|---|---|---|---|---|
| 01-A | 18.605449초 | 6.055053초 | 4 | 68.48% |
| 02-B | 10.029289초 | 7.027759초 | 5 | 73.23% |
| 03-A | 11.902707초 | 6.207060초 | 4 | 68.23% |
| 04-B | 9.816730초 | 6.913695초 | 5 | 73.01% |

정상 표본 4개의 중앙값은 6.5603775초이며 `(최대-최소)/중앙값`은 14.83%, 표본 표준편차/평균은 7.49%였다. 같은 A 위치 두 표본의 범위/중앙값은 2.48%, B는 1.64%였다. 표본 수가 적고 A/B 위치 간 시간 차이도 관측됐으므로 안정성이나 작은 성능 변화의 검출 능력을 단정하지 않는다. 허용 편차/검출할 변화 크기/본 측정 규모는 확정하지 않았고, 결과에 맞춰 기준을 정하거나 추가 반복으로 수치를 고르지 않았다.

전체 실제 자원 수집 간격은 2.018~3.802초였다. 6초 초과 공백, 빠진 서비스와 수집 오류는 없었지만 정상 관측 창 커버리지는 68.23~73.23%였다. 수집 간격 2초를 보장했다고 표현하지 않으며 짧은 렌더 구간의 CPU/메모리 사용을 충분히 포착했다고 주장하지 않는다. 원시 간격과 누락/커버리지, 지표별 표본 수는 [검증 요약 JSON](evidence/ci-measurement-86-success.json)과 다운로드 원본에 보존했다.

검증한 범위:

- GitHub ZIP digest와 내부 `archive.json`의 raw.tar.gz 크기/해시가 실제 다운로드 파일과 각각 일치했다. manifest 189개 파일의 크기/해시와 전체 파일 집합이 일치했고 `.env` 계열은 없었다.
- 네 실행과 공유 사본의 입력 ZIP 5개가 같은 바이트였다. 입력 SHA-256은 `35db9dc02a5660d7dd2be0eb7c5e70871be83e7cae728d149984d6c74ff3d3bc`이며 64px·64 samples·2프레임·1스레드 설정을 각 사본에서 확인했다.
- 네 실행의 실제 CPU/메모리/swap 한도와 빌드·기동 이미지 ID가 계획과 일치했다. 각 Job을 독립된 DB 문맥으로 감사해 Task/Attempt/RenderOutput의 현재 소유권과 완료 상태를 확인했다. PNG 16개는 DB 참조/크기, 64×64 크기, 청크 CRC, 실행 기록의 해시와 일치했다.
- 네 전용 Compose 환경은 모두 볼륨 삭제 확인이 true였고 정리 오류는 0건이었다. workflow 후속 정리도 오류 0건이었다.
- 실제 runner에서 Python 수집/분석/포트 회귀 테스트 46개와 Node 게이트 테스트 7개가 통과했다. 기본 제품 설정과 기존 자료는 변경하지 않았다.

| 검증 대상 | 크기 | 확인한 SHA-256 |
|---|---|---|
| GitHub artifact ZIP | 1,176,352 bytes | `b20b55dd73c23ccd88b93a673fbe9dd66d5c7b7333ea8ab2827f9ad6e2d1cb2a` |
| 내부 raw.tar.gz | 1,118,331 bytes | `0e00ead1999d5ef4ff0c95f664bb31c37bf78250856be5d2cfef4faafa3da41d` |

artifact 이름은 `measurement86-42001475487-1`, 원격 만료는 2026-11-08 18:29 KST다. 요청한 E: 저장소의 새 ignored 경로 `data/measurement86-actions-42001475487-attempt1`에 원본 ZIP, 펼친 artifact, workflow 로그, 승인 근거와 오프라인 검증 도구/결과를 보존했다. 이전 실패도 E:의 별도 `data/measurement86-actions-41996454309-attempt1`에 보존하고 ZIP/압축본/메타데이터/요약의 사본 해시를 대조했다. Git에는 작은 요약만 기록하며 원본과 로컬 절대 경로는 추가하지 않는다. 별도 장기 외부 전송은 없다.

이 결과로 승인된 작은 CI 구성의 실행 가능성, 동일 입력 반복과 성공/실패 자료 보관 흐름은 확인했다. #54 본 측정, 로컬과 CI의 절대 성능 우열, 최적 자원 설정은 이 결과에서 판단하지 않는다. 최초 실패 기록과 본 성공 기록을 함께 유지한다.
