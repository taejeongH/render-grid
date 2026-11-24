"""실제 Blender 분석 결과로 다중 Scene Job 생성·재요청·전체 거부를 검증한다."""
import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--java', required=True)
    parser.add_argument('--blender', required=True)
    parser.add_argument('--db-container', default='rendergrid-issue-67-postgres')
    parser.add_argument('--db-port', type=int, default=15468)
    parser.add_argument('--port', type=int, default=15967)
    args = parser.parse_args()
    repository = Path(__file__).resolve().parents[1]
    root = args.root.resolve(); root.mkdir(parents=True, exist_ok=False)
    schema = 'rg67_http_' + secrets.token_hex(6)
    base = f'http://127.0.0.1:{args.port}'
    summary = {'scope': 'actual-http-postgresql-blender-metadata-batch', 'schema': schema, 'passed': []}
    process = None
    server_log = None

    def sql(statement):
        result = subprocess.run(['docker', 'exec', args.db_container, 'psql', '-U', 'rendergrid', '-d', 'rendergrid', '-XqAt', '-c', statement], capture_output=True, text=True, timeout=30, check=True)
        return result.stdout.strip()

    def http(path, body=None, method=None, expected=200, headers=None):
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode(); headers = {**(headers or {}), 'Content-Type': 'application/json'}
        try:
            with urllib.request.urlopen(urllib.request.Request(base + path, body, headers or {}, method=method), timeout=10) as response:
                status, payload = response.status, response.read()
        except urllib.error.HTTPError as failure:
            status, payload = failure.code, failure.read()
        assert status == expected, (path, status, payload[:200])
        return json.loads(payload)

    def wait(check, timeout=90):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            value = check()
            if value: return value
            time.sleep(.2)
        raise TimeoutError('배치 Job 검증 조건의 대기 시간이 초과되었습니다.')

    try:
        sql(f'CREATE SCHEMA {schema}')
        with (root / 'fixture.log').open('wb') as log:
            subprocess.run([args.blender, '--background', '--factory-startup', '--disable-autoexec', '--python-exit-code', '1', '--python', str(repository / 'server/src/test/resources/metadata/create_fixture.py'), '--', str(root / 'fixture')], stdout=log, stderr=subprocess.STDOUT, timeout=60, check=True)
        env = {**os.environ, 'DB_URL': f'jdbc:postgresql://localhost:{args.db_port}/rendergrid', 'DB_USERNAME': 'rendergrid', 'DB_PASSWORD': 'rendergrid_issue67_test',
               'SPRING_DATASOURCE_HIKARI_SCHEMA': schema, 'SPRING_FLYWAY_DEFAULT_SCHEMA': schema, 'SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA': schema,
               'INTERNAL_API_TOKEN': secrets.token_urlsafe(32), 'SERVER_PORT': str(args.port), 'SERVER_BIND_ADDRESS': '127.0.0.1', 'BLENDER_EXECUTABLE': args.blender,
               'PROJECTS_DIRECTORY': str(root / 'projects'), 'OUTPUTS_DIRECTORY': str(root / 'outputs'), 'ANALYSIS_DIRECTORY': str(root / 'analysis'),
               'RENDERGRID_SCHEDULER_ASSIGNMENT_MODE': 'PULL', 'RENDERGRID_METADATA_QUEUE_ENABLED': 'true'}
        server_log = (root / 'server.log').open('wb')
        jar = repository / 'server/build/libs/server-0.1.0-SNAPSHOT.jar'
        process = subprocess.Popen([args.java, '-Xmx512m', '-jar', str(jar)], env=env, stdout=server_log, stderr=subprocess.STDOUT)
        def ready():
            if process.poll() is not None: raise RuntimeError('검증 서버 기동 실패. 서버 로그를 확인해 주세요.')
            try: return http('/actuator/health')['status'] == 'UP'
            except OSError: return False
        wait(ready)
        archive = root / 'fixture.zip'
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as output:
            for file in (root / 'fixture/files').rglob('*'):
                if file.is_file(): output.write(file, file.relative_to(root / 'fixture/files').as_posix())
        boundary = 'batch-job-fixture'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="batch.zip"\r\nContent-Type: application/zip\r\n\r\n').encode() + archive.read_bytes() + f'\r\n--{boundary}--\r\n'.encode()
        project = http('/api/v1/projects', body, expected=201, headers={'Content-Type': 'multipart/form-data; boundary=' + boundary})['id']
        query = urllib.parse.urlencode({'blendFile': '장면 폴더/main.blend'})
        http(f'/api/v1/projects/{project}/analyses?{query}', method='POST', expected=202)
        def analyzed():
            value = http(f'/api/v1/projects/{project}/analyses?{query}')
            if value['status'] == 'FAILED': raise AssertionError(value)
            return value if value['status'] == 'READY' else None
        analysis = wait(analyzed)
        request = {'projectId': project, 'blendFile': '장면 폴더/main.blend', 'scenes': [
            {'sceneName': '제품 Scene', 'startFrame': 1, 'endFrame': 2}, {'sceneName': '미리보기 Scene', 'startFrame': 5, 'endFrame': 7}]}
        first = http('/api/v1/jobs/batch', request, expected=201)
        second = http('/api/v1/jobs/batch', request, expected=201)
        assert [job['sceneName'] for job in first['jobs']] == ['제품 Scene', '미리보기 Scene']
        assert first['totalTasks'] == 5 and second['totalTasks'] == 5
        assert set(job['jobId'] for job in first['jobs']).isdisjoint(job['jobId'] for job in second['jobs'])
        assert sql(f'SELECT count(*) FROM {schema}.job') == '4'
        assert sql(f'SELECT count(*) FROM {schema}.task') == '10'
        assert sql(f'SELECT attempts FROM {schema}.metadata_analysis') == '1'
        invalid = {**request, 'scenes': [request['scenes'][0], {**request['scenes'][1], 'sceneName': 'Missing'}]}
        assert http('/api/v1/jobs/batch', invalid, expected=422)['code'] == 'JOB_SCENE_NOT_FOUND'
        assert sql(f'SELECT count(*) FROM {schema}.job') == '4'
        summary.update({'projectId': project, 'analysisAttempts': analysis['attempts'], 'blenderVersion': analysis['result']['blenderVersion'], 'first': first, 'resubmitted': second})
        summary['passed'] = ['actual_blender_metadata_reused', 'two_scene_independent_ranges', 'resubmission_new_jobs', 'invalid_later_scene_no_partial_rows']
    finally:
        if process is not None and process.poll() is None:
            process.terminate(); process.wait(timeout=30)
        if server_log: server_log.close()
        (root / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
