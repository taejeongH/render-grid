"""제품 실행과 분리된 자원 수집의 요청 경계와 제한된 병렬 실행을 관리한다."""

from concurrent.futures import FIRST_EXCEPTION, ThreadPoolExecutor, wait
from datetime import datetime, timezone
import json
import math
import time


MODES = ('legacy', 'bounded', 'off')


def utc_now():
    return datetime.now(timezone.utc).isoformat()


def timed_sample(kind, operation, service=None):
    before, monotonic = utc_now(), time.monotonic()
    record = {'collector_schema_version': 2, 'kind': kind, 'before': before,
              'monotonic_seconds': monotonic}
    if service is not None:
        record['service'] = service
    try:
        record['raw'] = operation()
    except Exception as error:
        record.update(collector_error=type(error).__name__, message=str(error), at=utc_now())
    record.update(after=utc_now(), elapsed_seconds=time.monotonic() - monotonic)
    return record


def periodic(stop, interval, sample, emit):
    # 지연된 표본을 한꺼번에 따라잡지 않으며 생략한 예정 횟수를 원본에 남긴다.
    deadline = time.monotonic()
    while not stop.is_set():
        if stop.wait(max(0, deadline - time.monotonic())):
            break
        record = sample()
        deadline += interval
        skipped = max(0, math.floor((time.monotonic() - deadline) / interval) + 1)
        deadline += skipped * interval
        record.update(target_interval_seconds=interval, skipped_deadlines=skipped)
        emit(record)


def collect_resources(pilot, directory, stop, host_sample, services):
    mode = pilot.collector_mode
    if mode not in MODES:
        raise ValueError('알 수 없는 자원 수집 방식입니다.')
    if mode == 'off':
        # DB 관측/Job 시각/게이트/시계 확인은 공통 실행기에 그대로 남는다.
        return
    interval = pilot.profile['sampling']['resource_seconds']
    if type(interval) not in (int, float) or not math.isfinite(interval) or interval <= 0:
        raise ValueError('자원 수집 주기는 유한한 양수여야 합니다.')

    def emit(record):
        record['collector_mode'] = mode
        pilot.append(directory / 'resources.jsonl', record)

    def containers():
        raw = pilot.invoke('docker', 'stats', '--no-stream', '--format', '{{json .}}',
                           *(f'{pilot.project}-{service}-1' for service in services), maximum=15)
        return [json.loads(line) for line in raw.splitlines() if line]

    def cgroup(service):
        return pilot.invoke('docker', 'exec', f'{pilot.project}-{service}-1', 'sh', '-c',
                            'cat /sys/fs/cgroup/cpu.stat /sys/fs/cgroup/memory.events '
                            '/sys/fs/cgroup/memory.swap.current', maximum=5)

    def details():
        values = {}
        for service in services:
            if stop.is_set():
                break
            record = timed_sample('cgroup_service', lambda: cgroup(service), service)
            emit(record)
            if 'raw' in record:
                values[service] = record['raw']
        return values

    stages = [('host', host_sample), ('containers', containers), ('cgroup', details)]
    if mode == 'legacy':
        while not stop.is_set():
            cycle = time.monotonic()
            for kind, operation in stages:
                if stop.is_set():
                    break
                emit(timed_sample(kind, operation))
            stop.wait(max(0, interval - (time.monotonic() - cycle)))
        return

    # 각 종류는 한 개의 작업만 유지한다. 대기열/연결/표본 버퍼가 계속 증가하지 않는다.
    # 서비스별 상세 조회는 세 번째 스레드 안에서 순차 실행해 최대 동시 외부 명령은 3개다.
    with ThreadPoolExecutor(max_workers=3, thread_name_prefix='resource-collector') as executor:
        futures = [executor.submit(periodic, stop, 10 if kind == 'cgroup' else interval,
                                  lambda kind=kind, operation=operation: timed_sample(kind, operation), emit)
                   for kind, operation in stages]
        try:
            wait(futures, return_when=FIRST_EXCEPTION)
            stop.set()
            for future in futures:
                future.result()
        finally:
            stop.set()
