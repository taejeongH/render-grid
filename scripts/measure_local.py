"""#85 승인 프로필의 공간 사전 확인과 최대 7 Job 사전 검증을 수행한다."""

import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import statistics
import subprocess
import tarfile
import threading
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from analyze_measurement import analyze
from resource_collector import MODES, collect_resources


REPOSITORY = Path(__file__).resolve().parents[1]
PROFILE = Path(__file__).with_name('measurement85.json')
SERVICES = ('server', 'postgres', 'gateway', 'worker-1', 'worker-2')
TERMINAL = {'COMPLETED', 'FAILED', 'PARTIALLY_COMPLETED', 'CANCELLED'}
GIB = 1024 ** 3


def now():
    return datetime.now(timezone.utc).isoformat()


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False), encoding='utf-8')


def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def command(*arguments, timeout=30, input=None):
    return subprocess.run(arguments, input=input, capture_output=True, text=True,
                          encoding='utf-8', errors='replace', check=True, timeout=timeout).stdout.strip()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def load_profile(path):
    profile = read(path)
    # #86의 별도 프로필은 그 이슈의 승인 뒤 확장한다. 이번 CLI로 규모를 늘릴 수 없다.
    require(profile == read(PROFILE), '이번 실행은 승인된 measurement85.json 프로필만 지원합니다.')
    return profile


def tree_bytes(root):
    return sum(path.stat().st_size for path in root.rglob('*') if path.is_file() and not path.is_symlink())


def existing_parent(path):
    while not path.exists():
        path = path.parent
    return path


def capacity_report(root, storage_paths, minimum, disk_usage=shutil.disk_usage):
    require(bool(storage_paths), 'Docker 실제 저장 위치를 먼저 확인해야 합니다.')
    locations = [('results', existing_parent(root.resolve()))]
    for path in storage_paths:
        require(path.exists(), 'Docker 저장 위치가 존재하지 않습니다.')
        locations.append(('docker', path.resolve()))
    checks = []
    for kind, path in locations:
        usage = disk_usage(path if path.is_dir() else path.parent)
        checks.append({'kind': kind, 'path': str(path), 'free_bytes': usage.free,
                       'minimum_bytes': minimum, 'ok': usage.free >= minimum})
    return {'at': now(), 'ok': all(row['ok'] for row in checks), 'checks': checks}


def check_ports(ports):
    # 종료된 연결의 TIME_WAIT는 허용하되 실제 리스너와의 충돌은 그대로 거부한다.
    for port in ports:
        with socket.create_server(('127.0.0.1', port)):
            pass


def discover_storage(explicit):
    if explicit:
        return [Path(value).resolve() for value in explicit]
    if os.name == 'nt':
        base = Path(os.environ['LOCALAPPDATA']) / 'Docker' / 'wsl'
        return sorted(base.rglob('*.vhdx'))
    return [Path(command('docker', 'info', '--format', '{{.DockerRootDir}}'))]


def containers():
    result = []
    for identity in command('docker', 'ps', '-aq').splitlines():
        # Config.Env와 프로세스 인자를 읽지 않으며 공개 가능한 상태 필드만 선택한다.
        template = ('{"id":{{json .Id}},"name":{{json .Name}},"project":'
                    '{{json (index .Config.Labels "com.docker.compose.project")}},'
                    '"running":{{json .State.Running}},"started_at":{{json .State.StartedAt}},'
                    '"finished_at":{{json .State.FinishedAt}},"restart_count":{{.RestartCount}}}')
        result.append(json.loads(command('docker', 'inspect', '--format', template, identity)))
    return result


def pause_targets(before, allowed):
    return [row['id'] for row in before if row['running'] and row['project'] in allowed]


def deterministic_zip(directory, destination):
    with zipfile.ZipFile(destination, 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in ('measurement.blend', 'texture.png'):
            entry = zipfile.ZipInfo(name, (2020, 1, 1, 0, 0, 0))
            entry.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(entry, (directory / name).read_bytes())


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def host_sample():
    if os.name == 'nt':
        script = ("$c=Get-CimInstance Win32_PerfFormattedData_PerfOS_Processor -Filter \"Name='_Total'\" -ErrorAction Stop;"
                  "$m=Get-CimInstance Win32_OperatingSystem -ErrorAction Stop;"
                  "$d=Get-CimInstance Win32_PerfFormattedData_PerfDisk_PhysicalDisk -Filter \"Name='_Total'\" -ErrorAction Stop;"
                  "@{cpu_percent=$c.PercentProcessorTime;memory_available_bytes=($m.FreePhysicalMemory*1024);"
                  "disk_bytes_per_second=$d.DiskBytesPersec;disk_queue=$d.CurrentDiskQueueLength} | ConvertTo-Json -Compress")
        return json.loads(command('powershell', '-NoProfile', '-Command', script, timeout=15))
    return {'proc_stat': Path('/proc/stat').read_text().splitlines()[0],
            'proc_meminfo': Path('/proc/meminfo').read_text(),
            'proc_diskstats': Path('/proc/diskstats').read_text()}


def environment_snapshot():
    if os.name == 'nt':
        script = ("$ErrorActionPreference='Stop';@{cpu=@(Get-CimInstance Win32_Processor | Select-Object Name,NumberOfCores,NumberOfLogicalProcessors);"
                  "os=Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,TotalVisibleMemorySize;"
                  "power=(powercfg /getactivescheme)} | ConvertTo-Json -Depth 4 -Compress")
        result = json.loads(command('powershell', '-NoProfile', '-Command', script, timeout=20))
        raw = subprocess.run(['wsl', '--version'], capture_output=True, check=True, timeout=15).stdout
        result['wsl'] = raw.decode('utf-16-le' if raw.count(b'\0') > len(raw) / 4 else 'utf-8', errors='replace').strip()
        return result
    return {'uname': command('uname', '-a'), 'cpuinfo': Path('/proc/cpuinfo').read_text(),
            'meminfo': Path('/proc/meminfo').read_text()}


def recovery_intervals(snapshot, samples):
    reservations = {}
    for sample in samples:
        for task in sample.get('database', {}).get('task', []):
            if task.get('retry_available_at') and task.get('current_attempt_id'):
                reservations.setdefault(task['current_attempt_id'], task['retry_available_at'])
    def gap(start, end):
        if not start or not end:
            return None
        return (datetime.fromisoformat(end) - datetime.fromisoformat(start)).total_seconds()
    result = []
    for old in snapshot['task_attempt']:
        if old['status'] != 'EXPIRED':
            continue
        successor = next((row for row in snapshot['task_attempt'] if row['task_id'] == old['task_id']
                          and row['execution_round'] == old['execution_round']
                          and row['attempt_number'] == old['attempt_number'] + 1), None)
        reservation = reservations.get(old['id'])
        if old.get('stop_reason') == 'RESULT_SUPERSEDED' and old.get('stop_requested_at') == old['finished_at']:
            # 채택에 따른 실행 권한 종료를 Lease 만료 후 회수 시간으로 계산하지 않는다.
            result.append({'attempt_id': old['id'], 'L': old['lease_expires_at'], 'R': old['finished_at'],
                           'B': None, 'A': successor['assigned_at'] if successor else None,
                           'expiry_to_recovery_seconds': None, 'backoff_seconds': None, 'post_backoff_seconds': None,
                           'not_applicable_reason': 'RESULT_SUPERSEDED'})
            continue
        result.append({'attempt_id': old['id'], 'L': old['lease_expires_at'], 'R': old['finished_at'],
                       'B': reservation, 'A': successor['assigned_at'] if successor else None,
                       'expiry_to_recovery_seconds': gap(old['lease_expires_at'], old['finished_at']),
                       'backoff_seconds': gap(old['finished_at'], reservation),
                       'post_backoff_seconds': gap(reservation, successor['assigned_at'] if successor else None)})
    return result


def variation(values):
    if not values:
        return {'n': 0}
    mean = statistics.mean(values)
    median = statistics.median(values)
    return {'n': len(values), 'values': values, 'min': min(values), 'median': median, 'max': max(values),
            'range_over_median': (max(values) - min(values)) / median if median else None,
            'sample_stdev_over_mean': statistics.stdev(values) / mean if len(values) > 1 and mean else None}


def timestamp(value):
    return datetime.fromisoformat(value.replace('Z', '+00:00').replace(',', '.')).timestamp()


def memory_bytes(value):
    match = re.fullmatch(r'([\d.]+)\s*(B|kB|KB|MB|GB|KiB|MiB|GiB|TiB)', value.strip())
    require(match is not None, '메모리 단위를 해석할 수 없습니다.')
    unit = {'B': 1, 'kB': 1000, 'KB': 1000, 'MB': 1000 ** 2, 'GB': 1000 ** 3,
            'KiB': 1024, 'MiB': 1024 ** 2, 'GiB': GIB, 'TiB': 1024 ** 4}[match[2]]
    return float(match[1]) * unit


def resource_summary(records, start, end, profile):
    groups, errors = {}, []
    version = 2 if any(row.get('collector_schema_version') == 2 for row in records) else 1
    missing_observations, stages = [], {}
    for record in records:
        if record.get('collector_schema_version') == 2:
            key = record['kind'] + (':' + record['service'] if 'service' in record else '')
            stage = stages.setdefault(key, {'cost_seconds': [], 'after': [], 'errors': 0, 'skipped_deadlines': 0})
            stage['cost_seconds'].append(record['elapsed_seconds'])
            stage['after'].append(record['monotonic_seconds'] + record['elapsed_seconds'])
            stage['errors'] += int('collector_error' in record)
            stage['skipped_deadlines'] += record.get('skipped_deadlines', 0)
        if 'collector_error' in record:
            errors.append({'kind': record['kind'], 'service': record.get('service'),
                           'at': record['at'], 'type': record['collector_error']})
        if record.get('kind') != 'containers':
            continue
        present = set()
        for raw in record.get('raw', []):
            service = next((name for name in SERVICES if raw['Name'].endswith('-' + name + '-1')), None)
            # 중지된 컨테이너의 Docker 0 표시는 유효한 CPU/메모리 표본으로 세지 않는다.
            if service and not (version == 2 and str(raw.get('PIDs')) == '0'):
                present.add(service)
                groups.setdefault(service, []).append((timestamp(record['after']),
                    float(raw['CPUPerc'].strip('%')), memory_bytes(raw['MemUsage'].split('/')[0])))
        if version == 2:
            missing = sorted(set(SERVICES) - present)
            if missing:
                at = record['after']
                missing_observations.append({'at': at, 'services': missing})
                for service in missing:
                    groups.setdefault(service, []).append((timestamp(at), None, None))
    window_start, window_end = timestamp(start), timestamp(end)
    require(window_end >= window_start, '자원 관측 창이 역전되었습니다.')
    output = {}
    for service, samples in groups.items():
        covered = cpu_area = memory_area = 0
        gaps = []
        for previous, following in zip(samples, samples[1:]):
            duration = following[0] - previous[0]
            require(duration >= 0, '자원 관측 시계가 역전되었습니다.')
            if duration > profile['sampling']['max_gap_seconds']:
                gaps.append(duration)
                continue
            if previous[1] is None or following[1] is None:
                continue
            width = max(0, min(window_end, following[0]) - max(window_start, previous[0]))
            covered += width
            cpu_area += previous[1] * width
            memory_area += previous[2] * width
        valid = [sample for sample in samples if sample[1] is not None]
        output[service] = {'samples': len(valid), 'covered_seconds': covered, 'long_gaps_seconds': gaps,
            'window_seconds': window_end - window_start,
            'coverage': covered / (window_end - window_start) if window_end > window_start else None,
            'cpu_percent_one_logical_cpu': cpu_area / covered if covered else None,
            'cpu_percent_of_quota': cpu_area / covered / profile['resources'][service]['cpus'] if covered else None,
            'memory_bytes': memory_area / covered if covered else None,
            'actual_interval_seconds': variation([right[0] - left[0] for left, right in zip(valid, valid[1:])])}
    return {'analysis_schema_version': version, 'services': output, 'errors': errors,
            'host_aggregation': 'raw_only', 'missing_observations': missing_observations,
            'missing_services': sorted(name for name in SERVICES if not output.get(name, {}).get('samples')),
            'stages': {key: {'cost_seconds': variation(value['cost_seconds']),
                'actual_interval_seconds': variation([right - left for left, right in zip(value['after'], value['after'][1:])]),
                'errors': value['errors'], 'skipped_deadlines': value['skipped_deadlines']} for key, value in stages.items()}}


def lines(path):
    return [json.loads(line) for line in path.read_text(encoding='utf-8').splitlines() if line] if path.exists() else []


def request_summary(events):
    groups = {}
    for event in events:
        if event['event'] == 'response':
            key = f'{event["method"]} {event["path"]} {event["status"]}'
            groups.setdefault(key, []).append(event['elapsed_seconds'])
    return {key: variation(values) for key, values in groups.items()}


def slot_wait_observations(events, samples):
    output = []
    for claim in events:
        if claim.get('attempt_id') is None or claim['event'] != 'response':
            continue
        worker = claim['worker_id']
        idle = [row for row in events if row['seq'] < claim['seq'] and row.get('worker_id') == worker
                and row.get('available_slots') == 1 and row.get('active_attempt_ids') == []]
        if not idle:
            continue
        idle = idle[-1]
        if any(row['seq'] > idle['seq'] and row['seq'] < claim['seq'] and row.get('worker_id') == worker
               and row.get('attempt_id') is not None for row in events):
            continue
        # 준비된 Task가 실제 관측된 경우에만 빈 슬롯 대기 후보를 만든다.
        prior = [sample for sample in samples if timestamp(sample['after']) <= timestamp(idle['at'])]
        ready = prior and prior[-1]['database']['job'][0]['status'] in ('PENDING', 'RUNNING') and any(
            task['status'] == 'PENDING' and (not task['retry_available_at']
            or timestamp(task['retry_available_at']) <= timestamp(idle['at'])) for task in prior[-1]['database']['task'])
        if ready:
            output.append({'worker_id': worker, 'attempt_id': claim['attempt_id'], 'idle_report_at': idle['at'],
                'claim_response_at': claim['at'], 'observed_idle_report_to_claim_seconds': timestamp(claim['at']) - timestamp(idle['at']),
                'exact_slot_release_measured': False})
    return output


def audit_snapshot(snapshot):
    for task in snapshot['task']:
        attempts = [row for row in snapshot['task_attempt'] if row['task_id'] == task['id']]
        active = [row for row in attempts if row['status'] in ('ASSIGNED', 'RUNNING')]
        require(len(active) <= 1, 'Task에 활성 Attempt가 둘 이상 있습니다.')
        require(not active or active[0]['id'] == task['current_attempt_id'], '활성 Attempt와 현재 참조가 다릅니다.')
        require(0 <= task['retry_count'] <= 3, '재시도 예산 범위가 유효하지 않습니다.')
        outputs = [row for row in snapshot['render_output'] if row['task_id'] == task['id']]
        require(len(outputs) == (1 if task['status'] == 'COMPLETED' else 0), 'Task와 확정 결과 수가 일치하지 않습니다.')
        if outputs:
            owner = next((row for row in attempts if row['id'] == outputs[0]['attempt_id']), None)
            ordinary = owner is not None and owner['id'] == task['current_attempt_id'] and owner['status'] == 'COMPLETED'
            adopted = (owner is not None and not active and outputs[0].get('adopted_at') is not None
                       and owner['execution_round'] == task['execution_round'] and owner['started_at'] is not None
                       and outputs[0].get('sha256') is not None)
            require(ordinary or adopted, '확정 결과 소유권 또는 채택 근거가 일치하지 않습니다.')


def recovery_detection(directory, result):
    records = []
    log = directory / 'server.log'
    if log.exists():
        for line in log.read_text(encoding='utf-8', errors='replace').splitlines():
            if '{' not in line:
                continue
            try:
                row = json.loads(line[line.index('{'):])
            except ValueError:
                continue
            if row.get('event') in ('attempt_detection', 'worker_detection'):
                records.append(row)
    offsets = []
    for clock in result.get('clock_before', []) + result.get('clock_after', []):
        if clock['service'] == 'server' and 'utc' in clock:
            offsets.append((timestamp(clock['utc']) - timestamp(clock['after']),
                            timestamp(clock['utc']) - timestamp(clock['before'])))
    # 재기동/시계 점프가 있을 수 있으므로 모든 표본을 포함하는 보수적 범위를 쓴다.
    low = min((value[0] for value in offsets), default=None)
    high = max((value[1] for value in offsets), default=None)
    for recovery in result.get('recovery', []):
        detection = next((row for row in records if row.get('attempt_id') == recovery['attempt_id']
                          and row.get('result') == 'recovered'), None)
        recovery['D_attempt'] = detection.get('observed_at') if detection else None
        recovery['fault_to_detection_bounds_seconds'] = None
        if detection and result.get('fault') and low is not None:
            at = timestamp(detection['observed_at'])
            recovery['fault_to_detection_bounds_seconds'] = [at - timestamp(result['fault']['after']) - high,
                                                              at - timestamp(result['fault']['before']) - low]
    return {'server_offset_bounds_seconds': [low, high], 'records': records}


class Pilot:
    def __init__(self, root, storage_paths, profile):
        self.root, self.storage_paths, self.profile = root.resolve(), storage_paths, profile
        self.project = 'rendergrid-measure85-' + datetime.now(timezone.utc).strftime('%Y%m%d%H%M%S') + '-' + secrets.token_hex(2)
        self.base = f'http://127.0.0.1:{profile["ports"]["api"]}'
        self.gate = f'http://127.0.0.1:{profile["ports"]["control"]}'
        self.compose = ['docker', 'compose', '-p', self.project, '--env-file', str(self.root / '.env'),
                        '-f', str(REPOSITORY / 'scripts/compose.measurement.yaml')]
        self.deadline = time.monotonic() + profile['limits']['session_seconds']
        self.job_deadline = self.deadline
        self.cursor = 0
        self.lock = threading.Lock()
        self.cleanup_errors = []
        self.paused = []
        self.current_job = None
        self.current_job_terminal = False
        self.mutated = False
        self.prebuilt = False
        self.shared_input = None
        self.collector_mode = 'legacy'

    def remaining(self, maximum=30):
        seconds = min(self.deadline, self.job_deadline) - time.monotonic()
        if seconds <= 0:
            raise TimeoutError('승인된 실행 시간 상한에 도달했습니다.')
        return max(0.01, min(maximum, seconds))

    def invoke(self, *arguments, maximum=30, input=None):
        return command(*arguments, timeout=self.remaining(maximum), input=input)

    def check_budget(self):
        self.remaining()
        require(tree_bytes(self.root) < self.profile['limits']['raw_bytes'], '원시 자료 상한에 도달했습니다.')
        report = capacity_report(self.root, self.storage_paths, self.profile['limits']['min_free_bytes'])
        require(report['ok'], '결과 또는 Docker 저장소 여유가 프로필의 최소값보다 작습니다.')
        return report

    def append(self, path, value):
        with self.lock:
            require(tree_bytes(self.root) < self.profile['limits']['raw_bytes'], '원시 자료 상한에 도달했습니다.')
            with path.open('a', encoding='utf-8') as stream:
                stream.write(json.dumps(value, ensure_ascii=False, allow_nan=False) + '\n')

    def request(self, base, path='', data=None, expected=200, headers=None, method=None):
        headers = dict(headers or {})
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data).encode()
            headers['Content-Type'] = 'application/json'
        started, monotonic = now(), time.monotonic()
        try:
            response = urllib.request.urlopen(urllib.request.Request(base + path, data, headers, method=method),
                                              timeout=self.remaining(15))
        except urllib.error.HTTPError as error:
            response = error
        with response:
            # 파일 다운로드는 승인된 자료 상한 안에서만 메모리에 읽는다.
            size_limit = min(self.profile['limits']['raw_bytes'] - tree_bytes(self.root), 64 * 1024 ** 2)
            require(size_limit > 0, '원시 자료 상한에 도달했습니다.')
            payload = response.read(size_limit + 1)
            require(len(payload) <= size_limit, '개별 HTTP 자료 크기 상한을 초과했습니다.')
            status = response.code
        self.append(self.root / 'requests.jsonl', {'path': path.split('?')[0], 'started_at': started,
                    'received_at': now(), 'monotonic_seconds': monotonic, 'elapsed_seconds': time.monotonic() - monotonic,
                    'status': status})
        require(status == expected, f'측정 요청이 실패했습니다: HTTP {status}')
        return json.loads(payload) if payload[:1] in (b'{', b'[') else payload

    def container(self, service):
        require(service in SERVICES, '알 수 없는 측정 서비스입니다.')
        name = f'{self.project}-{service}-1'
        label = self.invoke('docker', 'inspect', '--format', '{{index .Config.Labels "com.docker.compose.project"}}', name)
        require(label == self.project, '측정 전용 컨테이너 소속이 일치하지 않습니다.')
        return name

    def wait(self, check, seconds=120):
        end = min(time.monotonic() + seconds, self.deadline, self.job_deadline)
        last_error = None
        while time.monotonic() < end:
            try:
                value = check()
                if value:
                    return value
            except (OSError, ValueError, subprocess.SubprocessError) as error:
                last_error = error
                self.append(self.root / 'wait-errors.jsonl', {'at': now(), 'type': type(error).__name__, 'message': str(error)})
            time.sleep(min(1, max(0, end - time.monotonic())))
        raise TimeoutError('측정 조건 확인 시간이 초과되었습니다.') from last_error

    def clocks(self):
        samples = []
        for service in ('server', 'worker-1', 'worker-2', 'postgres'):
            for _ in range(5):
                started, mono = now(), time.monotonic()
                sample = {'service': service, 'before': started, 'monotonic_seconds': mono}
                try:
                    sample['utc'] = self.invoke('docker', 'exec', self.container(service), 'date', '--iso-8601=ns')
                except subprocess.SubprocessError as error:
                    sample['error'] = str(error)
                sample.update(after=now(), elapsed_seconds=time.monotonic() - mono)
                samples.append(sample)
        return samples

    def ready_workers(self):
        sql = ("SELECT count(*) FROM (SELECT DISTINCT ON (name) * FROM worker "
               "WHERE name IN ('measurement-worker-1','measurement-worker-2') ORDER BY name,id DESC) w "
               "WHERE status='IDLE' AND available_slots=1 AND last_heartbeat_at > now()-interval '20 seconds';")
        return self.invoke('docker', 'exec', '-i', self.container('postgres'), 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1',
                           '-U', 'rendergrid', '-d', 'rendergrid', input=sql) == '2'

    def snapshot(self):
        require(type(self.current_job) is int and self.current_job > 0, '수집할 Job이 없습니다.')
        selected = f'SELECT id FROM task WHERE job_id={self.current_job}'
        filters = {'job': f'id={self.current_job}', 'task': f'job_id={self.current_job}',
                   'task_attempt': f'task_id IN ({selected})', 'render_output': f'task_id IN ({selected})',
                   'worker': f'id IN (SELECT worker_id FROM task_attempt WHERE task_id IN ({selected}))'}
        sql = 'SELECT json_build_object(' + ','.join(
            f"'{table}',(SELECT coalesce(json_agg(x),'[]') FROM (SELECT * FROM {table} WHERE {where} ORDER BY id) x)"
            for table, where in filters.items()) + ');'
        snapshot = json.loads(self.invoke('docker', 'exec', '-i', self.container('postgres'), 'psql', '-XqAt',
                                         '-v', 'ON_ERROR_STOP=1', '-U', 'rendergrid', '-d', 'rendergrid', input=sql))
        for attempt in snapshot['task_attempt']:
            attempt.pop('recovery_secret_hash', None)
        return snapshot

    def setup(self):
        self.check_budget()
        write(self.root / 'host-environment.json', environment_snapshot())
        engine = json.loads(self.invoke('docker', 'info', '--format', '{"cpus":{{.NCPU}},"memory":{{.MemTotal}}}'))
        minimum = self.profile.get('engine', {'cpus': 12, 'memory_gib': 30})
        require(engine['cpus'] >= minimum['cpus'] and engine['memory'] >= minimum['memory_gib'] * GIB, '측정 프로필에 필요한 Docker CPU/메모리가 부족합니다.')
        require(not self.invoke('docker', 'ps', '-aq', '--filter', f'label=com.docker.compose.project={self.project}'), '기존 측정 컨테이너가 있습니다.')
        require(not self.invoke('docker', 'volume', 'ls', '-q', '--filter', f'label=com.docker.compose.project={self.project}'), '기존 측정 볼륨이 있습니다.')
        check_ports(self.profile['ports'].values())
        before = containers()
        write(self.root / 'preserved-before.json', before)
        for identity in pause_targets(before, self.profile['pause_projects']):
            # 명령 실패 직전 일부 중지된 경우에도 복원 대상으로 남긴다.
            self.paused.append(identity)
            self.invoke('docker', 'stop', '-t', '30', identity, maximum=45)
        env = (f'MEASUREMENT_PROJECT={self.project}\nMEASUREMENT_API_PORT={self.profile["ports"]["api"]}\n'
               f'MEASUREMENT_CONTROL_PORT={self.profile["ports"]["control"]}\n'
               f'DB_PASSWORD={secrets.token_hex(24)}\nINTERNAL_API_TOKEN={secrets.token_hex(32)}\n')
        with (self.root / '.env').open('x', encoding='utf-8') as stream:
            stream.write(env)
        self.mutated = True
        # 빌드 출력은 비공개 원시 자료로 남기며 측정 창과 분리한다.
        if not self.prebuilt:
            self.capture(self.root / 'build.log', *self.compose, 'build', 'server', 'worker-1', timeout=1800)
        self.check_budget()
        self.invoke(*self.compose, 'up', '-d', '--no-build', 'postgres', 'server', 'gateway', maximum=120)
        self.wait(lambda: self.request(self.base, '/actuator/health')['status'] == 'UP')
        self.wait(lambda: self.request(self.gate).get('cursor') is not None)
        self.invoke(*self.compose, 'up', '-d', '--no-build', 'worker-1', 'worker-2', maximum=120)
        identities = {}
        for service in SERVICES:
            name = self.container(service)
            template = '{"image":{{json .Image}},"cpu":{{.HostConfig.NanoCpus}},"memory":{{.HostConfig.Memory}},"swap":{{.HostConfig.MemorySwap}}}'
            actual = json.loads(self.invoke('docker', 'inspect', '--format', template, name))
            expected = self.profile['resources'][service]
            require(actual['cpu'] == expected['cpus'] * 1e9 and actual['memory'] == expected['memory_gib'] * GIB
                    and actual['swap'] == actual['memory'], '실제 컨테이너 자원 한도가 승인 프로필과 다릅니다.')
            actual['repo_digests'] = json.loads(self.invoke('docker', 'image', 'inspect', actual['image'], '--format', '{{json .RepoDigests}}'))
            identities[service] = actual
        identities['java'] = self.invoke('docker', 'exec', self.container('worker-1'), 'java', '--version')
        identities['blender'] = self.invoke('docker', 'exec', self.container('worker-1'), 'blender', '--version')
        identities['postgres_version'] = self.invoke('docker', 'exec', self.container('postgres'), 'postgres', '--version')
        identities['node'] = self.invoke('docker', 'exec', self.container('gateway'), 'node', '--version')
        identities['docker'] = self.invoke('docker', 'info', '--format', '{"cpus":{{.NCPU}},"memory":{{.MemTotal}},"version":{{json .ServerVersion}}}')
        write(self.root / 'versions.json', identities)
        self.wait(self.ready_workers)

    def capture(self, destination, *arguments, timeout=30):
        # 대용량 로그도 상한을 넘겨 무제한 저장하지 않는다. 비밀 env는 명령 인자로 전달하지 않는다.
        with destination.open('xb') as output:
            process = subprocess.Popen(arguments, stdout=output, stderr=subprocess.STDOUT)
            end = time.monotonic() + min(timeout, self.remaining(timeout))
            try:
                while process.poll() is None:
                    self.check_budget()
                    require(time.monotonic() < end, '명령 실행 시간 상한에 도달했습니다.')
                    time.sleep(0.2)
                require(process.returncode == 0, f'외부 명령이 실패했습니다. 종료 코드: {process.returncode}')
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=10)

    def fixture(self):
        shared = self.shared_input
        if shared and (shared / 'input.zip').exists():
            shutil.copytree(shared / 'fixture', self.root / 'fixture')
            shutil.copyfile(shared / 'input.zip', self.root / 'input.zip')
        else:
            server = self.container('server')
            self.invoke('docker', 'cp', str(REPOSITORY / 'scripts/measurement_fixture.py'), server + ':/tmp/measurement_fixture.py')
            write(self.root / 'fixture-profile.json', self.profile['input'])
            self.invoke('docker', 'cp', str(self.root / 'fixture-profile.json'), server + ':/tmp/fixture-profile.json')
            self.invoke('docker', 'exec', server, 'blender', '--background', '--factory-startup', '--python-exit-code', '20',
                        '--python', '/tmp/measurement_fixture.py', '--', '/tmp/measurement85', '/tmp/fixture-profile.json', maximum=120)
            self.invoke('docker', 'cp', server + ':/tmp/measurement85', str(self.root / 'fixture'))
            deterministic_zip(self.root / 'fixture', self.root / 'input.zip')
            if shared:
                shared.mkdir(parents=True, exist_ok=False)
                shutil.copytree(self.root / 'fixture', shared / 'fixture')
                shutil.copyfile(self.root / 'input.zip', shared / 'input.zip')
        self.register_fixture(self.root)

    def register_fixture(self, directory):
        actual = read(directory / 'fixture/settings.json')
        expected = self.profile['input']
        require(actual['threads_mode'] == 'FIXED' and actual['threads'] == expected['threads']
                and actual['samples'] == expected['samples'] and actual['frames'] == [1, expected['frames']]
                and actual['resolution'] == [expected['resolution']] * 2
                and not actual['adaptive'] and not actual['denoising'], '저장된 측정 입력 설정이 다릅니다.')
        payload = (directory / 'input.zip').read_bytes()
        boundary = 'rendergrid-measure85'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="measurement.zip"\r\n'
                'Content-Type: application/zip\r\n\r\n').encode() + payload + f'\r\n--{boundary}--\r\n'.encode()
        self.project_id = self.request(self.base, '/api/v1/projects', body, expected=201,
            headers={'Content-Type': f'multipart/form-data; boundary={boundary}'})['id']
        self.request(self.base, f'/api/v1/projects/{self.project_id}/scenes?' + urllib.parse.urlencode({'blendFile': 'measurement.blend'}))
        write(directory / 'input.json', {'sha256': digest(directory / 'input.zip'), 'settings': actual,
                                        'generator_sha256': digest(REPOSITORY / 'scripts/measurement_fixture.py')})

    def collect(self, directory, stop):
        try:
            self._collect(directory, stop)
        except Exception:
            # 스레드 실패를 주 실행이 확인할 수 있도록 반드시 보존한다.
            (directory / 'collector-error.txt').write_text(traceback.format_exc(), encoding='utf-8')

    def _collect(self, directory, stop):
        collect_resources(self, directory, stop, host_sample, SERVICES)

    def gate_events(self, directory):
        data = self.request(self.gate, f'/?after={self.cursor}')
        self.append(directory / 'gateway.jsonl', data)
        self.cursor = data['cursor']
        require(data['lost'] == 0, '게이트 사건 수집에 공백이 발생했습니다.')
        return data

    def kill(self, service, events):
        name = self.container(service)
        events.append({'event': 'kill_started', 'service': service, 'at': now(), 'monotonic_seconds': time.monotonic()})
        self.invoke('docker', 'kill', '--signal', 'KILL', name)
        state = json.loads(self.invoke('docker', 'inspect', '--format', '{"running":{{.State.Running}},"exit":{{.State.ExitCode}}}', name))
        require(not state['running'] and state['exit'] == 137, '강제 종료를 확인하지 못했습니다.')
        events.append({'event': 'kill_confirmed', 'service': service, 'at': now(), 'monotonic_seconds': time.monotonic()})

    def render_log(self, attempt_id):
        path = f'/data/work/attempt-{attempt_id}-*/blender.log'
        return self.invoke('docker', 'exec', self.container('worker-1'), 'sh', '-c',
                           f'for f in {path}; do if [ -f "$f" ]; then cat "$f"; fi; done')

    def run_one(self, index, condition):
        self.check_budget()
        self.wait(self.ready_workers)
        directory = self.root / 'runs' / f'{index:02d}-{condition}'
        directory.mkdir(parents=True, exist_ok=False)
        self.job_deadline = min(self.deadline, time.monotonic() + self.profile['limits']['job_seconds'])
        events, samples = [], []
        stop = threading.Event()
        collector = threading.Thread(target=self.collect, args=(directory, stop), daemon=True)
        result = {'condition': condition, 'index': index, 'outcome': 'incomplete', 'started_at': now(), 'fault': None,
                  'collector_mode': self.collector_mode,
                  'pure_render_seconds': None, 'resource_shortage_queue_seconds': None}
        network_until = restart_at = target = render_seen = None
        try:
            result['clock_before'] = self.clocks()
            collector.start()
            created = time.monotonic()
            self.job_deadline = min(self.deadline, created + self.profile['limits']['job_seconds'])
            result['observation_start'] = now()
            self.current_job = self.request(self.base, '/api/v1/jobs', {'projectId': self.project_id,
                'blendFile': 'measurement.blend', 'sceneName': '선택 Scene', 'startFrame': 1, 'endFrame': self.profile['input']['frames']}, expected=201)['jobId']
            self.current_job_terminal = False
            result['job_id'] = self.current_job
            while True:
                self.check_budget()
                before = now()
                snapshot = self.snapshot()
                sample = {'before': before, 'after': now(), 'monotonic_seconds': time.monotonic(), 'database': snapshot}
                self.append(directory / 'database-samples.jsonl', sample)
                samples.append(sample)
                self.gate_events(directory)
                if condition not in ('warmup', 'normal') and not result['fault']:
                    running = [a for a in snapshot['task_attempt'] if a['status'] == 'RUNNING'
                               and next(w for w in snapshot['worker'] if w['id'] == a['worker_id'])['name'] == 'measurement-worker-1']
                    if target is None and running:
                        target = running[0]
                    if target and render_seen is None:
                        # API 시작 보고가 아닌 해당 Attempt 원본 로그의 렌더 진입 문구를 읽는다.
                        log = self.render_log(target['id'])
                        if 'RenderGrid: CYCLES CPU' in log:
                            render_seen = time.monotonic()
                            (directory / 'render-entry.log').write_text(log, encoding='utf-8')
                            events.append({'event': 'render_observed', 'attempt_id': target['id'], 'at': now(), 'monotonic_seconds': render_seen})
                    if render_seen and time.monotonic() - render_seen >= self.profile['render_delay_seconds']:
                        active = next(a for a in snapshot['task_attempt'] if a['id'] == target['id'])
                        require(active['status'] == 'RUNNING', '주입 전에 대상 Attempt가 종료되었습니다.')
                        fault = {'before': now(), 'monotonic_before': time.monotonic(), 'attempt_id': target['id'], 'worker_id': target['worker_id']}
                        if condition == 'worker_kill':
                            self.kill('worker-1', events)
                        elif condition == 'network':
                            reply = self.request(self.gate, data={'blocked_workers': [target['worker_id']]})
                            require(reply['blocked_workers'] == [target['worker_id']], '통신 차단 확인에 실패했습니다.')
                            network_until = time.monotonic() + self.profile['network_seconds']
                        else:
                            self.kill('server', events)
                            restart_at = time.monotonic() + self.profile['server_down_seconds']
                        fault.update(after=now(), monotonic_after=time.monotonic())
                        result['fault'] = fault
                    require(result['fault'] is not None or time.monotonic() - created < self.profile['limits']['injection_seconds'], '렌더 진입/장애 주입 대기 시간이 초과되었습니다.')
                if restart_at and time.monotonic() >= restart_at:
                    self.invoke(*self.compose, 'start', 'server', maximum=120)
                    self.wait(lambda: self.request(self.base, '/actuator/health')['status'] == 'UP')
                    events.append({'event': 'server_ready', 'at': now(), 'monotonic_seconds': time.monotonic()})
                    restart_at = None
                if network_until and time.monotonic() >= network_until:
                    self.request(self.gate, data={'blocked_workers': []})
                    events.append({'event': 'network_restored', 'at': now(), 'monotonic_seconds': time.monotonic()})
                    network_until = None
                if snapshot['job'][0]['status'] in TERMINAL and not network_until and not restart_at:
                    result['outcome'] = snapshot['job'][0]['status'].lower()
                    self.current_job_terminal = True
                    break
                time.sleep(min(self.profile['sampling']['state_seconds'], self.remaining()))
            result['observation_end'] = now()
            stop.set()
            self.job_deadline = self.deadline
            write(directory / 'database.json', snapshot)
            result['analysis'] = analyze(snapshot, self.current_job)
            result['recovery'] = recovery_intervals(snapshot, samples)
            result['clock_after'] = self.clocks()
            result['files'] = self.verify_outputs(snapshot, directory)
            require(result['outcome'] == 'completed', 'Job이 정상 완료되지 않았습니다.')
        except Exception as error:
            result.update(outcome='incomplete' if isinstance(error, TimeoutError) else 'failed', error_type=type(error).__name__, error=str(error))
            result['missed_fault'] = condition not in ('warmup', 'normal') and result['fault'] is None
            (directory / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
            if samples:
                write(directory / 'database-last-observed.json', samples[-1]['database'])
            raise
        finally:
            stop.set()
            if collector.ident:
                collector.join(timeout=45)
            result['collector_joined'] = not collector.is_alive()
            result['collector_failed'] = (directory / 'collector-error.txt').exists()
            result['ended_at'] = now()
            write(directory / 'events.json', events)
            write(directory / 'result.json', result)
            self.job_deadline = self.deadline
            # 마지막 실행 뒤 정리 실패도 결과를 덮어쓰지 않고 보존한다.
            self.safe_cleanup(lambda: self.request(self.gate, data={'blocked_workers': []}), 'unblock')
            if condition in ('worker_kill', 'server_restart'):
                service = 'worker-1' if condition == 'worker_kill' else 'server'
                self.safe_cleanup(lambda: command(*self.compose, 'start', service, timeout=120), 'restart_' + service)
            for service in ('server', 'worker-1', 'worker-2'):
                self.safe_cleanup(lambda service=service: self.capture(directory / (service + '.log'), *self.compose,
                                  'logs', '--no-color', '--since', result['started_at'], service), 'logs_' + service)
            if result['outcome'] == 'completed':
                self.current_job = None
            require(result['collector_joined'] and not result['collector_failed'], '관측기 종료/수집에 실패했습니다.')

    def verify_outputs(self, snapshot, directory):
        audit_snapshot(snapshot)
        require(len(snapshot['task']) == self.profile['input']['frames'] and sorted(row['frame_number'] for row in snapshot['task']) == list(range(1, self.profile['input']['frames'] + 1)), '프로필의 프레임 작업량과 다릅니다.')
        rows = []
        for task in snapshot['task']:
            outputs = [o for o in snapshot['render_output'] if o['task_id'] == task['id']]
            require(len(outputs) == (1 if task['status'] == 'COMPLETED' else 0), 'Task와 확정 결과 수가 일치하지 않습니다.')
            if not outputs:
                continue
            output = outputs[0]
            path = Path(output['storage_path'])
            require(not path.is_absolute() and '..' not in path.parts, '보관 결과 경로가 유효하지 않습니다.')
            payload = self.request(self.base, f'/api/v1/jobs/{self.current_job}/outputs/{task["frame_number"]}/download')
            require(payload.startswith(b'\x89PNG\r\n\x1a\n') and len(payload) == output['file_size'], '다운로드 결과 형식/크기가 다릅니다.')
            sha = hashlib.sha256(payload).hexdigest()
            server_sha = self.invoke('docker', 'exec', self.container('server'), 'sha256sum', '/data/outputs/' + output['storage_path']).split()[0]
            require(sha == server_sha, '서버 원본과 다운로드 해시가 다릅니다.')
            require(output.get('sha256') is None or output['sha256'] == sha, 'DB에 기록한 결과 해시가 파일과 다릅니다.')
            (directory / f'frame-{task["frame_number"]}.png').write_bytes(payload)
            rows.append({'task_id': task['id'], 'attempt_id': output['attempt_id'], 'sha256': sha, 'bytes': len(payload)})
        return rows

    def safe_cleanup(self, action, label):
        try:
            action()
        except Exception as error:
            self.cleanup_errors.append({'action': label, 'type': type(error).__name__, 'message': str(error)})

    def cleanup(self):
        if self.mutated:
            # 전체 세션 시간이 끝나도 전용 환경 해제/중지는 별도 정리 제한으로 시도한다.
            self.deadline = self.job_deadline = time.monotonic() + 120
            self.safe_cleanup(lambda: self.request(self.gate, data={'blocked_workers': []}), 'unblock_final')
            if self.current_job and not self.current_job_terminal:
                self.safe_cleanup(lambda: self.request(self.base, f'/api/v1/jobs/{self.current_job}/cancel', expected=202, method='POST'), 'cancel')
            self.safe_cleanup(lambda: command(*self.compose, 'stop', '-t', '30', timeout=60), 'stop_measurement')
        for identity in self.paused:
            self.safe_cleanup(lambda identity=identity: command('docker', 'start', identity, timeout=60), 'restore_' + identity)
        after = None
        try:
            after = containers()
            write(self.root / 'preserved-after.json', after)
            if (self.root / 'preserved-before.json').exists():
                for before in read(self.root / 'preserved-before.json'):
                    current = next((row for row in after if row['id'] == before['id']), None)
                    require(current is not None and current['running'] == before['running'], '기존 컨테이너 실행 상태를 복원하지 못했습니다.')
                    if before['id'] not in self.paused:
                        require(current == before, '중지 대상이 아닌 기존 컨테이너 상태가 변경되었습니다.')
            require(all(not row['running'] for row in after if row['project'] == self.project), '측정 전용 컨테이너가 아직 실행 중입니다.')
        except Exception as error:
            self.cleanup_errors.append({'action': 'verify_restoration', 'type': type(error).__name__, 'message': str(error)})
        write(self.root / 'cleanup.json', {'errors': self.cleanup_errors, 'restored_ids': self.paused,
                                          'restoration_verified': after is not None and not self.cleanup_errors,
                                          'volumes_deleted': False})


def summarize(root, profile=None):
    profile = profile or read(PROFILE)
    runs = []
    for path in sorted((root / 'runs').glob('*/result.json')):
        run = read(path)
        directory = path.parent
        if run.get('observation_end'):
            run['resources'] = resource_summary(lines(directory / 'resources.jsonl'), run['observation_start'], run['observation_end'], profile)
            run['resources']['collector_mode'] = run.get('collector_mode', 'legacy')
            run['resources']['collection_disabled'] = run.get('collector_mode') == 'off'
        events = [event for page in lines(directory / 'gateway.jsonl') for event in page['events']]
        run['requests'] = request_summary(events)
        run['idle_slot_observations'] = slot_wait_observations(events, lines(directory / 'database-samples.jsonl'))
        run['detection'] = recovery_detection(directory, run)
        write(directory / 'analysis.json', run)
        runs.append(run)
    normal = [run['analysis']['job_created_to_finished_seconds'] for run in runs
              if run['condition'] == 'normal' and run['outcome'] == 'completed' and 'analysis' in run]
    summary = {'schema_version': 1, 'runs': [{'index': run['index'], 'condition': run['condition'],
                'collector_mode': run.get('collector_mode', 'legacy'),
                'outcome': run['outcome'], 'error_type': run.get('error_type'), 'error': run.get('error'),
                'job_id': run.get('job_id'), 'pure_render_seconds': None,
                'job_seconds': run.get('analysis', {}).get('job_created_to_finished_seconds'),
                'resource_errors': len(run.get('resources', {}).get('errors', [])),
                'recovery': run.get('recovery', []), 'requests': run.get('requests', {})} for run in runs],
               'normal_variation': variation(normal), 'performance_pass_threshold': None,
               'overhead_measured': False, 'pure_render_measured': False}
    write(root / 'summary.json', summary)
    return summary


def archive(root):
    require(not (root / 'raw.tar.gz').exists(), '기존 압축 자료를 덮어쓰지 않습니다.')
    files = [path for path in sorted(root.rglob('*')) if path.is_file() and not path.is_symlink()
             and not path.name.startswith('.env') and path.name not in ('.pilot-started', 'manifest.json', 'raw.tar.gz', 'archive.json')]
    manifest = [{'path': path.relative_to(root).as_posix(), 'bytes': path.stat().st_size, 'sha256': digest(path)} for path in files]
    write(root / 'manifest.json', manifest)
    with tarfile.open(root / 'raw.tar.gz', 'x:gz') as output:
        for path in [*files, root / 'manifest.json']:
            output.add(path, arcname=path.relative_to(root).as_posix(), recursive=False)
    write(root / 'archive.json', {'logical_location': 'session/raw.tar.gz', 'bytes': (root / 'raw.tar.gz').stat().st_size,
                                'sha256': digest(root / 'raw.tar.gz'),
                                'review_after': (datetime.now(timezone.utc) + timedelta(days=30)).date().isoformat(),
                                'automatic_deletion': False})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('preflight', 'pilot', 'analyze', 'archive'))
    parser.add_argument('--root', type=Path, required=True, help='새 세션의 비공개 원시 자료 경로')
    parser.add_argument('--docker-storage-path', action='append', help='확인한 Docker VHDX 또는 Linux 데이터 경로. 생략 시 탐색')
    parser.add_argument('--profile', type=Path, default=PROFILE)
    parser.add_argument('--collector-mode', choices=MODES, default='legacy', help='자원 수집 방식. off도 Job/DB/게이트 관측은 유지')
    args = parser.parse_args()
    profile = load_profile(args.profile)
    root = args.root.resolve()
    root.mkdir(parents=True, exist_ok=True)
    if args.action == 'analyze':
        print(json.dumps(summarize(root), ensure_ascii=False))
        return
    if args.action == 'archive':
        archive(root)
        return
    if args.action == 'pilot':
        require(not (root / '.pilot-started').exists() and not (root / 'session.json').exists(), '기존 세션을 덮어쓰거나 자동 재개하지 않습니다.')
    storage = discover_storage(args.docker_storage_path)
    report = capacity_report(root, storage, profile['limits']['min_free_bytes'])
    report['container_inventory'] = containers()
    report_name = 'preflight-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%f') + '.json'
    write(root / report_name, report)
    if not report['ok']:
        print('공간 사전 확인 실패: 결과/Docker 저장소에 각각 최소 20GiB가 필요합니다. 환경은 변경하지 않았습니다.')
        raise SystemExit(2)
    if args.action == 'preflight':
        print('공간 사전 확인 통과. 아직 실험을 시작하지 않았습니다.')
        return
    require(not command('git', '-C', str(REPOSITORY), 'status', '--porcelain'), '측정 전에 소스와 도구를 커밋하고 작업 트리를 정리해야 합니다.')
    # 실패한 세션도 재사용하지 않아 실행 수가 조용히 증가하지 않는다.
    with (root / '.pilot-started').open('x', encoding='utf-8') as marker:
        marker.write(now())
    require(not (root / 'session.json').exists(), '기존 세션을 덮어쓰지 않습니다.')
    pilot = Pilot(root, storage, profile)
    pilot.collector_mode = args.collector_mode
    write(root / 'session.json', {'schema_version': 1, 'profile': profile, 'project': pilot.project,
          'collector_mode': pilot.collector_mode, 'collector_schema_version': 2,
          'source_sha': command('git', '-C', str(REPOSITORY), 'rev-parse', 'HEAD'),
          'tool_sha256': digest(Path(__file__)), 'started_at': now(), 'status': 'started'})
    try:
        pilot.setup()
        pilot.fixture()
        stop = threading.Event()
        observer = threading.Thread(target=pilot.collect, args=(root, stop), daemon=True)
        observer.start()
        try:
            # 유휴 관찰은 120초지만 짧은 구간으로 예산과 종료 요청을 계속 확인한다.
            end = time.monotonic() + profile['idle_seconds']
            while time.monotonic() < end:
                pilot.check_budget()
                time.sleep(min(1, end - time.monotonic()))
        finally:
            stop.set()
            observer.join(timeout=45)
            require(not observer.is_alive(), '유휴 관측기가 종료되지 않았습니다.')
        for index, condition in enumerate(profile['schedule'], 1):
            pilot.run_one(index, condition)
    except BaseException:
        (root / 'session-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        pilot.cleanup()
        summarize(root)
        session = read(root / 'session.json')
        session.update(ended_at=now(), status='failed' if (root / 'session-error.txt').exists() or pilot.cleanup_errors else 'completed')
        write(root / 'session.json', session)
        archive(root)
    require(not pilot.cleanup_errors, '정리/복원 검증이 실패했습니다. cleanup.json을 확인해야 합니다.')


if __name__ == '__main__':
    main()
