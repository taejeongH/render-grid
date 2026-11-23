"""실제 HTTP·PostgreSQL·Blender로 비동기 분석과 JVM 종료 이후 복구를 검증한다."""
import argparse
import hashlib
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
    parser.add_argument('--db-container', default='rendergrid-issue-66-postgres')
    parser.add_argument('--db-port', type=int, default=15466)
    parser.add_argument('--port', type=int, default=15467)
    args = parser.parse_args()
    repository = Path(__file__).resolve().parents[1]
    root = args.root.resolve()
    root.mkdir(parents=True, exist_ok=False)
    schema = 'rg66_' + secrets.token_hex(6)
    base = f'http://127.0.0.1:{args.port}'
    jar = repository / 'server/build/libs/server-0.1.0-SNAPSHOT.jar'
    summary = {'schema': schema, 'scope': 'actual-http-postgresql-blender-jvm-crash', 'passed': [],
               'serverJarSha256': hashlib.sha256(jar.read_bytes()).hexdigest()}
    process = None
    logs = []

    def sql(query):
        output = subprocess.run(['docker', 'exec', args.db_container, 'psql', '-U', 'rendergrid', '-d', 'rendergrid', '-XqAt', '-c', query],
                                capture_output=True, text=True, check=True)
        return output.stdout.strip()

    def http(path, body=None, method=None, expected=200, headers=None):
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode()
            headers = {**(headers or {}), 'Content-Type': 'application/json'}
        try:
            with urllib.request.urlopen(urllib.request.Request(base + path, body, headers or {}, method=method), timeout=10) as response:
                status, payload = response.status, response.read()
        except urllib.error.HTTPError as failure:
            status, payload = failure.code, failure.read()
        if expected is not None:
            assert status == expected, (path, status, payload[:200])
        return status, json.loads(payload) if payload[:1] in (b'{', b'[') else None

    def wait(check, timeout=100):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            value = check()
            if value:
                return value
            time.sleep(.2)
        raise TimeoutError('분석 검증 조건이 제한 시간 안에 충족되지 않았습니다.')

    def stop(crash=False):
        nonlocal process
        if process is not None and process.poll() is None:
            process.kill() if crash else process.terminate()
            process.wait(timeout=30)
        process = None

    def start(script=None):
        nonlocal process
        env = {**os.environ, 'DB_URL': f'jdbc:postgresql://localhost:{args.db_port}/rendergrid',
               'DB_USERNAME': 'rendergrid', 'DB_PASSWORD': 'rendergrid_issue66_test',
               'SPRING_DATASOURCE_HIKARI_SCHEMA': schema, 'SPRING_FLYWAY_DEFAULT_SCHEMA': schema,
               'SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA': schema,
               'INTERNAL_API_TOKEN': secrets.token_urlsafe(32), 'SERVER_PORT': str(args.port),
               'SERVER_BIND_ADDRESS': '127.0.0.1', 'BLENDER_EXECUTABLE': args.blender,
               'PROJECTS_DIRECTORY': str(root / 'projects'), 'OUTPUTS_DIRECTORY': str(root / 'outputs'),
               'ANALYSIS_DIRECTORY': str(root / 'analysis'), 'METADATA_ANALYSIS_TIMEOUT': '60s',
               'RENDERGRID_SCHEDULER_ASSIGNMENT_MODE': 'PULL', 'RENDERGRID_METADATA_QUEUE_ENABLED': 'true',
               'RENDERGRID_PROJECTS_DELETION_ENABLED': 'true'}
        env['METADATA_ANALYSIS_SCRIPT_LOCATION'] = script or 'classpath:/metadata/analyze.py'
        handle = (root / f'server-{len(logs)}.log').open('wb')
        logs.append(handle)
        process = subprocess.Popen([args.java, '-Xmx512m', '-jar', str(jar)], env=env, stdout=handle, stderr=subprocess.STDOUT)

        def ready():
            if process.poll() is not None:
                raise RuntimeError('검증 서버가 기동 중 종료됐습니다. 서버 로그를 확인해 주세요.')
            try:
                return http('/actuator/health', expected=None)[1].get('status') == 'UP'
            except OSError:
                return False
        wait(ready)

    def analysis(project, file, method=None, refresh=False):
        return http(f'/api/v1/projects/{project}/analyses?' + urllib.parse.urlencode({'blendFile': file, 'refresh': str(refresh).lower()}),
                    method=method, expected=202 if method == 'POST' else 200)[1]

    def completed(project, file):
        state = analysis(project, file)
        if state['status'] == 'FAILED':
            raise AssertionError(state)
        return state if state['status'] == 'READY' else None

    try:
        sql(f'CREATE SCHEMA {schema}')
        fixture = root / 'fixture'
        with (root / 'fixture.log').open('wb') as log:
            subprocess.run([args.blender, '--background', '--factory-startup', '--disable-autoexec', '--python-exit-code', '1',
                            '--python', str(repository / 'server/src/test/resources/metadata/create_fixture.py'), '--', str(fixture)],
                           stdout=log, stderr=subprocess.STDOUT, timeout=60, check=True)
        script = (repository / 'server/src/main/resources/metadata/analyze.py').read_text(encoding='utf-8')
        delayed = root / 'delayed.py'
        delayed.write_text('import time\ntime.sleep(20)\n' + script, encoding='utf-8')
        start()
        archive = root / 'fixture.zip'
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as output:
            for file in (fixture / 'files').rglob('*'):
                if file.is_file():
                    output.write(file, file.relative_to(fixture / 'files').as_posix())
        boundary = 'metadata-66-upload'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.zip"\r\n'
                'Content-Type: application/zip\r\n\r\n').encode() + archive.read_bytes() + f'\r\n--{boundary}--\r\n'.encode()
        project = http('/api/v1/projects', body, expected=201, headers={'Content-Type': 'multipart/form-data; boundary=' + boundary})[1]['id']
        submitted = analysis(project, 'other.blend', 'POST')
        assert submitted['status'] == 'PENDING'
        ready = wait(lambda: completed(project, 'other.blend'))
        assert len(ready['result']['scenes']) == 2
        assert ready['result']['blenderVersion']
        assert sql(f'SELECT count(*) FROM {schema}.metadata_analysis') == '1'
        for _ in range(2):
            http('/api/v1/jobs', {'projectId': project, 'blendFile': 'other.blend', 'sceneName': '다른 파일 Scene', 'startFrame': 1, 'endFrame': 1}, expected=201)
        assert analysis(project, 'other.blend', 'POST')['attempts'] == 1
        summary['passed'].append('selected_file_durable_result_and_jobs_without_reanalysis')
        stop()
        start((root / 'missing.py').as_uri())
        assert analysis(project, 'other.blend')['resultVersion'] == ready['resultVersion']
        analysis(project, 'other.blend', 'POST', True)
        failed = wait(lambda: (state if (state := analysis(project, 'other.blend'))['status'] == 'FAILED' else None))
        assert failed['attempts'] == 1 and failed['result'] == ready['result']
        summary['passed'].append('restart_persists_results_and_failed_refresh_preserves_success')
        stop()
        start(delayed.as_uri())
        analysis(project, '장면 폴더/main.blend', 'POST')
        wait(lambda: sql(f"SELECT count(*) FROM {schema}.project_analysis_use WHERE phase = 'RUNNING'") == '1')
        stop(crash=True)
        start()
        recovered = wait(lambda: completed(project, '장면 폴더/main.blend'))
        assert recovered['attempts'] == 2 and len(recovered['result']['scenes']) == 3
        summary['passed'].append('jvm_kill_orphan_blender_termination_and_retry')
        stop()
        start(delayed.as_uri())
        analysis(project, '장면 폴더/main.blend', 'POST', True)
        wait(lambda: sql(f"SELECT count(*) FROM {schema}.project_analysis_use WHERE phase = 'RUNNING'") == '1')
        http(f'/api/v1/projects/{project}', method='DELETE', expected=202)
        wait(lambda: http(f'/api/v1/projects/{project}', expected=None)[0] == 404)
        assert sql(f'SELECT count(*) FROM {schema}.metadata_analysis') == '0'
        assert sql(f'SELECT count(*) FROM {schema}.project_analysis_use') == '0'
        summary['passed'].append('delete_during_actual_blender_analysis')
    finally:
        stop()
        for log in logs:
            log.close()
        (root / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
