"""#54 전용 환경에서 운영 초기값의 40회 순차 측정과 원시 수집을 수행한다."""

import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import secrets
import re
import socket
import subprocess
import threading
import time
import zipfile

import verify_recovery as recovery


ROOT = Path(__file__).resolve().parents[1]
PROJECT = 'rendergrid-issue54'
BASE = 'http://127.0.0.1:18054'
GATE = 'http://127.0.0.1:18057'
CONDITIONS = ('normal', 'worker_kill', 'network', 'server_restart')
recovery.PROJECT, recovery.BASE, recovery.GATE = PROJECT, BASE, GATE
command, http = recovery.command, recovery.http


def now():
    return datetime.now(timezone.utc).isoformat()


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')


def append(path, value):
    with path.open('a', encoding='utf-8') as output:
        output.write(json.dumps(value, ensure_ascii=False) + '\n')


def stats_payload(line):
    # 실제 Docker CLI 스트림에 포함된 화면 이동·줄 지우기 ANSI 지시문만 제거한다.
    cleaned = re.sub(r'\x1b\[[0-?]*[ -/]*[@-~]', '', line).strip()
    return json.loads(cleaned) if cleaned else None


class Measurement(recovery.Verification):
    def __init__(self, root):
        super().__init__(root)
        self.compose[-1] = str(ROOT / 'scripts/compose.measurement.yaml')
        self.current_job = None

    def clock_samples(self):
        samples = []
        for _ in range(5):
            before, monotonic = now(), time.monotonic()
            container_time = command('docker', 'exec', self.container('server'),
                                     'date', '--iso-8601=ns')
            samples.append({'before': before, 'after': now(), 'container_time': container_time,
                            'elapsed_seconds': time.monotonic() - monotonic})
        return samples

    def scoped_snapshot(self):
        job_id = int(self.current_job)
        task_filter = f'SELECT id FROM task WHERE job_id={job_id}'
        filters = {
            'job': f'id={job_id}', 'task': f'job_id={job_id}',
            'task_attempt': f'task_id IN ({task_filter})',
            'render_output': f'task_id IN ({task_filter})',
            'worker': f'id IN (SELECT worker_id FROM task_attempt WHERE task_id IN ({task_filter}))',
        }
        statement = 'SELECT json_build_object(' + ','.join(
            f"'{table}',(SELECT coalesce(json_agg(x),'[]') FROM (SELECT * FROM {table} WHERE {where} ORDER BY id) x)"
            for table, where in filters.items()) + ');'
        return json.loads(self.sql(statement))

    def fixture_payload(self):
        if (self.root / 'project.zip').exists():
            return (self.root / 'project.zip').read_bytes()
        server = self.container('server')
        command('docker', 'cp', str(ROOT / 'scripts/mvp_fixture.py'), server + ':/tmp/mvp_fixture.py')
        command('docker', 'exec', server, 'blender', '--background', '--python', '/tmp/mvp_fixture.py',
                '--', '/tmp/fixture54')
        expression = ("import bpy; bpy.ops.wm.open_mainfile(filepath='/tmp/fixture54/png.blend'); "
                      "s=bpy.data.scenes['선택 Scene']; s.render.resolution_x=256; s.render.resolution_y=256; "
                      "s.cycles.samples=2048; s.cycles.use_adaptive_sampling=False; "
                      "bpy.ops.wm.save_as_mainfile(filepath='/tmp/fixture54/measurement.blend')")
        command('docker', 'exec', server, 'blender', '--background', '--python-expr', expression)
        command('docker', 'cp', server + ':/tmp/fixture54', str(self.root / 'fixtures'))
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as output:
            for name in ('measurement.blend', 'texture.png'):
                # ZIP의 메타데이터도 고정해 같은 입력의 재생성을 쉽게 한다.
                info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                output.writestr(info, (self.root / 'fixtures' / name).read_bytes())
        payload = archive.getvalue()
        (self.root / 'project.zip').write_bytes(payload)
        return payload

    def fixture54(self):
        assert 'projectId' not in self.summary, '기존 측정 입력을 덮어쓸 수 없습니다.'
        self.start('server')
        server = self.container('server')
        payload = self.fixture_payload()
        boundary = 'rendergrid-measurement54'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="measurement54.zip"\r\n'
                'Content-Type: application/zip\r\n\r\n').encode() + payload + f'\r\n--{boundary}--\r\n'.encode()
        project = http(BASE, '/api/v1/projects', body, expected=201,
                       headers={'Content-Type': f'multipart/form-data; boundary={boundary}'})
        self.summary['projectId'] = project['id']
        self.summary['fixture'] = {'zip_sha256': hashlib.sha256(payload).hexdigest(),
            'frames': [1, 2], 'resolution': [256, 256], 'samples': 2048, 'adaptive_sampling': False,
            'scene': '선택 Scene', 'format': 'PNG', 'git_sha': command('git', 'rev-parse', 'HEAD'),
            'blender': command('docker', 'exec', server, 'blender', '--version'),
            'java': command('docker', 'exec', server, 'java', '--version'),
            'postgres': self.sql('SELECT version();'),
            'docker_info': command('docker', 'info', '--format', '{{json .}}'),
            'images': command('docker', 'image', 'inspect', 'rendergrid-issue54-server',
                              'rendergrid-issue54-worker', '--format', '{{.Id}}'),
            'cpu': command('docker', 'exec', server, 'lscpu'),
            'settings': {'heartbeat_seconds': 10, 'lease_seconds': 60, 'offline_seconds': 60,
                         'scan_delay_seconds': 5, 'batch_size': 100},
        }
        self.save('summary.json', self.summary)

    def hashes(self, directory, snapshot):
        result = []
        for output in snapshot['render_output']:
            task = next(t for t in snapshot['task'] if t['id'] == output['task_id'])
            payload = http(BASE, f'/api/v1/jobs/{self.current_job}/outputs/{task["frame_number"]}/download')
            digest = hashlib.sha256(payload).hexdigest()
            disk_hash = command('docker', 'exec', self.container('server'), 'sha256sum',
                                '/data/outputs/' + output['storage_path']).split()[0]
            assert digest == disk_hash and len(payload) == output['file_size']
            assert payload.startswith(b'\x89PNG\r\n\x1a\n')
            (directory / f'frame-{task["frame_number"]}.png').write_bytes(payload)
            result.append({'task_id': task['id'], 'attempt_id': output['attempt_id'],
                           'frame': task['frame_number'], 'bytes': len(payload), 'sha256': digest})
        return result

    def sample_resources(self, path, stop):
        names = [self.container(s) for s in ('server', 'postgres', 'gateway', 'worker-1', 'worker-2')]
        with (path.parent / 'stats-stderr.txt').open('w', encoding='utf-8') as errors:
            process = subprocess.Popen(['docker', 'stats', '--no-trunc', '--format', '{{json .}}', *names],
                                       stdout=subprocess.PIPE, stderr=errors, text=True, encoding='utf-8')
            def finish():
                stop.wait()
                if process.poll() is None:
                    process.terminate()
            monitor = threading.Thread(target=finish, daemon=True)
            monitor.start()
            try:
                for line in process.stdout:
                    payload = stats_payload(line)
                    record = {'received_at': now(), 'monotonic_seconds': time.monotonic(), 'raw_line': line}
                    if payload is not None:
                        record['raw'] = payload
                    append(path, record)
            except Exception as error:
                append(path, {'collector_error': type(error).__name__, 'message': str(error), 'at': now()})
            finally:
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=15)
                append(path, {'collector_exit': process.returncode, 'expected_stop': stop.is_set(), 'at': now()})

    def run_one(self, run_id, condition, limit=600):
        directory = self.root / 'runs' / run_id
        directory.mkdir(parents=True, exist_ok=False)
        self.events = []
        self.stop('worker-1', 'worker-2')
        self.control(reset=True)
        self.start('worker-1', 'worker-2')
        self.wait(lambda: self.sql("SELECT count(*) FROM (SELECT DISTINCT ON (name) * FROM worker "
                                  "WHERE name IN ('issue54-worker-1','issue54-worker-2') ORDER BY name,id DESC) w "
                                  "WHERE status='IDLE' AND available_slots=1;") == '2')
        clocks_before = self.clock_samples()
        stop = threading.Event()
        collector = threading.Thread(target=self.sample_resources,
                                     args=(directory / 'resources.jsonl', stop), daemon=True)
        collector.start()
        self.record('run_started', runId=run_id, condition=condition, limitSeconds=limit)
        fault = None
        target = None
        restart_at = unblock_at = None
        result = {'run_id': run_id, 'condition': condition, 'outcome': 'incomplete',
                  'clock_before': clocks_before, 'time_limit_seconds': limit}
        since = now()
        result['observation_start'] = since
        try:
            response = http(BASE, '/api/v1/jobs', {'projectId': self.summary['projectId'],
                'blendFile': 'measurement.blend', 'sceneName': '선택 Scene',
                'startFrame': 1, 'endFrame': 2}, expected=201)
            self.current_job = response['jobId']
            result['job_id'] = self.current_job
            self.record('job_created', jobId=self.current_job)
            deadline = time.monotonic() + limit
            while time.monotonic() < deadline:
                before = now()
                snapshot = self.scoped_snapshot()
                append(directory / 'database-samples.jsonl', {'before': before, 'after': now(), 'database': snapshot})
                if condition != 'normal' and fault is None:
                    running = [a for a in snapshot['task_attempt'] if a['status'] == 'RUNNING'
                               and next(t for t in snapshot['task'] if t['id'] == a['task_id'])['frame_number'] == 1]
                    if running:
                        target = running[0]
                        worker = next(w for w in snapshot['worker'] if w['id'] == target['worker_id'])
                        service = worker['name'].replace('issue54-', '')
                        processes = command('docker', 'top', self.container(service), '-eo', 'pid,args')
                        if '/opt/blender/blender --background' in processes:
                            self.record('render_observed', target=target, worker=worker, processes=processes)
                            fault = {'before': now(), 'monotonic_before': time.monotonic(), 'service': service,
                                     'worker_id': target['worker_id'], 'attempt_id': target['id']}
                            if condition == 'worker_kill':
                                self.kill(service)
                            elif condition == 'network':
                                self.control(blockedWorkers=[target['worker_id']])
                                unblock_at = time.monotonic() + 90
                            elif condition == 'server_restart':
                                self.kill('server')
                                restart_at = time.monotonic() + 10
                            fault.update(after=now(), monotonic_after=time.monotonic())
                            self.record('fault_confirmed', **fault)
                if restart_at and time.monotonic() >= restart_at:
                    self.record('restart_command_started')
                    self.start('server')
                    self.record('restart_ready')
                    restart_at = None
                if unblock_at and time.monotonic() >= unblock_at:
                    self.record('network_restore_started')
                    self.control()
                    self.record('network_restored')
                    unblock_at = None
                status = snapshot['job'][0]['status']
                if status in ('COMPLETED', 'FAILED', 'PARTIALLY_COMPLETED', 'CANCELLED'):
                    result['outcome'] = status.lower()
                    self.record('terminal_observed', status=status)
                    break
                time.sleep(1)
            else:
                self.record('observation_limit_reached')
            if condition != 'normal' and fault is None:
                result['harness_missed_fault'] = True
            result['fault'] = fault
            result['target'] = target
            # 종료 후 해시 검증 시간은 측정 창의 자원 평균에 포함하지 않는다.
            result['observation_end'] = now()
            result['clock_after'] = self.clock_samples()
            snapshot = self.scoped_snapshot()
            write(directory / 'database.json', snapshot)
            result['files'] = self.hashes(directory, snapshot)
        except Exception as error:
            result.update(outcome='harness_error', error_type=type(error).__name__, error=str(error))
            self.record('run_error', errorType=type(error).__name__, message=str(error))
        finally:
            stop.set()
            collector.join(timeout=20)
            result['collector_joined'] = not collector.is_alive()
            resource_path = directory / 'resources.jsonl'
            collected = [json.loads(line) for line in resource_path.read_text(encoding='utf-8').splitlines()] if resource_path.exists() else []
            result['collection_valid'] = (any('raw' in row for row in collected)
                and not any('collector_error' in row for row in collected)
                and any(row.get('expected_stop') is True for row in collected))
            # 이 측정 환경의 단절만 해제하고 서버/Worker 종료 상태를 확인한다.
            self.control()
            if restart_at:
                self.start('server')
            self.stop('worker-1', 'worker-2')
            write(directory / 'result.json', result)
            write(directory / 'events.json', self.events)
            write(directory / 'gateway.json', http(GATE))
            for service in ('server', 'worker-1', 'worker-2'):
                log = command(*self.compose, 'logs', '--no-color', '--since', since, service)
                (directory / (service + '.log')).write_text(log, encoding='utf-8')
            print(f'{run_id}: {result["outcome"]}', flush=True)
        if result['outcome'] != 'completed' or result.get('harness_missed_fault') or not result['collection_valid']:
            raise RuntimeError(f'{run_id}: 측정 결과를 보존했으며 원인 확인 후 재개해야 합니다.')


def prepare(root):
    assert not command('docker', 'ps', '-aq', '--filter', f'label=com.docker.compose.project={PROJECT}'), '기존 측정 컨테이너를 보존합니다.'
    assert not command('docker', 'volume', 'ls', '-q', '--filter', f'label=com.docker.compose.project={PROJECT}'), '기존 측정 볼륨을 보존합니다.'
    for port in (18054, 18057):
        with socket.socket() as listener:
            listener.bind(('127.0.0.1', port))
    root.mkdir(parents=True, exist_ok=True)
    with (root / '.env').open('x', encoding='utf-8') as output:
        output.write(f'DB_PASSWORD={secrets.token_hex(24)}\nINTERNAL_API_TOKEN={secrets.token_hex(32)}\n')
    write(root / 'preserved-before.json', preserved_containers())


def preserved_containers():
    ids = command('docker', 'ps', '-aq').splitlines()
    result = []
    for container_id in ids:
        fields = json.loads(command('docker', 'inspect', '--format',
            '{{json .}}', container_id))
        if (fields['Config'].get('Labels') or {}).get('com.docker.compose.project') == PROJECT:
            continue
        result.append({'id': fields['Id'], 'name': fields['Name'], 'state': fields['State'],
                       'restart_count': fields['RestartCount']})
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=ROOT / 'data/measurement54')
    parser.add_argument('--prepare', action='store_true')
    parser.add_argument('--fixture', action='store_true')
    parser.add_argument('--pilot', choices=CONDITIONS)
    parser.add_argument('--start-index', type=int, default=0)
    parser.add_argument('--count', type=int, default=40)
    args = parser.parse_args()
    if args.prepare:
        prepare(args.root)
        return
    measurement = Measurement(args.root)
    if args.fixture:
        measurement.fixture54()
    elif args.pilot:
        measurement.run_one('pilot-' + args.pilot + '-' + datetime.now(timezone.utc).strftime('%H%M%S'), args.pilot)
    else:
        # 반복마다 네 조건의 시작 위치를 순환해 시간대·캐시 편향을 줄인다.
        schedule = [(repeat + 1, CONDITIONS[(position + repeat) % 4])
                    for repeat in range(10) for position in range(4)]
        for index in range(args.start_index, min(args.start_index + args.count, 40)):
            repeat, condition = schedule[index]
            measurement.run_one(f'{index + 1:02d}-{condition}-{repeat:02d}', condition)
    write(args.root / 'preserved-after.json', preserved_containers())


if __name__ == '__main__':
    main()
