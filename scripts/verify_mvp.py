"""격리 Compose의 실제 Worker 종단 흐름과 명시적인 HTTP 프로토콜 실험을 기록한다."""

from metadata_client import ensure_metadata
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
from pathlib import Path
import subprocess
import struct
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


class Verification:
    def __init__(self, root, base):
        self.root, self.base = root, base.rstrip('/')
        self.env = dict(line.split('=', 1) for line in (root / 'isolated.env').read_text().splitlines() if line)
        events_file = root / 'http-events.json'
        self.events = json.loads(events_file.read_text(encoding='utf-8')) if events_file.exists() else []
        self.event_lock = threading.Lock()

    def save(self, name, value):
        (self.root / name).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')

    # 예상 HTTP 상태를 검사하고 인증 값·본문을 제외한 요청 사건만 기록한다.
    def api(self, path, data=None, method=None, expected=200, worker=None, raw=False, content_type=None):
        headers = {}
        if worker is not None or '/internal/' in path:
            headers['Authorization'] = 'Bearer ' + self.env['INTERNAL_API_TOKEN']
        if worker is not None:
            headers['X-Worker-Id'] = str(worker)
        if isinstance(data, dict):
            data, content_type = json.dumps(data).encode(), 'application/json'
        if content_type:
            headers['Content-Type'] = content_type
        request = urllib.request.Request(self.base + '/api/v1' + path, data=data, method=method, headers=headers)
        try:
            response = urllib.request.urlopen(request, timeout=120)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = response.read()
            assert response.status in (expected if isinstance(expected, tuple) else (expected,)), (path, response.status, payload)
        with self.event_lock:
            self.events.append({'path': path, 'method': request.get_method(), 'status': response.status, 'time': time.time()})
            self.save('http-events.json', self.events)
        return payload if raw or not payload else json.loads(payload)

    def compose(self, *arguments):
        return subprocess.check_output(['docker', 'compose', '--env-file', str(self.root / 'isolated.env'), '-p', 'rendergrid-issue17', *arguments], text=True, encoding="utf-8")

    def wait(self, path, predicate, timeout=240):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            value = self.api(path)
            if predicate(value):
                return value
            time.sleep(1)
        raise AssertionError(f'예상 상태 대기 시간 초과: {path}: {value}')

    def job(self, project, blend, end=2):
        ensure_metadata(self.base, project, blend + ".blend")
        return self.api('/jobs', {'projectId': project, 'blendFile': blend + '.blend', 'sceneName': '선택 Scene', 'startFrame': 1, 'endFrame': end}, expected=201)['jobId']

    def tasks(self, job):
        return self.api(f'/jobs/{job}/tasks?size=100')['items']

    def attempts(self, job, task):
        return self.api(f'/jobs/{job}/tasks/{task}/attempts')['items']

    def upload(self):
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as output:
            for path in sorted((self.root / 'analysis/fixtures').iterdir()):
                if path.suffix in ('.blend', '.png'):
                    output.write(path, path.name)
        (self.root / 'project.zip').write_bytes(archive.getvalue())
        boundary = 'rendergrid-mvp-boundary'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="mvp.zip"\r\nContent-Type: application/zip\r\n\r\n').encode() + archive.getvalue() + f'\r\n--{boundary}--\r\n'.encode()
        return self.api('/projects', body, expected=201, content_type=f'multipart/form-data; boundary={boundary}')['id']

    # 미리보기 전후 원본 바이트와 성공 프레임 ZIP의 해시를 비교해 변환으로 원본이 바뀌지 않았는지 검사한다.
    def outputs(self, job, count):
        outputs = self.api(f'/jobs/{job}/outputs')
        assert len(outputs) == count, outputs
        hashes = {}
        for output in outputs:
            prefix = f'/jobs/{job}/outputs/{output["frameNumber"]}'
            original = self.api(prefix + '/download', raw=True)
            preview = self.api(prefix + '/preview', raw=True)
            assert preview.startswith(b'\x89PNG\r\n\x1a\n')
            assert struct.unpack('>II', preview[16:24]) == (32, 24)
            assert original == self.api(prefix + '/download', raw=True)
            hashes[str(output['frameNumber'])] = hashlib.sha256(original).hexdigest()
            (self.root / f'{job}-{output["frameNumber"]}.{output["fileFormat"].lower()}').write_bytes(original)
        archive = self.api(f'/jobs/{job}/outputs/download', raw=True)
        with zipfile.ZipFile(io.BytesIO(archive)) as output_zip:
            assert len(output_zip.namelist()) == count
            assert sorted(hashlib.sha256(output_zip.read(name)).hexdigest() for name in output_zip.namelist()) == sorted(hashes.values())
        return hashes

    # 실제 Worker의 정상 렌더·영구 오류·자동 재시도·수동 재실행을 검증하고 단계별 증거를 저장한다.
    def run(self):
        project = self.upload()
        summary = {'projectId': project, 'realWorkerJobs': {}, 'sha256': {}}
        self.save('mvp-summary.json', summary)
        for name in ('png', 'exr', 'multilayer'):
            metadata = ensure_metadata(self.base, project, name + ".blend")
            assert {s['name'] for s in metadata['scenes']} == {'선택 Scene', '다른 Scene'}
            assert metadata['diagnostics'] == [], metadata
            self.save(name + '-metadata.json', metadata)
            job = self.job(project, name)
            self.wait(f'/jobs/{job}', lambda j: j['status'] == 'COMPLETED')
            summary['realWorkerJobs'][name] = job
            summary['sha256'][str(job)] = self.outputs(job, 2)
            if name == 'multilayer':
                assert b'UserAOV' in (self.root / f'{job}-1.exr').read_bytes()
            self.save('mvp-summary.json', summary)
            print(f'실제 Worker {name}: 완료·원본·미리보기·ZIP 통과', flush=True)
        cache = list((self.root / 'outputs').glob('attempt-results/*/previews/v1/*.png'))
        assert len(cache) >= 4, cache
        before = {str(p.relative_to(self.root)): [p.stat().st_mtime_ns, hashlib.sha256(p.read_bytes()).hexdigest()] for p in cache}
        with ThreadPoolExecutor(max_workers=8) as executor:
            list(executor.map(lambda _: self.api(f'/jobs/{summary["realWorkerJobs"]["multilayer"]}/outputs/1/preview', raw=True), range(8)))
        assert before == {str(p.relative_to(self.root)): [p.stat().st_mtime_ns, hashlib.sha256(p.read_bytes()).hexdigest()] for p in cache}
        self.save('cache-evidence.json', before)
        for name, reason, count in [('missing', 'ASSET_MISSING', 1), ('failure', 'RENDER_ERROR', 4)]:
            if name == 'missing':
                metadata = ensure_metadata(self.base, project, "missing.blend")
                assert any(d['code'] == 'ASSET_MISSING' for d in metadata['diagnostics'])
                self.save('missing-metadata.json', metadata)
            job = self.job(project, name, 1)
            self.wait(f'/jobs/{job}', lambda j: j['status'] == 'FAILED')
            task = self.tasks(job)[0]
            attempts = self.attempts(job, task['id'])
            assert len(attempts) == count and all(a['failureReason'] == reason for a in attempts), attempts
            self.save(name + '-attempts.json', attempts)
            summary['realWorkerJobs'][name] = job
            if name == 'failure':
                self.api(f'/jobs/{job}/retry', b'', expected=202)
                self.wait(f'/jobs/{job}', lambda j: j['status'] == 'FAILED')
                task = self.tasks(job)[0]
                attempts = self.attempts(job, task['id'])
                assert task['executionRound'] == 2 and len(attempts) == 8
                self.save('manual-retry-attempts.json', attempts)
                self.check_backoff(attempts)
            self.save('mvp-summary.json', summary)
            print(f'실제 Worker {name}: 실패·재시도 검증 통과', flush=True)
        self.save('mvp-summary.json', summary)
        self.cancel()

    # 실제 두 Worker의 Blender 실행을 확인한 뒤 취소와 프로세스 중단 확인 및 슬롯 제한을 검사한다.
    def cancel(self):
        summary = json.loads((self.root / 'mvp-summary.json').read_text(encoding='utf-8'))
        project = summary['projectId']
        existing = self.api('/jobs?size=100')['items']
        job = next((j['id'] for j in existing if j['blendFile'] == 'slow.blend' and j['status'] == 'RUNNING'), None)
        if job is None:
            job = self.job(project, 'slow', 3)
        self.wait('/workers', lambda workers: sum(bool(w['activeTasks']) for w in workers) == 2)
        workers = self.api('/workers')
        self.save('busy-workers.json', workers)
        processes = {}
        for service in ('worker-1', 'worker-2'):
            deadline = time.monotonic() + 30
            while not self.compose('exec', '-T', service, 'sh', '-c', 'pgrep -x blender || true').strip():
                assert time.monotonic() < deadline, f'{service}의 Blender 시작 대기 시간 초과'
                time.sleep(0.2)
            processes[service] = self.compose('exec', '-T', service, 'sh', '-c', 'ps -eo pid,ppid,args | grep "[/]opt/blender/blender"')
            assert len(processes[service].strip().splitlines()) == 1, processes
        self.save('blender-processes.json', processes)
        assert all(w['availableSlots'] == 0 for w in workers)
        self.api(f'/jobs/{job}', method='DELETE', expected=409)
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.wait(f'/jobs/{job}', lambda j: j['status'] == 'CANCELLED')
        assert all(t['status'] == 'CANCELLED' for t in self.tasks(job))
        for service in ('worker-1', 'worker-2'):
            assert self.compose('exec', '-T', service, 'sh', '-c', 'pgrep -x blender || true').strip() == ''
        summary['realWorkerJobs']['cancelled'] = job
        self.save('mvp-summary.json', summary)
        print('실제 Worker 2개 슬롯·프로세스 제한·취소 확인 통과', flush=True)

    # 같은 실행 주기의 연속 Attempt 간격이 최소 Backoff보다 짧지 않은지만 확인한다.
    # 할당 대기 시간이 포함되므로 정확한 jitter 값이나 순수 Backoff를 측정한 것으로 해석하지 않는다.
    def check_backoff(self, attempts):
        from datetime import datetime
        ordered = sorted(attempts, key=lambda a: a['attemptNumber'])
        gaps = []
        for previous, following in zip(ordered, ordered[1:]):
            if previous['executionRound'] != following['executionRound']:
                continue
            seconds = (datetime.fromisoformat(following['assignedAt'].replace('Z', '+00:00')) - datetime.fromisoformat(previous['finishedAt'].replace('Z', '+00:00'))).total_seconds()
            minimum = (10, 20, 40)[(following['attemptNumber'] - 2) % 4]
            assert seconds >= minimum, (previous, following)
            gaps.append({'attemptNumber': following['attemptNumber'], 'seconds': seconds, 'minimumSeconds': minimum})
        self.save('retry-gaps.json', gaps)

    # 검증 전용 실행 파일의 실패 주입으로 부분 완료·예산 소진·성공 보존과 수동 재실행을 검사한다.
    def lifecycle(self):
        summary = json.loads((self.root / 'mvp-summary.json').read_text(encoding='utf-8'))
        project = summary['projectId']
        # 실패 주입은 검증용 실행 파일에만 적용한다. 정상 프레임은 실제 Blender로 실행한다.
        wrapper = '''#!/bin/sh
# 두 번째 프레임에만 프로세스 실패를 주입하는 검증 전용 실행 파일이다.
after=0
position=0
for argument in "$@"; do
  if [ "$after" = 1 ]; then
    position=$((position + 1))
    if [ "$position" = 4 ] && [ "$argument" = 2 ] && [ -f /data/work/inject-failure ]; then
      echo '검증용 frame 2 프로세스 실패 주입'
      exit 86
    fi
  fi
  if [ "$argument" = -- ]; then after=1; fi
done
exec /opt/blender/blender "$@"
'''
        for service in ('worker-1', 'worker-2'):
            (self.root / service / 'fail-frame-two.sh').write_text(wrapper, encoding='utf-8', newline='\n')
            (self.root / service / 'inject-failure').touch()
            self.compose('exec', '-T', service, 'chmod', '+x', '/data/work/fail-frame-two.sh')
        override = self.root / 'failure-override.yaml'
        override.write_text('services:\n  worker-1:\n    environment:\n      BLENDER_EXECUTABLE: /data/work/fail-frame-two.sh\n  worker-2:\n    environment:\n      BLENDER_EXECUTABLE: /data/work/fail-frame-two.sh\n', encoding='utf-8')
        def injected(*arguments):
            return self.compose('-f', 'compose.yaml', '-f', str(override), *arguments)
        try:
            injected('up', '-d', '--no-deps', '--force-recreate', 'worker-1', 'worker-2')
            job = self.job(project, 'png')
            self.wait(f'/jobs/{job}', lambda j: j['status'] == 'PARTIALLY_COMPLETED')
            hashes = self.outputs(job, 1)
            tasks = self.tasks(job)
            assert [t['status'] for t in tasks] == ['COMPLETED', 'FAILED'], tasks
            failed = self.attempts(job, tasks[1]['id'])
            assert len(failed) == 4 and all(a['processExitCode'] == 86 for a in failed), failed
            self.save('injected-partial-attempts.json', failed)
            for service in ('worker-1', 'worker-2'):
                (self.root / service / 'inject-failure').unlink()
            self.api(f'/jobs/{job}/retry', b'', expected=202)
            self.wait(f'/jobs/{job}', lambda j: j['status'] == 'COMPLETED')
            assert len(self.attempts(job, tasks[0]['id'])) == 1
            assert len(self.attempts(job, tasks[1]['id'])) == 5
            assert self.tasks(job)[1]['executionRound'] == 2
            assert self.outputs(job, 2)['1'] == hashes['1']
            summary['injectedPartialJob'] = job
            print('프로세스 실패 주입: 부분 완료·4회 소진·수동 재실행 성공·기존 원본 보존 통과', flush=True)
        finally:
            self.compose('up', '-d', '--no-deps', '--force-recreate', 'worker-1', 'worker-2')
        job = self.job(project, 'png', 100)
        self.wait(f'/jobs/{job}', lambda j: j['completedTasks'] > 0)
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.wait(f'/jobs/{job}', lambda j: j['status'] == 'CANCELLED')
        count = len(self.api(f'/jobs/{job}/outputs'))
        assert 0 < count < 100
        hashes = self.outputs(job, count)
        assert all(t['status'] in ('COMPLETED', 'CANCELLED') for t in self.tasks(job))
        summary['cancelPreservedJob'] = job
        summary['cancelPreservedHashes'] = hashes
        self.save('mvp-summary.json', summary)
        print('실제 Worker: 취소 후 성공 결과·ZIP 보존 통과', flush=True)

    # 실제 Worker를 멈추고 명시적 HTTP 호출로 동시 할당·중복 제출·취소 경합의 계약을 검사한다.
    def protocol(self):
        summary = json.loads((self.root / 'mvp-summary.json').read_text(encoding='utf-8'))
        project = summary['projectId']
        self.compose('stop', 'worker-1', 'worker-2')
        workers = [self.api('/internal/workers/register', {'name': f'protocol-{i}'}, expected=201)['workerId'] for i in range(2)]
        def heartbeat(worker):
            self.api(f'/internal/workers/{worker}/heartbeat', {'availableSlots': 1, 'activeAttemptIds': []})
        for worker in workers:
            heartbeat(worker)
        job = self.job(project, 'png', 1)
        def claim(worker):
            # 경합의 200 또는 204 응답을 각각 원본 상태 코드로 보관한다.
            request = urllib.request.Request(self.base + '/api/v1/internal/tasks/claim', data=json.dumps({'workerId': worker}).encode(), headers={'Authorization': 'Bearer ' + self.env['INTERNAL_API_TOKEN'], 'Content-Type': 'application/json'})
            with urllib.request.urlopen(request, timeout=30) as response:
                payload = response.read()
                assignment = json.loads(payload) if payload else None
                if assignment is not None:
                    # 복구 자격은 실행에 쓰지 않으며 원본 증거와 실패 진단에도 남기지 않는다.
                    assignment.pop('recoverySecret', None)
                return {'worker': worker, 'status': response.status, 'assignment': assignment}
        with ThreadPoolExecutor(max_workers=2) as executor:
            claims = list(executor.map(claim, workers))
        assert sorted(c['status'] for c in claims) == [200, 204], claims
        self.save('concurrent-claims.json', claims)
        owner = next(c for c in claims if c['status'] == 200)
        worker, attempt = owner['worker'], owner['assignment']['attemptId']
        self.api('/internal/tasks/claim', {'workerId': worker}, expected=204)
        self.api(f'/internal/attempts/{attempt}/start', b'', worker=worker, expected=204)
        original = (self.root / f'{summary["realWorkerJobs"]["png"]}-1.png').read_bytes()
        self.api(f'/internal/attempts/{attempt}/output', original, method='PUT', worker=worker, expected=201, content_type='application/octet-stream')
        for _ in range(2):
            self.api(f'/internal/attempts/{attempt}/complete', {'fileFormat': 'PNG'}, worker=worker)
            self.api(f'/internal/attempts/{attempt}/output', original, method='PUT', worker=worker, expected=201, content_type='application/octet-stream')
        self.api(f'/internal/attempts/{attempt}/complete', {'fileFormat': 'PNG'}, worker=next(w for w in workers if w != worker), expected=409)
        assert len(self.api(f'/jobs/{job}/outputs')) == 1
        summary['protocolDuplicateJob'] = job
        for worker in workers:
            heartbeat(worker)
        job = self.job(project, 'png', 1)
        claim_result = claim(worker)
        attempt = claim_result['assignment']['attemptId']
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.api('/internal/tasks/claim', {'workerId': workers[0]}, expected=204)
        self.api(f'/internal/attempts/{attempt}/output', original, method='PUT', worker=worker, expected=409, content_type='application/octet-stream')
        self.api(f'/internal/attempts/{attempt}/complete', {'fileFormat': 'PNG'}, worker=worker, expected=409)
        self.api(f'/internal/attempts/{attempt}/cancelled', b'', worker=worker, expected=204)
        assert self.api(f'/jobs/{job}')['status'] == 'CANCELLED'
        assert self.api(f'/jobs/{job}/outputs') == []
        summary['protocolCancelledJob'] = job
        races = []
        for _ in range(5):
            heartbeat(worker)
            job = self.job(project, 'png', 1)
            attempt = claim(worker)['assignment']['attemptId']
            self.api(f'/internal/attempts/{attempt}/start', b'', worker=worker, expected=204)
            self.api(f'/internal/attempts/{attempt}/output', original, method='PUT', worker=worker, expected=201, content_type='application/octet-stream')
            with ThreadPoolExecutor(max_workers=2) as executor:
                completed = executor.submit(self.api, f'/internal/attempts/{attempt}/complete', {'fileFormat': 'PNG'}, expected=(200, 409), worker=worker)
                cancelled = executor.submit(self.api, f'/jobs/{job}/cancel', b'', expected=(202, 409))
                completed.result()
                cancelled.result()
            state = self.api(f'/jobs/{job}')['status']
            if state == 'CANCELLING':
                self.api(f'/internal/attempts/{attempt}/cancelled', b'', worker=worker, expected=204)
            state = self.api(f'/jobs/{job}')['status']
            outputs = self.api(f'/jobs/{job}/outputs')
            assert (state == 'COMPLETED' and len(outputs) == 1) or (state == 'CANCELLED' and not outputs)
            races.append({'jobId': job, 'status': state, 'outputs': len(outputs)})
        self.save('completion-cancel-races.json', races)
        self.save('mvp-summary.json', summary)
        self.compose('start', 'worker-1', 'worker-2')
        print('HTTP 프로토콜 실험: 동시 claim·슬롯·중복 제출·다른 Worker·취소 후 제출 거부 통과', flush=True)

    # 공유 프로젝트 보존과 마지막 참조 정리 및 같은 삭제 재전송을 실제 저장 파일과 대조한다.
    def deletion(self):
        summary = json.loads((self.root / 'mvp-summary.json').read_text(encoding='utf-8'))
        job = summary['realWorkerJobs']['exr']
        attempts = [a['id'] for t in self.tasks(job) for a in self.attempts(job, t['id'])]
        self.api(f'/jobs/{job}', method='DELETE', expected=204)
        self.api(f'/jobs/{job}', method='DELETE', expected=204)
        self.api(f'/jobs/{job}', expected=404)
        self.api(f'/projects/{summary["projectId"]}')
        for attempt in attempts:
            assert not (self.root / f'outputs/attempt-results/{attempt}').exists()
            assert not (self.root / f'outputs/attempt-logs/{attempt}.log').exists()
        project = self.upload()
        unused = self.upload()
        job = self.job(project, 'multilayer', 1)
        self.wait(f'/jobs/{job}', lambda j: j['status'] == 'COMPLETED')
        self.outputs(job, 1)
        attempt = self.attempts(job, self.tasks(job)[0]['id'])[0]['id']
        self.api(f'/jobs/{job}', method='DELETE', expected=204)
        self.api(f'/projects/{project}', expected=404)
        self.api(f'/projects/{unused}')
        assert not (self.root / f'outputs/attempt-results/{attempt}').exists()
        summary['deletedSharedJob'] = summary['realWorkerJobs'].pop('exr')
        summary['deletedSharedJobHashes'] = summary['sha256'].pop(str(summary['deletedSharedJob']))
        summary['deletedLastReference'] = {'jobId': job, 'projectId': project}
        summary['unusedProject'] = unused
        self.save('mvp-summary.json', summary)
        print('실제 삭제: 원본·캐시·로그 정리, 공유·미사용 프로젝트 보존, 마지막 참조 삭제 통과', flush=True)

    # 실제 Worker를 강제 종료해 만료 권한의 제출 거부를 확인하는 MVP 기준선 실험이다.
    # 자동 복구 미구현을 전제로 하므로 후속 복구 구현의 합격 테스트로 사용하지 않는다.
    def expiry(self):
        from datetime import datetime, timezone
        summary = json.loads((self.root / 'mvp-summary.json').read_text(encoding='utf-8'))
        job = self.job(summary['projectId'], 'slow', 1)
        workers = self.wait('/workers', lambda values: any(any(t['jobId'] == job for t in w['activeTasks']) for w in values))
        owner = next(w for w in workers if any(t['jobId'] == job for t in w['activeTasks']))
        active = next(t for t in owner['activeTasks'] if t['jobId'] == job)
        service = owner['name']
        deadline = time.monotonic() + 30
        while not self.compose('exec', '-T', service, 'sh', '-c', 'pgrep -x blender || true').strip():
            assert time.monotonic() < deadline
            time.sleep(0.2)
        self.compose('kill', '-s', 'SIGKILL', service)
        latest = self.api(f'/workers/{owner["id"]}')
        lease = next(t['leaseExpiresAt'] for t in latest['activeTasks'] if t['jobId'] == job)
        while datetime.now(timezone.utc) <= datetime.fromisoformat(lease.replace('Z', '+00:00')):
            time.sleep(0.5)
        original = (self.root / f'{summary["realWorkerJobs"]["png"]}-1.png').read_bytes()
        attempt, worker = active['attemptId'], owner['id']
        self.api(f'/internal/attempts/{attempt}/output', original, method='PUT', worker=worker, expected=409, content_type='application/octet-stream')
        self.api(f'/internal/attempts/{attempt}/complete', {'fileFormat': 'PNG'}, worker=worker, expected=409)
        heartbeat = self.api(f'/internal/workers/{worker}/heartbeat', {'availableSlots': 0, 'activeAttemptIds': [attempt]})
        assert attempt in heartbeat['rejectedAttemptIds']
        assert self.api(f'/jobs/{job}')['status'] == 'RUNNING'
        assert self.api(f'/jobs/{job}/outputs') == []
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        assert self.api(f'/jobs/{job}')['status'] == 'CANCELLING'
        summary['stoppedWorkerBaseline'] = {'jobId': job, 'workerId': worker, 'attemptId': attempt, 'leaseExpiresAt': lease, 'status': 'CANCELLING'}
        self.save('mvp-summary.json', summary)
        print('실제 Worker SIGKILL: Lease 만료·오래된 결과/갱신 거부·자동 복구 없음 통과', flush=True)

    # 재생성 후 이미 확정된 결과 해시와 MVP 미완료 상태가 유지되는지 기존 요약으로 비교한다.
    def preserved(self):
        summary = json.loads((self.root / 'mvp-summary.json').read_text(encoding='utf-8'))
        self.api(f'/projects/{summary["projectId"]}')
        for job, hashes in summary['sha256'].items():
            assert self.api(f'/jobs/{job}')['status'] == 'COMPLETED'
            assert self.outputs(job, 2) == hashes
        baseline = summary['stoppedWorkerBaseline']
        assert self.api(f'/jobs/{baseline["jobId"]}')['status'] == 'CANCELLING'
        assert self.api(f'/jobs/{baseline["jobId"]}/outputs') == []
        print('DB·서버 재생성 후 프로젝트·확정 원본·미완료 상태 보존 통과', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path('data/issue17'))
    parser.add_argument('--base-url', default='http://127.0.0.1:15187')
    parser.add_argument('--phase', choices=['render', 'cancel', 'lifecycle', 'protocol', 'deletion', 'expiry', 'preserved'], default='render')
    args = parser.parse_args()
    verification = Verification(args.root.resolve(), args.base_url)
    {'render': verification.run, 'cancel': verification.cancel, 'lifecycle': verification.lifecycle,
     'protocol': verification.protocol, 'deletion': verification.deletion, 'expiry': verification.expiry,
     'preserved': verification.preserved}[args.phase]()


if __name__ == '__main__':
    main()
