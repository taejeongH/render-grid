"""공용 Gradle을 기동하지 않고 실제 제품 parser/기존 표적 테스트를 소유 Job에서 한 번 호출한다."""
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

BASE = '702aad98843b1d9611f360224b7577bb27572716'
CORE = 'output-validation/src/main/java/io/rendergrid/validation/'
SERVER = 'server/src/main/java/io/rendergrid/server/'
PROBE = 'server/src/test/java/io/rendergrid/validation/OutputFileValidatorCursorTest.java'
ARTIFACTS = {
    'org.junit.jupiter/junit-jupiter-api/6.0.3': 'junit-jupiter-api-6.0.3.jar',
    'org.junit.platform/junit-platform-commons/6.0.3': 'junit-platform-commons-6.0.3.jar',
    'org.opentest4j/opentest4j/1.3.0': 'opentest4j-1.3.0.jar',
    'org.apiguardian/apiguardian-api/1.1.2': 'apiguardian-api-1.1.2.jar',
    'org.springframework/spring-core/7.0.10': 'spring-core-7.0.10.jar',
    'org.springframework/spring-context/7.0.10': 'spring-context-7.0.10.jar',
    'org.springframework/spring-web/7.0.10': 'spring-web-7.0.10.jar',
    'org.springframework.boot/spring-boot/4.1.2': 'spring-boot-4.1.2.jar',
    'org.jspecify/jspecify/1.0.1': 'jspecify-1.0.1.jar',
    'commons-logging/commons-logging/1.3.6': 'commons-logging-1.3.6.jar',
}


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
    cache=Path.home()/'.gradle/caches/modules-2/files-2.1'; jars=[]
    for relative,name in ARTIFACTS.items():
        matches=list((cache/relative).glob('*/'+name))
        if len(matches)!=1: raise RuntimeError('고정된 기존 테스트 라이브러리를 찾지 못했습니다.')
        jars.append(matches[0])
    base_bytes=subprocess.check_output(['git','show',BASE+':'+CORE+'OutputFileValidator.java'],cwd=ROOT)
    before=base_bytes.decode('utf-8').replace('\r\n','\n')
    after=(ROOT/(CORE+'OutputFileValidator.java')).read_text(encoding='utf-8').replace('\r\n','\n')
    if (before[before.index('    private void validatePng('):].replace('RandomAccessFile file','ReadOnlyCursor file')!=
        after[after.index('    private void validatePng('):]): raise ValueError('parser 조건 변경이 있어 단일 실행을 중단합니다.')
    old_dispatch=before[before.index('            if (file.length()'):before.index('        } catch (EOFException')]
    new_dispatch=after[after.index('            if (file.length()'):after.index('        } catch (EOFException')]
    if old_dispatch!=new_dispatch: raise ValueError('형식 분기 로직이 변경됐습니다.')
    root=parent/('vc-'+run); root.mkdir(exist_ok=False); (root/'.cursor-owned').write_text(run,encoding='ascii')
    sources=list((ROOT/CORE).glob('*.java'))+[ROOT/p for p in [
        SERVER+'common/exception/ErrorCode.java',SERVER+'common/exception/BusinessException.java',
        SERVER+'common/config/RenderGridProperties.java',SERVER+'domain/output/exception/OutputErrorCode.java',
        SERVER+'domain/output/service/OutputValidator.java',SERVER+'domain/output/service/OutputStorage.java',
        'server/src/test/java/io/rendergrid/server/domain/output/OutputValidatorTest.java',
        'worker/src/main/java/io/rendergrid/worker/LocalResultValidator.java',
        'worker/src/test/java/io/rendergrid/worker/LocalResultValidatorTest.java',
        'worker/src/test/java/io/rendergrid/worker/OutputFormatFixture.java',PROBE]]
    result={'schemaVersion':1,'runId':run,'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),
        'baselineCommit':BASE,'status':'NOT_RUN','release':release,'osBuild':os.sys.getwindowsversion().build,
        'filesystem':'NTFS','cacheReadOnly':True,'gradleRuns':0,'suiteRuns':0,'compileRuns':0,
        'parserTailUnchangedExceptInputType':True,'dispatchBodyUnchanged':True,
        'sourceHashes':{str(p.relative_to(ROOT)).replace('\\','/'):sha256(p) for p in sources},
        'toolHashes':{p:sha256(ROOT/p) for p in ['scripts/test_validator_cursor.py','scripts/test_windows_read_handle.py','scripts/windows_e2e_scope.py']},
        'cachedArtifacts':{p.name:sha256(p) for p in jars},'cleanup':{},'servicesStarted':0,
        'peakJobCommitBytes':0,'peakSampledJobRssBytes':0,
        'budget':{'jobBytes':512*1024**2,'cpuCores':1,'seconds':120,'hostBytes':16*1024**2,
            'payloadReadBytes':16*1024**2,'compilerHeapBytes':128*1024**2,'testHeapBytes':128*1024**2}}
    (root/'before.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
    scope=None;logs=[];started=time.monotonic()
    def check():
        usage=scope.usage();result['peakJobCommitBytes']=max(result['peakJobCommitBytes'],usage['peakCommitBytes'])
        result['peakSampledJobRssBytes']=max(result['peakSampledJobRssBytes'],usage['workingSetBytes'])
        if time.monotonic()-started>120 or sum(p.stat().st_size for p in root.rglob('*') if p.is_file())>16*1024**2:
            raise TimeoutError('parser 검증 자원 상한을 넘었습니다.')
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
        base_source=root/'baseline-source';base_source.mkdir();base_classes=root/'baseline-classes';base_classes.mkdir()
        (root/'classes').mkdir()
        originals=[]
        for name in ['OutputFileValidator.java','InvalidOutputFormatException.java']:
            path=base_source/name;path.write_bytes(subprocess.check_output(['git','show',BASE+':'+CORE+name],cwd=ROOT));originals.append(path)
        compiler=[str(home/'bin/javac.exe'),'-J-Xmx128m','-J-XX:ActiveProcessorCount=1','-encoding','UTF-8']
        result['compileRuns']+=1
        if launch(compiler+['-d',str(base_classes)]+[str(p) for p in originals],'baseline-compile'):
            raise RuntimeError('원래 parser 컴파일에 실패했습니다.')
        classpath=os.pathsep.join(str(p) for p in jars)
        result['compileRuns']+=1
        if launch(compiler+['-cp',classpath,'-d',str(root/'classes')]+[str(p) for p in sources],'current-compile'):
            raise RuntimeError('입력 seam/표적 테스트 컴파일에 실패했습니다.')
        result['suiteRuns']=1
        code=launch([str(home/'bin/java.exe'),'-Xmx128m','-XX:MaxMetaspaceSize=128m','-XX:ReservedCodeCacheSize=32m',
            '-XX:ActiveProcessorCount=1','-Djava.awt.headless=true','--add-modules','jdk.unsupported','-cp',str(root/'classes')+os.pathsep+classpath,
            'io.rendergrid.validation.OutputFileValidatorCursorTest',str(root),run,str(base_classes),str(home)],'parity',True)
        if (root/'parity.json').is_file():result['parity']=json.loads((root/'parity.json').read_text())
        if code or result.get('parity',{}).get('status')!='PASS':raise RuntimeError('실제 parser 회귀가 실패했습니다.')
        if len(result['parity']['cases'])!=45:raise AssertionError('고정한 판정 행 수가 다릅니다.')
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
            if (root/'parity.json').is_file() and 'parity' not in result:result['parity']=json.loads((root/'parity.json').read_text())
        actions.append(('OBSERVATIONS',observe))
        def cleanup():
            if (root/'.cursor-owned').read_text(encoding='ascii')!=run:raise RuntimeError('소유 표식이 달라 정리를 중단합니다.')
            # fixture 루트 두 종류만 허용한다. 컴파일 산출물/원장은 증거로 보존한다.
            targets=[p for p in root.iterdir() if p.name=='new-tests' or p.name.startswith('old-')]
            for path in targets:
                if path.parent.resolve()!=root.resolve() or not path.is_dir() or path.is_symlink():raise RuntimeError('fixture 정리 범위가 다릅니다.')
                shutil.rmtree(path)
            result['cleanup']['fixtureRootsRemoved']=len(targets)
        actions.append(('FIXTURE_CLEANUP',cleanup))
        exit_code=finalize_result(result,actions,root/'evidence.json')
    return exit_code


if __name__=='__main__':
    try:code=main()
    except BaseException as failure:
        print(json.dumps({'status':'FAIL','exitCode':1,'failureType':type(failure).__name__,'finalEvidenceWritten':False}));code=1
    raise SystemExit(code)
