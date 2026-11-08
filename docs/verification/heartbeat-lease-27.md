# #27 Heartbeat와 Lease 사전 비교

통신이 잠깐 끊겼을 때 기존 Attempt가 실행을 이어가는지, 통신이 더 오래 끊기면 Lease 만료와 회수가 언제 일어나는지 확인한다. 현재 Lease 60초를 먼저 실행하고 후보 45초를 같은 조건으로 비교한다. Heartbeat는 10초로 고정한다. [실행 계획](https://github.com/taejeongH/render-grid/issues/27#issuecomment-6715281886)

- 실제 Worker 두 개를 사용한다. claim 2초, Scheduler 검사 5초, Worker 무응답 기준 60초와 재시도 설정을 고정한다.
- Lease마다 유휴 60초를 관측한다. 이어서 정상 실행, Worker 한 개의 통신 20초 차단, 같은 통신 75초 차단을 8프레임 Job으로 각 한 번 실행한다. 게이트는 대상 Attempt가 실제 렌더에 진입한 뒤 Worker의 요청을 차단한다.
- 두 환경은 동일한 Docker 이미지와 자원 한도를 사용한다. 보존 이미지의 소스는 `b3151bae66de5f3e7f283ba6401ccff80bd1baaa`다. 기준 main `78e638a9dec4cf1572eb670835a734f0bcd3c28a`과 달라진 Worker 기본값은 명시적으로 claim 2000ms를 전달해 맞춘다.
- 전체 60분, Job별 10분, Docker 및 결과 드라이브 각각 20GiB 여유를 적용한다.

Heartbeat 요청은 게이트의 시작과 응답 기록으로 집계한다. 성공 요청 간격은 Worker별로 계산한다. 실제 Lease 갱신과 만료·회수는 Heartbeat 응답의 새 만료 시각 및 DB 기록으로 별도로 확인한다. DB 트랜잭션 건수에는 관측용 조회 등 같은 DB에서 실행한 다른 활동도 포함된다.

조건당 한 Job의 사전 관측이다. 측정은 정상 완료 및 장애 경로에서 어떤 일이 일어나는지 확인하는 데 사용한다. 운영 기본값을 변경하려면 반복 측정에서 정상 렌더의 가장 긴 갱신 간격과 허용할 통신 단절 시간을 비교해야 한다.

## 재현

별도 실험 경로와 보존한 입력 ZIP 및 Docker 이미지 기록을 지정한다. 입력은 #54의 8프레임, 256×256 ZIP이다. 결과 경로를 새로 지정하고 같은 실행을 병렬로 시작하지 않는다.

```powershell
python -X utf8 -B -u scripts/measure_lease27.py --root <새-결과-경로> `
  --long-input <8프레임-shared-input> --image-manifest <#93-product-images.json> `
  --prior-plan <#94-plan.json> --docker-storage-path <Docker-VHDX> `
  --registration-url <실행-계획-URL>
```
