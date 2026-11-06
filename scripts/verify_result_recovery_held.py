"""추가 렌더 없이 삭제된 과거 기록의 보류와 슬롯 제한 경계를 검증한다."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import time
if __package__:
    from .verify_result_recovery import Verification
else:
    from verify_result_recovery import Verification


class HeldVerification(Verification):
    def prepare(self, worker, source, uncertain=False):
        target = self.root / worker / 'result-recovery' / source.name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(source, target)
        if uncertain:
            file = target / 'submission.json'
            entry = json.loads(file.read_text(encoding='utf-8'))
            entry.update(phase='RENDERING', processId=None, processStartedAt=None)
            file.write_text(json.dumps(entry), encoding='utf-8')
        return {file.relative_to(target).as_posix(): hashlib.sha256(file.read_bytes()).hexdigest()
                for file in target.rglob('*') if file.is_file() and file.name != 'submission.json'}

    def kept(self, worker, directory_name, expected):
        root = self.root / worker / 'result-recovery' / directory_name
        return all((root / path).is_file() and hashlib.sha256((root / path).read_bytes()).hexdigest() == digest
                   for path, digest in expected.items())

    def worker(self, name, pressure=None):
        environment = {'WORKER_SUBMISSION_MAX_ATTEMPTS': '4', 'WORKER_SUBMISSION_MAX_SECONDS': '10',
                       'WORKER_SUBMISSION_INITIAL_DELAY_MILLIS': '100', 'WORKER_SUBMISSION_MAX_DELAY_MILLIS': '500',
                       'WORKER_CLAIM_INTERVAL_MILLIS': '500', 'WORKER_HEARTBEAT_INTERVAL_SECONDS': '1'}
        if pressure is not None:
            environment['WORKER_RESULT_PRESSURE_BYTES'] = str(pressure)
        self.start_worker(name, environment)

    def log_contains(self, name, text):
        file = self.root / f'{name}-{self.generations[name]}.log'
        raw = file.read_bytes()
        try:
            decoded = raw.decode('utf-8')
        except UnicodeDecodeError:
            # Windows 콘솔 로깅의 원본 CP949도 읽되 보존 파일은 변환하지 않는다.
            decoded = raw.decode('cp949', errors='replace')
        return text in decoded

    def latest_worker(self, name):
        return self.rows(f"SELECT id,available_slots FROM worker WHERE name='issue93-{name}' ORDER BY id DESC LIMIT 1")[0]

    def run_probe(self, source, archive):
        self.summary['probeToolSha256'] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        shutil.copyfile(__file__, self.root / 'held-verification-tool.py')
        source_entry = json.loads((source / 'submission.json').read_text(encoding='utf-8'))
        assert self.sql("SELECT count(*) FROM job WHERE status IN ('PENDING','RUNNING','CANCELLING');") == '0', '기존 미완료 Job이 있는 DB에서는 보류 검증을 시작하지 않습니다.'
        assert source_entry['phase'] in ('STOPPED', 'STOP_CONFIRMED')
        old_attempt = source_entry['task']['attemptId']
        old_task = source_entry['task']['taskId']
        assert self.sql(f'SELECT count(*) FROM task_attempt WHERE id={old_attempt};') == '0'
        assert self.sql(f'SELECT count(*) FROM task WHERE id={old_task};') == '0'
        self.record('held_probe_started', plannedJobs=1, plannedBlenderRenders=0)
        expected = self.prepare('worker-held', source)
        self.start_server()
        self.gateway.hold('/candidate/stopped')
        self.worker('worker-held')
        self.hold_seen('/candidate/stopped')
        self.stop('server')
        self.gateway.release('/candidate/stopped')
        self.wait(lambda: any(event['path'].endswith('/candidate/stopped') and event.get('finishedAt')
                              and (event.get('transportError') or event.get('status', 0) >= 500)
                              for event in self.gateway.events))
        assert self.journal('worker-held')[1]['phase'] in ('STOPPED', 'STOP_CONFIRMED')
        assert self.latest_worker('worker-held')['available_slots'] == 0
        assert not any(event['path'].endswith('/tasks/claim') for event in self.gateway.events)
        assert self.kept('worker-held', source.name, expected)
        self.summary['passed'].append('server-unavailable-is-not-deletion')
        self.stop('worker-held')

        self.start_server()
        self.worker('worker-held')
        self.wait(lambda: self.journal('worker-held', 'HELD_TARGET_REMOVED'))
        self.wait(lambda: self.latest_worker('worker-held')['available_slots'] == 1)
        assert self.kept('worker-held', source.name, expected)
        self.summary['passed'].append('identified-deletion-held-after-worker-restart')
        self.gateway.hold('/start')
        self.upload_project(archive)
        job = self.job('held-record-allows-next-claim')
        self.hold_seen('/start')
        attempts = self.attempts(job)
        assert len(attempts) == 1 and attempts[0]['worker_id'] == self.latest_worker('worker-held')['id']
        assert attempts[0]['status'] == 'ASSIGNED'
        self.stop('worker-held')
        self.gateway.release('/start')
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.api(f'/internal/attempts/{attempts[0]["id"]}/cancelled', b'', expected=204,
                 headers={**self.auth, 'X-Worker-Id': str(attempts[0]['worker_id'])})
        self.pass_scenario('held-record-allows-next-claim', job)

        # 작은 테스트 기준으로 압력을 주며 실제 10GiB 파일을 만들지 않는다.
        mark = len(self.gateway.events)
        self.worker('worker-held', pressure=1)
        self.wait(lambda: self.log_contains('worker-held', '보관 압력 기준'))
        time.sleep(1.1)
        assert self.latest_worker('worker-held')['available_slots'] == 0
        assert not any(event['path'].endswith('/tasks/claim') for event in self.gateway.events[mark:])
        assert self.kept('worker-held', source.name, expected)
        self.summary['passed'].append('held-files-count-toward-pressure')
        self.stop('worker-held')

        expected_uncertain = self.prepare('worker-uncertain', source, uncertain=True)
        mark = len(self.gateway.events)
        self.worker('worker-uncertain')
        self.wait(lambda: self.log_contains('worker-uncertain', '실제 종료를 확인할 수 없습니다.'))
        assert self.latest_worker('worker-uncertain')['available_slots'] == 0
        assert self.journal('worker-uncertain')[1]['phase'] == 'RENDERING'
        assert not any(event['path'].endswith(('/candidate/stopped', '/tasks/claim')) for event in self.gateway.events[mark:])
        assert self.kept('worker-uncertain', source.name, expected_uncertain)
        self.summary['passed'].append('uncertain-termination-still-blocks')
        self.summary['durationSeconds'] = time.monotonic() - self.started
        self.summary['blenderRenderInvocations'] = 0
        self.save('runtime-summary.json', self.summary)
        self.record('held_probe_passed', cases=self.summary['passed'])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', required=True, type=Path)
    parser.add_argument('--source', required=True, type=Path)
    parser.add_argument('--archive', required=True, type=Path)
    args = parser.parse_args()
    verification = HeldVerification(args.root)
    try:
        verification.run_probe(args.source, args.archive)
    except BaseException as failure:
        verification.summary['failure'] = str(failure)
        verification.save('runtime-summary.json', verification.summary)
        raise
    finally:
        verification.close()


if __name__ == '__main__':
    main()
