"""새 전용 PostgreSQL에서만 HTTP status→회차 변경→finalize를 검증한다. S3/Worker/Blender는 기동하지 않는다."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import time
import uuid

from prepare_exr_measurement import free_memory, generated_bytes
from verify_result_recovery import free_port
from verify_seaweedfs_s3_145 import command
from verify_worker_s3 import owned, run_root
from windows_e2e_scope import WindowsScope

ROOT=Path(__file__).resolve().parents[1]
SOURCES=('scripts/verify_multipart_round_toctou.py',
    'server/src/test/java/io/rendergrid/server/integration/MultipartRoundToctouIntegrationTest.java',
    'server/src/test/java/io/rendergrid/server/integration/ControlledDomainClock.java')


def main():
    if command(['docker','info','--format','{{.OSType}}'])!='linux':raise RuntimeError('이미 실행 중인 Docker Linux 엔진이 필요합니다.')
    if free_memory()<4*1024**3 or shutil.disk_usage(ROOT).free<2*1024**3:raise RuntimeError('격리 검증 자원 여유가 부족합니다.')
    run=uuid.uuid4().hex
    (ROOT/'data').mkdir(exist_ok=True)
    root=run_root(run,str(ROOT/'data'/('worker-s3-'+run)))
    root.mkdir(exist_ok=False)
    started=time.monotonic();identifier=None;scope=None;failures=[]
    result={'runId':run,'mode':'PG_HTTP_TEST_CLOCK_NO_STORAGE','budgetSeconds':600,'hostFileLimitBytes':128*1024**2,
        'sourceCommit':command(['git','rev-parse','HEAD']),'sourceWorkingTreeDirty':bool(command(['git','status','--porcelain'])),
        'sourceHashes':{name:hashlib.sha256((ROOT/name).read_bytes()).hexdigest() for name in SOURCES},
        'actualPostgreSQL':True,'actualHttpSocket':True,'serverInTestJvm':True,'actualWorkerApplication':False,
        'actualBlender':False,'actualSeaweedFS':False,'storageProof':'MODEL_FIXTURE','objectDeleteRequests':0,
        'permissionAttackRequests':0,'containersRemoved':[],'windowsJobClosed':False,'status':'FAIL'}
    (root/'preflight.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
    try:
        password=secrets.token_hex(24);port=free_port();name='rendergrid-round-toctou-pg-'+run
        identifier=command(['docker','create','--pull','never','--name',name,'--memory','512m','--cpus','1','--pids-limit','128',
            '--tmpfs','/var/lib/postgresql/data:rw,size=192m','-p',f'127.0.0.1:{port}:5432',
            '--label','io.rendergrid.issue=159','--label','io.rendergrid.run='+run,'--label','io.rendergrid.disposable=true',
            '-e','POSTGRES_USER=rendergrid','-e','POSTGRES_PASSWORD='+password,'-e','POSTGRES_DB=rendergrid','postgres:17-alpine'])
        if not owned(json.loads(command(['docker','inspect',identifier]))[0],identifier,name,run):raise RuntimeError('새 컨테이너 소유권을 확인하지 못했습니다.')
        command(['docker','start',identifier])
        for _ in range(60):
            if subprocess.run(['docker','exec',identifier,'pg_isready','-U','rendergrid'],capture_output=True).returncode==0:break
            time.sleep(.5)
        else:raise RuntimeError('새 PostgreSQL 준비에 실패했습니다.')
        env={**os.environ,'TEST_DB_URL':f'jdbc:postgresql://127.0.0.1:{port}/rendergrid','TEST_DB_USERNAME':'rendergrid',
            'TEST_DB_PASSWORD':password,'TEST_RUN_ROOT':str(root),'TEST_ROUND_TOCTOU_ONLY':'true','JAVA_TOOL_OPTIONS':'-XX:ActiveProcessorCount=1 -Xmx512m'}
        env.pop('TEST_PUT_EVIDENCE', None)
        scope=WindowsScope()
        with (root/'private-gradle.log').open('w',encoding='utf-8') as log:
            process,_=scope.spawn([os.environ['COMSPEC'],'/c',str(ROOT/'gradlew.bat'),':server:integrationTest',
                '--tests','*MultipartRoundToctouIntegrationTest','--no-daemon'],env,log,0)
            while process.poll() is None:
                if time.monotonic()-started>600 or generated_bytes(root)>128*1024**2:raise TimeoutError('검증 시간 또는 파일 예산을 넘었습니다.')
                time.sleep(.1)
            result['testExitCode']=process.returncode
        result['status']='PASS' if result['testExitCode']==0 else 'FAIL'
    except Exception as failure:
        failures.append(failure);result['failureType']=type(failure).__name__
    finally:
        if scope:
            try:scope.close();result['windowsJobClosed']=True
            except Exception as failure:failures.append(failure)
        if identifier:
            try:
                if not owned(json.loads(command(['docker','inspect',identifier]))[0],identifier,name,run):raise RuntimeError('소유권이 다른 컨테이너는 회수하지 않습니다.')
                command(['docker','rm','-f',identifier]);result['containersRemoved'].append(identifier)
            except Exception as failure:failures.append(failure)
        result['elapsedSeconds']=round(time.monotonic()-started,3);result['generatedHostBytes']=generated_bytes(root)
        result['cleanupOrFailureTypes']=[type(failure).__name__ for failure in failures]
        (root/'resource-receipt.json').write_text(json.dumps(result,indent=2),encoding='utf-8');print(json.dumps(result))
    if failures:raise ExceptionGroup('검증 또는 자기 소유 자원 회수 실패',failures)
    if result.get('testExitCode')!=0:raise RuntimeError('실제 PG 테스트가 실패했습니다. 같은 실행을 자동 반복하지 않습니다.')


if __name__=='__main__':main()
