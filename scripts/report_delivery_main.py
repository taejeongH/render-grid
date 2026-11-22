"""#114 본 실험 집계를 결과 변경 없이 읽기 쉬운 표로 출력한다."""

import argparse
import statistics
from pathlib import Path
from analyze_delivery_pilot import load


def number(value):
    return '미측정' if value is None else f'{value:.3f}'


def report(data):
    rows = data['results']
    lines = ['# #114 Pull / Long Polling 실제 Blender 본 실험', '',
        '> 실제 RenderGrid 서버, PostgreSQL, Worker 및 Blender를 사용한 54회 결과다. 예비·계측 진단은 본 실험 표본에서 제외한다. 운영 기본값은 PULL이며 이 보고서는 자동 전환을 제안하지 않는다.', '',
        '## 1. 비교 조건과 범위', '',
        'A는 기존 Pull/FIFO, B는 중앙 Long Polling/수신 등록 순서, C는 중앙 Long Polling/FIFO·Fastest다. B와 C는 후보 정렬 외에 수신 확인, 저널, Attempt, 실행 계약을 공유한다. A→B 차이에는 Polling뿐 아니라 수신 확인과 내구성 기록 비용도 포함된다.', '',
        'S3/S4는 Heavy 3프레임, S5는 Light 3프레임으로 Worker를 예열한 뒤 IDLE 60초를 유지했다. Worker CPU 한도는 1/2/3, 서버 2, PostgreSQL 1이다. CPU 한도는 전용 물리 코어가 아니다. 동일 이미지와 동일 바이너리·입력 hash를 유지했다. 입력, 시계, DB tmpfs 및 계측 제한은 [예비 보고서](114-delivery-pilot.md)와 [확정 계획](../proposals/114-performance-comparison-plan.md)을 따른다.', '',
        '| 조건 | 입력 | 제출 목표 |', '|---|---|---|',
        '| X-S3 | Heavy/Light 교차 6 Job, 각 1프레임 | 0,70,140,210,280,350초 |',
        '| X-S4 | Heavy/Light 교차 10 Job, 각 2프레임 | 0부터 4초 간격 |',
        '| X-S5 | Heavy 6프레임 1 Job + Light 2프레임 6 Job | Heavy 0초, Light 1,5,9,13,17,21초 |', '',
        '각 조건·모드 6회다. 라운드 순서는 ABC, ACB, BAC, BCA, CAB, CBA다. 조건 순서와 Worker 서비스 시작 순서는 계획대로 순환한다. 같은 라운드 A/B/C는 같은 제출 목표와 시작 순서를 사용하지만 실제 HTTP 도착 시각이 완전히 같다고 가정하지 않는다.', '',
        '전체 162회의 비용을 줄이고 여유 상태의 Worker 선택, 포화 시 지연 전이, 긴 Job 혼합을 집중 검증하려고 범위를 축소했다. 동종 Worker와 일괄 유입, 다른 부하 수준, Worker 6대 이상, 원격 네트워크, 영속 디스크 DB의 성능은 이번 본 실험에서 검증하지 않았다. 결과에 맞춰 정책이나 입력을 바꾸지 않았다.', '',
        '## 2. 주요 시간 결과', '',
        'Flow Time은 Job 생성 commit 관측부터 완료 commit 관측까지 같은 서버 JVM의 monotonic clock으로 계산한다. Makespan은 첫 생성 commit 관측부터 마지막 완료 commit 관측까지다. API 전송부터의 보조 시간은 evidence에 별도로 보존한다. 단위는 초다. 각 칸은 6회 실행 지표의 평균이며, 아래 대응 차이는 같은 라운드끼리 비교한다. 실행별 P95는 nearest-rank이고 Job 수가 6~10이므로 해당 실행의 최대 Flow Time과 같다. 운영 트래픽 P95로 일반화하지 않는다.', '',
        '| 조건 | 모드 | 평균 Flow Time | 실행별 P95 평균 | Makespan |', '|---|---|---:|---:|---:|']
    for scenario in ('X-S3','X-S4','X-S5'):
        for mode in 'ABC':
            chosen = [row for row in rows if row['scenario'] == scenario and row['mode'] == mode]
            lines.append(f"| {scenario} | {mode} | {statistics.mean(r['flow']['mean'] for r in chosen):.3f} | {statistics.mean(r['flow']['p95'] for r in chosen):.3f} | {statistics.mean(r['makespan'] for r in chosen):.3f} |")
    lines += ['', '차이는 앞 모드−뒤 모드다. 음수는 빨라짐이다. bootstrap은 6개 대응 블록만 10,000번 재표본화했으며, 작은 반복 수의 불확실성을 함께 봐야 한다.', '',
              '| 조건 | 비교 | 평균 Flow 차이 [95% 구간] | P95 차이 | Makespan 차이 | 최악 개별 Job 지연 |', '|---|---|---:|---:|---:|---:|']
    for row in data['aggregates']:
        metrics = row['metrics']; flow = metrics['meanFlowDelta']; lo,hi = flow['bootstrap95']
        lines.append(f"| {row['scenario']} | {row['contrast']} | {flow['mean']:.3f} [{lo:.3f}, {hi:.3f}] | {metrics['p95Delta']['mean']:.3f} | {metrics['makespanDelta']['mean']:.3f} | {row['worstIndividualJobDelay']:.3f} |")
    lines += ['', '## 3. HTTP·SQL과 Worker 선택', '',
        'SQL은 pg_stat_statements의 서버 업무 계정 실행 수다. 통계 reset, observer 관찰 SQL, BEGIN/COMMIT/ROLLBACK 등 트랜잭션 제어문은 제외했다. HTTP는 서버 MVC 접수 기준이며 열린 Long Polling 연결 자체의 비용을 모두 나타내지는 않는다. DB 구간은 reset부터 완료 확인 직후까지여서 제출 목표 구간보다 약간 넓다.', '',
        '| 조건 | 모드 | HTTP 평균 | SQL 실행 평균 | 복수 후보 선택 합계 | 이종 후보 선택 합계 | 배정 트랜잭션 중앙값 평균(ms) |', '|---|---|---:|---:|---:|---:|---:|']
    for scenario in ('X-S3','X-S4','X-S5'):
        for mode in 'ABC':
            chosen=[row for row in rows if row['scenario']==scenario and row['mode']==mode]
            multiple = '해당 없음' if mode=='A' else str(sum(row['multipleCandidateChoices'] for row in chosen))
            hetero = '해당 없음' if mode=='A' else str(sum(row['heterogeneousCandidateChoices'] for row in chosen))
            tx = statistics.mean(row['assignedTransactionSeconds']['median']*1000 for row in chosen)
            lines.append(f"| {scenario} | {mode} | {statistics.mean(r['httpRequestCount'] for r in chosen):.1f} | {statistics.mean(r['dbStatementCalls'] for r in chosen):.1f} | {multiple} | {hetero} | {tx:.3f} |")
    lines += ['', '배정 트랜잭션은 프록시 진입부터 commit 반환까지의 경과 시간이다. Lock 대기만을 뜻하지 않는다. 후보 수는 DB 조회 시점의 목록이며 모든 후보가 최종 Lock 재검사를 통과했다는 뜻은 아니다. 실제 B/C 선택은 당시 유효한 수신 요청에 한정된다.', '',
        '## 4. 대응 블록의 개별 Job 지연', '',
        '| 조건 | 라운드 | C−B 평균 Flow | C−B P95 | C−B Makespan | 완료 차이가 가장 큰 Job | 차이 | Worker 배정 변경 수 |', '|---|---:|---:|---:|---:|---|---:|---:|']
    for row in data['comparisons']:
        if row['contrast'] != 'C-B': continue
        worst = max(row['jobChanges'], key=row['jobChanges'].get)
        lines.append(f"| {row['scenario']} | {row['round']} | {row['meanFlowDelta']:.3f} | {row['p95Delta']:.3f} | {row['makespanDelta']:.3f} | {worst} | {row['jobChanges'][worst]:.3f} | {len(row['workerPlacementChanges'])} |")
    lines += ['', '개별 Job 차이는 별도 실행 간 대응 비교다. 서로 다른 실행의 CPU 경합과 렌더 시간 변동도 포함되므로 배정 변경만의 인과 효과라고 단정하지 않는다. 동일 Worker 배정이어도 완료 시간이 달라질 수 있다. 원본 evidence에는 모든 Job 차이와 프레임별 Worker를 보존했다.', '',
        '## 5. 단계별 시간과 Worker 가동률', '',
        '각 값은 실행별 중앙값 6개의 평균이다. 단계는 서로 겹칠 수 있으므로 합해서 전체 시간을 만들지 않는다. 다른 프로세스 사이 UTC 차이는 시계 오차 영향을 받으며, 같은 프로세스는 monotonic clock을 쓴다. 빈 단계는 0초가 아닌 미측정/해당 없음이다.', '',
        '| 조건 | 모드 | 첫 배정 대기 | 배정→수신 | 수신→ACK commit | 준비 | 권한→렌더 | 렌더(저장 포함) |', '|---|---|---:|---:|---:|---:|---:|---:|']
    for scenario in ('X-S3','X-S4','X-S5'):
        for mode in 'ABC':
            chosen=[row for row in rows if row['scenario']==scenario and row['mode']==mode]
            values=[statistics.mean(row['firstAssignmentWait']['median'] for row in chosen)]
            for stage in ('assignment_to_receive','receive_to_ack_commit','preparation','authorization_to_render','render_including_save'):
                available=[row['stages'][stage]['median'] for row in chosen if row['stages'][stage]['n']]
                values.append(statistics.mean(available) if available else None)
            lines.append(f"| {scenario} | {mode} | " + ' | '.join('해당 없음' if mode == 'A' and index == 2 else number(v) for index, v in enumerate(values)) + ' |')
    lines += ['', 'Worker별 CPU 한도 대비 docker stats 표본과 실제 Blender render 구간 점유율은 evidence에 따로 보존한다. render 점유율은 전체 슬롯 점유율이나 CPU 사용률과 같지 않다. 정확한 코어·초, 커넥션 획득/Lock 대기 분해 및 최대 열린 연결 수는 미측정이다.', '',
        '## 6. 계측 on/off 진단', '',
        'on/off 양쪽 모두 DB Job.created_at→finished_at을 비교한다. 본 실험의 commit 관측 monotonic Flow Time과 섞지 않는다. 모드별 on/off/off/on 각 2회이므로 OS 변동과 구분되는 정확한 인과 비용을 보장하지 않는다. 이 비용을 본 실험 결과에서 빼거나 결과에 따라 입력을 변경하지 않았다. 단일 Worker 진단은 배정 조합 차이를 없애는 대신, 다중 Worker의 경합 순서가 계측에 의해 바뀌는 효과까지 검증하지는 못한다.', '',
        '| 모드 | on 평균 | off 평균 | 차이 | 차이율 |', '|---|---:|---:|---:|---:|']
    for row in data.get('overhead',[]):
        lines.append(f"| {row['mode']} | {row['onMean']:.3f} | {row['offMean']:.3f} | {row['deltaSeconds']:.3f} | {row['deltaPercent']:.2f}% |")
    lines += ['', '## 7. 원본·검증·제한', '',
        '실행별 원본과 단계 이벤트는 `data/issue114-main-20261121/`에 보존한다. 예비는 별도 `data/issue114-pilot-20261120/`, 계측 진단은 `data/issue114-overhead-main-20261121/`다. 원본 파일 hash 목록은 본 실험 root의 raw-file-manifest.json에 있다. Git에는 [작은 검산 evidence](114-delivery-main-evidence.json)와 보고서만 올린다.', '',
        '서버 단위 253개(Windows 심볼릭 링크 3개 skip), Worker 단위 57개, PostgreSQL 통합 131개, 실제 Blender 서버 8개와 Worker 6개가 실패 없이 통과했다. Python 계측·분석·블록 구성 테스트 15개도 통과했다. 비활성 계측에서 선택하지 않은 후보의 진단용 getter를 읽지 않는지 재현 테스트로 확인했다.', '',
        '54회에 동일 바이너리와 입력을 사용했는지, 각 Task의 Attempt가 하나이고 완료됐는지, 단계 이벤트 수와 CPU 한도가 일치하는지 검사했다. 로컬 PC의 백그라운드 작업, 온도 및 CPU 스케줄링 영향까지 완전히 격리한 실험은 아니다. CI 신뢰구간은 이 환경과 입력의 반복 변동에 관한 값이다.', '',
        '재분석은 Blender를 다시 실행하지 않는다:', '', '```powershell',
        'python -X utf8 scripts/analyze_delivery_main.py --root data/issue114-main-20261121 --overhead-root data/issue114-overhead-main-20261121 --output docs/verification/114-delivery-main-evidence.json',
        'python -X utf8 scripts/report_delivery_main.py --input docs/verification/114-delivery-main-evidence.json --output docs/verification/114-delivery-main.md', '```', '']
    lines += detailed_findings(data)
    return '\n'.join(lines)


def detailed_findings(data):
    """평균 차이와 실제 배정 원인을 구분하고 관측하지 못한 원인은 단정하지 않는다."""
    auxiliary = data['auxiliary']
    lines = ['', '## 8. 결과 해석', '',
        '### 8.1 X-S3: 여유 Worker 선택의 효과와 수신 공백', '',
        'C−B 평균 Flow Time은 6개 블록 모두 음수였다. 평균 차이는 −3.823초이고 bootstrap 95% 구간은 [−4.301, −3.295]초다. P95 차이도 6개 블록 모두 음수였다. C−A 평균 차이는 −5.374초다. 본 조건에서는 선택 효과가 반복해서 관찰됐다.', '',
        '18개 Heavy 프레임 중 A는 1/2/3코어에 각각 6/8/4장, B는 6/0/12장, C는 0/2/16장을 배정했다. C는 주로 3코어를 사용해 Heavy Job의 Flow Time을 B보다 평균 7.194초 줄였다. Light Job의 차이는 평균 −0.453초다. S3 Makespan은 350초의 마지막 제출 목표에 크게 좌우되므로 Flow Time 개선과 같은 크기로 줄어들지 않는다. C−B Makespan 차이의 95% 구간은 0을 포함한다.', '',
        '그러나 개별 Job의 무지연을 보장하지는 못했다. 3번째 블록의 1-heavy는 C에서 B보다 8.775초 늦었다. 당시 3코어의 직전 수신 등록은 선택 30.683초 전이었고, 다음 등록은 선택 0.311초 후였다. 이전 요청이 만료된 뒤 새 요청이 등록되기 전이어서 후보에는 2/1코어만 있었다. C는 계약대로 2코어를 선택했다. 물리적으로 IDLE인 Worker 전체를 고른 이상적인 Push와 실제 Long Polling의 수신 준비 후보는 다르다.', '',
        'B/C는 같은 초기 시작 순서와 입력을 사용하지만 실제 수신 요청의 위상은 완전히 같지 않다. 고정한 예열, IDLE 60초 및 30초 Long Polling 아래 관찰한 결과이며 다른 초기 위상은 별도로 검증하지 않았다. C−B를 Worker 정렬 하나만의 완벽한 인과 효과라고 해석하지 않는다. 결과가 불리하다고 타임아웃이나 준비 절차를 바꾸지 않았다.', '',
        '### 8.2 X-S4: 평균 악화와 지연 전이', '',
        'C−B 평균 Flow Time은 6개 블록 모두 양수였다. 평균 +3.648초의 95% 구간은 [+1.724, +5.659]초다. Heavy는 평균 +4.911초, Light는 +2.385초였다. Makespan은 평균 −2.808초지만 그 구간은 [−10.069, +3.935]초여서 일관된 개선을 확정하기 어렵다. C−A 평균 차이 +0.635초의 구간도 0을 포함한다.', '',
        'C의 복수 후보 선택은 120개 프레임 중 10회였다. 포화된 이후에는 대체로 현재 복귀한 Worker 한 대만 선택할 수 있었다. 첫 블록 B/C는 프레임별 Worker가 모두 같아도 평균 +1.713초 차이가 났다. 그 차이를 배정 정책에 의한 지연 전이라고 단정할 수는 없다.', '',
        '반면 네 번째 블록은 16개 프레임의 Worker가 달랐다. 최초 Heavy 두 장은 B가 3/2코어, C가 2/1코어에 배정했다. C의 첫 선택 당시 후보에 3코어가 없었으므로 준비 후보 차이도 섞여 있다. 이후 3-heavy는 C에서 13.098초 빨라졌지만 5-heavy는 46.541초 늦어졌다. 9-heavy는 12.687초 빨라져, 전체 Makespan은 12.770초 줄어도 평균은 7.126초 늘었다.', '',
        '| 모드 | Job | 프레임 | Worker 코어 | 첫 배정 대비 배정 시각 | 실제 render 구간 |',
        '|---|---|---:|---:|---:|---:|']
    for mode in data['diagnostics'][1]['modes']:
        for frame in mode['frames']:
            if frame['logicalJob'] not in ('3-heavy', '5-heavy'): continue
            lines.append(f"| {mode['mode']} | {frame['logicalJob']} | {frame['frameNumber']} | {frame['cores']} | {frame['assignedOffset']:.3f} | {frame['renderSeconds']:.3f} |")
    lines += ['', '배정 시각은 각 실행의 첫 배정을 0으로 잡은 상대 시각이다. 서로 다른 실행의 절대 시각을 뺀 것이 아니다. C의 5-heavy 마지막 프레임은 더 늦게 1코어에 배정됐고 렌더도 길었다. Job 완료를 결정하는 마지막 프레임이 바뀌었다. 실제 렌더 시간 변동도 있으므로 46.541초 전체를 Worker 선택만의 인과 효과라고 분해할 수는 없다. 여섯 번째 블록에서도 첫 Heavy가 +27.546초 늦어지는 대신 뒤 Job이 빨라지는 배정 차이가 있었다. 예비와 동일한 Job에 동일한 수치가 반복된 것은 아니지만, 다른 Job으로 큰 지연이 옮겨가는 현상은 다시 관찰됐다.', '',
        '### 8.3 X-S5: 렌더 시간 변동과 정책 효과의 구분', '',
        'C−B 평균 차이는 +0.988초이며 구간 [−3.485, +5.910]초가 0을 포함한다. 블록별 평균 차이는 −7.627초부터 +11.737초까지였다. 개선도 악화도 한 방향으로 확정하지 않는다.', '',
        '다섯 번째 블록의 Heavy 6장 Worker 배정은 B/C 모두 3/2/1/3/2/3코어로 같았다. 하지만 1코어 프레임의 render 구간은 B 44.956초, C 55.506초였다. 2코어는 약 20.9~21.4초에서 26.0~26.3초로, 3코어도 약 13.7~14.2초에서 16.3~16.8초로 길어졌다. 이 블록의 평균 +11.737초를 Fastest 선택의 손해로만 해석할 수 없다. 지연된 Heavy의 종료와 뒤 Light의 대기가 함께 늘었다. CPU 클럭과 호스트 외부 부하를 따로 기록하지 않아 이 렌더 변동의 근본 원인은 분리하지 못했다.', '',
        '### 8.4 적용 판단', '',
        'Long Polling에서 여유 Worker 선택 효과는 확인했지만 모든 부하에서 평균/P95/Makespan/개별 지연을 함께 개선하지는 않았다. A→B도 포화 조건에서는 SQL과 수신 확인 비용을 추가하며, Polling 제거만의 효과가 아니다. C는 수신 준비 집합과 비선점 실행의 제약을 그대로 받는다. 이 결과만으로 기본값을 전환하지 않으며 PULL을 유지한다. 새 정책이나 입력 조정은 수행하지 않았다.', '',
        '## 9. 비용·가동률·변동성 세부 집계', '',
        '아래 값도 실행별 지표 6개의 평균이다. SQL/프레임은 업무 계정 SQL을 완료 프레임 수로 나눈 값이다. 성공 배정 P95는 실행별 배정 트랜잭션 P95의 평균이며 전체 표본을 합친 P95가 아니다.', '',
        '| 조건 | 모드 | HTTP/Job | SQL/프레임 | 유휴 204 | 빈 배정 TX 수 | 성공 배정 TX P95(ms) | 빈 배정 TX 중앙값(ms) |',
        '|---|---|---:|---:|---:|---:|---:|---:|']
    for row in auxiliary['byMode']:
        lines.append(f"| {row['scenario']} | {row['mode']} | {row['httpPerJob']:.2f} | {row['sqlPerFrame']:.2f} | {row['idle204Mean']:.1f} | {row['emptyTransactionsMean']:.1f} | {row['assignedTransactionP95Ms']:.3f} | {row['emptyTransactionMedianMs']:.3f} |")
    lines += ['', 'S3의 HTTP 평균은 A 662.5회에서 B 206.0회, C 207.5회로 줄었다. 반면 S4의 SQL/프레임은 A 94.65에서 B 108.07, C 107.78로 늘었다. S5도 A 87.07에서 B 100.27, C 100.56으로 늘었다. 요청 수 감소와 DB 비용 감소를 같은 효과로 보지 않는다.', '',
        '### 9.1 Worker별 render 점유율', '',
        '첫 제출 목표부터 완료 확인까지의 공통 관찰 구간에서 Blender render 호출이 차지한 비율이다. 준비와 수신 확인을 포함한 슬롯 점유율은 아니다. 역할 이름 pilot-1/2/3은 각각 1/2/3 CPU 한도이며 예비 표본이라는 뜻이 아니다.', '',
        '| 조건 | 모드 | 1코어(%) | 2코어(%) | 3코어(%) |', '|---|---|---:|---:|---:|']
    for row in auxiliary['byMode']:
        values = [row['workers'][str(index)]['renderUtilizationMean'] * 100 for index in (1,2,3)]
        lines.append(f"| {row['scenario']} | {row['mode']} | " + ' | '.join(f'{value:.1f}' for value in values) + ' |')
    lines += ['', '### 9.2 CPU 한도 대비 사용률', '',
        'docker stats 표본의 CPU 사용량을 해당 Worker의 CPU 한도로 나눈 평균이다. 전용 물리 코어를 측정한 값이나 정확한 코어·초 적분값은 아니다.', '',
        '| 조건 | 모드 | 1코어(%) | 2코어(%) | 3코어(%) |', '|---|---|---:|---:|---:|']
    for row in auxiliary['byMode']:
        values = [row['workers'][str(index)]['cpuQuotaUtilizationMean'] * 100 for index in (1,2,3)]
        lines.append(f"| {row['scenario']} | {row['mode']} | " + ' | '.join(f'{value:.1f}' for value in values) + ' |')
    lines += ['', '### 9.3 실행 간 평균 Flow Time 변동', '',
        'CV는 6개 실행 평균의 표준편차를 그 평균으로 나눈 값이다. 실행 내 Job들의 CV와 구분한다. 작은 CV를 이유로 결과를 조기 종료하거나 추가 반복하지 않았다.', '',
        '| 조건 | 모드 | 실행 평균 중앙값 | 최소 | 최대 | CV(%) |', '|---|---|---:|---:|---:|---:|']
    for row in auxiliary['byMode']:
        value = row['meanFlowAcrossRuns']
        lines.append(f"| {row['scenario']} | {row['mode']} | {value['median']:.3f} | {value['min']:.3f} | {value['max']:.3f} | {value['cv']*100:.2f} |")
    lines += ['', '## 10. 통제 확인과 실제 비용', '',
        f"본 실험은 {auxiliary['jobCount']}개 Job, {sum(row['frames'] for row in data['coverage'])}개 프레임이다. 모든 프레임은 완료 Attempt 한 개와 render 시작/종료 한 쌍을 갖는다. 예열 162프레임은 주요 성능 표본에서 제외하지만 실행 비용에는 포함한다. 실제 준비·예열·IDLE·환경 종료를 포함한 경과 시간은 {auxiliary['observedWallSeconds']/3600:.3f}시간이었다. 계측 진단 12회와 회귀 테스트는 이 시간에 포함하지 않는다.", '',
        f"제출 목표 대비 최대 실제 전송 지연은 {auxiliary['maximumSubmissionLatenessSeconds']*1000:.1f}ms였다. A/B/C의 Job 생성 순서는 18개 대응 블록 모두 일치했다. S3 18회 모두 이전 Job이 다음 Job commit 전에 끝났다. 입력과 제출 목표를 조건별로 유리하게 다시 잡지 않았다.", '',
        f"컨테이너는 같은 Linux kernel clock을 공유했다. 호스트↔컨테이너 시계 offset의 전후 midpoint 범위 최대는 {auxiliary['maximumMidpointClockRangeSeconds']*1000:.2f}ms였고, 일정 offset 구간의 교집합이 없는 실행은 {auxiliary['invalidConstantClockIntersections']}/54회였다. 따라서 수 ms의 교차 프로세스 차이를 우열로 해석하지 않는다. 같은 서버 JVM의 주요 Flow Time/Makespan은 monotonic clock을 사용하므로 이 offset을 빼서 계산하지 않는다.", '',
        '본 실험 접수 구간에서 집계한 HTTP 응답은 200/201/204뿐이었다. 전체 begin/end는 구간 경계에 걸친 Long Polling 때문에 완전히 같은 요청 집합이 아니므로 둘의 건수를 강제로 맞추지 않았다.', '',
        '계측 진단은 5회 완료 후 C: 여유가 시작보다 약 2.4GB 줄어 기존 공간 보호 조건으로 멈췄다. 완료한 5회를 재실행하지 않고 남은 7회만 같은 도구·입력·바이너리로 재개했다. 그 뒤 공간이 회복됐으며 정확한 감소 원인은 확정하지 못했다. 다른 프로젝트의 컨테이너/볼륨/이미지는 삭제하지 않았다. 이 중단은 본 실험 시작 전이며 54회 본 실험에는 실패·중단·대체 실행이 없다.', '',
        '원본 보존과 Docker 정리는 분리했다. Compose 프로젝트 rendergrid-issue-114의 실행별 컨테이너와 네트워크만 종료했다. 새 이미지나 명명 볼륨은 만들지 않았다. 전용 회귀 PostgreSQL은 중지 상태로 유지한다. 원본 로그·DB 발췌·리소스 표본·단계 이벤트는 로컬에 남기고 Git에는 집계만 포함한다.', '']
    return lines


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input',required=True,type=Path)
    parser.add_argument('--output',required=True,type=Path)
    args=parser.parse_args()
    args.output.write_text(report(load(args.input)),encoding='utf-8')


if __name__ == '__main__': main()
