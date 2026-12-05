"""제품 클래스 대신 작은 단일 handle 모델만 자기 Windows Job에서 한 번 실행한다."""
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
from test_windows_read_handle import finalize_result, record_failure
from windows_e2e_scope import ExtendedLimits, WindowsScope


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
    if (os.name != 'nt' or run != args.run_id or parent != args.parent or args.parent.is_symlink() or
        release.get('IMPLEMENTOR') != 'Eclipse Adoptium' or release.get('JAVA_RUNTIME_VERSION') != '21.0.11+10-LTS' or
        release.get('OS_ARCH') != 'x86_64' or filesystem(parent) != 'NTFS' or
        free_memory() < 1024**3 or shutil.disk_usage(parent).free < 128*1024**2):
        raise RuntimeError('승인된 플랫폼/여유자원 게이트가 다릅니다.')
    if subprocess.check_output(['git','status','--porcelain'],cwd=ROOT,text=True).strip():
        raise ValueError('실행 소스가 clean이 아닙니다.')
    source = subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip()
    root = parent/('source-chain-'+run); root.mkdir(exist_ok=False)
    (root/'.source-chain-owned').write_text(run, encoding='ascii')
    tools = ['scripts/test_protected_source_chain.py','scripts/c1/ProtectedSourceChain.java',
        'scripts/test_windows_read_handle.py','scripts/preflight_windows_read_handle.py','scripts/windows_e2e_scope.py']
    result = {'schemaVersion':1,'runId':run,'sourceCommit':source,'status':'NOT_RUN',
        'release':release,'osBuild':os.sys.getwindowsversion().build,'filesystem':'NTFS',
        'toolHashes':{p:sha256(ROOT/p) for p in tools},'suiteRuns':0,'compileRuns':0,
        'budget':{'seconds':120,'handshakeSeconds':5,'hostBytes':16*1024**2,'payloadReadBytes':16*1024**2,
            'jobBytes':512*1024**2,'cpuCores':1,'compilerHeapBytes':128*1024**2,'testHeapBytes':64*1024**2},
        'peakJobCommitBytes':0,'peakSampledJobRssBytes':0,'cleanup':{},'productClassesCalled':False,
        'servicesStarted':0}
    (root/'before.json').write_text(json.dumps(result,indent=2), encoding='utf-8')
    scope = None; logs = []; started = time.monotonic()

    def check():
        usage = scope.usage()
        result['peakJobCommitBytes'] = max(result['peakJobCommitBytes'], usage['peakCommitBytes'])
        result['peakSampledJobRssBytes'] = max(result['peakSampledJobRssBytes'], usage['workingSetBytes'])
        if (time.monotonic()-started > 120 or
            sum(p.stat().st_size for p in root.rglob('*') if p.is_file()) > 16*1024**2):
            raise TimeoutError('단일 모델 실행 자원 상한을 넘었습니다.')

    def spawn(command, name):
        log = (root/(name+'-private.log')).open('wb'); logs.append(log)
        process, identity = scope.spawn(command,os.environ.copy(),log,0)
        if process.pid not in scope.members() or Path(identity['image']).resolve() != Path(command[0]).resolve():
            raise RuntimeError('자기 Job/실행 파일 결합이 다릅니다.')
        result[name+'Identity'] = {key:value for key,value in identity.items() if key!='image'}
        return process, identity

    def wait(process, path=None):
        deadline = min(started+120,time.monotonic()+5) if path else started+120
        while (not path.is_file()) if path else (process.poll() is None):
            check()
            if time.monotonic()>deadline or path and process.poll() is not None:
                raise TimeoutError('모델 실행/handshake가 완료되지 않았습니다.')
            time.sleep(.01)

    try:
        scope = WindowsScope()
        limits = ExtendedLimits(); limits.basic.flags = 0x2000|0x200|0x10|0x8
        limits.job_memory=512*1024**2; limits.basic.affinity=scope.cores[0]; limits.basic.active=1
        scope.check(scope.kernel.SetInformationJobObject(scope.job,9,ctypes.byref(limits),ctypes.sizeof(limits)))
        actual=ExtendedLimits()
        scope.check(scope.kernel.QueryInformationJobObject(scope.job,9,ctypes.byref(actual),ctypes.sizeof(actual),None))
        if (actual.job_memory!=limits.job_memory or actual.basic.affinity!=limits.basic.affinity or
            actual.basic.active!=1 or actual.basic.flags & limits.basic.flags != limits.basic.flags):
            raise RuntimeError('첫 실행 전 Job 한도 확인에 실패했습니다.')
        result['jobVerifiedBeforeSpawn']=True; result['cpuMask']=int(actual.basic.affinity)
        (root/'classes').mkdir()
        result['compileRuns']=1
        compiler,_=spawn([str(home/'bin/javac.exe'),'-J-Xmx128m','-J-XX:ActiveProcessorCount=1',
            '--add-modules','jdk.unsupported','-d',str(root/'classes'),str(ROOT/'scripts/c1/ProtectedSourceChain.java')],'compiler')
        wait(compiler); result['compileExitCode']=compiler.returncode
        if compiler.returncode: raise RuntimeError('단일 모델 컴파일에 실패했습니다.')
        process,identity=spawn([str(home/'bin/java.exe'),'-Xms16m','-Xmx64m','-XX:MaxMetaspaceSize=64m',
            '-XX:ReservedCodeCacheSize=32m','-XX:ActiveProcessorCount=1','-Djava.awt.headless=true',
            '--add-modules','jdk.unsupported','-cp',str(root/'classes'),'ProtectedSourceChain',str(root),run,str(home)],'model')
        (root/'permit').write_text(run,encoding='ascii')
        wait(process,root/'runtime.json'); runtime=json.loads((root/'runtime.json').read_text())
        result['runtime']=runtime
        if (not runtime.get('javaHomeMatches') or runtime.get('vendor')!='Eclipse Adoptium' or
            runtime.get('version')!='21.0.11+10-LTS' or runtime.get('filesystem')!='NTFS' or
            runtime.get('provider')!='sun.nio.fs.WindowsFileSystemProvider' or runtime.get('pid')!=process.pid or
            runtime.get('startEpochMillis')!=identity['creationFileTime']//10000-11644473600000):
            result['status']='BLOCKED'
        else:
            result['suiteRuns']=1
            (root/'execute').write_text(run,encoding='ascii')
            wait(process)
            result['modelExitCode']=process.returncode
            if (root/'chain-result.json').is_file():
                result['model']=json.loads((root/'chain-result.json').read_text())
            if result.get('model',{}).get('status')=='UNSUPPORTED':
                result['status']='UNSUPPORTED'
            elif process.returncode or result.get('model',{}).get('status')!='PASS_MODEL_ONLY':
                raise RuntimeError('단일 모델이 성공하지 않았습니다.')
            elif (result['model'].get('logicalChannelReadBytes',16*1024**2+1)>16*1024**2 or
                len(result['model']['cases'])!=10 or any(case['status']!='PASS' for case in result['model']['cases'])):
                raise AssertionError('정해진 모델 판정 또는 읽기 예산이 다릅니다.')
            else:
                result['status']='PASS_NARROW_ONLY'
    except BaseException as failure:
        record_failure(result,'EXECUTION',failure,root/'controller-private.log')
    finally:
        result['elapsedSeconds']=time.monotonic()-started
        actions=[]
        if scope:
            actions.append(('FINAL_RESOURCE_CHECK',check))
            def close_scope():
                scope.close(); result['cleanup']['jobClosed']=True
            actions.append(('WINDOWS_JOB_CLOSE',close_scope))
        actions.extend(('LOG_CLOSE',log.close) for log in logs)
        def observe():
            exited=all(p.poll() is not None for p in scope.processes) if scope else True
            result['cleanup']['allOwnedProcessesExited']=exited
            if not exited: raise RuntimeError('자기 프로세스 종료가 확인되지 않았습니다.')
            if (root/'chain-result.json').is_file() and 'model' not in result:
                result['model']=json.loads((root/'chain-result.json').read_text())
        actions.append(('FINAL_PROCESSES_AND_MODEL',observe))
        def fixture_cleanup():
            if (root/'.source-chain-owned').read_text(encoding='ascii')!=run:
                raise RuntimeError('자기 표식이 달라 정리를 중단합니다.')
            fixture=root/'owned.png'
            result['cleanup']['fixturePresentBeforeCleanup']=fixture.exists()
            fixture.unlink(missing_ok=True)
            result['cleanup']['fixtureRemoved']=not fixture.exists()
        actions.append(('FIXTURE_CLEANUP',fixture_cleanup))
        exit_code=finalize_result(result,actions,root/'evidence.json')
    return exit_code


if __name__=='__main__':
    try:
        code=main()
    except BaseException as failure:
        print(json.dumps({'status':'FAIL','exitCode':1,'failureType':type(failure).__name__,'finalEvidenceWritten':False}))
        code=1
    raise SystemExit(code)
