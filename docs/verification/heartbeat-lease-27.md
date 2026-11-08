# #27 Heartbeat와 Lease 사전 비교

통신이 잠깐 끊겼을 때 기존 Attempt가 실행을 이어가는지, 통신이 더 오래 끊기면 Lease 만료와 회수가 언제 일어나는지 확인한다. 현재 Lease 60초를 먼저 실행하고 후보 45초를 같은 조건으로 비교한다. Heartbeat는 10초로 고정한다. [실행 계획](https://github.com/taejeongH/render-grid/issues/27#issuecomment-6715281886)

- 실제 Worker 두 개를 사용한다. claim 2초, Scheduler 검사 5초, Worker 무응답 기준 60초와 재시도 설정을 고정한다.
- Lease마다 유휴 60초를 관측한다. 이어서 정상 실행, Worker 한 개의 통신 20초 차단, 같은 통신 75초 차단을 8프레임 Job으로 각 한 번 실행한다. 게이트는 대상 Attempt가 실제 렌더에 진입한 뒤 Worker의 요청을 차단한다.
- 두 환경은 동일한 Docker 이미지와 자원 한도를 사용한다. 보존 이미지의 소스는 `b3151bae66de5f3e7f283ba6401ccff80bd1baaa`다. 기준 main `78e638a9dec4cf1572eb670835a734f0bcd3c28a`과 달라진 Worker 기본값은 명시적으로 claim 2000ms를 전달해 맞춘다.
- 전체 60분, Job별 10분, Docker 및 결과 드라이브 각각 20GiB 여유를 적용한다.

Heartbeat 요청은 게이트의 시작과 응답 기록으로 집계한다. 성공 요청 간격은 Worker별로 계산한다. 실제 Lease 갱신과 만료·회수는 Heartbeat 응답의 새 만료 시각 및 DB 기록으로 별도로 확인한다. DB 트랜잭션 건수에는 관측용 조회 등 같은 DB에서 실행한 다른 활동도 포함된다.

조건당 한 Job의 사전 관측이다. 측정은 정상 완료 및 장애 경로에서 어떤 일이 일어나는지 확인하는 데 사용한다. 운영 기본값을 변경하려면 반복 측정에서 정상 렌더의 가장 긴 갱신 간격과 허용할 통신 단절 시간을 비교해야 한다.

## 2026-11-08 사전 비교 결과

Lease 60초와 45초에서 각각 8프레임 Job 세 개를 완료했다. 유휴 관측에서는 설정별 Heartbeat 12건이 모두 성공했다. 정상 렌더에서는 각각 35건과 36건이 성공했고, 두 설정에서 의도하지 않은 Lease 만료는 없었다. 정상 렌더에서 관측한 성공 Heartbeat의 최장 간격은 각각 10.09초와 10.04초였다.

| 지표 | Lease 60초 | Lease 45초 |
| --- | ---: | ---: |
| 20초 차단의 실제 차단 시간 | 21.13초 | 20.09초 |
| 20초 차단의 대상 Worker 연속 Heartbeat 실패 | 2회 | 2회 |
| 20초 차단 결과 | 기존 Attempt로 완료 | 기존 Attempt로 완료 |
| 75초 차단의 실제 차단 시간 | 75.36초 | 75.42초 |
| 75초 차단의 대상 Worker 연속 Heartbeat 실패 | 7회 | 7회 |
| 75초 차단 시작부터 Lease 만료까지 | 58.23초 | 43.68초 |
| Lease 만료부터 Scheduler 회수까지 | 1.75초 | 3.00초 |
| 75초 차단 Job 전체 완료 시간 | 151.47초 | 152.95초 |

75초 조건에서 Lease 45초는 차단 후 만료 시점을 약 14.55초, 회수 시점을 약 13.29초 앞당겼다. 두 Job 모두 해당 프레임의 후속 Attempt가 배정되기 전에 통신이 복구됐고, 서버는 만료된 Attempt가 저장해 둔 결과를 채택했다. 두 조건 모두 해당 프레임의 재렌더가 없었다. 회수 시점의 차이는 전체 Job 완료 시간 단축으로 이어지지 않았다.

20초 차단은 두 설정 모두 통과했고 75초 차단은 두 설정 모두 만료됐다. 두 값의 실질적인 차이를 확인하려면 차단 시간을 마지막 유효 갱신 기준으로 맞춰 두 Lease 만료 시점 사이에 통신을 복구하고, 다음 성공 Heartbeat까지의 시간을 함께 관측해야 한다. 각 조건을 한 번씩 실행했으므로 성공 간격의 p95·p99, 장시간 또는 더 큰 부하에서의 안전성은 이 결과로 판단할 수 없다. 기본값 결정은 반복 검증 후 진행한다.

실행 도구는 `d1e027b6e6dbd9b344a08f0daa5106d0dac22db9`였다. 결과 PNG 48개의 서버 원본과 다운로드 해시를 대조했다. 원본 압축본 2개와 파일 148개를 검증했고 전용 컨테이너와 볼륨, 네트워크가 정리된 것을 확인했다. Docker 드라이브의 실행 중 최소 여유는 약 21.07GiB, 결과 드라이브는 약 103.42GiB였다. 원본은 E:의 `data/measurement27-lease-pilot-20261108`에 보관했다.

## 재현

별도 실험 경로와 보존한 입력 ZIP 및 Docker 이미지 기록을 지정한다. 입력은 #54의 8프레임, 256×256 ZIP이다. 결과 경로를 새로 지정하고 같은 실행을 병렬로 시작하지 않는다.

```powershell
python -X utf8 -B -u scripts/measure_lease27.py --root <새-결과-경로> `
  --long-input <8프레임-shared-input> --image-manifest <#93-product-images.json> `
  --prior-plan <#94-plan.json> --docker-storage-path <Docker-VHDX> `
  --registration-url <실행-계획-URL>
```

## Worker 종료와 만료 경계 복귀 추가 비교

첫 측정에서 75초 차단은 두 설정 모두 파일 재사용으로 끝났다. 이번에는 한 Worker가 같은 긴 프레임 하나를 렌더하고 다른 Worker는 비어 있는 상태로 시작한다. 두 설정에서 강제 종료와 통신 복귀를 두 번씩 실행한다. [추가 실행 계획](https://github.com/taejeongH/render-grid/issues/27#issuecomment-6720711815)

- 강제 종료는 대상 Attempt의 렌더 진입 로그와 Blender 프로세스를 확인하고 결과 파일이 아직 없는 상태에서 수행한다. 만료와 회수, 새 Attempt 할당, 시작 보고와 실제 렌더 진입 관측을 분리한다.
- 통신 차단은 성공한 Lease 갱신 직후 시작한다. 그 갱신 기준 47초에 연결을 열고, 대상 Worker의 첫 성공 Heartbeat 요청과 응답이 모두 45~60초 사이인지 확인한다. 연결을 여는 시점에 원래 Blender 프로세스가 살아 있고 결과 파일이 없는지 확인한다. 실제 Heartbeat가 기존 Attempt를 보고했는지와 서버의 갱신·거부 결과도 기록한다.
- 기존 8프레임 입력의 복사본에서 프레임 범위를 1~1, 해상도를 512×512로 바꿨다. 씬의 보호 대상 상태와 텍스처 파일을 대조했다. 새 입력 ZIP의 SHA-256은 `51dd24ddf79af20abb8d29fa892ec5a0c32711a746b43e8d89828bb489c16c0e`다.
- 환경은 사전 비교에서 확인한 이미지와 설정을 사용한다. 조건당 두 Job을 관측하며 실제 차단과 Heartbeat 시각이 기준을 벗어난 표본은 따로 표시한다.

준비한 단일 프레임 ZIP과 해당 설정을 기록한 `fixture/settings.json`, 사전 측정의 `plan.json`을 지정한다. 첫 측정과 다른 결과 폴더에서 실행한다.

```powershell
python -X utf8 -B -u scripts/measure_lease_boundary27.py --root <새-결과-경로> `
  --input <단일-프레임-입력-디렉터리> --input-sha256 <입력-SHA256> `
  --prior-plan <사전-측정-plan.json> --docker-storage-path <Docker-VHDX> `
  --registration-url <추가-실행-계획-URL>
```
