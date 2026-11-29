"""고정된 두 제품에서 최대 8 Job만 실행하고 제한 초과 또는 실패 시 중단한다."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import time

if __package__:
    from scripts import verify_result_recovery as verification
else:
    import verify_result_recovery as verification


def require_disk_outputs(outputs):
    """S3 위치를 로컬 경로로 추정하지 않고 기존 DISK 전용 진단을 중단한다."""
    if any(row.get('storage_backend', 'DISK') != 'DISK' or not row.get('storage_path') for row in outputs):
        raise ValueError('이 진단은 DISK 결과만 지원합니다. S3 또는 불명확한 위치는 별도 진단이 필요합니다.')


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def wait_database(context):
    # 초기화용 Unix 소켓과 구분하기 위해 본 서버의 TCP 연결 준비를 확인한다.
    for _ in range(60):
        if datetime.now(timezone.utc) >= datetime.fromisoformat(context['deadline']):
            raise RuntimeError('DB 준비 중 전체 시간 상한에 도달했습니다.')
        try:
            verification.command('docker', 'exec', context['container'], 'pg_isready',
                                 '-h', '127.0.0.1', '-U', context['username'], '-d', 'before')
            return
        except RuntimeError:
            time.sleep(0.5)
    raise RuntimeError('전용 PostgreSQL의 TCP 연결 준비가 완료되지 않았습니다.')


class Comparison(verification.Verification):
    def __init__(self, root, parent_context):
        self.parent_context = parent_context
        self.captured = set()
        super().__init__(root)

    def stop(self, name):
        process = self.processes.get(name)
        if name.startswith('worker-') and process is not None and process.poll() is None:
            # 직접 시작한 Worker의 자식 Blender까지 종료해 실패 후 실행이 남지 않게 한다.
            verification.command('taskkill', '/PID', str(process.pid), '/T', '/F')
            process.wait(10)
            self.record('process_tree_killed', name=name, pid=process.pid)
        else:
            super().stop(name)

    def guard(self):
        free = verification.c_free_gib()
        self.summary['minimumCFreeGiB'] = min(self.summary['minimumCFreeGiB'], free)
        if free < 20:
            raise RuntimeError('C: 여유 공간이 20GiB 미만입니다.')
        if datetime.now(timezone.utc) >= datetime.fromisoformat(self.parent_context['deadline']):
            raise RuntimeError('준비 포함 20분 상한에 도달했습니다.')
        if sum(file.stat().st_size for file in Path(self.parent_context['root']).rglob('*') if file.is_file()) > 5 * 1024**3:
            raise RuntimeError('원자료 5GiB 상한에 도달했습니다.')
        for worker in ('worker-1', 'worker-2'):
            for file in (self.root / worker).rglob('result.png'):
                if file in self.captured:
                    continue
                # 저장 완료 표시가 있는 PNG만 원본으로 보관한다.
                payload = file.read_bytes()
                if not payload.endswith(b'IEND\xaeB`\x82'):
                    continue
                original = self.root / 'originals' / worker / file.parent.parent.name / file.name
                original.parent.mkdir(parents=True, exist_ok=True)
                original.write_bytes(payload)
                self.captured.add(file)
                self.record('original_captured', path=str(file.relative_to(self.root)),
                            sha256=hashlib.sha256(payload).hexdigest(), bytes=len(payload))

    def attempts(self, job):
        return self.rows(f'''SELECT a.id,a.task_id,a.worker_id,a.status,a.assigned_at,a.started_at,a.finished_at,
            a.execution_round,a.lease_expires_at,a.execution_duration_millis FROM task_attempt a
            JOIN task t ON t.id=a.task_id WHERE t.job_id={job} ORDER BY a.id''')

    def run_case(self, name, outage):
        self.guard()
        created = time.monotonic()
        prior_logs = {str(file) for file in self.root.glob('worker-*/**/blender.log')}
        result = self.api('/jobs', {'projectId': self.project_id, 'blendFile': 'measurement.blend',
                                  'sceneName': '선택 Scene', 'startFrame': 1, 'endFrame': 2}, expected=201)
        job = result['jobId']
        entry = {'scenario': name, 'jobId': job, 'outageSeconds': outage}
        self.summary['jobs'].append(entry)
        self.save('runtime-summary.json', self.summary)
        self.record('job_created', scenario=name, job=job)
        if outage:
            def rendering():
                for file in self.root.glob('worker-*/**/blender.log'):
                    if str(file) not in prior_logs and b'RenderGrid: CYCLES CPU' in file.read_bytes():
                        return str(file.relative_to(self.root))
                return None

            entry['renderLog'] = self.wait(rendering, 90)
            entry['attemptsAtInjection'] = self.attempts(job)
            assert any(attempt['status'] == 'RUNNING' for attempt in entry['attemptsAtInjection']), '실제 렌더 중단 조건을 충족하지 못했습니다.'
            self.record('render_entry_confirmed', job=job, log=entry['renderLog'])
            self.stop('server')
            stopped = time.monotonic()
            self.record('outage_started', job=job, requestedSeconds=outage)
            while time.monotonic() - stopped < outage:
                self.guard()
                time.sleep(0.2)
            self.record('server_restart_requested', job=job, actualDownSeconds=time.monotonic() - stopped)
            self.start_server()
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'COMPLETED', min(600, 600 - (time.monotonic() - created)))
        entry['elapsedSeconds'] = time.monotonic() - created
        entry['attempts'] = self.attempts(job)
        adoption = ',o.adopted_at,o.sha256' if self.context['product'] == 'after' else ''
        entry['outputs'] = self.rows(f'''SELECT o.id,o.task_id,o.attempt_id,o.storage_path,o.file_size,o.created_at{adoption}
            FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id={job} ORDER BY o.task_id''')
        require_disk_outputs(entry['outputs'])
        for output in entry['outputs']:
            output['actualSha256'] = digest(self.root / 'outputs' / output['storage_path'])
        entry['workerFiles'] = [str(file.relative_to(self.root)) for worker in ('worker-1', 'worker-2')
                                for file in (self.root / worker).rglob('*') if file.is_file()]
        self.record('job_completed', job=job, elapsedSeconds=entry['elapsedSeconds'], attempts=len(entry['attempts']))
        self.save('runtime-summary.json', self.summary)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--input', type=Path, required=True)
    args = parser.parse_args()
    root = args.root.resolve()
    context = json.loads((root / 'context.json').read_text(encoding='utf-8-sig'))
    repository = verification.REPOSITORY
    context.update(container='rendergrid-compare-' + secrets.token_hex(4), port=verification.free_port(),
                   username='rendergrid', password=secrets.token_urlsafe(32))
    (root / 'context.json').write_text(json.dumps(context), encoding='utf-8')
    shutil.copyfile(args.input, root / 'input.zip')
    plan = {'before': context['before'], 'after': context['after'], 'inputSha256': digest(root / 'input.zip'),
            'collectorSha256': digest(Path(__file__)), 'gatewaySha256': digest(Path(verification.__file__)),
            'order': ['before:warmup', 'before:normal', 'before:down20', 'before:down80',
                      'after:warmup', 'after:normal', 'after:down20', 'after:down80'],
            'preparedAt': context['preparedAt'], 'deadline': context['deadline'],
            'lease': '60s', 'heartbeatSeconds': 2, 'claimMillis': 10000,
            'detectionDelay': '500ms', 'resource': '동일 호스트의 네이티브 JVM, Blender 입력 FIXED CPU 3 threads, Worker 2개'}
    (root / 'plan.json').write_text(json.dumps(plan, ensure_ascii=False, indent=2), encoding='utf-8')
    env_file = root / 'postgres.env'
    env_file.write_text(f"POSTGRES_USER={context['username']}\nPOSTGRES_PASSWORD={context['password']}\nPOSTGRES_DB=before\n", encoding='utf-8')
    active = None
    container_created = False
    try:
        verification.command('docker', 'run', '-d', '--name', context['container'], '--label', 'rendergrid.verification=issue93',
                             '--label', 'rendergrid.purpose=bounded-comparison', '--env-file', str(env_file),
                             '-p', f"127.0.0.1:{context['port']}:5432", '-v', str(root / 'postgres') + ':/var/lib/postgresql/data', 'postgres:17-alpine')
        container_created = True
        wait_database(context)
        verification.command('docker', 'exec', context['container'], 'createdb', '-U', context['username'], 'after')
        for product in ('before', 'after'):
            product_root = root / product
            product_root.mkdir()
            (product_root / 'context.json').write_text(json.dumps({**context, 'root': str(product_root), 'db': product, 'product': product}), encoding='utf-8')
            verification.REPOSITORY = root / 'before-source' if product == 'before' else repository
            active = Comparison(product_root, context)
            active.start_server()
            active.upload_project(root / 'input.zip')
            active.start_worker('worker-1')
            active.start_worker('worker-2')
            for scenario, outage in (('warmup', 0), ('normal', 0), ('down20', 20), ('down80', 80)):
                active.run_case(scenario, outage)
            active.close()
            active = None
        (root / 'outcome.json').write_text(json.dumps({'completed': True}), encoding='utf-8')
    except BaseException as failure:
        (root / 'outcome.json').write_text(json.dumps({'completed': False, 'failure': str(failure)}, ensure_ascii=False), encoding='utf-8')
        raise
    finally:
        if active is not None:
            active.close()
        if container_created:
            verification.command('docker', 'stop', context['container'])


if __name__ == '__main__':
    main()
