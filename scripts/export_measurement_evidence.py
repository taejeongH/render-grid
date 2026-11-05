"""#54 원시 측정 자료를 비밀값 없이 압축 보존하고 최종 해시와 불변식을 감사한다."""

import argparse
import base64
import gzip
import hashlib
import json
from pathlib import Path
import platform
import shutil
import subprocess
import sys

from analyze_recovery_runs import read
from measure_recovery import Measurement, ROOT, command, preserved_containers, write


def digest(path):
    payload = path.read_bytes()
    return {'sha256': hashlib.sha256(payload).hexdigest(), 'bytes': len(payload)}


def collect_worker_reports():
    # 실제 Worker 볼륨을 읽기 전용으로 연결하며 로그 원본 바이트와 수정 시각을 보존한다.
    source = """
const fs = require('node:fs');
const result = [];
for (const worker of ['worker1', 'worker2']) {
  const root = '/' + worker;
  for (const entry of fs.readdirSync(root, {withFileTypes: true})) {
    if (!entry.isDirectory() || !/^attempt-[0-9]+-/.test(entry.name)) continue;
    for (const file of ['blender.log', 'report.json', 'execution.json']) {
      const path = root + '/' + entry.name + '/' + file;
      if (!fs.existsSync(path)) continue;
      result.push({worker, directory: entry.name, file,
        modified_at: fs.statSync(path).mtime.toISOString(),
        base64: fs.readFileSync(path).toString('base64')});
    }
  }
}
process.stdout.write(JSON.stringify(result));
"""
    return json.loads(command('docker', 'run', '--rm', '--read-only', '--network', 'none',
        '--label', 'com.docker.compose.project=rendergrid-issue54',
        '--mount', 'type=volume,src=rendergrid-issue54_worker1,dst=/worker1,readonly',
        '--mount', 'type=volume,src=rendergrid-issue54_worker2,dst=/worker2,readonly',
        '--entrypoint', 'node', 'rendergrid-issue55-web', '-e', source))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=ROOT / 'data/measurement54')
    parser.add_argument('--output', type=Path, default=ROOT / 'docs/verification/evidence/recovery-measurement-54')
    args = parser.parse_args()
    measurement = Measurement(args.root)
    audit = measurement.audit()
    expected_files = [file for directory in (args.root / 'runs').iterdir()
                if (directory / 'result.json').exists() for file in read(directory / 'result.json').get('files', [])]
    current = {file['taskId']: file for file in audit['files']}
    for old in expected_files:
        assert old['sha256'] == current[old['task_id']]['sha256'], '기존 성공 결과의 해시가 변경되었습니다.'
        assert old['bytes'] == current[old['task_id']]['bytes'], '기존 성공 결과의 크기가 변경되었습니다.'
        assert old['attempt_id'] == current[old['task_id']]['attemptId'], '기존 성공 결과의 소유권이 변경되었습니다.'
    write(args.root / 'final-audit.json', {**audit, 'previous_successes_preserved': len(expected_files)})
    after = preserved_containers()
    write(args.root / 'preserved-after.json', after)
    before = read(args.root / 'preserved-before.json')
    selected_fields = ('Status', 'Running', 'Restarting', 'StartedAt', 'FinishedAt', 'ExitCode')
    def state(row):
        return {key: row['state'][key] for key in selected_fields} | {'restart_count': row['restart_count']}
    after_by_id = {row['id']: row for row in after}
    preservation = [{'id': row['id'], 'name': row['name'], 'unchanged': row['id'] in after_by_id
                     and state(row) == state(after_by_id[row['id']])} for row in before]
    write(args.root / 'preservation-check.json', {'existing_container_count': len(before),
        'unchanged_count': sum(row['unchanged'] for row in preservation),
        'rendergrid_containers': [row for row in preservation if 'rendergrid' in row['name'] or 'render-grid' in row['name']]})

    # env·토큰·Docker 사용자별 파이프/호스트 이름은 공개하지 않는다.
    summary = read(args.root / 'summary.json')
    environment = summary['fixture'].copy()
    docker_info = json.loads(environment.pop('docker_info'))
    environment['docker'] = {key: docker_info[key] for key in
        ('ServerVersion', 'NCPU', 'MemTotal', 'OperatingSystem', 'OSType', 'Architecture', 'KernelVersion', 'Driver')}
    environment['project_id'] = summary['projectId']
    environment['compose_project'] = 'rendergrid-issue54'
    environment['server_port'] = 18054
    environment['gateway_control_port'] = 18057
    environment['python'] = platform.python_version()
    environment['host_os'] = platform.platform()
    environment['docker_client'] = command('docker', '--version')
    environment['gateway_node'] = command('docker', 'exec', measurement.container('gateway'), 'node', '--version')
    expected_settings = {
        'server': {'WORKER_LEASE_DURATION': '60s', 'WORKER_OFFLINE_THRESHOLD': '60s',
                   'WORKER_DETECTION_DELAY': '5s', 'WORKER_DETECTION_BATCH_SIZE': '100'},
        'worker-1': {'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10'},
        'worker-2': {'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10'},
    }
    observed_settings = {}
    for service, expected_environment in expected_settings.items():
        container_env = json.loads(command('docker', 'inspect', '--format', '{{json .Config.Env}}',
                                           measurement.container(service)))
        values = dict(line.split('=', 1) for line in container_env)
        selected = {key: values[key] for key in expected_environment}
        assert selected == expected_environment, '실제 컨테이너 설정이 확정된 운영 초기값과 다릅니다.'
        observed_settings[service] = selected
    environment['observed_container_settings'] = observed_settings
    collector_sources = read(args.root / 'collector-sources.json')
    for name, expected_hash in collector_sources['files'].items():
        assert digest(ROOT / 'scripts' / name)['sha256'] == expected_hash, '본 측정 중 수집 도구 파일이 변경되었습니다.'
    args.output.mkdir(parents=True, exist_ok=False)
    (args.output / '.gitattributes').write_text(
        '* -text whitespace=blank-at-eol,blank-at-eof,space-before-tab,cr-at-eol\n.gitattributes text eol=lf\n',
        encoding='utf-8', newline='\n')
    write(args.output / 'environment.json', environment)
    shutil.copyfile(args.root / 'project.zip', args.output / 'input.zip')
    for name in ('final-audit.json', 'preservation-check.json', 'pilot-notes.json', 'tool-sources.json', 'collector-sources.json', 'unit-tests.txt'):
        shutil.copyfile(args.root / name, args.output / name)
    raw_sources = {}
    for directory in sorted((args.root / 'runs').iterdir()):
        target = args.output / 'runs' / directory.name
        target.mkdir(parents=True)
        for path in sorted(directory.iterdir()):
            if not path.is_file():
                continue
            raw_sources[path.relative_to(args.root).as_posix()] = digest(path)
            if path.suffix in ('.jsonl', '.log'):
                (target / (path.name + '.gz')).write_bytes(gzip.compress(path.read_bytes(), mtime=0))
            else:
                shutil.copyfile(path, target / path.name)
    write(args.output / 'raw-sources.json', raw_sources)
    worker_sources = []
    worker_logs = {}
    execution_metadata = {}
    for row in collect_worker_reports():
        payload = base64.b64decode(row.pop('base64'), validate=True)
        target = args.output / 'worker-reports' / row['worker'] / row['directory'] / row['file']
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.suffix == '.log':
            target = target.with_name(target.name + '.gz')
            target.write_bytes(gzip.compress(payload, mtime=0))
        else:
            target.write_bytes(payload)
        worker_sources.append({**row, 'sha256': hashlib.sha256(payload).hexdigest(), 'bytes': len(payload),
                               'file_in_evidence': target.relative_to(args.output).as_posix()})
        if row['file'] == 'blender.log':
            worker_logs[int(row['directory'].split('-')[1])] = payload
        if row['file'] == 'execution.json':
            execution_metadata[int(row['directory'].split('-')[1])] = json.loads(payload)
    write(args.output / 'worker-report-sources.json', worker_sources)
    render_entries = []
    for directory in sorted((args.root / 'runs').iterdir()):
        if directory.name.startswith('pilot-') or not (directory / 'result.json').exists():
            continue
        result = read(directory / 'result.json')
        if result['condition'] != 'worker_kill':
            continue
        attempt_id = result['fault']['attempt_id']
        log = worker_logs.get(attempt_id, b'')
        render_entries.append({'run_id': result['run_id'], 'attempt_id': attempt_id,
            'render_entry_marker': b'RenderGrid: CYCLES CPU,' in log,
            'no_saved_output_marker': b'Saved:' not in log, 'log_bytes': len(log)})
    write(args.output / 'killed-render-entries.json', render_entries)
    verified_metadata = []
    for output in audit['files']:
        metadata = execution_metadata[output['attemptId']]
        expected_render_settings = {'resolutionX': 256, 'resolutionY': 256, 'resolutionPercentage': 100,
                    'samples': 2048, 'engine': 'CYCLES', 'device': 'CPU', 'fileFormat': 'PNG'}
        assert all(metadata[key] == value for key, value in expected_render_settings.items()), '성공 실행의 실제 렌더 설정이 다릅니다.'
        assert metadata['failureReason'] is None and metadata['frame'] in (1, 2), '성공 실행의 원본 진단이 불일치합니다.'
        verified_metadata.append({'attempt_id': output['attemptId'], 'task_id': output['taskId'],
                                  'job_id': output['jobId'], **metadata})
    write(args.output / 'verified-render-settings.json', verified_metadata)
    subprocess.run([sys.executable, '-B', str(ROOT / 'scripts/analyze_recovery_runs.py'),
                    '--root', str(args.output), '--output', str(args.output / 'analysis.json')],
                   check=True, stdout=subprocess.DEVNULL)
    manifest = {path.relative_to(args.output).as_posix(): digest(path)
                for path in sorted(args.output.rglob('*')) if path.is_file()}
    write(args.output / 'manifest.json', manifest)
    print(f'공개 원시 자료 {len(manifest)}개와 원본 해시 보존 감사 {len(expected_files)}개를 기록했습니다.')


if __name__ == '__main__':
    main()
