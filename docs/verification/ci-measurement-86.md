# GitHub Actions 측정 사전 검증 (#86)

## 현재 상태

2026-11-05에 최신 main `cbc0045`와 병합된 #87의 공통 도구를 기준으로 구현했다. #54 본 측정이나 성능 개선 완료를 뜻하지 않는다. 기준 버전과 비교 버전의 제품 소스를 각각 빌드하되 수집기, 입력 생성기, 분석기와 Compose 정의는 workflow를 실행한 커밋의 것을 함께 사용한다.

**작은 사전 검증 프로필과 보관 조건은 승인되었으며, 실제 Actions 실행은 보류 중이다.** [2026-11-05 승인 댓글](https://github.com/taejeongH/render-grid/issues/86#issuecomment-6652771017)에 따라 `scripts/measurement86.json`의 `status`를 `approved`로 변경하고 `approval`에 승인 근거를 기록했다. 첫 사전 검증은 A와 B에 같은 전체 SHA를 지정한다. 이 승인은 비용 확인이나 실제 실행 승인을 대신하지 않는다. #54 본 측정과 PR 병합은 승인 범위 밖이다.

## runner와 비용 확인

[GitHub 공식 runner 사양](https://docs.github.com/en/actions/reference/runners/github-hosted-runners)을 2026-11-05 확인했다. 비공개 저장소의 일반 `ubuntu-24.04` x64 runner는 2 CPU, 메모리 8 GB, SSD 14 GB로 안내되어 있다. SSD 전체가 여유 공간이라는 뜻은 아니다. 실제 OS 이미지 버전, CPU, 메모리, Docker 저장 위치의 여유, 도구와 이미지 식별자는 실행 자료에 기록한다. GitHub-hosted runner의 작업 제한은 [6시간](https://docs.github.com/en/actions/reference/limits)이며 이 workflow의 상한은 45분이다. 물리 서버를 독점한다고 가정하지 않는다.

[공식 요금 문서](https://docs.github.com/en/billing/concepts/product-billing/github-actions)는 포함 연산 사용량을 월별 금액으로 안내한다. Free는 월 $12와 artifact 500 MB, Pro는 월 $18와 1 GB다. 표준 Linux 2 CPU의 안내 요율은 분당 $0.006이다. 계정의 실제 플랜이나 잔여량을 이 표로 추정하지 않는다. 저장소 공개 범위는 비공개로 확인했다. 현재 CLI 인증에서는 계정 plan이 null이고 사용량/예산 조회는 404 및 `user` scope 부족으로 실패했다. 인증 scope나 계정 설정을 변경하지 않았다.

사용자는 이번 달 Actions를 사용하지 않았다고 밝혔다. 이 진술은 기존 artifact/Packages 저장량이나 추가 지출 차단 설정의 확인을 뜻하지 않는다. 따라서 **실제 Actions 실행과 짧은 CI 렌더 검증은 보류**한다. 이 처리는 [이슈 댓글의 비용 지침](https://github.com/taejeongH/render-grid/issues/86#issuecomment-6652290948)을 따른다. 아래 항목을 소유자가 계정 Billing 화면에서 확인한 후에만 `cost_checked`를 선택한다.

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

workflow는 기본 브랜치에 등록되어야 Actions의 일반 수동 실행 목록에서 선택할 수 있다. 이 PR은 병합하지 않으므로 현재 목록에 이미 등록되었다고 주장하지 않는다. 승인/병합 후 같은 SHA로 시작하는 예시다.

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
- 실제 Actions 실행, artifact 업로드/다운로드와 작은 입력의 Linux runner 렌더링은 미검증이다. 프로필 승인은 반영했으며 비용 상한 확인이 남은 선행 조건이다. 제품 Java/웹 코드와 상태 정책을 변경하지 않아 해당 테스트를 다시 실행하지 않았다.

승인 반영 후 Python 테스트 44개와 actionlint 검증을 다시 통과했다. 비용 미확인 차단 테스트는 승인된 실제 프로필을 읽고도 Docker 조회 전에 중단되는지 확인한다. workflow의 `cost_checked` 기본값 false와 작업 실행 조건은 유지했다. 실제 Actions는 실행하지 않았다.

#86은 실제 CI 동일 버전 반복/편차와 artifact 수신까지 확인하기 전 완료로 닫지 않는다. #54 본 측정과 성능 합격 기준은 여전히 미확정이다.
