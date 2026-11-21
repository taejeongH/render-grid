"""#114 전용 Compose에서 실제 Blender 예비·본 실험과 별도 계측 진단을 실행한다."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import ipaddress
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import threading
import time

from verify_result_recovery import command, free_port, http, REPOSITORY, NO_WINDOW

IMAGE = 'rendergrid-claim3-20261109-worker'
PROJECT = 'rendergrid-issue-114'
INPUTS = REPOSITORY / 'data/issue106-main-tail-20261110/runtime/inputs'
EXPECTED_HASHES = {'heavy': 'ef70265410c4d7f2942aaa4d9d4f1165c781dff7e5436abfa33121fd106f1d79',
                   'light': '54faf90cbb30a91f8148c2dd57bd3c04f9b3c6dd63b1d5894de7bf9f118b865c'}
SOURCE_BYTES = Path(__file__).read_bytes()
SOURCE_SHA256 = hashlib.sha256(SOURCE_BYTES).hexdigest()


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def health_ready(base):
    """기동 중의 정상적인 503은 대기 상태로 취급하고 무한 재시도하지 않는다."""
    try:
        value = http(base, '/actuator/health', expected=None)
        return isinstance(value, dict) and value.get('status') == 'UP'
    except (OSError, ValueError):
        return False


def epoch(value):
    return datetime.fromisoformat(value.replace('Z', '+00:00')).timestamp()


def events(text):
    rows = []
    for line in text.splitlines():
        if 'RG_PERF ' in line:
            rows.append(json.loads(line.split('RG_PERF ', 1)[1]))
    return rows


def schedule(scenario, sparse):
    if scenario == 'S1': return [(0, 'heavy', 1), (0, 'light', 1)]
    if scenario == 'S3': return [(index * sparse, 'heavy' if index % 2 == 0 else 'light', 1) for index in range(6)]
    if scenario == 'S4': return [(index * 4, 'heavy' if index % 2 == 0 else 'light', 2) for index in range(10)]
    if scenario == 'S5': return [(0, 'heavy', 6)] + [(1 + index * 4, 'light', 2) for index in range(6)]
    raise ValueError('허용한 예비 시나리오가 아닙니다.')


def pilot_combinations():
    """승인된 5조건×3모드만 반환하며 본 실험 반복은 포함하지 않는다."""
    return [(f'{profile}-{scenario}-{mode}', mode, [2, 2, 2] if profile == 'H' else [1, 2, 3], True)
        for profile, scenario, order in [('H', 'S1', 'ABC'), ('X', 'S1', 'BCA'), ('X', 'S3', 'CAB'),
                                        ('X', 'S4', 'ACB'), ('X', 'S5', 'CBA')]
        for mode in order]


BLOCK_ORDERS = ('ABC', 'ACB', 'BAC', 'BCA', 'CAB', 'CBA')


def main_combinations():
    """승인된 3조건의 6개 대응 블록을 고정하며 예비 표본은 포함하지 않는다."""
    scenarios = ('S3', 'S4', 'S5')
    return [(f'X-{scenario}-r{round_index + 1:02d}-{mode}', mode, [1, 2, 3], True)
            for round_index, order in enumerate(BLOCK_ORDERS)
            for scenario in scenarios[round_index % 3:] + scenarios[:round_index % 3]
            for mode in order]


def overhead_combinations():
    """모드마다 동일 Worker·입력에서 on/off를 ABBA 순서로 비교한다."""
    return [(f'overhead-{mode}-{index + 1}', mode, [3], instrument)
            for mode in 'ABC' for index, instrument in enumerate((True, False, False, True))]


def measurement_started(root, name):
    """준비 재시도 하위 폴더도 확인해 실제 측정 실패가 자동 반복되지 않게 한다."""
    return (root / name / 'measurement-initial-workers.json').exists() or any(
        root.glob(f'preparation-retry-*/{name}/measurement-initial-workers.json'))


class Trial:
    def __init__(self, root, name, mode, cores, instrument=True, worker_start_order=None):
        self.root, self.mode, self.cores = root / name, mode, cores
        self.root.mkdir(parents=True, exist_ok=False)
        self.server_port, self.db_port = free_port(), free_port()
        self.base = f'http://127.0.0.1:{self.server_port}'
        self.token = secrets.token_hex(24)
        self.file = self.root / 'compose.json'
        self.log_processes, self.handles = [], []
        self.instrument = instrument
        self.worker_start_order = worker_start_order or list(range(1, len(cores) + 1))
        assert sorted(self.worker_start_order) == list(range(1, len(cores) + 1))
        self.started = time.monotonic()
        self.stop_stats = threading.Event()
        jar = next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar')).resolve()
        library = (REPOSITORY / 'worker/build/install/worker/lib').resolve()
        env = {'INTERNAL_API_TOKEN': self.token, 'BLENDER_EXECUTABLE': '/opt/blender/blender',
               'RENDERGRID_TEST_PERFORMANCE': str(instrument).lower(), 'HOME': '/tmp'}
        common = dict(image=IMAGE, read_only=True, tmpfs=['/tmp:rw,size=512m'], logging={'driver': 'none'},
                      labels={'io.rendergrid.issue': '114'}, mem_limit='6g')
        services = {'postgres': dict(image='postgres:18.6', cpus=1, mem_limit='1g',
                     environment={'POSTGRES_DB': 'rendergrid', 'POSTGRES_USER': 'rendergrid',
                                  'POSTGRES_PASSWORD': 'rendergrid_issue114_test', 'PGDATA': '/var/lib/postgresql/data'},
                     command=['postgres', '-c', 'shared_preload_libraries=pg_stat_statements', '-c', 'track_io_timing=on'],
                     tmpfs=['/var/lib/postgresql:rw,size=768m'], ports=[f'127.0.0.1:{self.db_port}:5432'],
                     labels={'io.rendergrid.issue': '114'}, logging={'driver': 'none'}),
                    'server': {**common, 'cpus': 2, 'mem_limit': '3g',
                     'environment': {**env, 'SPRING_PROFILES_ACTIVE': 'test', 'SERVER_BIND_ADDRESS': '0.0.0.0',
                         'DB_URL': 'jdbc:postgresql://postgres:5432/rendergrid', 'DB_USERNAME': 'rendergrid',
                         'DB_PASSWORD': 'rendergrid_issue114_test', 'PROJECTS_DIRECTORY': '/data/projects',
                         'OUTPUTS_DIRECTORY': '/data/outputs', 'ANALYSIS_DIRECTORY': '/data/analysis',
                         'RENDERGRID_SCHEDULER_ASSIGNMENT_MODE': 'PULL' if mode == 'A' else 'CENTRAL_LONG_POLL',
                         'RENDERGRID_WORKER_TEST_LONG_POLL_ENABLED': 'false' if mode == 'A' else 'true',
                         'RENDERGRID_SCHEDULER_WORKER_SELECTION': 'RECEIVE_ORDER' if mode == 'B' else 'FASTEST'},
                     'entrypoint': ['java', '-XX:ActiveProcessorCount=2', '-Xmx1536m', '-jar', '/app/server.jar'],
                     'ports': [f'127.0.0.1:{self.server_port}:8080'],
                     'volumes': [f'{jar.as_posix()}:/app/server.jar:ro', f'{(self.root / "server").as_posix()}:/data']}}
        # 파일 출력은 모두 E:의 실행 폴더로 보낸다. 이미지 빌드와 DB 명명 볼륨은 만들지 않는다.
        (self.root / 'server').mkdir()
        for index, cpu in enumerate(cores, 1):
            work = self.root / f'worker-{index}'
            work.mkdir()
            services[f'worker-{index}'] = {**common, 'cpus': cpu,
                'environment': {**env, 'SERVER_URL': 'http://server:8080', 'WORKER_NAME': f'pilot-{index}',
                    'WORKER_WORK_DIRECTORY': '/data', 'WORKER_ASSIGNMENT_MODE': 'PULL' if mode == 'A' else 'CENTRAL_LONG_POLL',
                    'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10', 'WORKER_CLAIM_INTERVAL_MILLIS': '2000'},
                'entrypoint': ['java', f'-XX:ActiveProcessorCount={cpu}', '-Xmx512m', '-cp', '/app/lib/*',
                               'io.rendergrid.worker.WorkerApplication'],
                'volumes': [f'{library.as_posix()}:/app/lib:ro', f'{work.as_posix()}:/data']}
        # Docker 로그 저장 대신 실제 stdout을 E:로 직접 보존하기 위해 attach 스트림을 사용한다.
        self.services = services
        save(self.file, {'services': services, 'networks': {'default': {'ipam': {'config': [{'subnet': '10.250.114.0/24'}]}}}})
        save(self.root / 'manifest.json', {'mode': mode, 'cores': cores, 'instrument': instrument,
            'measurementToolSha256': SOURCE_SHA256, 'workerStartOrder': self.worker_start_order,
            'serverJarSha256': digest(jar), 'workerJars': {p.name: digest(p) for p in library.glob('*.jar')},
            'inputHashes': {kind: digest(INPUTS / f'{kind}.zip') for kind in EXPECTED_HASHES}})

    def compose(self, *args, timeout=120):
        return command('docker', 'compose', '-p', PROJECT, '-f', str(self.file), *args, timeout=timeout)

    def sql(self, query, observer=False):
        user = 'observer' if observer else 'rendergrid'
        raw = self.compose('exec', '-T', 'postgres', 'psql', '-U', user, '-d', 'rendergrid', '-tA', '-c', query)
        return raw

    def rows(self, query, observer=False):
        return json.loads(self.sql(f"SELECT coalesce(json_agg(q), '[]'::json) FROM ({query}) q", observer))

    def wait(self, action, seconds=120):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            value = action()
            if value: return value
            time.sleep(.5)
        raise TimeoutError('예비 실행의 조건 대기 시간이 초과됐습니다.')

    def attach(self, service):
        cid = self.compose('ps', '-q', service)
        log = open(self.root / f'{service}.log', 'wb')
        self.handles.append(log)
        self.log_processes.append(subprocess.Popen(['docker', 'attach', '--no-stdin', '--sig-proxy=false', cid],
            stdout=log, stderr=subprocess.STDOUT, creationflags=NO_WINDOW))

    def api(self, path, data=None, **kwargs):
        return http(self.base, '/api/v1' + path, data, **kwargs)

    def start(self):
        self.compose('up', '-d', 'postgres')
        def db_ready():
            try: return self.sql('SELECT 1') == '1'
            except RuntimeError: return False
        self.wait(db_ready, 45)
        self.sql("CREATE EXTENSION pg_stat_statements; CREATE ROLE observer LOGIN; GRANT pg_read_all_data TO observer; GRANT pg_read_all_stats TO observer;")
        # attach 전에 출력된 초기 로그는 성능 측정 구간이 아니다.
        self.compose('up', '-d', 'server')
        self.attach('server')
        self.wait(lambda: health_ready(self.base), 90)
        self.projects = {}
        for kind in ('heavy', 'light'):
            boundary = 'rendergrid114'
            archive = INPUTS / f'{kind}.zip'
            body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{kind}.zip"\r\nContent-Type: application/zip\r\n\r\n').encode() + archive.read_bytes() + f'\r\n--{boundary}--\r\n'.encode()
            self.projects[kind] = self.api('/projects', body, expected=201,
                headers={'Content-Type': f'multipart/form-data; boundary={boundary}'})['id']
        # Worker 생성 순서를 고정하고 초기 요청 도달 시각은 실제 로그로 검증한다.
        for index in self.worker_start_order:
            self.compose('up', '-d', f'worker-{index}')
            self.attach(f'worker-{index}')
        self.wait(lambda: len(self.api('/workers')) == len(self.cores) and all(w.get('availableSlots') == 1 for w in self.api('/workers')))
        workers = self.rows('SELECT id,name,cpu_cores,status,available_slots FROM worker ORDER BY id', True)
        assert {r['name']: r['cpu_cores'] for r in workers} == {f'pilot-{i}': c for i, c in enumerate(self.cores, 1)}, workers
        save(self.root / 'workers.json', workers)
        self.worker_ids = {r['id']: r['name'] for r in workers}
        save(self.root / 'kernel-clocks.json', {name: self.compose('exec', '-T', name, 'cat', '/proc/sys/kernel/random/boot_id')
             for name in self.services})
        self.clock('before')
        self.thread = threading.Thread(target=self.stats_loop, daemon=True)
        self.thread.start()

    def clock(self, label):
        samples = []
        for _ in range(7):
            begin = time.time()
            value = http(self.base, '/__test/performance/clock')
            end = time.time()
            samples.append({'sentEpoch': begin, 'receivedEpoch': end, 'serverEpoch': epoch(value['at']),
                'offsetLow': epoch(value['at']) - end, 'offsetHigh': epoch(value['at']) - begin})
        save(self.root / f'clock-{label}.json', samples)

    def stats_loop(self):
        with open(self.root / 'resources.jsonl', 'w', encoding='utf-8') as output:
            while not self.stop_stats.is_set():
                begin = time.time()
                try:
                    raw = self.compose('ps', '-q')
                    ids = raw.splitlines()
                    data = command('docker', 'stats', '--no-stream', '--format', '{{json .}}', *ids, timeout=20)
                    output.write(json.dumps({'at': begin, 'finishedAt': time.time(), 'rows': [json.loads(r) for r in data.splitlines()]}) + '\n')
                    output.flush()
                except RuntimeError as failure:
                    output.write(json.dumps({'at': begin, 'error': str(failure)}) + '\n')
                    output.flush()
                self.stop_stats.wait(2)

    def submit(self, spec, target, label):
        offset, kind, frames = spec
        time.sleep(max(0, target - time.monotonic()))
        begin, wall = time.monotonic(), time.time()
        job = self.api('/jobs', {'projectId': self.projects[kind], 'blendFile': 'measurement.blend',
            'sceneName': '선택 Scene', 'startFrame': 1, 'endFrame': frames}, expected=201)
        return {'logicalJob': label, 'jobId': job['jobId'], 'kind': kind, 'frames': frames,
            'targetOffset': offset, 'requestEpoch': wall, 'responseEpoch': time.time(),
            'requestLateness': begin - target}

    def execute(self, specs, label, idle_seconds=0):
        if idle_seconds: time.sleep(idle_seconds)
        initial = self.rows('SELECT id,name,status,cpu_cores,available_slots,last_heartbeat_at,idle_since FROM worker ORDER BY id', True)
        save(self.root / f'{label}-initial-workers.json', initial)
        assert all(row['status'] == 'IDLE' and row['available_slots'] == 1 for row in initial), '제출 전 Worker가 모두 가용 상태여야 합니다.'
        self.sql('SELECT pg_stat_statements_reset()')
        target = time.monotonic() + .5
        started = time.time() + .5
        with ThreadPoolExecutor(max_workers=len(specs)) as executor:
            tasks = [executor.submit(self.submit, spec, target + spec[0], f'{index + 1}-{spec[1]}') for index, spec in enumerate(specs)]
            submissions = [task.result() for task in tasks]
        save(self.root / f'{label}-submissions.json', submissions)
        ids = ','.join(str(r['jobId']) for r in submissions)
        self.wait(lambda: all(r['status'] == 'COMPLETED' for r in self.rows(f'SELECT status FROM job WHERE id IN ({ids})', True)), 600)
        ended = time.time()
        query_counts = self.rows("SELECT queryid,calls,total_exec_time,rows FROM pg_stat_statements WHERE userid=(SELECT oid FROM pg_roles WHERE rolname='rendergrid') AND query NOT ILIKE '%pg_stat_statements_reset%' AND upper(trim(query)) !~ '^(BEGIN|START TRANSACTION|COMMIT|ROLLBACK)([[:space:]]|;|$)'", True)
        database = {table: self.rows(f'SELECT * FROM {table} WHERE ' + (
            f'id IN ({ids})' if table == 'job' else f'job_id IN ({ids})' if table == 'task' else
            f'task_id IN (SELECT id FROM task WHERE job_id IN ({ids}))'), True)
            for table in ['job', 'task', 'task_attempt']}
        # 복구 비밀값과 hash는 분석에 필요하지 않으므로 DB 발췌에서 제거한다.
        for attempt in database['task_attempt']:
            for key in list(attempt):
                if 'secret' in key: del attempt[key]
        save(self.root / f'{label}-database.json', database)
        save(self.root / f'{label}-queries.json', query_counts)
        save(self.root / f'{label}-window.json', {'beginEpoch': started, 'endEpoch': ended})
        assert all(r['attempt_number'] == 1 and r['status'] == 'COMPLETED' for r in database['task_attempt'])
        self.clock(label + '-after')
        return submissions

    def close(self):
        self.stop_stats.set()
        if hasattr(self, 'thread'): self.thread.join(25)
        if self.file.exists():
            try:
                for name in self.services:
                    if name == 'postgres': continue
                    try:
                        cid = self.compose('ps', '-a', '-q', name)
                        if cid:
                            inspect = json.loads(command('docker', 'inspect', cid))[0]
                            save(self.root / f'{name}-resources.json', {'image': inspect['Image'], 'NanoCpus': inspect['HostConfig']['NanoCpus'],
                                'Memory': inspect['HostConfig']['Memory'], 'State': inspect['State']})
                    except RuntimeError as failure:
                        save(self.root / f'{name}-inspect-error.json', str(failure))
            finally:
                self.compose('down', '--timeout', '15')
        for process in self.log_processes:
            try: process.wait(10)
            except subprocess.TimeoutExpired: process.terminate(); process.wait(5)
        for handle in self.handles: handle.close()


def main():
    global INPUTS
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--calibrate', action='store_true')
    parser.add_argument('--pilot', action='store_true')
    parser.add_argument('--main-experiment', action='store_true')
    parser.add_argument('--overhead', action='store_true')
    parser.add_argument('--sparse-interval', type=float, default=60)
    parser.add_argument('--inputs', type=Path, default=INPUTS, help='동일한 원본 hash의 Heavy/Light ZIP을 보관한 폴더')
    args = parser.parse_args()
    INPUTS = args.inputs.resolve()
    root = args.root.resolve()
    root.mkdir(parents=True, exist_ok=True)
    if sum([args.calibrate, args.pilot, args.overhead, args.main_experiment]) != 1: parser.error('캘리브레이션, 계측 비용 진단, 예비, 본 실험 중 하나만 지정해야 합니다.')
    for kind, expected in EXPECTED_HASHES.items(): assert digest(INPUTS / f'{kind}.zip') == expected
    assert args.sparse_interval >= 45
    # 새 이미지 빌드 없이 기존 Blender 이미지를 사용하고 DB는 메모리에만 둔다.
    assert not command('docker', 'ps', '--format', '{{.Names}}'), '다른 실행 환경과의 자원 경쟁을 먼저 해소해야 합니다.'
    networks = command('docker', 'network', 'ls', '-q').splitlines()
    network_data = json.loads(command('docker', 'network', 'inspect', *networks))
    proposed = ipaddress.ip_network('10.250.114.0/24')
    for network in network_data:
        for config in network.get('IPAM', {}).get('Config') or []:
            if config.get('Subnet'):
                existing = ipaddress.ip_network(config['Subnet'])
                assert proposed.version != existing.version or not proposed.overlaps(existing), '예비 전용 네트워크와 기존 네트워크가 겹칩니다.'
    generation = len(list(root.glob('environment*.json')))
    suffix = '' if generation == 0 else f'-resume-{generation}'
    save(root / f'environment{suffix}.json', {'dockerInfo': command('docker', 'info', '--format', '{{.NCPU}} {{.MemTotal}}'),
        'baseImage': command('docker', 'image', 'inspect', '--format', '{{.Id}}', IMAGE),
        'diskFree': {drive: shutil.disk_usage(drive).free for drive in ['C:/', str(root)]},
        'scriptSha256': SOURCE_SHA256, 'recordedAt': datetime.now(timezone.utc).isoformat()})
    (root / f'measurement-tool{suffix}.py').write_bytes(SOURCE_BYTES)
    runs = json.loads((root / 'runs.json').read_text(encoding='utf-8')) if (root / 'runs.json').exists() else []
    minimum_c_free = shutil.disk_usage('C:/').free - 1024 ** 3
    if args.overhead:
        # Worker 한 대와 단일 Job으로 배정 순서 차이를 제거하고 계측 on/off를 ABBA 순서로 비교한다.
        combinations = overhead_combinations()
    elif args.main_experiment:
        assert args.sparse_interval == 70, '본 실험의 확정된 S3 간격은 70초입니다.'
        combinations = main_combinations()
    elif args.calibrate:
        combinations = [('calibrate-on', 'A', [1, 2, 3], True), ('calibrate-off', 'A', [1, 2, 3], False)]
    else:
        # 예비 5조건×3모드는 본 실험과 분리한다.
        combinations = pilot_combinations()
    initial_protocol = root / 'protocol.json'
    if initial_protocol.exists():
        prior = json.loads(initial_protocol.read_text(encoding='utf-8'))
        if prior['sparseIntervalSeconds'] != args.sparse_interval or prior['combinations'] != json.loads(json.dumps(combinations)):
            raise RuntimeError('재개할 때 승인된 입력 간격과 실행 구성을 변경할 수 없습니다.')
    save(root / f'protocol{suffix}.json', {'scope': '승인된 본 실험 54회' if args.main_experiment else '예비 또는 사전 진단이며 본 실험 반복이 아니다.',
         'combinations': combinations, 'sparseIntervalSeconds': args.sparse_interval,
         'minimumCFreeBytes': minimum_c_free, 'minimumResultDriveFreeBytes': 20 * 1024 ** 3,
         'sourceSha256': SOURCE_SHA256, 'createdAt': datetime.now(timezone.utc).isoformat()})
    for name, mode, cores, instrument in combinations:
        if any(row['name'] == name and row['status'] == 'completed' for row in runs): continue
        if shutil.disk_usage('C:/').free < minimum_c_free or shutil.disk_usage(root).free < 20 * 1024 ** 3:
            raise RuntimeError('예비 실행의 디스크 여유 예산을 초과했습니다.')
        print('시작', name, flush=True)
        trial_root = root
        if (root / name).exists():
            if measurement_started(root, name):
                raise RuntimeError('측정을 시작한 실패 실행은 자동으로 반복하지 않습니다. 원본을 검토해야 합니다.')
            trial_root = root / f'preparation-retry-{generation}'
            trial_root.mkdir(exist_ok=True)
        start_order = list(range(1, len(cores) + 1))
        if args.main_experiment:
            round_index = int(name.split('-')[2][1:]) - 1
            rotation = round_index % 3
            start_order = start_order[rotation:] + start_order[:rotation]
        trial = Trial(trial_root, name, mode, cores, instrument, start_order)
        # 재개 시 바이너리나 입력을 바꾸어 서로 다른 실험을 합치지 않는다.
        completed = next((row for row in runs if row['status'] == 'completed'), None)
        if completed:
            previous = json.loads((root / completed.get('artifact', completed['name']) / 'manifest.json').read_text(encoding='utf-8'))
            current = json.loads((trial.root / 'manifest.json').read_text(encoding='utf-8'))
            for field in ('serverJarSha256', 'workerJars', 'inputHashes', 'measurementToolSha256'):
                if previous[field] != current[field]:
                    raise RuntimeError(f'재개 시 고정된 실행 산출물을 변경할 수 없습니다: {field}')
        start = time.monotonic()
        try:
            trial.start()
            if args.overhead:
                trial.execute([(0, 'heavy', 1)], 'warmup')
                trial.execute([(0, 'heavy', 2)], 'overhead')
            elif args.calibrate:
                # 먼저 한 프레임씩 실행해 각 Worker의 실제 입력과 Blender 경로를 확인한다.
                trial.execute([(0, 'heavy', 3), (0, 'light', 3)], 'calibration')
            else:
                scenario = name.split('-')[1]
                trial.execute([(0, 'light' if scenario == 'S5' else 'heavy', 3)], 'warmup')
                trial.execute(schedule(scenario, args.sparse_interval), 'measurement', idle_seconds=60)
            runs.append({'name': name, 'mode': mode, 'artifact': str(trial.root.relative_to(root)), 'elapsedSeconds': time.monotonic() - start, 'status': 'completed'})
        except BaseException as failure:
            runs.append({'name': name, 'mode': mode, 'artifact': str(trial.root.relative_to(root)), 'elapsedSeconds': time.monotonic() - start, 'status': 'failed', 'failure': str(failure)})
            raise
        finally:
            trial.close()
            save(root / 'runs.json', runs)
        print('완료', name, round(time.monotonic() - start, 2), flush=True)


if __name__ == '__main__': main()
