"""소유 Windows Job에 제한한 C1 actor를 단 한 번 실행한다. 제품 코드는 호출하거나 변경하지 않는다."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid
from preflight_windows_read_handle import ROOT, filesystem, free_memory, jdk_release, sha256
from windows_e2e_scope import ExtendedLimits, WindowsScope


class StopGate(Exception):
    pass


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
        result['status']='FAIL'; result['failureType']=type(failure).__name__
        save()
    finally:
        result['elapsedSeconds']=time.monotonic()-started
        if scope:
            try:
                check()
                scope.close(); result['cleanup']['windowsJobClosed']=True
            except BaseException as failure:
                result['cleanup']['failureType']=type(failure).__name__
                # 자원 관측 실패가 종료를 건너뛰게 하지 않는다.
                try: scope.close()
                except BaseException as closing: result['cleanup']['closeFailureType']=type(closing).__name__
        for log in logs: log.close()
        result['cleanup']['ownedProcessesExited']=all(p.poll() is not None for p in scope.processes) if scope else True
        result['cleanup']['actorExitCodes']={a['name']:a['process'].poll() for a in actors}
        result['cleanup']['fixtureFilesRemoved']=0
        # 새 루트 안의 표식/하위 파일만 지운다. 로그·원장은 그대로 보존한다.
        if (root/'.c1-owned').read_text(encoding='ascii') == run:
            for path in root.glob('*.bin'):
                try: path.unlink(); result['cleanup']['fixtureFilesRemoved']+=1
                except OSError as failure: result['cleanup']['fixtureRemovalError']=type(failure).__name__
        executed={case['case'] for case in result['cases']}
        for name in ('existing_writer','new_writer','rename','delete','atomic_replace','positional_ranges',
                     'close_token_invalidation','hardlink_write','mapped_writer_open','mapping_after_writer_close'):
            if name not in executed:
                result['cases'].append({'case':name,'status':'NOT_RUN','reason':'STOPPED_BEFORE_THIS_CASE'})
        if 'symlink_reparse_parent_swap' not in executed:
            result['cases'].append({'case':'symlink_reparse_parent_swap','status':'NOT_TESTED','reason':'OWNERSHIP_AND_SUPPORT_NOT_VERIFIED'})
        save()
        result['hostBytesAtEnd']=sum(p.stat().st_size for p in root.rglob('*') if p.is_file())
        save()
    print(json.dumps({'runId':run,'status':result['status'],'elapsedSeconds':result['elapsedSeconds'],
        'rawSha256':sha256(root/'test-evidence.json')}))


if __name__ == '__main__':
    main()
