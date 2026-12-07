"""실제 parser와 SHA·HTTP를 단일 TEST source owner에서 한 번 확인한다."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid
import sys

# helper import가 clean 실행 소스에 bytecode를 생성하지 않도록 한다.
sys.dont_write_bytecode = True
from preflight_windows_read_handle import ROOT, filesystem, free_memory, jdk_release, sha256
from test_windows_read_handle import finalize_result, record_failure
from windows_e2e_scope import ExtendedLimits, WindowsScope

BASE = '96937540dc8514a5727d02143ef8fb2c624434ab'


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--parent',type=Path,required=True)
    parser.add_argument('--java-home',type=Path,required=True)
    parser.add_argument('--run-id',required=True)
    args=parser.parse_args(); run=uuid.UUID(hex=args.run_id).hex
    parent=args.parent.resolve(strict=True); home=args.java_home.resolve(strict=True)
    release=jdk_release(home)
    if (os.name!='nt' or run!=args.run_id or parent!=args.parent or args.parent.is_symlink() or
        release.get('IMPLEMENTOR')!='Eclipse Adoptium' or release.get('JAVA_RUNTIME_VERSION')!='21.0.11+10-LTS' or
        release.get('OS_ARCH')!='x86_64' or filesystem(parent)!='NTFS' or free_memory()<1024**3 or
        shutil.disk_usage(parent).free<128*1024**2): raise RuntimeError('승인된 환경/자원 게이트가 다릅니다.')
    if subprocess.check_output(['git','status','--porcelain'],cwd=ROOT,text=True).strip():
        raise ValueError('실행 소스가 clean이 아닙니다.')
    subprocess.run(['git','diff','--exit-code',BASE,'--','output-validation/src/main','worker/src/main','server/src/main'],cwd=ROOT,check=True,stdout=subprocess.DEVNULL)
    root=parent/('owner-'+run); root.mkdir(exist_ok=False); (root/'.source-owner-owned').write_text(run,encoding='ascii')
    sources=list((ROOT/'output-validation/src/main/java/io/rendergrid/validation').glob('*.java'))+[ROOT/'worker/src/test/java/io/rendergrid/worker/OutputFormatFixture.java',ROOT/'scripts/c1/ProtectedOwnerIntegrationTest.java']
    result={'schemaVersion':1,'runId':run,'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),
        'baselineCommit':BASE,'status':'NOT_RUN','release':release,'osBuild':os.sys.getwindowsversion().build,
        'filesystem':'NTFS','cacheReadOnly':True,'gradleRuns':0,'suiteRuns':0,'compileRuns':0,
        'productSourcesUnchanged':True,
        'requestBudget':{'requestsMax':6,'payloadPerRequestMax':65536,'bind':'127.0.0.1','wireBytes':None},
        'sourceHashes':{str(p.relative_to(ROOT)).replace('\\','/'):sha256(p) for p in sources},
        'toolHashes':{p:sha256(ROOT/p) for p in ['scripts/test_source_owner.py','scripts/test_windows_read_handle.py','scripts/windows_e2e_scope.py']},
        'cleanup':{},'externalServicesStarted':0,'loopbackListenerPlanned':1,'controllerOutsideJob':True,'wireBytes':'NO_SENSOR',
        'peakJobCommitBytes':0,'peakSampledJobRssBytes':0,
        'budget':{'jobBytes':512*1024**2,'cpuCores':1,'seconds':120,'hostBytes':16*1024**2,
            'payloadReadBytes':16*1024**2,'compilerHeapBytes':128*1024**2,'testHeapBytes':128*1024**2}}
    (root/'before.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
    scope=None;logs=[];started=time.monotonic()
    def check():
        usage=scope.usage();result['peakJobCommitBytes']=max(result['peakJobCommitBytes'],usage['peakCommitBytes'])
        result['peakSampledJobRssBytes']=max(result['peakSampledJobRssBytes'],usage['workingSetBytes'])
        if time.monotonic()-started>120 or sum(p.stat().st_size for p in root.rglob('*') if p.is_file())>16*1024**2:
            raise TimeoutError('HTTP 수명 검증 자원 상한을 넘었습니다.')
    def launch(arguments,name,permit=False):
        log=(root/(name+'-private.log')).open('wb');logs.append(log)
        process,identity=scope.spawn(arguments,os.environ.copy(),log,0)
        if process.pid not in scope.members() or Path(identity['image']).resolve()!=Path(arguments[0]).resolve():
            raise RuntimeError('소유 Job/실행 파일 결합이 다릅니다.')
        result[name+'Identity']={k:v for k,v in identity.items() if k!='image'}
        if permit:(root/'permit').write_text(run,encoding='ascii')
        while process.poll() is None:check();time.sleep(.01)
        result[name+'ExitCode']=process.returncode
        return process.returncode
    try:
        scope=WindowsScope();limits=ExtendedLimits();limits.basic.flags=0x2000|0x200|0x10|0x8
        limits.job_memory=512*1024**2;limits.basic.affinity=scope.cores[0];limits.basic.active=1
        scope.check(scope.kernel.SetInformationJobObject(scope.job,9,ctypes.byref(limits),ctypes.sizeof(limits)))
        actual=ExtendedLimits();scope.check(scope.kernel.QueryInformationJobObject(scope.job,9,ctypes.byref(actual),ctypes.sizeof(actual),None))
        if actual.job_memory!=limits.job_memory or actual.basic.affinity!=limits.basic.affinity or actual.basic.active!=1 or actual.basic.flags&limits.basic.flags!=limits.basic.flags:
            raise RuntimeError('첫 spawn 전 Job 한도 재조회가 다릅니다.')
        result['jobVerifiedBeforeSpawn']=True
        (root/'classes').mkdir()
        compiler=[str(home/'bin/javac.exe'),'-J-Xmx128m','-J-XX:ActiveProcessorCount=1','--add-modules','jdk.unsupported,jdk.httpserver','-encoding','UTF-8']
        result['compileRuns']=1
        if launch(compiler+['-d',str(root/'classes')]+[str(p) for p in sources],'compile'):
            raise RuntimeError('HTTP 수명 TEST 컴파일에 실패했습니다.')
        result['suiteRuns']=1
        code=launch([str(home/'bin/java.exe'),'-Xmx128m','-XX:MaxMetaspaceSize=128m','-XX:ReservedCodeCacheSize=32m',
            '-XX:ActiveProcessorCount=1','-Djava.awt.headless=true','--add-modules','jdk.unsupported,jdk.httpserver','-cp',str(root/'classes'),
            'ProtectedOwnerIntegrationTest',str(root),run,str(home)],'lifetime',True)
        if (root/'owner.json').is_file():result['lifetime']=json.loads((root/'owner.json').read_text())
        if code or result.get('lifetime',{}).get('status')!='PASS_NARROW_ONLY':raise RuntimeError('실제 HTTP 수명 시험이 실패했습니다.')
        if len(result['lifetime']['cases'])!=8:raise AssertionError('고정한 판정 행 수가 다릅니다.')
        result['status']='PASS_NARROW_ONLY'
    except BaseException as failure:record_failure(result,'EXECUTION',failure,root/'controller-private.log')
    finally:
        result['elapsedSeconds']=time.monotonic()-started;actions=[]
        if scope:
            actions.append(('RESOURCE_CHECK',check))
            def close():scope.close();result['cleanup']['jobClosed']=True
            actions.append(('JOB_CLOSE',close))
        actions.extend(('LOG_CLOSE',log.close) for log in logs)
        def observe():
            exited=all(p.poll() is not None for p in scope.processes) if scope else True
            result['cleanup']['ownedProcessesExited']=exited
            if not exited:raise RuntimeError('소유 프로세스 종료가 확인되지 않았습니다.')
            if (root/'owner.json').is_file() and 'lifetime' not in result:result['lifetime']=json.loads((root/'owner.json').read_text())
        actions.append(('OBSERVATIONS',observe))
        def cleanup():
            if (root/'.source-owner-owned').read_text(encoding='ascii')!=run:raise RuntimeError('소유 표식이 달라 정리를 중단합니다.')
            # 자기 HTTP fixture만 정리한다. 컴파일 산출물과 원장은 보존한다.
            targets=[p for p in root.iterdir() if p.name in ('owner-png.bin','owner-exr.bin')]
            for path in targets:
                if path.parent.resolve()!=root.resolve() or not path.is_file() or path.is_symlink():raise RuntimeError('fixture 정리 범위가 다릅니다.')
                path.unlink()
            result['cleanup']['fixtureRootsRemoved']=len(targets)
        actions.append(('FIXTURE_CLEANUP',cleanup))
        exit_code=finalize_result(result,actions,root/'evidence.json')
    return exit_code


if __name__=='__main__':
    try:code=main()
    except BaseException as failure:
        print(json.dumps({'status':'FAIL','exitCode':1,'failureType':type(failure).__name__,'finalEvidenceWritten':False}));code=1
    raise SystemExit(code)
