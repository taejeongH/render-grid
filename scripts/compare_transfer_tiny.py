"""새 전용 PG/S3와 별도 서버·클라이언트 JVM에서 tiny EXR 한 쌍만 전송한다."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import time
import uuid
import zipfile
import statistics
from datetime import datetime,timezone

from exr_measurement import digest,inspect_exr
from measure_result_storage import rss_bytes
from prepare_exr_measurement import free_memory, generated_bytes
from transfer_measurement import record,row,write,STAGES,UNITS
from verify_result_recovery import free_port
from verify_seaweedfs_s3_145 import IMAGE,command
from windows_e2e_scope import WindowsScope

ROOT=Path(__file__).resolve().parents[1]
SOURCE_RUN='1b2fa2fba83d4017b329a4a1ff298d08'
SOURCE_SHA='6e865623c196d67d8582b4b0994cfe31300df91f49a29fddbcf274a6d571607d'
LIMIT=128*1024*1024


def completion_status(errors, before_cleanup):
    return {'status':'FAIL' if errors else 'PASS','cleanupFailureTypes':[type(e).__name__ for e in errors[before_cleanup:]]}


def checked_classpath(file):
    value=Path(file).read_text(encoding='utf-8').strip()
    jars=[Path(item) for item in value.split(os.pathsep) if item.endswith('.jar')]
    if not jars or any(not jar.is_file() for jar in jars):raise ValueError('실행 클래스패스 JAR가 누락됐습니다. 준비 빌드를 먼저 실행해야 합니다.')
    validator=[jar for jar in jars if jar.name.startswith('output-validation-')]
    if not validator:raise ValueError('공통 검증기 JAR 경로가 없습니다.')
    for jar in validator:
        with zipfile.ZipFile(jar) as archive:
            if 'io/rendergrid/validation/InvalidOutputFormatException.class' not in archive.namelist():
                raise ValueError('공통 검증기 실행 클래스가 누락됐습니다.')
    return value


def owned(info,identifier,name,run):
    labels=info.get('Config',{}).get('Labels',{})
    return (info.get('Id')==identifier and info.get('Name')=='/'+name and labels.get('io.rendergrid.issue')=='134'
        and labels.get('io.rendergrid.run')==run and labels.get('io.rendergrid.disposable')=='true'
        and all(m.get('Type')!='volume' for m in info.get('Mounts',[])))


def source_file(base):
    root=base/('exr-fixture-'+SOURCE_RUN)
    if root.is_symlink() or root.resolve()!=root or (root/'.exr-fixture-owned').read_text()!=SOURCE_RUN:raise ValueError('기존 자기 입력 소유권이 다릅니다.')
    file=root/'fixture-32.exr'
    if file.is_symlink() or file.stat().st_size!=13251 or digest(file)!=SOURCE_SHA:raise ValueError('승인된 tiny 원본과 다릅니다.')
    return file,root/'input-manifest.json'


def medium_source(root):
    if not root.is_absolute() or root.resolve()!=root or root.is_symlink() or not root.name.startswith('exr-fixture-'):
        raise ValueError('새 소유 입력 루트가 유효하지 않습니다.')
    run=root.name.removeprefix('exr-fixture-')
    if uuid.UUID(hex=run).hex!=run or (root/'.exr-fixture-owned').read_text()!=run:raise ValueError('새 입력 소유권 표식이 다릅니다.')
    manifest=root/'input-manifest.json';metadata=json.loads(manifest.read_text(encoding='utf-8'))
    if metadata.get('profile')!='medium' or len(metadata['inputs'])!=1:raise ValueError('고정 중간 프로필만 사용할 수 있습니다.')
    item=metadata['inputs'][0];name=item['logicalPath']
    if Path(name).name!=name:raise ValueError('입력 상대 이름이 유효하지 않습니다.')
    file=root/name
    if file.is_symlink() or not file.is_file() or not 1024**2<=file.stat().st_size<=16*1024**2 or digest(file)!=item['sha256']:
        raise ValueError('실제 중간 파일 크기 또는 해시가 다릅니다.')
    if item['width']!=512 or item['height']!=512 or item['requestedCompression']!='NONE' or item['requestedDepth']!='32':
        raise ValueError('사전에 고정한 중간 입력 설정과 다릅니다.')
    header=inspect_exr(file)
    if len(header['parts'])!=5 or len(header['channels'])!=13 or any(p['compressionCode']!=0 or p['dataWindow']!=[0,0,511,511] for p in header['parts']) or any(c['pixelType']!='FLOAT' for c in header['channels']):
        raise ValueError('실제 EXR 헤더가 고정한 중간 입력과 다릅니다.')
    return file,manifest


def paired_sequence(blocks):
    if blocks not in (1,3):raise ValueError('승인된 블록 수가 아닙니다.')
    return [(block,route) for block in range(1,blocks+1) for route in
            (['HTTP_DISK','S3_PUT'] if block%2 else ['S3_PUT','HTTP_DISK'])]


def paired_summary(samples):
    indexed={(s['block'],s['route']):s['metrics'] for s in samples}
    if len(indexed)!=6 or len(samples)!=6 or set(indexed)!={(b,r) for b,r in paired_sequence(3)}:
        raise ValueError('세 대응 블록이 완성되지 않았습니다.')
    result={'blocks':3,'p95Computed':False,'pairedDifferenceDefinition':'S3_MINUS_HTTP','metrics':{}}
    for metric in indexed[(1,'HTTP_DISK')]:
        values={route:[indexed[(b,route)][metric] for b in (1,2,3)] for route in ('HTTP_DISK','S3_PUT')}
        values['pairedS3MinusHttp']=[values['S3_PUT'][i]-values['HTTP_DISK'][i] for i in range(3)]
        result['metrics'][metric]={name:{'n':3,'values':v,'median':statistics.median(v),'min':min(v),'max':max(v)} for name,v in values.items()}
    return result


def three_arm_sequence():
    routes=('HTTP_DISK','S3_PUT','S3_MULTIPART')
    return [(0,r) for r in routes]+[(b,r) for b,order in enumerate((routes,routes[1:]+routes[:1],routes[2:]+routes[:2]),1) for r in order]


def three_arm_summary(samples):
    measured=[s for s in samples if s['block']!=0]
    indexed={(s['block'],s['route']):s['metrics'] for s in measured}
    expected={(b,r) for b,r in three_arm_sequence() if b!=0}
    if len(measured)!=9 or set(indexed)!=expected:raise ValueError('세 경로의 고정 대응 블록이 완성되지 않았습니다.')
    result={'blocks':3,'warmupsExcluded':3,'p95Computed':False,'metrics':{}}
    for metric in indexed[(1,'HTTP_DISK')]:
        values={r:[indexed[(b,r)][metric] for b in (1,2,3)] for r in ('HTTP_DISK','S3_PUT','S3_MULTIPART')}
        for label,left,right in [('C_MINUS_A','S3_MULTIPART','HTTP_DISK'),('C_MINUS_B','S3_MULTIPART','S3_PUT'),('B_MINUS_A','S3_PUT','HTTP_DISK')]:
            values[label]=[a-b for a,b in zip(values[left],values[right])]
        result['metrics'][metric]={label:{'n':3,'values':v,'median':statistics.median(v),'min':min(v),'max':max(v)} for label,v in values.items()}
    return result


def parse_container_counters(text):
    cpu=None;memory=None
    for line in text.splitlines():
        parts=line.split()
        if len(parts)==2 and parts[0]=='usage_usec':cpu=int(parts[1])/1e6
        if len(parts)==2 and parts[0]=='memory_current':memory=int(parts[1])
    if cpu is None or memory is None or cpu<0 or memory<0:raise ValueError('cgroup v2 관측 필드가 없습니다.')
    return {'cpuSeconds':cpu,'memoryCurrentBytes':memory}


def storage_snapshot(identifier):
    # 자기 컨테이너 cgroup의 누적 CPU와 메모리 current다. RSS나 S3 요청만의 CPU가 아니다.
    captured=datetime.now(timezone.utc).isoformat()
    try:
        values=parse_container_counters(command(['docker','exec',identifier,'sh','-c',
            'cat /sys/fs/cgroup/cpu.stat; printf "memory_current "; cat /sys/fs/cgroup/memory.current'],timeout=3))
        return {'capturedAtUtc':captured,'status':'MEASURED',**values}
    except Exception as failure:
        return {'capturedAtUtc':captured,'status':'UNMEASURED','failureType':type(failure).__name__,'cpuSeconds':None,'memoryCurrentBytes':None}


def schema_result(run,commit,root,route,raw,observed):
    result=record(run,commit,digest(root/'config.json'),digest(root/'input-manifest.json'),route)
    result.update(outcome=raw.get('outcome','FAIL'),lastStage=raw.get('lastStage'),failureType=raw.get('failureType'))
    if 'sample' in observed:result['environment']['sample']=observed['sample']
    result['warmup']=observed.get('sample',{}).get('block')==0
    for event in raw.get('rows',[]):
        stage=event['stage']
        result['rows'].extend([row('CLIENT',stage,'elapsed_ms',event['elapsedMs']),
            row('CLIENT',stage,'process_cpu_seconds',event['clientCpuSeconds']),row('CLIENT',stage,'heap_used_bytes',event['clientHeapUsedAtEnd'])])
    for actor in ('SERVER','CLIENT'):
        result['rows'].extend([row(actor,'route_total','process_cpu_seconds',observed[actor]['cpuSeconds']),
            row(actor,'route_total','sampled_rss_peak_bytes',observed[actor]['rssPeakBytes'])])
    result['rows'].append(row('CLIENT','route_total','elapsed_ms',observed['elapsedMs']))
    if 'storageBefore' in observed:
        before,after=observed['storageBefore'],observed['storageAfter']
        delta=after['cpuSeconds']-before['cpuSeconds'] if before['cpuSeconds'] is not None and after['cpuSeconds'] is not None else None
        result['rows'].append(row('STORAGE','route_total','container_cpu_seconds',delta))
        result['rows'].append(row('STORAGE','route_total','container_memory_current_bytes',after['memoryCurrentBytes']))
    result['rows'].append(row('CLIENT','upload','successful_payload_bytes',raw.get('successfulUploadPayloadBytes'),reason='NOT_EXECUTED'))
    # 해석 가능한 성공 payload와 실제 NIC 전송량을 섞지 않는다. 실패 body 전송량은 추측하지 않는다.
    result['rows'].append(row('CLIENT','route_total','application_retries',0))
    existing={(r['actor'],r['stage'],r['metric']) for r in result['rows']}
    for actor in ('CLIENT','SERVER','STORAGE'):
        for stage in STAGES:
            for metric in UNITS:
                if (actor,stage,metric) not in existing:result['rows'].append(row(actor,stage,metric))
    return result


def main(arguments=None):
    parser=argparse.ArgumentParser();parser.add_argument('--run-id',default=uuid.uuid4().hex)
    parser.add_argument('--parent',type=Path,required=True);parser.add_argument('--classpath-file',type=Path,required=True)
    parser.add_argument('--source-root',type=Path);parser.add_argument('--blocks',type=int,choices=(1,3),default=1)
    parser.add_argument('--server-spans',action='store_true')
    parser.add_argument('--three-arm',action='store_true')
    args=parser.parse_args(arguments);run=args.run_id
    cp=checked_classpath(args.classpath_file)
    if uuid.UUID(hex=run).hex!=run or not args.parent.is_absolute() or args.parent.resolve()!=args.parent:raise ValueError('전용 루트 식별자가 유효하지 않습니다.')
    if shutil.disk_usage(args.parent).free<2*1024**3 or free_memory()<5*1024**3:raise RuntimeError('전용 실측 여유가 부족합니다.')
    source,manifest=medium_source(args.source_root) if args.source_root else source_file(args.parent)
    sequence=three_arm_sequence() if args.three_arm else paired_sequence(args.blocks)
    if args.three_arm and (args.source_root is None or not args.server_spans):raise ValueError('세 경로 비교는 고정 중간 입력과 서버 계측이 필요합니다.')
    if args.three_arm and (source.stat().st_size!=13685571 or digest(source)!='b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c'):
        raise ValueError('승인된 동일 EXR 바이트가 아닙니다.')
    if args.blocks==3 and args.source_root is None:raise ValueError('중간 비교는 고정된 새 입력 manifest가 필요합니다.')
    root=args.parent/('transfer-compare-'+run)
    if root.exists():raise ValueError('기존 실행 루트는 재사용하지 않습니다.')
    root.mkdir();(root/'.transfer-compare-owned').write_text(run,encoding='ascii')
    shutil.copyfile(source,root/'input.exr');shutil.copyfile(manifest,root/'input-manifest.json')
    config={'routes':['HTTP_DISK','S3_PUT','S3_MULTIPART'] if args.three_arm else ['HTTP_DISK','S3_PUT'],'sequence':[{'block':b,'route':r,'warmup':b==0} for b,r in sequence],'repeats':3 if args.three_arm else args.blocks,'warmup':args.three_arm,'inputSha256':digest(source),'inputBytes':source.stat().st_size,
            'workerApplication':False,'serverClientSameJvm':False,'serverSpans':args.server_spans,'pollMillis':50,'budgetSeconds':900,'maxHostFilesBytes':LIMIT,
            'pgMemoryMiB':512,'s3MemoryMiB':768,'serverHeapMiB':512,'clientHeapMiB':256,'putTimeoutSeconds':5,'connectTimeoutSeconds':5}
    (root/'config.json').write_text(json.dumps(config,sort_keys=True),encoding='utf-8')
    commit=subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip()
    access,secret,password,token=[secrets.token_hex(24) for _ in range(4)]
    credentials=root/'private-s3.json';credentials.write_text(json.dumps({'identities':[{'name':'owned-tiny','credentials':[{'accessKey':access,'secretKey':secret}],
        'actions':['Admin','Read','List','Write']}]}),encoding='utf-8')
    pg_port,s3_port=free_port(),free_port();ids=[];scope=None;errors=[];started=time.monotonic();deadline=started+(600 if args.blocks==3 else 870)
    receipt={'runId':run,'containersRemoved':[],'windowsJobClosed':False,'credentialsRemoved':False,'failureType':None,'clientObservations':{}}
    receipt['executionCommit']=commit
    receipt['toolHashes']={p:digest(ROOT/p) for p in ('scripts/compare_transfer_tiny.py','scripts/transfer_measurement.py','server/src/test/java/io/rendergrid/server/diagnostics/TransferComparisonProbe.java')}
    if args.server_spans:
        for name in ('TransferServerSpans.java','TransferSpanCollector.java'):
            relative='server/src/test/java/io/rendergrid/server/diagnostics/'+name
            receipt['toolHashes'][relative]=digest(ROOT/relative)
    (root/'execution-ledger.json').write_text(json.dumps({'runId':run,'commit':commit,'toolHashes':receipt['toolHashes'],'inputSha256':digest(source),'inputBytes':source.stat().st_size},indent=2),encoding='utf-8')
    environment={**os.environ,'TEST_DB_URL':f'jdbc:postgresql://127.0.0.1:{pg_port}/rendergrid','TEST_DB_PASSWORD':password,
        'INTERNAL_API_TOKEN':token,'TEST_S3_ENDPOINT':f'http://127.0.0.1:{s3_port}','TEST_S3_BUCKET':'comparison-'+run,
        'TEST_S3_ACCESS_KEY':access,'TEST_S3_SECRET_KEY':secret}
    if args.server_spans:environment['TEST_SERVER_SPANS']='true'
    if args.three_arm:environment['TEST_THREE_ARM']='true'
    logs=[];samples=[]
    try:
        for role,image,options in [('pg','postgres:17-alpine',['--memory','512m','--tmpfs','/var/lib/postgresql/data:rw,size=192m','-p',f'127.0.0.1:{pg_port}:5432','-e','POSTGRES_USER=rendergrid','-e',f'POSTGRES_PASSWORD={password}','-e','POSTGRES_DB=rendergrid']),
            ('s3',IMAGE,['--memory','768m','--tmpfs','/data:rw,size=256m','--tmpfs','/tmp:rw,size=16m','-p',f'127.0.0.1:{s3_port}:8333','--mount',f'type=bind,source={credentials},target=/config/s3.json,readonly'])]:
            name='rendergrid-transfer-tiny-'+role+'-'+run
            identifier=command(['docker','create','--pull','never','--name',name,'--cpus','1','--pids-limit','128',
                '--label','io.rendergrid.issue=134','--label','io.rendergrid.run='+run,'--label','io.rendergrid.disposable=true',*options,image,
                *(['mini','-dir=/data','-ip=127.0.0.1','-ip.bind=0.0.0.0','-s3.config=/config/s3.json','-volume.max=2','-master.volumeSizeLimitMB=64'] if role=='s3' else [])])
            ids.append((identifier,name))
            if not owned(json.loads(command(['docker','inspect',identifier]))[0],identifier,name,run):raise RuntimeError('새 컨테이너 소유권이 다릅니다.')
            command(['docker','start',identifier])
        for _ in range(60):
            probe=subprocess.run(['docker','exec',ids[0][0],'pg_isready','-U','rendergrid'],capture_output=True,timeout=5)
            if probe.returncode==0:break
            time.sleep(.5)
        else:raise RuntimeError('새 DB가 준비되지 않았습니다.')
        scope=WindowsScope()
        def spawn(role,mode,env,extra=()):
            log=(root/('private-'+role+'.log')).open('wb');logs.append(log)
            argsfile=root/(role+'.private.args');argsfile.write_text('\n'.join('"'+x.replace('\\','\\\\').replace('"','\\"')+'"' for x in
                ['-Xmx'+('512m' if mode=='server' else '256m'),'-XX:ActiveProcessorCount=1','-cp',cp,'io.rendergrid.server.diagnostics.TransferComparisonProbe',mode,str(root),run,*extra]),encoding='utf-8')
            process,identity=scope.spawn([shutil.which('java') or 'java','@'+str(argsfile)],env,log,0 if mode=='server' else 1)
            receipt[role+'Pid']=identity['pid'];return process
        server=spawn('server','server',environment)
        while not (root/'server-ready.json').exists():
            if server.poll() is not None or time.monotonic()>min(deadline,started+100):raise RuntimeError('전용 서버 준비 실패입니다.')
            time.sleep(.1)
        ready=json.loads((root/'server-ready.json').read_text());client_env={k:v for k,v in environment.items() if not k.startswith(('TEST_S3_','AWS_'))}
        client_env['TEST_SERVER_URL']='http://127.0.0.1:'+str(ready['port'])
        for sequence_index,(block,route) in enumerate(sequence,1):
            sample_id=f'{"w0" if block==0 else "b"+str(block)}-{route}' if args.three_arm else f'b{block}-{route}' if args.blocks==3 else route
            if args.three_arm:
                # 자기 tmpfs만 조회한다. 내부 증폭을 추정하지 않고 다음 최대 입력 두 벌과 여유16MiB를 요구한다.
                free=int(command(['docker','exec',ids[1][0],'sh','-c','df -k /data | tail -1 | awk \'{print $4}\''],timeout=3).strip())*1024
                receipt.setdefault('storageFreeBeforeRoute',[]).append({'sampleId':sample_id,'freeBytes':free})
                if free<2*source.stat().st_size+16*1024**2:raise RuntimeError('고정 표본을 안전하게 계속할 저장소 여유가 부족합니다.')
            if args.server_spans:(root/'active-sample.json').write_text(json.dumps({'sampleId':sample_id}),encoding='utf-8')
            storage_before=storage_snapshot(ids[1][0]) if args.blocks==3 or args.three_arm else None
            interval_start=datetime.now(timezone.utc).isoformat()
            begin=time.perf_counter_ns();server_cpu=scope.cpu_seconds(ctypes.c_void_p(int(server._handle)));peaks={'SERVER':0,'CLIENT':0}
            client=spawn('client-'+sample_id,'client',client_env,(route,sample_id));observed=None
            try:
                while client.poll() is None:
                    peaks['SERVER']=max(peaks['SERVER'],rss_bytes(server));peaks['CLIENT']=max(peaks['CLIENT'],rss_bytes(client))
                    if time.monotonic()>deadline or generated_bytes(root)>LIMIT:raise TimeoutError('전용 tiny 실행 예산을 넘었습니다.')
                    time.sleep(.05)
                if client.returncode:raise RuntimeError('제품 전송 클라이언트가 실패했습니다.')
            finally:
                observed={'SERVER':{'cpuSeconds':scope.cpu_seconds(ctypes.c_void_p(int(server._handle)))-server_cpu,'rssPeakBytes':peaks['SERVER']},
                          'CLIENT':{'cpuSeconds':scope.cpu_seconds(ctypes.c_void_p(int(client._handle))),'rssPeakBytes':peaks['CLIENT']},'elapsedMs':(time.perf_counter_ns()-begin)/1e6}
                interval_end=datetime.now(timezone.utc).isoformat()
                if args.blocks==3 or args.three_arm:
                    observed['sample']={'sampleId':sample_id,'block':block,'sequenceIndex':sequence_index,'serverCpuIntervalStartUtc':interval_start,'serverCpuIntervalEndUtc':interval_end}
                    observed['storageBefore']=storage_before;observed['storageAfter']=storage_snapshot(ids[1][0])
                receipt['clientObservations'][sample_id]=observed
                rawfile=root/('client-'+sample_id+'.json');raw=json.loads(rawfile.read_text()) if rawfile.exists() else {'outcome':'FAIL','failureType':'CLIENT_EVIDENCE_MISSING'}
                write(schema_result(run,commit,root,route,raw,observed),root/('measurement-'+sample_id+'.json'))
                if args.server_spans:
                    (root/'flush-spans').write_text(sample_id,encoding='utf-8');flush_deadline=time.monotonic()+3
                    while time.monotonic()<flush_deadline:
                        done=root/'flushed-spans.json'
                        if done.exists() and json.loads(done.read_text())['sampleId']==sample_id:break
                        time.sleep(.05)
                    else:raise RuntimeError('서버 span 증거 flush를 확인하지 못했습니다.')
                    if json.loads((root/'server-spans.json').read_text())['droppedRows']!=0:raise RuntimeError('서버 span 용량을 넘었습니다.')
                if (args.blocks==3 or args.three_arm) and raw.get('outcome')=='PASS':
                    events={e['stage']:e['elapsedMs'] for e in raw['rows']}
                    samples.append({'block':block,'route':route,'metrics':{'routeTotalMs':observed['elapsedMs'],'uploadMs':events['upload'],
                        'submissionCallSumMs':sum(events.get(s,0) for s in ('authorize','upload','verify','finalize_adopt')),
                        'serverCpuSeconds':observed['SERVER']['cpuSeconds'],'clientCpuSeconds':observed['CLIENT']['cpuSeconds'],
                        'serverSampledRssPeakBytes':observed['SERVER']['rssPeakBytes']}})
        if args.three_arm:(root/'paired-summary.json').write_text(json.dumps(three_arm_summary(samples),indent=2),encoding='utf-8')
        elif args.blocks==3:(root/'paired-summary.json').write_text(json.dumps(paired_summary(samples),indent=2),encoding='utf-8')
        receipt['status']='PASS'
    except BaseException as failure:errors.append(failure);receipt['failureType']=type(failure).__name__;receipt['status']='FAIL'
    finally:
        before_cleanup=len(errors)
        if scope:
            try:scope.close();receipt['windowsJobClosed']=True
            except BaseException as failure:errors.append(failure)
        for log in logs:
            try:log.close()
            except BaseException as failure:errors.append(failure)
        for identifier,name in reversed(ids):
            try:
                if not owned(json.loads(command(['docker','inspect',identifier]))[0],identifier,name,run):raise RuntimeError('기존 자원은 회수하지 않습니다.')
                command(['docker','rm','-f',identifier]);receipt['containersRemoved'].append(identifier)
            except BaseException as failure:errors.append(failure)
        try:credentials.unlink();receipt['credentialsRemoved']=True
        except BaseException as failure:errors.append(failure)
        receipt['elapsedSeconds']=time.monotonic()-started;receipt.update(completion_status(errors,before_cleanup))
        (root/'resource-receipt.json').write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    if errors:raise BaseExceptionGroup('tiny 비교 또는 소유 자원 회수 실패',errors)
    print(json.dumps({'runId':run,'status':receipt['status'],'elapsedSeconds':receipt['elapsedSeconds']}))


if __name__=='__main__':main()
