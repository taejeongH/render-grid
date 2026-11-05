"""#54 원시 측정 자료를 비밀값 없이 압축 보존하고 최종 해시와 불변식을 감사한다."""

import argparse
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=ROOT / 'data/measurement54')
    parser.add_argument('--output', type=Path, default=ROOT / 'docs/verification/evidence/recovery-measurement-54')
    args = parser.parse_args()
    measurement = Measurement(args.root)
    audit = measurement.audit()
    expected = [file for directory in (args.root / 'runs').iterdir()
                if (directory / 'result.json').exists() for file in read(directory / 'result.json').get('files', [])]
    current = {file['taskId']: file for file in audit['files']}
    for old in expected:
        assert old['sha256'] == current[old['task_id']]['sha256'], '기존 성공 결과의 해시가 변경되었습니다.'
        assert old['bytes'] == current[old['task_id']]['bytes'], '기존 성공 결과의 크기가 변경되었습니다.'
        assert old['attempt_id'] == current[old['task_id']]['attemptId'], '기존 성공 결과의 소유권이 변경되었습니다.'
    write(args.root / 'final-audit.json', {**audit, 'previous_successes_preserved': len(expected)})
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
    environment['gateway_node'] = command('docker', 'exec', measurement.container('gateway'), 'node', '--version')
    expected_settings = {
        'server': {'WORKER_LEASE_DURATION': '60s', 'WORKER_OFFLINE_THRESHOLD': '60s',
                   'WORKER_DETECTION_DELAY': '5s', 'WORKER_DETECTION_BATCH_SIZE': '100'},
        'worker-1': {'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10'},
        'worker-2': {'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10'},
    }
    observed_settings = {}
    for service, expected in expected_settings.items():
        container_env = json.loads(command('docker', 'inspect', '--format', '{{json .Config.Env}}',
                                           measurement.container(service)))
        values = dict(line.split('=', 1) for line in container_env)
        selected = {key: values[key] for key in expected}
        assert selected == expected, '실제 컨테이너 설정이 확정된 운영 초기값과 다릅니다.'
        observed_settings[service] = selected
    environment['observed_container_settings'] = observed_settings
    args.output.mkdir(parents=True, exist_ok=False)
    (args.output / '.gitattributes').write_text('* -text\n.gitattributes text eol=lf\n', encoding='utf-8')
    write(args.output / 'environment.json', environment)
    shutil.copyfile(args.root / 'project.zip', args.output / 'input.zip')
    for name in ('final-audit.json', 'preservation-check.json', 'pilot-notes.json', 'tool-sources.json'):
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
    subprocess.run([sys.executable, '-B', str(ROOT / 'scripts/analyze_recovery_runs.py'),
                    '--root', str(args.output), '--output', str(args.output / 'analysis.json')],
                   check=True, stdout=subprocess.DEVNULL)
    manifest = {path.relative_to(args.output).as_posix(): digest(path)
                for path in sorted(args.output.rglob('*')) if path.is_file()}
    write(args.output / 'manifest.json', manifest)
    print(f'공개 원시 자료 {len(manifest)}개와 원본 해시 보존 감사 {len(expected)}개를 기록했습니다.')


if __name__ == '__main__':
    main()
