"""기존 PR의 17개 JUnit 계약을 캐시 의존성·단일 TEST JVM으로 한 번 검증한다."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET

# helper import 이전부터 자기 checkout의 bytecode 생성을 차단한다.
sys.dont_write_bytecode = True
from preflight_windows_read_handle import ROOT, filesystem, free_memory, jdk_release, sha256
from test_windows_read_handle import finalize_result, record_failure
from windows_e2e_scope import ExtendedLimits, WindowsScope
from windows_job_diagnostics import snapshot as job_snapshot

BASE = 'e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1'
ARTIFACTS = [
    ('org.junit.platform', 'junit-platform-launcher', '6.0.3'),
    ('org.junit.platform', 'junit-platform-engine', '6.0.3'),
    ('org.junit.platform', 'junit-platform-commons', '6.0.3'),
    ('org.junit.jupiter', 'junit-jupiter-engine', '6.0.3'),
    ('org.junit.jupiter', 'junit-jupiter-api', '6.0.3'),
    ('org.opentest4j', 'opentest4j', '1.3.0'),
    ('org.apiguardian', 'apiguardian-api', '1.1.2'),
]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--parent', type=Path, required=True)
    parser.add_argument('--java-home', type=Path, required=True)
    parser.add_argument('--run-id', required=True)
    args = parser.parse_args()
    run = uuid.UUID(hex=args.run_id).hex
    parent = args.parent.resolve(strict=True)
    home = args.java_home.resolve(strict=True)
    release = jdk_release(home)
    if (os.name != 'nt' or run != args.run_id or parent != args.parent or args.parent.is_symlink()
            or release.get('IMPLEMENTOR') != 'Eclipse Adoptium'
            or release.get('JAVA_RUNTIME_VERSION') != '21.0.11+10-LTS'
            or release.get('OS_ARCH') != 'x86_64' or filesystem(parent) != 'NTFS'
            or free_memory() < 1024**3 or shutil.disk_usage(parent).free < 128*1024**2):
        raise RuntimeError('승인된 Windows/JDK/NTFS/자원 조건이 다릅니다.')
    if any(os.environ.get(key) for key in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS')):
        raise RuntimeError('외부 Java 옵션이 있어 명시적 한도를 보장할 수 없습니다.')
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT, text=True).strip():
        raise RuntimeError('실행 소스가 clean이 아닙니다.')
    subprocess.run(['git', 'diff', '--exit-code', BASE, '--', 'worker/src/main', 'output-validation/src/main',
                    'server/src/main', 'worker/build.gradle.kts', 'build.gradle.kts', 'gradle'],
                   cwd=ROOT, check=True, stdout=subprocess.DEVNULL)
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    sources = [ROOT/('worker/src/main/java/io/rendergrid/worker/'+name+'.java')
               for name in ('SourceCapability', 'SourceSession', 'SourceView')]
    sources += [ROOT/('worker/src/test/java/io/rendergrid/worker/'+name+'.java')
                for name in ('SourceSessionContractTest', 'SourceSessionJUnitTest')]
    sources.append(ROOT/'scripts/c1/SourceSessionJupiterLauncher.java')
    expected = re.findall(r'@Test\s+void\s+(\w+)\(', sources[-2].read_text(encoding='utf-8'))
    if len(expected) != 17 or len(set(expected)) != 17:
        raise AssertionError('고정한 고유 JUnit 메서드 선언이 17개가 아닙니다.')
    jars = []
    cache = Path.home()/'.gradle/caches/modules-2/files-2.1'
    for group, artifact, version in ARTIFACTS:
        matches = list((cache/group/artifact/version).glob('*/'+artifact+'-'+version+'.jar'))
        if len(matches) != 1: raise RuntimeError('기존 캐시 의존성 식별이 유일하지 않습니다.')
        jars.append(matches[0])
    # 전체 복사/다운로드 없이 기존 JAR만 읽는다. 빌드 도구·daemon은 실행하지 않는다.
    root = parent/('d1-jupiter-'+run)
    root.mkdir(exist_ok=False)
    (root/'.owned').write_text(run, encoding='ascii')
    result = {'schemaVersion': 2, 'runId': run, 'sourceCommit': source, 'baseCommit': BASE,
              'status': 'NOT_RUN', 'kind': 'ACTUAL_JUPITER_SINGLE_JVM', 'release': release,
              'osBuild': sys.getwindowsversion().build, 'filesystem': 'NTFS',
              'sourceHashes': {str(p.relative_to(ROOT)).replace('\\', '/'): sha256(p) for p in sources},
              'toolHashes': {p: sha256(ROOT/p) for p in ('scripts/test_source_session_jupiter.py',
                  'scripts/windows_e2e_scope.py', 'scripts/windows_job_diagnostics.py',
                  'scripts/test_windows_read_handle.py', 'scripts/preflight_windows_read_handle.py')},
              'runtimeHashes': {name: sha256(home/'bin'/name) for name in ('java.exe', 'javac.exe')},
              'dependencies': [{'artifact': artifact, 'version': version, 'bytes': p.stat().st_size, 'sha256': sha256(p)}
                               for (_, artifact, version), p in zip(ARTIFACTS, jars)],
              'budget': {'jobBytes': 512*1024**2, 'activeProcesses': 1, 'cpuCores': 1, 'heapBytesEach': 128*1024**2,
                         'hostBytes': 16*1024**2, 'logicalReadBytes': 16*1024**2, 'seconds': 120, 'handshakeSeconds': 5},
              'payloadReadUpperBoundBytes': 65536, 'payloadReadBoundKind': 'SOURCE_DERIVED_NOT_PHYSICAL_IO',
              'gradleRuns': 0, 'compileRuns': 0, 'junitRuns': 0, 'productionChanges': 0,
              'externalServicesStarted': 0, 'networkRequests': 0, 'controllerOutsideJob': True,
              'peakJobCommitBytes': 0, 'peakSampledJobRssBytes': 0, 'peakObservedActiveProcesses': 0,
              'peakObservedJobPidListLength': 0, 'jobDiagnostics': [], 'cleanup': {}}
    (root/'before.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    scope = None
    logs = []
    started = time.monotonic()
    expected_actors = []
    executable_paths = {'JAVA': (home/'bin/java.exe').resolve(), 'JAVAC': (home/'bin/javac.exe').resolve()}

    def capture(phase, usage=None, anomaly=False):
        # 기존 실패 원장을 재사용하지 않는다. 새 실행 root에만 첫 이상과 후속 정리를 분리한다.
        try:
            if time.monotonic()-started >= 120:
                observation = {'phase': phase, 'notQueried': 'TOTAL_TIME_BUDGET_REACHED'}
            else:
                observation = job_snapshot(scope, expected_actors, executable_paths, usage)
                observation['phase'] = phase
        except (KeyboardInterrupt, SystemExit):
            raise
        except Exception as failure:
            observation = {'phase': phase, 'diagnosticFailure': {'failureType': type(failure).__name__,
                           'winerror': getattr(failure, 'winerror', None)}}
        if anomaly and 'firstJobAnomaly' not in result: result['firstJobAnomaly'] = observation
        if len(result['jobDiagnostics']) < 12: result['jobDiagnostics'].append(observation)
        else: result['diagnosticSnapshotsDropped'] = result.get('diagnosticSnapshotsDropped', 0)+1
        try:
            payload = {'runId': run, 'firstJobAnomaly': result.get('firstJobAnomaly'),
                       'snapshots': result['jobDiagnostics']}
            staged = root/'job-observations.tmp'
            staged.write_text(json.dumps(payload, indent=2), encoding='utf-8')
            staged.replace(root/'job-observations.json')
        except BaseException as failure:
            result.setdefault('diagnosticWriteErrors', []).append({'phase': phase, 'failureType': type(failure).__name__})
            raise
        return observation

    def require_observation(observation):
        # 불확실한 진단을 성공으로 간주해 다음 JVM/허가 단계로 진행하지 않는다.
        listing = observation.get('pidList', {})
        limits = observation.get('limitsAfter', {})
        accounting = observation.get('accountingAfter', {})
        if (observation.get('errors') or observation.get('diagnosticFailure') or observation.get('notQueried')
                or not listing.get('complete') or listing.get('duplicatePids') or listing.get('zeroPid') or listing.get('invalidDwordPids')
                or not limits.get('layoutMatches') or not accounting.get('layoutMatches')
                or len(listing.get('rawPids', [])) > 1 or accounting.get('activeProcesses', 2) > 1):
            result.setdefault('firstJobAnomaly', observation)
            raise RuntimeError('Job 진단이 불완전하거나 승인된 프로세스 상한과 다릅니다.')

    def check():
        try: usage = scope.usage()
        except BaseException:
            try: capture('USAGE_QUERY_FAILED_BEFORE_CLEANUP', anomaly=True)
            except BaseException as diagnostic_failure:
                result.setdefault('secondaryDiagnosticErrors', []).append({'failureType': type(diagnostic_failure).__name__})
            raise
        result['peakJobCommitBytes'] = max(result['peakJobCommitBytes'], usage['peakCommitBytes'])
        result['peakSampledJobRssBytes'] = max(result['peakSampledJobRssBytes'], usage['workingSetBytes'])
        result['peakObservedActiveProcesses'] = max(result['peakObservedActiveProcesses'], len(usage['pids']))
        # 기존 key는 호환을 위해 남기지만 Accounting.ActiveProcesses의 측정값이 아니다.
        result['peakObservedJobPidListLength'] = max(result['peakObservedJobPidListLength'], len(usage['pids']))
        owned_bytes = sum(p.stat().st_size for p in root.rglob('*') if p.is_file())
        result['peakObservedHostBytes'] = max(result.get('peakObservedHostBytes', 0), owned_bytes)
        if (len(usage['pids']) > 1 or usage['peakCommitBytes'] > 512*1024**2
                or owned_bytes > 16*1024**2 or time.monotonic()-started > 120):
            primary = RuntimeError('승인된 실행 자원 상한을 넘었습니다.')
            try: capture('RESOURCE_ANOMALY_BEFORE_CLEANUP', usage, anomaly=True)
            except BaseException as diagnostic_failure:
                result.setdefault('secondaryDiagnosticErrors', []).append({'failureType': type(diagnostic_failure).__name__})
            raise primary

    def launch(arguments, actor, permit=False):
        result['currentPhase'] = actor+'_PRE_SPAWN'
        require_observation(capture(actor+'_PRE_SPAWN'))
        if scope.members(): raise RuntimeError('다음 JVM 시작 전 기존 소유 프로세스가 남았습니다.')
        log = (root/(actor+'-private.log')).open('wb')
        logs.append(log)
        def before_resume(process, identity):
            expected_actors.append({'actor': actor, **identity})
            observed = capture(actor+'_SUSPENDED_ASSIGNED_BEFORE_RESUME')
            require_observation(observed)
            process_row = next((row for row in observed.get('processes', []) if row['pid'] == process.pid), {})
            limits = observed.get('limitsAfter', {})
            if (observed.get('errors') or observed.get('diagnosticFailure') or observed.get('notQueried')
                    or not observed.get('pidList', {}).get('complete')
                    or process_row.get('errors') or not process_row.get('inOwnedJobBefore')
                    or not process_row.get('inOwnedJobAfter') or not process_row.get('matchesExpectedCreation')
                    or not process_row.get('matchesExpectedImage') or process_row.get('signaledExit') is not False
                    or limits.get('activeProcessLimit') != 1 or limits.get('jobMemoryLimitBytes') != 512*1024**2
                    or limits.get('affinityMask') != scope.cores[0] or not limits.get('layoutMatches')
                    or limits.get('flags', 0) & 0x2218 != 0x2218
                    or observed.get('accountingAfter', {}).get('activeProcesses', 2) > 1):
                raise RuntimeError('재개 전 진단에서 소유권/상한을 확인하지 못했습니다.')
        process, identity = scope.spawn(arguments, os.environ.copy(), log, 0, before_resume=before_resume)
        result['currentPhase'] = actor+'_POST_RESUME'
        require_observation(capture(actor+'_POST_RESUME'))
        if (scope.members() != [process.pid] or scope.identity(process) != identity
                or Path(identity['image']).resolve() != Path(arguments[0]).resolve()):
            raise RuntimeError('소유 PID/시작시각/실행 파일/Job membership이 다릅니다.')
        result[actor+'Identity'] = {key: value for key, value in identity.items() if key != 'image'}
        result[actor+'MembershipVerified'] = True
        if permit: (root/'permit').write_text(run, encoding='ascii')
        while True:
            polled = process.poll()
            result['lastProcessPoll'] = {'actor': actor, 'pid': process.pid, 'returnCode': polled,
                                         'monotonic': time.monotonic()}
            if polled is not None: break
            check()
            time.sleep(.01)
        result[actor+'ExitCode'] = process.returncode
        result['currentPhase'] = actor+'_POST_EXIT'
        require_observation(capture(actor+'_POST_EXIT'))
        check()
        if process.returncode: raise RuntimeError(actor+' 단계가 실패했습니다. 재실행하지 않습니다.')

    try:
        scope = WindowsScope()
        limits = ExtendedLimits()
        limits.basic.flags = 0x2000 | 0x200 | 0x10 | 0x8
        limits.job_memory = 512*1024**2
        limits.basic.affinity = scope.cores[0]
        limits.basic.active = 1
        scope.check(scope.kernel.SetInformationJobObject(scope.job, 9, ctypes.byref(limits), ctypes.sizeof(limits)))
        actual = ExtendedLimits()
        scope.check(scope.kernel.QueryInformationJobObject(scope.job, 9, ctypes.byref(actual), ctypes.sizeof(actual), None))
        if (actual.job_memory != limits.job_memory or actual.basic.affinity != limits.basic.affinity
                or actual.basic.active != 1 or actual.basic.flags & limits.basic.flags != limits.basic.flags):
            raise RuntimeError('첫 spawn 전 Job 한도 재조회가 다릅니다.')
        result['jobVerifiedBeforeSpawn'] = True
        classes = root/'classes'
        classes.mkdir()
        (root/'tmp').mkdir()
        classpath = os.pathsep.join(map(str, jars))
        result['compileRuns'] = 1
        launch([str(home/'bin/javac.exe'), '-J-Xmx128m', '-J-XX:MaxMetaspaceSize=128m', '-J-XX:ReservedCodeCacheSize=32m',
                '-J-XX:ActiveProcessorCount=1', '-J-XX:-UsePerfData', '-J-Djava.io.tmpdir='+str(root/'tmp'), '-encoding', 'UTF-8',
                '-cp', classpath, '-d', str(classes)]+list(map(str, sources)), 'compile')
        service = classes/'META-INF/services/org.junit.jupiter.api.extension.Extension'
        service.parent.mkdir(parents=True)
        service.write_text('io.rendergrid.worker.SourceSessionJupiterLauncher$StopAfterFailure\n', encoding='ascii')
        result['junitRuns'] = 1
        launch([str(home/'bin/java.exe'), '-Xmx128m', '-XX:MaxMetaspaceSize=128m', '-XX:ReservedCodeCacheSize=32m',
                '-XX:ActiveProcessorCount=1', '-XX:-UsePerfData', '-Djava.io.tmpdir='+str(root/'tmp'),
                '-cp', str(classes)+os.pathsep+classpath, 'io.rendergrid.worker.SourceSessionJupiterLauncher', str(root), run],
               'junit', True)
        suite = ET.parse(root/'jupiter-results.xml').getroot()
        rows = [dict(case.attrib) for case in suite.findall('testcase')]
        if (suite.get('engine') != 'junit-jupiter' or len(rows) != 17 or len({r['uniqueId'] for r in rows}) != 17
                or {r['name'] for r in rows} != set(expected) or any(r['status'] != 'SUCCESSFUL' for r in rows)
                or suite.get('failures') != '0' or suite.get('skipped') != '0'):
            raise AssertionError('실제 Jupiter 실행 XML의 17개 고유 결과가 모두 성공하지 않았습니다.')
        result['junit'] = {'engine': suite.get('engine'), 'provider': suite.get('provider'),
                           'osName': suite.get('osName'), 'osVersion': suite.get('osVersion'),
                           'discovered': len(rows), 'succeeded': 17,
                           'failed': 0, 'skipped': 0, 'cases': rows, 'rawXmlSha256': sha256(root/'jupiter-results.xml')}
        result['status'] = 'PASS_NARROW_ONLY'
    except BaseException as failure:
        result.setdefault('primaryFailure', {'phase': result.get('currentPhase', 'PREFLIGHT_OR_JOB_SETUP'),
                                             'failureType': type(failure).__name__})
        record_failure(result, 'EXECUTION', failure, root/'controller-private.log')
    finally:
        actions = []
        if scope:
            actions.append(('BEFORE_CLEANUP_DIAGNOSTIC', lambda: capture('BEFORE_CLEANUP')))
            actions.append(('RESOURCE_CHECK', check))
            def close():
                scope.close()
                result['cleanup']['jobClosed'] = True
            actions.append(('JOB_CLOSE', close))
        actions.extend(('LOG_CLOSE', log.close) for log in logs)
        def observe():
            result['cleanup']['ownedProcessesExited'] = all(p.poll() is not None for p in scope.processes) if scope else True
            if not result['cleanup']['ownedProcessesExited']: raise RuntimeError('소유 프로세스가 남았습니다.')
            for path in root.glob('*-private.log'):
                result.setdefault('privateLogHashes', {})[path.name] = sha256(path)
            if (root/'jupiter-results.xml').is_file():
                result['rawXmlSha256'] = sha256(root/'jupiter-results.xml')
                result['partialJunitCases'] = [dict(c.attrib) for c in ET.parse(root/'jupiter-results.xml').getroot().findall('testcase')]
        actions.append(('OBSERVATIONS', observe))
        def cleanup():
            if (root/'.owned').read_text(encoding='ascii') != run or root.is_symlink():
                raise RuntimeError('자기 정리 root의 소유 표식이 다릅니다.')
            for name in ('classes', 'tmp'):
                target = root/name
                if target.exists():
                    if target.is_symlink() or target.resolve().parent != root.resolve():
                        raise RuntimeError('자기 산출물 정리 경계가 다릅니다.')
                    shutil.rmtree(target)
            (root/'permit').unlink(missing_ok=True)
            result['cleanup']['classesAndFixturesRemoved'] = True
        actions.append(('OWNED_ARTIFACT_CLEANUP', cleanup))
        result['elapsedSeconds'] = time.monotonic()-started
        exit_code = finalize_result(result, actions, root/'evidence.json')
    return exit_code


if __name__ == '__main__':
    try: code = main()
    except BaseException as failure:
        print(json.dumps({'status': 'FAIL', 'exitCode': 1, 'failureType': type(failure).__name__, 'finalEvidenceWritten': False}))
        code = 1
    raise SystemExit(code)
