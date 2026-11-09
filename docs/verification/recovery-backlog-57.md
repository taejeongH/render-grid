# #57 재시작 후 만료 Attempt 적체 비교

서버가 재기동할 때 이미 만료된 Attempt가 한꺼번에 있으면, 검사 간격과 배치 크기에 따라 마지막 작업의 복구 시점과 정상 요청 응답이 달라질 수 있다. 첫 비교에서는 다른 설정과 입력을 고정하고 두 설정을 하나씩 바꾼다. [실행 계획](https://github.com/taejeongH/render-grid/issues/57#issuecomment-6731230053)

| 조건 | 만료 Attempt | 검사 간격 | 배치 상한 |
| --- | ---: | ---: | ---: |
| 대조 | 0 | 5초 | 100 |
| 현재 설정 | 300 | 5초 | 100 |
| 검사 간격 단축 | 300 | 2초 | 100 |
| 배치 확대 | 300 | 5초 | 200 |

각 조건을 두 번씩 실행하고 두 번째에는 순서를 뒤집는다. 같은 이미지와 CPU·메모리 제한을 적용한 전용 서버와 PostgreSQL을 사용한다. Scheduler를 끈 서버로 마이그레이션한 뒤, 별도 PostgreSQL에 시험용 Job·Task·Worker·Attempt를 넣는다. 장애 Worker는 OFFLINE이고 Attempt는 각 Task의 현재 RUNNING Attempt다. Lease는 이미 만료됐다. 그 상태에서 서버를 재기동해 실제 기동 복구 로직이 처리하도록 한다.

같은 DB에 Lease가 유효한 별도 Attempt도 넣는다. 재기동부터 이 Attempt의 Heartbeat와 Job 상세 조회를 각 요청 종류별 목표 초당 5회로 보낸다. API에서 처음 성공한 요청을 기준으로 35초 창의 성공 응답 지연과 실패를 센다. 기동 중 연결 실패는 원시 기록에서 구분한다. DB에서 첫 회수와 마지막 회수 시각, 모든 Task의 재시도 예약 여부, 관측 시점의 Lock 대기 수를 확인한다. 트랜잭션 카운터에는 정상 API와 관측 요청도 포함된다.

시험용 SQL로 한꺼번에 만료된 상태를 만든 실험이다. 실제 Worker 300개의 처리량이나 렌더 부하는 추정하지 않는다. OFFLINE 전이, 실제 claim과 재렌더, 1초 미만의 짧은 Lock 대기와 반복 실패 후보는 별도 확인 범위다.

## 재현

같은 Docker 이미지를 검증한 #27 사전 측정 계획을 준비하고 별도 결과 경로를 지정한다. 실제 Docker 저장소와 결과 드라이브 각각 20GiB 이상이 필요하다.

```powershell
python -X utf8 -B -u scripts/measure_recovery57.py --root <새-결과-경로> `
  --prior-plan <#27-사전-측정-plan.json> --docker-storage-path <Docker-VHDX> `
  --registration-url <실행-계획-URL>
```
