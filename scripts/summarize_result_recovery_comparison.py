"""실제 비교 원자료에서 제출량과 원본·최종 파일 연결을 검증하고 요약한다."""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re


def load(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_output_hashes(actual, original, submitted, output):
    if actual != original or actual not in submitted:
        raise ValueError('원본과 제출 본문 및 최종 파일의 해시 연결에 실패했습니다.')
    if output.get('adopted_at') is not None and output.get('sha256') is None:
        raise ValueError('채택 결과에 DB 해시가 없습니다.')
    if output.get('sha256') is not None and output['sha256'] != actual:
        raise ValueError('DB 결과 해시와 최종 파일이 다릅니다.')


def summarize(root):
    outcome = load(root / 'outcome.json')
    if not outcome.get('completed'):
        raise ValueError('완료되지 않은 실제 비교는 성공 결과로 요약할 수 없습니다.')
    result = {'plan': load(root / 'plan.json'), 'products': {}, 'rawFiles': {}}
    for product in ('before', 'after'):
        directory = root / product
        runtime = load(directory / 'runtime-summary.json')
        events = load(directory / 'runtime-events.json')
        requests = load(directory / 'gateway-events.json')
        metadata = load(root / f'metadata-{product}.json')
        input_hash = result['plan']['inputSha256']
        archives = list((directory / 'projects').rglob('archive.zip'))
        if len(archives) != 1 or sha256(archives[0]) != input_hash:
            raise ValueError('서버에 보관한 프로젝트 ZIP이 고정 입력과 다릅니다.')
        for row in metadata:
            if row['job_status'] != 'COMPLETED':
                raise ValueError('완료되지 않은 Job이 포함되어 있습니다.')
            if product == 'after':
                values = ['cycles-cpu-v1', row['project_id'], row['blend_file_path'], row['scene_name'],
                          row['task_id'], row['frame_number'], row['execution_round']]
                expected = hashlib.sha256(json.dumps(values, ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()
                if row['input_fingerprint'] != expected:
                    raise ValueError('DB 입력 지문이 Job 및 Task 입력과 다릅니다.')
        originals = {}
        for event in events:
            if event['event'] == 'original_captured':
                source = Path(event['path'].replace('\\', '/'))
                match = re.match(r'(?:attempt-)?(\d+)-', source.parents[1].name)
                original = directory / 'originals' / source.parts[0] / source.parents[1].name / source.name
                if sha256(original) != event['sha256']:
                    raise ValueError('보관 원본 해시가 수집 기록과 다릅니다.')
                originals[int(match[1])] = {'path': original.relative_to(root).as_posix(), 'sha256': event['sha256']}
        jobs = []
        for job in runtime['jobs']:
            attempts = job['attempts']
            attempt_ids = {attempt['id'] for attempt in attempts}
            if not attempt_ids <= originals.keys():
                raise ValueError('실행한 Attempt 중 렌더 원본을 보관하지 못한 항목이 있습니다.')
            submissions = [request for request in requests
                           if (match := re.search(r'/attempts/(\d+)/', request['path']))
                           and int(match[1]) in attempt_ids]
            puts = [request for request in submissions if request['method'] == 'PUT' and request['path'].endswith('/output')]
            for request in puts:
                attempt_id = int(re.search(r'/attempts/(\d+)/', request['path'])[1])
                if request['requestSha256'] != originals[attempt_id]['sha256']:
                    raise ValueError('제출 요청 본문이 해당 Attempt의 보관 원본과 다릅니다.')
            seen_put_attempts = set()
            repeated_put_bytes = 0
            for request in puts:
                attempt_id = int(re.search(r'/attempts/(\d+)/', request['path'])[1])
                if attempt_id in seen_put_attempts:
                    repeated_put_bytes += request['requestBytes']
                seen_put_attempts.add(attempt_id)
            outputs = []
            for output in job['outputs']:
                final = directory / 'outputs' / output['storage_path']
                actual_hash = sha256(final)
                original = originals[output['attempt_id']]
                put_hashes = {request['requestSha256'] for request in puts
                              if f"/attempts/{output['attempt_id']}/" in request['path']}
                verify_output_hashes(actual_hash, original['sha256'], put_hashes, output)
                input_row = next(row for row in metadata if row['attempt_id'] == output['attempt_id'])
                outputs.append({'taskId': output['task_id'], 'attemptId': output['attempt_id'],
                                'original': original, 'finalSha256': actual_hash, 'putSha256': actual_hash,
                                'dbSha256': output.get('sha256'), 'adoptedAt': output.get('adopted_at'),
                                'sourceAttemptStatus': input_row['attempt_status'],
                                'inputSha256': input_hash, 'inputFingerprint': input_row.get('input_fingerprint'),
                                'frame': input_row['frame_number']})
            job_events = [event for event in events if event.get('job') == job['jobId']]
            started = next(event['at'] for event in job_events if event['event'] == 'job_created')
            completed = next(event['at'] for event in job_events if event['event'] == 'job_completed')
            timeline = [event for event in events if started <= event['at'] <= completed
                        and event['event'] in ('render_entry_confirmed', 'process_killed', 'outage_started',
                                               'server_restart_requested', 'process_started', 'server_ready')]
            jobs.append({'scenario': job['scenario'], 'jobId': job['jobId'], 'elapsedSeconds': job['elapsedSeconds'],
                         'attempts': len(attempts), 'firstAttempts': len({attempt['task_id'] for attempt in attempts}),
                         'rerenderAttempts': len(attempts) - len({attempt['task_id'] for attempt in attempts}),
                         'attemptStates': dict(Counter(attempt['status'] for attempt in attempts)),
                         'adoptedOutputs': sum(output.get('adopted_at') is not None for output in job['outputs']),
                         'outputPutRequests': len(puts), 'outputPutBodyBytes': sum(request['requestBytes'] for request in puts),
                         'submissionHttpRequests': len(submissions),
                         'submissionRequestBodyBytes': sum(request['requestBytes'] for request in submissions),
                         'sameAttemptRepeatedPutBytes': repeated_put_bytes,
                         'submissionOutcomes': dict(Counter(str(request.get('status', request.get('transportError', '미완료')))
                                                           for request in submissions)),
                         'outputPutOutcomes': dict(Counter(str(request.get('status', request.get('transportError', '미완료')))
                                                          for request in puts)),
                         'submissionRoutes': dict(Counter(request['method'] + ' ' + re.sub(r'/attempts/\d+/', '/attempts/{id}/', request['path'])
                                                          for request in submissions)),
                         'outputs': outputs, 'timeline': timeline, 'attemptTimeline': attempts,
                         'workerFileCountAtCompletion': len(job['workerFiles']),
                         'workerResultPngCountAtCompletion': sum(path.endswith('result.png') for path in job['workerFiles']),
                         'workerJournalCountAtCompletion': sum(path.endswith('submission.json') for path in job['workerFiles'])})
        result['products'][product] = {'jobs': jobs, 'minimumCFreeGiB': runtime['minimumCFreeGiB'],
                                       'capturedOriginals': len(originals)}
        for name in ('runtime-summary.json', 'runtime-events.json', 'gateway-events.json'):
            relative = f'{product}/{name}'
            result['rawFiles'][relative] = sha256(root / relative)
    if sum(len(product['jobs']) for product in result['products'].values()) != 8:
        raise ValueError('예열을 포함한 실제 Job 수가 계획과 다릅니다.')
    result['analyzerSha256'] = sha256(Path(__file__))
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    args.output.write_text(json.dumps(summarize(args.root), ensure_ascii=False, indent=2), encoding='utf-8')
