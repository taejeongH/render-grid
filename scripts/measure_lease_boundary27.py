"""같은 프레임에서 Worker 강제 종료와 Lease 경계 통신 복구를 비교한다."""

import argparse
import json
from pathlib import Path
import shutil
import threading
import time
import traceback

import measure_local as common
from measure_lease27 import LeasePilot, IMAGE_SHA, PRODUCT_SHA, SESSION_SECONDS
from measure_small_preflight import verify_archive


SCHEDULE = ((60, ('kill', 'boundary')), (45, ('boundary', 'kill')),
            (45, ('kill', 'boundary')), (60, ('boundary', 'kill')))
RESOLUTION = 512
RESTORE_AFTER_RENEWAL = 47
SERVICES = {'measurement-worker-1': 'worker-1', 'measurement-worker-2': 'worker-2'}


def renewal_at(rows, target, lease_seconds):
    for row in reversed(rows):
        for lease in (row.get('renewed_leases') or []):
            # API의 나노초 시각과 PostgreSQL의 마이크로초 반올림 차이를 허용한다.
            if (lease['attemptId'] == target['id']
                    and abs(common.timestamp(lease['leaseExpiresAt']) - common.timestamp(target['lease_expires_at'])) < 0.001):
                return common.timestamp(lease['leaseExpiresAt']) - lease_seconds
    return None


def boundary_heartbeat(rows, worker_id, attempt_id, restored_at, renewed_at):
    for row in rows:
        if (row.get('worker_id') != worker_id or not row['path'].endswith('/heartbeat')
                or row['event'] != 'response' or row['status'] != 200
                or common.timestamp(row['started_at']) < restored_at):
            continue
        begin, end = (common.timestamp(row[key]) - renewed_at for key in ('started_at', 'at'))
        return {'from_renewal_seconds': [begin, end], 'reported_attempt': attempt_id in (row.get('active_attempt_ids') or []),
                'renewed': any(lease['attemptId'] == attempt_id for lease in (row.get('renewed_leases') or [])),
                'rejected': attempt_id in (row.get('rejected_attempt_ids') or []),
                'inside_window': 45 < begin <= end < 60}
    return None


class BoundaryPilot(LeasePilot):
    def worker_evidence(self, service, attempt_id):
        path = f'/data/work/result-recovery/{attempt_id}-*'
        probe = (
            f'for d in {path}; do if [ -f "$d/blender.log" ]; then '
            'grep -q "RenderGrid: CYCLES CPU" "$d/blender.log" && printf "render_entry\n"; '
            'for f in "$d/output/result.png" "$d/output/result.exr"; do '
            'if [ -f "$f" ]; then printf "output_present\n"; fi; done; fi; done; '
            'for p in /proc/[0-9]*/comm; do '
            'if read -r process < "$p" 2>/dev/null && [ "$process" = blender ]; then '
            'printf "blender_alive\n"; break; fi; done; true'
        )
        observed = self.invoke('docker', 'exec', self.container(service), 'sh', '-c', probe).splitlines()
        return {key: key in observed for key in ('render_entry', 'output_present', 'blender_alive')}

    def run_trial(self, index, condition, lease_seconds, images):
        self.check_budget()
        self.require_no_overlap()
        self.verify_images(images)
        self.wait(self.ready_workers)
        directory = self.root / 'runs' / f'{index:02d}-{condition}'
        directory.mkdir(parents=True)
        self.job_deadline = min(self.deadline, time.monotonic() + self.profile['limits']['job_seconds'])
        self.cpu_after = None
        rows, samples = [], []
        target = service = fault = restored = stopped = successor_render = None
        stop = threading.Event()
        collector = threading.Thread(target=self.collect, args=(directory, stop), daemon=True)
        result = {'condition': condition, 'lease_seconds': lease_seconds, 'outcome': 'incomplete'}
        try:
            self.gate_events(directory)
            collector.start()
            self.current_job = self.request(self.base, '/api/v1/jobs', {'projectId': self.project_id, 'blendFile': 'measurement.blend',
                'sceneName': '선택 Scene', 'startFrame': 1, 'endFrame': 1}, expected=201)['jobId']
            self.current_job_terminal = False
            result['job_id'] = self.current_job
            while True:
                self.check_budget()
                before = common.now()
                snapshot = self.snapshot()
                sample = {'before': before, 'after': common.now(), 'database': snapshot}
                samples.append(sample)
                self.append(directory / 'database-samples.jsonl', sample)
                rows.extend(self.gate_events(directory)['events'])
                if not fault:
                    target = next((row for row in snapshot['task_attempt'] if row['status'] == 'RUNNING'), None)
                    if target:
                        worker = next(row for row in snapshot['worker'] if row['id'] == target['worker_id'])
                        service = SERVICES[worker['name']]
                        anchor = renewal_at(rows, target, lease_seconds)
                        if anchor is not None and 0 <= time.time() - anchor <= 4:
                            evidence = self.worker_evidence(service, target['id'])
                            if evidence['render_entry'] and evidence['blender_alive'] and not evidence['output_present']:
                                start = common.now()
                                if condition == 'kill':
                                    self.kill(service, [])
                                    stopped = service
                                else:
                                    response = self.request(self.gate, data={'blocked_workers': [worker['id']]})
                                    common.require(response['blocked_workers'] == [worker['id']], '대상 Worker 차단을 확인하지 못했습니다.')
                                fault = {'started_at': start, 'confirmed_at': common.now(), 'renewed_at': anchor,
                                         'worker_id': worker['id'], 'attempt_id': target['id'], 'worker': service, 'evidence': evidence}
                                if stopped:
                                    name = self.invoke(*self.compose, 'ps', '-a', '-q', service)
                                    common.require(self.invoke('docker', 'inspect', '--format', '{{.State.Running}}', name) == 'false',
                                                   '종료 대상 Worker가 아직 실행 중입니다.')
                                result['fault'] = fault
                                common.write(directory / 'fault.json', fault)
                if fault and condition == 'boundary' and restored is None and time.time() - fault['renewed_at'] >= RESTORE_AFTER_RENEWAL:
                    evidence = self.worker_evidence(service, target['id'])
                    released_at = common.now()
                    response = self.request(self.gate, data={'blocked_workers': []})
                    common.require(not response['blocked_workers'], '대상 Worker의 통신을 복구하지 못했습니다.')
                    restored = {'requested_at': released_at, 'confirmed_at': common.now(), 'evidence': evidence}
                    result['restored'] = restored
                    common.write(directory / 'restored.json', restored)
                if fault and successor_render is None:
                    successor = next((row for row in snapshot['task_attempt']
                                      if row['id'] != fault['attempt_id'] and row['status'] == 'RUNNING'), None)
                    if successor:
                        worker = next(row for row in snapshot['worker'] if row['id'] == successor['worker_id'])
                        evidence = self.worker_evidence(SERVICES[worker['name']], successor['id'])
                        if evidence['render_entry'] and evidence['blender_alive']:
                            successor_render = {'attempt_id': successor['id'], 'observed_at': common.now()}
                job = snapshot['job'][0]
                if job['status'] in common.TERMINAL and (condition == 'kill' or not fault or restored):
                    self.current_job_terminal = True
                    break
                time.sleep(min(0.5, self.remaining()))
            common.write(directory / 'database.json', snapshot)
            common.require(job['status'] == 'COMPLETED' and fault is not None, 'Job 완료 또는 장애 주입이 성립하지 않았습니다.')
            output = self.verify_outputs(snapshot, directory)[0]
            attempts = snapshot['task_attempt']
            original = next(row for row in attempts if row['id'] == fault['attempt_id'])
            successor = next((row for row in attempts if row['attempt_number'] > original['attempt_number']), None)
            recovery = next((row for row in common.recovery_intervals(snapshot, samples) if row['attempt_id'] == original['id']), None)
            heartbeat = (boundary_heartbeat(rows, fault['worker_id'], original['id'],
                                            common.timestamp(restored['requested_at']), fault['renewed_at'])
                         if restored else None)
            valid = (condition == 'kill' or bool(heartbeat and heartbeat['inside_window'] and heartbeat['reported_attempt']
                     and restored['evidence']['blender_alive'] and not restored['evidence']['output_present']))
            result.update(outcome='completed', valid=valid, heartbeat=heartbeat, original_attempt=original,
                          successor=successor, successor_render=successor_render, recovery=recovery, output=output,
                          fault_to_start_report_seconds=(common.timestamp(successor['started_at']) - common.timestamp(fault['confirmed_at'])
                                                         if successor and successor['started_at'] else None),
                          fault_to_render_observed_seconds=(common.timestamp(successor_render['observed_at']) - common.timestamp(fault['confirmed_at'])
                                                            if successor_render else None),
                          job_seconds=common.timestamp(job['finished_at']) - common.timestamp(job['created_at']))
            self.current_job = None
        finally:
            stop.set()
            if collector.ident:
                collector.join(timeout=35)
            self.job_deadline = self.deadline
            common.write(directory / 'result.json', result)
            self.safe_cleanup(lambda: self.request(self.gate, data={'blocked_workers': []}), 'unblock')
            if stopped and result['outcome'] == 'completed':
                self.invoke(*self.compose, 'start', stopped, maximum=60)
            common.require(not collector.is_alive() and not (directory / 'collector-error.txt').exists(),
                           '자원 기록 종료를 확인하지 못했습니다.')
        return result


def run(args):
    deadline = time.monotonic() + SESSION_SECONDS
    root = args.root.resolve()
    fixture = args.input.resolve()
    profile = common.read(common.PROFILE)
    profile['pause_projects'] = []
    profile['input'].update(frames=1, resolution=RESOLUTION)
    storage = common.discover_storage(args.docker_storage_path)
    common.require(common.capacity_report(root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker 및 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    prior = common.read(args.prior_plan)
    common.require(prior['main_sha'] == PRODUCT_SHA and prior['image_source_sha'] == IMAGE_SHA,
                   '사전 측정의 이미지 출처가 일치하지 않습니다.')
    images = prior['images']
    for row in images.values():
        common.require(common.command('docker', 'image', 'inspect', '--format', '{{.Id}}', row['tag']) == row['id'],
                       '사전 측정에 사용한 이미지와 ID가 다릅니다.')
    common.require(common.digest(fixture / 'input.zip') == args.input_sha256, '고정한 단일 프레임 ZIP의 해시가 다릅니다.')
    root.mkdir(parents=True, exist_ok=False)
    common.write(root / 'plan.json', {'registration': args.registration_url, 'profile': profile, 'images': images,
                 'image_source_sha': IMAGE_SHA, 'main_sha': PRODUCT_SHA, 'input_sha256': args.input_sha256,
                 'restore_after_renewal_seconds': RESTORE_AFTER_RENEWAL, 'schedule': SCHEDULE,
                 'tool_commit': common.command('git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD'), 'started_at': common.now()})
    for index, (lease, conditions) in enumerate(SCHEDULE, 1):
        directory = root / f'{index:02d}-lease-{lease}'
        directory.mkdir()
        pilot = BoundaryPilot(directory, storage, profile, deadline, images, lease)
        finished = False
        try:
            pilot.require_no_overlap()
            shutil.copyfile(fixture / 'input.zip', directory / 'input.zip')
            shutil.copytree(fixture / 'fixture', directory / 'fixture')
            pilot.setup()
            pilot.register_fixture(directory)
            for number, condition in enumerate(conditions, 1):
                print(f'{directory.name} {condition}: 시작', flush=True)
                result = pilot.run_trial(number, condition, lease, images)
                common.require(not pilot.cleanup_errors, 'Job 뒤 통신 복구를 확인하지 못했습니다.')
                print(f'{directory.name} {condition}: 완료, 조건 성립={result["valid"]}', flush=True)
            finished = True
        except BaseException:
            (directory / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
            raise
        finally:
            pilot.cleanup()
            common.write(directory / 'session-end.json', {'completed': finished and not pilot.cleanup_errors,
                         'minimum_free_bytes': pilot.capacity_minimum, 'finished_at': common.now()})
            common.archive(directory)
            verify_archive(directory)
            if finished and not pilot.cleanup_errors:
                common.command(*pilot.compose, 'down', '--volumes', timeout=120)
        common.require(not pilot.cleanup_errors, '기존 환경의 실행 상태 복원에 실패했습니다.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ('root', 'input', 'prior-plan'):
        parser.add_argument('--' + option, type=Path, required=True)
    parser.add_argument('--input-sha256', required=True)
    parser.add_argument('--docker-storage-path', action='append', required=True)
    parser.add_argument('--registration-url', required=True)
    run(parser.parse_args())
