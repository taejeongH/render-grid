"""통과가 명시된 실제 장애 사례만 모으고 비밀값·저널 원문 없이 검증 근거를 내보낸다."""

import argparse
import hashlib
import json
from pathlib import Path
from verify_result_recovery import command


def require_disk_outputs(outputs):
    """S3 위치를 로컬 경로로 추정하지 않고 기존 DISK 전용 진단을 중단한다."""
    if any(row.get('storage_backend', 'DISK') != 'DISK' or not row.get('storage_path') for row in outputs):
        raise ValueError('이 진단은 DISK 결과만 지원합니다. S3 또는 불명확한 위치는 별도 진단이 필요합니다.')


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def export(runs):
    selected, sources, binaries, observed = {}, [], None, {}
    for root in runs:
        summary = read(root / 'runtime-summary.json')
        actual = {name: summary[name] for name in ('serverJarSha256', 'workerJarSha256')}
        assert binaries is None or binaries == actual, '서로 다른 서버·Worker 빌드의 결과를 합칠 수 없습니다.'
        binaries = actual
        snapshot_hash = hashlib.sha256((root / 'verification-tool.py').read_bytes()).hexdigest()
        assert snapshot_hash == summary['verificationToolSha256']
        events = read(root / 'runtime-events.json')
        passed = {event['scenario'] for event in events if event['event'] == 'scenario_passed'}
        sources.append(dict(run=root.name, toolSha256=snapshot_hash, inputSha256=summary['inputSha256'],
                            partial='failure' in summary, unpassedTail=summary.get('failure')))
        pid_file = root / 'observed-blender-pids.json'
        if pid_file.exists():
            for attempt, pids in read(pid_file).items():
                observed.setdefault(attempt, set()).update(pids)
        for case in summary['cases']:
            name = case['name']
            assert name in passed and name in summary['passed']
            after = root / (name + '-after.json')
            assert after.is_file()
            item = dict(case, sourceRun=root.name, afterStateSha256=hashlib.sha256(after.read_bytes()).hexdigest())
            if case.get('jobId') is not None:
                item['afterAttempts'] = read(after)['attempts']
            faults = [root / (name + suffix + '.json') for suffix in ('-fault', '-server-down')]
            for file in faults:
                if file.exists():
                    item.setdefault('faultStates', {})[file.stem] = read(file)['attempts']
            selected[name] = item
        for file in ('network-expired.json', 'late-result-before-stop-confirmation.json',
                     'pull-before-transition.json', 'central-before-rollback.json', 'central-after-rollback.json'):
            path = root / file
            if path.exists():
                key = 'network-lease-late-result' if file.startswith(('network-', 'late-')) else (
                    'pull-to-central' if file.startswith('pull-') else 'central-to-pull')
                if key in selected and selected[key]['sourceRun'] == root.name:
                    selected[key].setdefault('faultStates', {})[path.stem] = read(path)['attempts']
    assert all(len(pids) <= 1 for pids in observed.values()), '같은 Attempt의 여러 PID가 관측됐습니다.'
    return dict(scope='실제 프로세스·HTTP·PostgreSQL 검증, 성능 비교 아님', binaries=binaries, sources=sources,
                scenarioCount=len(selected), scenarios=list(selected.values()),
                observedBlenderPids={k: sorted(v) for k, v in observed.items()})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runs', nargs='+', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--storage-root', type=Path)
    parser.add_argument('--container', default='rendergrid-issue-113-postgres')
    args = parser.parse_args()
    evidence = export(args.runs)
    if args.storage_root:
        assert command('docker', 'inspect', '--format', '{{index .Config.Labels "io.rendergrid.issue"}}', args.container) == '113'
        statement = "SELECT coalesce(json_agg(x),'[]') FROM (SELECT storage_path,file_size,file_format,sha256 FROM render_output ORDER BY id) x;"
        outputs = json.loads(command('docker', 'exec', args.container, 'psql', '-XqAt', '-U', 'rendergrid', '-d', 'rendergrid', '-c', statement))
        require_disk_outputs(outputs)
        storage = (args.storage_root / 'outputs').resolve()
        hashes = 0
        for row in outputs:
            path = (storage / row['storage_path']).resolve()
            assert path.is_relative_to(storage) and path.is_file()
            content = path.read_bytes()
            assert len(content) == row['file_size']
            assert row['file_format'] == 'PNG' and content.startswith(b'\x89PNG\r\n\x1a\n')
            if row['sha256']:
                assert hashlib.sha256(content).hexdigest() == row['sha256']
                hashes += 1
        evidence['finalOutputAudit'] = dict(filesChecked=len(outputs), sizesMatched=True, pngSignaturesMatched=True,
                                            persistedHashesChecked=hashes, persistedHashesMatched=True)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f'통과 사례 {evidence["scenarioCount"]}건의 비밀값 없는 검증 근거를 저장했습니다.')


if __name__ == '__main__': main()
