"""새 전용 PG/S3에서 서버 Multipart API 한 번만 검증한다. 기존 파일·자원은 변경하지 않는다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import time
import uuid

from compare_transfer_tiny import checked_classpath, medium_source
from exr_measurement import digest
from prepare_exr_measurement import free_memory, generated_bytes
from verify_result_recovery import free_port
from verify_seaweedfs_s3_145 import IMAGE, command
from windows_e2e_scope import WindowsScope

ROOT=Path(__file__).resolve().parents[1]
SOURCE_SHA='b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c'
SOURCE_BYTES=13685571


def source_projection(source):
    if source.stat().st_size!=SOURCE_BYTES or digest(source)!=SOURCE_SHA:raise ValueError('승인된 EXR 원본 크기나 SHA가 다릅니다.')
    parts=[]
    with source.open('rb') as file:
        for number in range(1,4):
            block=file.read(5*1024*1024);parts.append({'partNumber':number,'size':len(block),'sha256':hashlib.sha256(block).hexdigest()})
        if file.read(1):raise ValueError('승인된 파트 범위를 넘었습니다.')
    if [p['size'] for p in parts]!=[5242880,5242880,3199811]:raise ValueError('고정 파트 경계가 다릅니다.')
    return parts


def owned(info, identifier, name, run):
    labels=info.get('Config',{}).get('Labels',{})
    return (info.get('Id')==identifier and info.get('Name')=='/'+name
        and labels.get('io.rendergrid.issue')=='159' and labels.get('io.rendergrid.run')==run
        and labels.get('io.rendergrid.disposable')=='true'
        and not any(m.get('Type')=='volume' for m in info.get('Mounts',[])))


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--parent',type=Path,required=True)
    parser.add_argument('--source-root',type=Path,required=True);parser.add_argument('--classpath-file',type=Path,required=True)
    parser.add_argument('--remaining-gates',action='store_true')
    parser.add_argument('--worker-slice',action='store_true')
    parser.add_argument('--worker-finalize',action='store_true')
    args=parser.parse_args();cp=checked_classpath(args.classpath_file)
    if sum((args.remaining_gates,args.worker_slice,args.worker_finalize))>1:raise ValueError('서로 다른 검증 모드를 함께 실행할 수 없습니다.')
    if not args.parent.is_absolute() or args.parent.resolve()!=args.parent or args.parent.is_symlink():raise ValueError('전용 부모 경로가 유효하지 않습니다.')
    if shutil.disk_usage(args.parent).free<2*1024**3 or free_memory()<5*1024**3:raise RuntimeError('전용 실행 여유가 부족합니다.')
    source,_=medium_source(args.source_root);parts=source_projection(source);run=uuid.uuid4().hex;root=args.parent/('server-multipart-'+run)
    root.mkdir();(root/'.transfer-compare-owned').write_text(run,encoding='ascii');shutil.copyfile(source,root/'input.exr')
    started=time.monotonic();deadline=started+600;ids=[];logs=[];scope=None;failures=[]
    receipt={'runId':run,'issue':159,'status':'FAIL','sourceSha256':digest(source),'inputBytes':source.stat().st_size,
        'budgetSeconds':600,'hostFileLimitBytes':128*1024**2,'containersRemoved':[],'windowsJobClosed':False,
        'actualWorkerApplication':False,'newBlenderRender':False,'serverGetRequests':0,'objectDeleteRequests':0,'permissionAttackRequests':0}
    receipt['sourceCommit']=subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip()
    receipt['sourceWorkingTreeDirty']=bool(subprocess.check_output(['git','status','--porcelain'],cwd=ROOT,text=True).strip())
    receipt['mode']='WORKER_NORMAL_FINALIZE' if args.worker_finalize else 'WORKER_VERIFIED_SLICE' if args.worker_slice else 'REMAINING_GATES' if args.remaining_gates else 'NORMAL_AND_GATES'
    if args.worker_finalize:
        # Reader는 객체 GET을 사용한다. 예전 전송 전용 필드의 고정0을 실제 계측값처럼 남기지 않는다.
        receipt['serverGetRequests']=None
        receipt['serverGetScope']='SDK_GATEWAY_OBSERVATIONS_SEPARATE_FROM_WIRE_REQUESTS'
    receipt['parts']=parts;receipt['seaweedImage']=IMAGE
    receipt['toolSha256']={p:digest(ROOT/p) for p in ('scripts/verify_server_multipart.py',
        'server/src/test/java/io/rendergrid/server/diagnostics/MultipartServerSmoke.java',
        'server/src/test/java/io/rendergrid/server/diagnostics/TransferComparisonProbe.java',
        'server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferMultipartService.java',
        'server/src/main/java/io/rendergrid/server/domain/output/service/S3MultipartGateway.java',
        'server/src/main/resources/db/migration/V20__multipart_server_plan.sql')}
    if args.worker_slice or args.worker_finalize:
        for file in ['server/src/test/java/io/rendergrid/server/diagnostics/WorkerMultipartSmoke.java',
            *['worker/src/main/java/io/rendergrid/worker/'+name+'.java' for name in ('MultipartConfiguration','MultipartReceipt','MultipartReceiptStore','MultipartSubmission','ResultJournal','SubmissionConfiguration','SubmissionRecovery','WorkerApiClient')]]:
            receipt['toolSha256'][file]=digest(ROOT/file)
    if args.worker_finalize:
        for file in ['server/src/test/java/io/rendergrid/server/diagnostics/WorkerMultipartFinalizeSmoke.java',
            'server/src/main/java/io/rendergrid/server/domain/output/entity/RenderOutput.java',
            'server/src/main/java/io/rendergrid/server/domain/output/model/MultipartEvidence.java',
            'server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferFinalizeService.java',
            'server/src/main/resources/db/migration/V21__normal_multipart_output_proof.sql']:
            receipt['toolSha256'][file]=digest(ROOT/file)
    # 자원 생성 이전에 원장부터 남긴다. credential·URL·개인 절대 경로는 포함하지 않는다.
    (root/'preflight.json').write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    access,secret,password,token=[secrets.token_hex(24) for _ in range(4)]
    private=root/'private-s3.json';private.write_text(json.dumps({'identities':[{'name':'owned-multipart','credentials':[{'accessKey':access,'secretKey':secret}], 'actions':['Admin','Read','List','Write']}]}))
    pg,s3=free_port(),free_port()
    env={**os.environ,'TEST_DB_URL':f'jdbc:postgresql://127.0.0.1:{pg}/rendergrid','TEST_DB_PASSWORD':password,
        'TEST_S3_ENDPOINT':f'http://127.0.0.1:{s3}','TEST_S3_ACCESS_KEY':access,'TEST_S3_SECRET_KEY':secret,'TEST_S3_BUCKET':'multipart-'+run,
        'INTERNAL_API_TOKEN':token,'TEST_MULTIPART_SMOKE':'true','TEST_MULTIPART_ROOT':str(root)}
    if args.remaining_gates:env['TEST_MULTIPART_REMAINING_GATES']='true'
    if args.worker_finalize:env['TEST_WORKER_MULTIPART_FINALIZE']='true'
    try:
        for role,image,options in [('pg','postgres:17-alpine',['--memory','512m','--tmpfs','/var/lib/postgresql/data:rw,size=192m','-p',f'127.0.0.1:{pg}:5432','-e','POSTGRES_USER=rendergrid','-e',f'POSTGRES_PASSWORD={password}','-e','POSTGRES_DB=rendergrid']),
            ('s3',IMAGE,['--memory','768m','--tmpfs','/data:rw,size=256m','--tmpfs','/tmp:rw,size=16m','-p',f'127.0.0.1:{s3}:8333','--mount',f'type=bind,source={private},target=/config/s3.json,readonly'])]:
            name='rendergrid-multipart-'+role+'-'+run
            identifier=command(['docker','create','--pull','never','--name',name,'--cpus','1','--pids-limit','128',
                '--label','io.rendergrid.issue=159','--label','io.rendergrid.run='+run,'--label','io.rendergrid.disposable=true',*options,image,
                *(['mini','-dir=/data','-ip=127.0.0.1','-ip.bind=0.0.0.0','-s3.config=/config/s3.json','-volume.max=2','-master.volumeSizeLimitMB=64'] if role=='s3' else [])])
            ids.append((identifier,name))
            if not owned(json.loads(command(['docker','inspect',identifier]))[0],identifier,name,run):raise RuntimeError('새 컨테이너 소유권이 다릅니다.')
            command(['docker','start',identifier])
        for _ in range(60):
            if subprocess.run(['docker','exec',ids[0][0],'pg_isready','-U','rendergrid'],capture_output=True,timeout=5).returncode==0:break
            time.sleep(.5)
        else:raise RuntimeError('전용 PG 준비 시간이 지났습니다.')
        scope=WindowsScope()
        def spawn(role,classname,extra,environment):
            log=(root/('private-'+role+'.log')).open('wb');logs.append(log)
            file=root/(role+'.private.args');file.write_text('\n'.join('"'+v.replace('\\','\\\\').replace('"','\\"')+'"' for v in
                ['-Xmx'+('512m' if role=='server' else '256m'),'-XX:ActiveProcessorCount=1','-cp',cp,classname,*extra]),encoding='utf-8')
            process,identity=scope.spawn([shutil.which('java') or 'java','@'+str(file)],environment,log,0 if role=='server' else 1)
            receipt[role+'Pid']=identity['pid'];return process
        server=spawn('server','io.rendergrid.server.diagnostics.TransferComparisonProbe',['server',str(root),run],env)
        while not (root/'server-ready.json').exists():
            if server.poll() is not None or time.monotonic()>min(deadline,started+110):raise RuntimeError('전용 서버 준비가 실패했습니다.')
            time.sleep(.1)
        client_env={k:v for k,v in env.items() if not k.startswith(('TEST_S3_','AWS_'))}
        client_env['TEST_SERVER_URL']='http://127.0.0.1:'+str(json.loads((root/'server-ready.json').read_text())['port'])
        client_class='WorkerMultipartFinalizeSmoke' if args.worker_finalize else 'WorkerMultipartSmoke' if args.worker_slice else 'MultipartServerSmoke'
        client=spawn('client','io.rendergrid.server.diagnostics.'+client_class,[str(root),run],client_env)
        while client.poll() is None:
            if time.monotonic()>deadline or generated_bytes(root)>128*1024**2:raise TimeoutError('전용 검증 예산을 넘었습니다.')
            time.sleep(.1)
        if client.returncode:raise RuntimeError('Multipart 실제 검증이 실패했습니다.')
        receipt['status']='PASS'
    except BaseException as failure:failures.append(failure);receipt['failureType']=type(failure).__name__
    finally:
        if scope:
            try:scope.close();receipt['windowsJobClosed']=True
            except BaseException as failure:failures.append(failure)
        for log in logs:
            try:log.close()
            except BaseException as failure:failures.append(failure)
        for identifier,name in reversed(ids):
            try:
                if not owned(json.loads(command(['docker','inspect',identifier]))[0],identifier,name,run):raise RuntimeError('자기 소유 자원 확인이 실패했습니다.')
                command(['docker','rm','-f',identifier]);receipt['containersRemoved'].append(name)
            except BaseException as failure:failures.append(failure)
        for file in [private,*root.glob('*.private.args')]:
            try:file.unlink()
            except BaseException as failure:failures.append(failure)
        receipt['elapsedSeconds']=time.monotonic()-started;receipt['generatedHostBytes']=generated_bytes(root)
        receipt['cleanupErrors']=[type(e).__name__ for e in failures[1:]]
        if failures:receipt['status']='FAIL'
        (root/'resource-receipt.json').write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    print(json.dumps({'runId':run,'status':receipt['status']}))
    if failures:raise BaseExceptionGroup('전용 Multipart 검증 실패',failures)


if __name__=='__main__':main()
