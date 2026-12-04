"""소유 Windows Job에 제한한 C1 actor를 단 한 번 실행한다. 제품 코드는 호출하거나 변경하지 않는다."""
import argparse
import ctypes
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import traceback
import uuid
from preflight_windows_read_handle import ROOT, filesystem, free_memory, jdk_release, sha256
from windows_e2e_scope import ExtendedLimits, WindowsScope


class StopGate(Exception):
    pass


EXIT_CODES = {'PASS_NARROW_ONLY': 0, 'FAIL': 1, 'NO_GO': 2, 'HOLD': 3,
              'BLOCKED': 4, 'UNSUPPORTED': 5, 'NOT_RUN': 6}


def record_failure(result, phase, failure, private_log):
    result['status'] = 'FAIL'
    result.setdefault('errors', []).append({'phase': phase, 'failureType': type(failure).__name__})
    try:
        with private_log.open('a', encoding='utf-8') as log:
            traceback.print_exception(failure, file=log)
    except BaseException as logging_failure:
        result['errors'].append({'phase': 'PRIVATE_LOG', 'failureType': type(logging_failure).__name__})


def write_final_evidence(result, evidence_path):
    payload = (json.dumps(result, indent=2)+'\n').encode('utf-8')
    staged = evidence_path.with_suffix('.final.tmp')
    staged.write_bytes(payload)
    staged.replace(evidence_path)
    return hashlib.sha256(payload).hexdigest()


def finalize_result(result, cleanup_actions, evidence_path, emit=print):
    """모든 자기 자원 정리 시도와 최종 원장 저장 뒤에만 종료 코드를 반환한다."""
    private_log = evidence_path.parent/'controller-private.log'
    result['executionStatus'] = result.get('status', 'NOT_RUN')
    for phase, action in cleanup_actions:
        try:
            action()
        except BaseException as failure:
            record_failure(result, phase, failure, private_log)
    if result.get('status') not in EXIT_CODES:
        record_failure(result, 'UNKNOWN_STATUS', ValueError('정의하지 않은 종료 상태입니다.'), private_log)
    result['exitCode'] = EXIT_CODES[result['status']]
    raw_sha = None
    try:
        raw_sha = write_final_evidence(result, evidence_path)
    except BaseException as failure:
        record_failure(result, 'FINAL_EVIDENCE', failure, private_log)
        result['exitCode'] = EXIT_CODES['FAIL']
    summary = {key: result[key] for key in ('runId', 'status', 'exitCode')}
    summary.update({'elapsedSeconds': result.get('elapsedSeconds'),
                    'rawSha256': raw_sha, 'finalEvidenceWritten': raw_sha is not None})
    try:
        emit(json.dumps(summary))
    except BaseException as failure:
        record_failure(result, 'SUMMARY_OUTPUT', failure, private_log)
        result['exitCode'] = EXIT_CODES['FAIL']
        try:
            write_final_evidence(result, evidence_path)
        except BaseException as writing_failure:
            record_failure(result, 'FINAL_EVIDENCE', writing_failure, private_log)
    return result['exitCode']


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--parent', type=Path, required=True)
    parser.add_argument('--java-home', type=Path, required=True)
    parser.add_argument('--expected-vendor', required=True)
    parser.add_argument('--expected-runtime-version', required=True)
    parser.add_argument('--run-id', required=True)
    args = parser.parse_args()
    run = uuid.UUID(hex=args.run_id).hex
    parent = args.parent.resolve(strict=True)
    home = args.java_home.resolve(strict=True)
    java = home / 'bin/java.exe'
    javac = home / 'bin/javac.exe'
    if run != args.run_id or os.name != 'nt' or parent != args.parent or args.parent.is_symlink():
        raise ValueError('소유 Windows 실행 경로가 유효하지 않습니다.')
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT, text=True).strip():
        raise ValueError('실행 소스가 clean이 아닙니다.')
    release = jdk_release(home)
    if (release.get('IMPLEMENTOR') != args.expected_vendor or
        release.get('JAVA_RUNTIME_VERSION') != args.expected_runtime_version or
        release.get('JAVA_VERSION') != '21.0.11' or release.get('OS_ARCH') != 'x86_64' or
        filesystem(parent) != 'NTFS' or free_memory() < 1024**3 or shutil.disk_usage(parent).free < 128*1024**2):
        raise RuntimeError('승인된 JDK/NTFS/가용 자원 게이트가 맞지 않습니다.')
    if not java.is_file() or not javac.is_file():
        raise ValueError('명시한 동일 JDK의 java와 javac가 필요합니다.')
    root = parent / ('c1-test-' + run)
    root.mkdir(exist_ok=False)
    (root / '.c1-owned').write_text(run, encoding='ascii')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    tools = ['scripts/test_windows_read_handle.py', 'scripts/c1/ReadHandleActor.java',
             'scripts/preflight_windows_read_handle.py', 'scripts/windows_e2e_scope.py']
    result = {'schemaVersion': 2, 'runId': run, 'sourceCommit': source,
        'toolHashes': {p: sha256(ROOT/p) for p in tools}, 'status': 'NOT_RUN',
        'release': release, 'javaExecutableSha256': sha256(java), 'javacExecutableSha256': sha256(javac),
        'osVersion': os.sys.getwindowsversion().build, 'filesystem': 'NTFS',
        'budget': {'hostBytes': 16*1024**2, 'logicalPayloadReadBytes': 16*1024**2,
            'jobBytes': 512*1024**2, 'cpuCores': 1, 'seconds': 120, 'handshakeSeconds': 5,
            'compilerHeapBytes': 128*1024**2, 'actorHeapBytesEach': 64*1024**2},
        'cases': [], 'actors': [], 'payloadReadBytes': 0, 'suiteRuns': 0, 'buildRuns': 0,
        'peakJobCommitBytes': 0, 'peakSampledJobRssBytes': 0, 'servicesStarted': 0,
        'cleanup': {}, 'productChanges': 0}
    (root/'execution-ledger.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    scope = None
    actors = []
    logs = []
    started = time.monotonic()

    def save():
        (root/'test-evidence.json').write_text(json.dumps(result, indent=2)+'\n', encoding='utf-8')

    def check():
        usage = scope.usage()
        result['peakJobCommitBytes'] = max(result['peakJobCommitBytes'], usage['peakCommitBytes'])
        result['peakSampledJobRssBytes'] = max(result['peakSampledJobRssBytes'], usage['workingSetBytes'])
        if (time.monotonic()-started > 120 or sum(p.stat().st_size for p in root.rglob('*') if p.is_file()) > 16*1024**2
            or result['payloadReadBytes'] > 16*1024**2):
            raise TimeoutError('실험 자원 상한을 넘었습니다.')

    def await_file(path, process):
        deadline = min(started+120, time.monotonic()+5)
        while not path.is_file():
            check()
            if process.poll() is not None or time.monotonic() > deadline:
                raise TimeoutError('TEST actor handshake 또는 생존 게이트가 실패했습니다.')
            time.sleep(.01)
        return json.loads(path.read_text(encoding='utf-8'))

    def spawn_actor(name):
        log = (root/(name+'-private.log')).open('wb'); logs.append(log)
        process, identity = scope.spawn([str(java), '-Xms16m', '-Xmx64m', '-XX:MaxMetaspaceSize=64m',
            '-XX:ReservedCodeCacheSize=32m', '-XX:ActiveProcessorCount=1', '--add-modules', 'jdk.unsupported',
            '-cp', str(root/'classes'), 'ReadHandleActor', str(root), name, str(home), run], os.environ.copy(), log, 0)
        if (process.pid not in scope.members() or scope.identity(process) != identity or
            Path(identity['image']).resolve() != java.resolve()):
            raise RuntimeError('actor의 PID/시작 시각/Job 소속을 확인하지 못했습니다.')
        actor = {'name': name, 'process': process, 'sequence': 0}
        actors.append(actor)
        public = {key: value for key, value in identity.items() if key != 'image'}
        public.update({'actor': name, 'jobMembershipBeforePermit': True})
        result['actors'].append(public)
        (root/(name+'-permit')).write_text(run, encoding='ascii')
        ready = await_file(root/(name+'-reply-0.json'), process)
        public['runtime'] = ready
        if (ready.get('status') != 'READY' or not ready.get('javaHomeMatches') or
            ready.get('pid') != process.pid or ready.get('startEpochMillis') != identity['creationFileTime']//10000-11644473600000 or
            ready.get('vendor') != args.expected_vendor or ready.get('runtimeVersion') != args.expected_runtime_version or
            ready.get('arch') != 'amd64' or ready.get('filesystem') != 'NTFS' or
            ready.get('provider') != 'sun.nio.fs.WindowsFileSystemProvider'):
            result['status'] = 'BLOCKED'; raise StopGate('RUNTIME_BINDING_OR_PROVIDER_UNKNOWN')
        save()
        return actor

    def call(actor, *command):
        actor['sequence'] += 1
        n = actor['sequence']
        staged = root/(actor['name']+'-request.tmp')
        staged.write_text('\t'.join(str(x) for x in command), encoding='utf-8')
        staged.replace(root/(actor['name']+'-request-'+str(n)))
        value = await_file(root/(actor['name']+'-reply-'+str(n)+'.json'), actor['process'])
        result['payloadReadBytes'] += value.get('readBytes', 0)
        check()
        return value

    def record(name, status, **observations):
        result['cases'].append({'case': name, 'status': status, **observations})
        save()

    def require(value, expected):
        if value.get('status') != expected:
            raise AssertionError('정의한 응답과 다른 TEST 결과입니다: '+str(value.get('status')))
        if expected == 'DENIED' and value.get('errorType') not in (
                'FileSystemException', 'AccessDeniedException', 'ClosedChannelException'):
            raise AssertionError('예상한 공유/접근/닫힌 채널 거부가 아닙니다.')

    def fixture(name):
        (root/name).write_bytes(b'\x01\x02\x03')

    def exit_actor(actor):
        require(call(actor, 'EXIT'), 'EXIT')
        actor['process'].wait(timeout=5)
        if actor['process'].returncode != 0: raise AssertionError('actor 정상 종료를 확인하지 못했습니다.')

    def protected_bytes(guard, baseline, label, response):
        current = call(guard, 'READ', 0, 3); require(current, 'OK')
        if current['hex'] != baseline['hex']:
            record(label, 'NO_GO', response=response, before=baseline, after=current)
            result['status'] = 'NO_GO'; raise StopGate('PROTECTED_HANDLE_BYTES_CHANGED')
        return current

    try:
        scope = WindowsScope()
        limits = ExtendedLimits(); limits.basic.flags = 0x2000 | 0x200 | 0x10 | 0x8
        limits.basic.affinity = scope.cores[0]; limits.basic.active = 2; limits.job_memory = 512*1024**2
        scope.check(scope.kernel.SetInformationJobObject(scope.job, 9, ctypes.byref(limits), ctypes.sizeof(limits)))
        actual = ExtendedLimits()
        scope.check(scope.kernel.QueryInformationJobObject(scope.job, 9, ctypes.byref(actual), ctypes.sizeof(actual), None))
        if (actual.job_memory != limits.job_memory or actual.basic.affinity != limits.basic.affinity or
            actual.basic.active != 2 or actual.basic.flags & limits.basic.flags != limits.basic.flags):
            raise RuntimeError('실행 전 Job 한도 재조회가 다릅니다.')
        result['jobLimitsVerifiedBeforeSpawn'] = True
        result['jobCpuAffinityMask'] = int(actual.basic.affinity)
        (root/'classes').mkdir()
        log = (root/'compile-private.log').open('wb'); logs.append(log)
        result['buildRuns'] = 1
        compiler, identity = scope.spawn([str(javac), '-J-Xmx128m', '-J-XX:ActiveProcessorCount=1',
            '--add-modules', 'jdk.unsupported', '-d', str(root/'classes'), str(ROOT/'scripts/c1/ReadHandleActor.java')], os.environ.copy(), log, 0)
        if compiler.pid not in scope.members() or Path(identity['image']).resolve() != javac.resolve():
            raise RuntimeError('컴파일러의 소유 Job/실행 파일이 다릅니다.')
        result['compilerIdentity']={key:value for key,value in identity.items() if key!='image'}
        while compiler.poll() is None: check(); time.sleep(.02)
        result['compileExitCode'] = compiler.returncode
        if compiler.returncode: raise RuntimeError('사전 Java 컴파일에 실패했습니다.')
        guard = spawn_actor('guard'); writer = spawn_actor('writer')
        fixture('feature.bin')
        feature = call(guard, 'PROTECT', 'feature.bin')
        result['featureProbe'] = feature
        if feature.get('status') != 'OK':
            result['status'] = 'UNSUPPORTED' if feature.get('status') == 'UNSUPPORTED' else 'BLOCKED'
            raise StopGate('FEATURE_PROTECT_NOT_ACQUIRED')
        require(call(guard, 'CLOSE'), 'OK')
        result['suiteRuns'] = 1
        fixture('prior.bin'); require(call(writer, 'OPEN_WRITE', 'prior.bin'), 'OK')
        denied = call(guard, 'PROTECT', 'prior.bin'); require(denied, 'DENIED')
        record('existing_writer', 'PASS_EXPECT_REJECTION', protectionAcquired=False, response=denied)
        require(call(writer, 'CLOSE'), 'OK')
        fixture('protected.bin'); fixture('replacement.bin')
        require(call(guard, 'PROTECT', 'protected.bin'), 'OK')
        baseline = call(guard, 'READ', 0, 3); require(baseline, 'OK')
        for label, command in [('new_writer', ('TRY_WRITE','protected.bin')),
                ('rename', ('RENAME','protected.bin','renamed.bin')),
                ('delete', ('DELETE','protected.bin')),
                ('atomic_replace', ('REPLACE','replacement.bin','protected.bin'))]:
            response = call(writer, *command)
            current = protected_bytes(guard, baseline, label, response)
            if response.get('status') != 'DENIED':
                record(label, 'HOLD', response=response, sameHandle=current)
                result['status'] = 'HOLD'; raise StopGate('PATH_OR_WRITE_ACCESS_NOT_DENIED')
            require(response, 'DENIED')
            record(label, 'PASS_EXPECT_REJECTION', response=response, sameHandle=current,
                pathReopen=call(writer, 'PATH_READ', 'protected.bin'))
        first = call(guard, 'READ', 0, 1)
        between = call(writer, 'TRY_WRITE', 'protected.bin')
        protected_bytes(guard, baseline, 'positional_ranges', between)
        require(between, 'DENIED')
        rest = call(guard, 'READ', 1, 2)
        if first.get('hex') != '01' or rest.get('hex') != '0203': raise AssertionError('같은 handle 범위가 다릅니다.')
        record('positional_ranges', 'PASS', first=first, betweenRangeWriteAttempt=between, rest=rest)
        require(call(guard, 'CLOSE'), 'OK')
        closed = call(guard, 'READ', 0, 3); require(closed, 'DENIED')
        if closed.get('errorType') != 'ClosedChannelException': raise AssertionError('닫힌 handle 예외가 다릅니다.')
        after = call(writer, 'TRY_WRITE', 'protected.bin'); require(after, 'OK')
        record('close_token_invalidation', 'PASS', closedRead=closed, postCloseWrite=after,
            pathAfter=call(writer, 'PATH_READ', 'protected.bin'))
        fixture('hard.bin')
        linked = call(writer, 'LINK', 'alias.bin', 'hard.bin')
        if linked.get('status') in ('DENIED','UNSUPPORTED'):
            record('hardlink_write', 'SKIP', response=linked)
        else:
            require(linked, 'OK')
            if not linked.get('sameFile'): raise AssertionError('소유 hardlink identity가 다릅니다.')
            require(call(guard, 'PROTECT', 'hard.bin'), 'OK')
            baseline = call(guard, 'READ', 0, 3)
            response = call(writer, 'TRY_WRITE', 'alias.bin')
            current = protected_bytes(guard, baseline, 'hardlink_write', response)
            require(response, 'DENIED')
            record('hardlink_write', 'PASS_EXPECT_REJECTION', sameFile=True, response=response, sameHandle=current)
            require(call(guard, 'CLOSE'), 'OK')
        fixture('mapped-keep.bin'); require(call(writer,'MAP_KEEP','mapped-keep.bin'),'OK')
        protected = call(guard,'PROTECT','mapped-keep.bin')
        if protected.get('status') == 'DENIED':
            require(protected,'DENIED')
            record('mapped_writer_open', 'PASS_EXPECT_REJECTION', protectionAcquired=False, response=protected)
        else:
            require(protected,'OK'); baseline=call(guard,'READ',0,3)
            response=call(writer,'MAP_WRITE'); protected_bytes(guard,baseline,'mapped_writer_open',response)
            record('mapped_writer_open','PASS_OBSERVED_UNCHANGED', response=response)
            require(call(guard,'CLOSE'),'OK')
        exit_actor(writer)
        writer=spawn_actor('mapping-only')
        fixture('mapped-closed.bin'); mapped=call(writer,'MAP_CLOSE','mapped-closed.bin'); require(mapped,'OK')
        protected=call(guard,'PROTECT','mapped-closed.bin')
        if protected.get('status') == 'DENIED':
            require(protected,'DENIED')
            record('mapping_after_writer_close','PASS_EXPECT_REJECTION', protectionAcquired=False, mapping=mapped, response=protected)
        else:
            require(protected,'OK'); baseline=call(guard,'READ',0,3)
            response=call(writer,'MAP_WRITE')
            current=protected_bytes(guard,baseline,'mapping_after_writer_close',response)
            record('mapping_after_writer_close','PASS_OBSERVED_UNCHANGED',mapping=mapped,response=response,sameHandle=current)
            require(call(guard,'CLOSE'),'OK')
        record('symlink_reparse_parent_swap','NOT_TESTED', reason='OWNERSHIP_AND_SUPPORT_NOT_VERIFIED')
        exit_actor(writer); exit_actor(guard)
        result['status']='PASS_NARROW_ONLY'
    except StopGate as failure:
        result['stopReason']=str(failure)
    except BaseException as failure:
        record_failure(result, 'EXECUTION', failure, root/'controller-private.log')
    finally:
        result['elapsedSeconds']=time.monotonic()-started
        actions = []
        if scope:
            actions.append(('FINAL_RESOURCE_CHECK', check))
            def close_scope():
                scope.close()
                result['cleanup']['windowsJobClosed'] = True
            actions.append(('WINDOWS_JOB_CLOSE', close_scope))
        actions.extend(('LOG_CLOSE', log.close) for log in logs)
        def check_processes():
            exited = all(p.poll() is not None for p in scope.processes) if scope else True
            result['cleanup']['ownedProcessesExited'] = exited
            result['cleanup']['actorExitCodes'] = {a['name']: a['process'].poll() for a in actors}
            if not exited:
                raise RuntimeError('소유 프로세스 종료를 확인하지 못했습니다.')
        actions.append(('OWNED_PROCESS_CHECK', check_processes))
        def remove_fixtures():
            if (root/'.c1-owned').read_text(encoding='ascii') != run:
                raise RuntimeError('소유 표식이 달라 파일 정리를 중단합니다.')
            result['cleanup']['fixtureFilesRemoved'] = 0
            failures = []
            for path in root.glob('*.bin'):
                try:
                    path.unlink(); result['cleanup']['fixtureFilesRemoved'] += 1
                except BaseException as failure:
                    failures.append(failure)
            if failures:
                raise BaseExceptionGroup('자기 fixture 정리에 실패했습니다.', failures)
        actions.append(('FIXTURE_CLEANUP', remove_fixtures))
        def complete_observations():
            executed = {case['case'] for case in result['cases']}
            for name in ('existing_writer','new_writer','rename','delete','atomic_replace','positional_ranges',
                         'close_token_invalidation','hardlink_write','mapped_writer_open','mapping_after_writer_close'):
                if name not in executed:
                    result['cases'].append({'case':name,'status':'NOT_RUN','reason':'STOPPED_BEFORE_THIS_CASE'})
            if 'symlink_reparse_parent_swap' not in executed:
                result['cases'].append({'case':'symlink_reparse_parent_swap','status':'NOT_TESTED','reason':'OWNERSHIP_AND_SUPPORT_NOT_VERIFIED'})
            result['hostBytesBeforeFinalEvidenceWrite'] = sum(p.stat().st_size for p in root.rglob('*') if p.is_file())
        actions.append(('FINAL_OBSERVATIONS', complete_observations))
        exit_code = finalize_result(result, actions, root/'test-evidence.json')
    return exit_code


def cli():
    try:
        return main()
    except BaseException as failure:
        # 실행 루트 생성 전 오류나 최종 기록 실패도 성공으로 끝내지 않는다. 원문은 공개하지 않는다.
        try:
            print(json.dumps({'status': 'FAIL', 'exitCode': EXIT_CODES['FAIL'],
                'failureType': type(failure).__name__, 'phase': 'PREFLIGHT_OR_FINAL_RESULT',
                'rawSha256': None, 'finalEvidenceWritten': False}))
        except BaseException:
            return EXIT_CODES['FAIL']
        return EXIT_CODES['FAIL']


if __name__ == '__main__':
    raise SystemExit(cli())
