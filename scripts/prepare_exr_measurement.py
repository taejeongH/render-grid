"""새 소유 루트에서 작은 EXR 입력과 미측정이 명시된 공통 기록을 만든다."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid

from exr_measurement import digest, inspect_exr, measure, new_record, write_record, fixture_settings
from windows_e2e_scope import WindowsScope

ROOT=Path(__file__).resolve().parents[1]
MAX_BYTES=16*1024*1024


def owned_root(parent, run_id):
    if uuid.UUID(hex=run_id).hex!=run_id: raise ValueError('run ID는 소문자 UUID hex여야 합니다.')
    parent=Path(parent)
    if not parent.is_absolute() or not parent.is_dir() or parent.resolve()!=parent or parent.is_symlink():
        raise ValueError('전용 부모 경로가 유효하지 않습니다.')
    path=parent/('exr-fixture-'+run_id)
    if path.exists() or path.is_symlink():raise ValueError('기존 실행 루트는 사용하지 않습니다.')
    return path


def generated_bytes(root):
    total=0
    for path in root.rglob('*'):
        if path.is_symlink():raise ValueError('전용 루트에서 링크를 허용하지 않습니다.')
        if path.is_file():total+=path.stat().st_size
    return total


def free_memory():
    class Status(ctypes.Structure):
        _fields_=[('length',ctypes.c_ulong),('load',ctypes.c_ulong)]+[(x,ctypes.c_ulonglong) for x in
            ('totalPhysical','availablePhysical','totalPage','availablePage','totalVirtual','availableVirtual','extended')]
    status=Status();status.length=ctypes.sizeof(status)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(status)):raise ctypes.WinError()
    return status.availablePhysical


def run_child(scope, root, label, args, seconds, deadline, record, stage):
    started=time.monotonic();peak=0
    with (root/(label+'.private.log')).open('wb') as log:
        process,identity=scope.spawn(args,os.environ.copy(),log,0)
        while process.poll() is None:
            if time.monotonic()>min(deadline,started+seconds):
                measure(record,stage,'timeout_count',1);raise TimeoutError('전용 프로세스 제한 시간을 초과했습니다.')
            peak=max(peak,scope.usage()['workingSetBytes'])
            if generated_bytes(root)>MAX_BYTES:raise RuntimeError('작은 입력 파일 예산을 초과했습니다.')
            time.sleep(.05)
        measure(record,stage,'elapsed_ms',(time.monotonic()-started)*1000)
        measure(record,stage,'sampled_rss_peak_bytes',peak)
        measure(record,stage,'process_cpu_seconds',scope.cpu_seconds(ctypes.c_void_p(int(process._handle))))
        if process.returncode:raise RuntimeError('전용 프로세스 실행이 실패했습니다.')
        return {'role':label,'pid':identity['pid'],'creationFileTime':identity['creationFileTime'],'exitCode':process.returncode}


def main(arguments=None):
    parser=argparse.ArgumentParser();parser.add_argument('--blender',type=Path,required=True)
    parser.add_argument('--profile',choices=('tiny','medium'),default='tiny')
    parser.add_argument('--parent',type=Path,default=ROOT/'data');parser.add_argument('--run-id',default=uuid.uuid4().hex)
    args=parser.parse_args(arguments)
    if os.name!='nt':raise RuntimeError('이번 smoke는 기존 Windows Job 소유권 제한을 사용합니다.')
    if not args.blender.is_file():raise ValueError('Blender 실행 파일이 없습니다.')
    if shutil.disk_usage(args.parent).free<512*1024*1024 or free_memory()<4*1024**3:
        raise RuntimeError('작은 검증을 위한 디스크 또는 메모리 여유가 없습니다.')
    path=owned_root(args.parent,args.run_id);path.mkdir();(path/'.exr-fixture-owned').write_text(args.run_id,encoding='ascii')
    settings=fixture_settings(args.profile)
    config={'width':settings['resolution'],'height':settings['resolution'],'depths':settings['depths'],'profile':args.profile,'samples':1,'threads':1,'compression':settings['compression'],'maxGeneratedBytes':MAX_BYTES,
            'childSeconds':120,'totalSeconds':900,'javaHeapMiB':128,'windowsJobGiB':3,'dockerStarted':False}
    (path/'config.json').write_text(json.dumps(config,sort_keys=True),encoding='utf-8')
    commit=subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip()
    record=new_record(args.run_id,commit,digest(path/'config.json'),'0'*64)
    receipt={'runId':args.run_id,'processes':[],'windowsJobClosed':False,'cleanupErrorType':None,'failureType':None,
             'toolHashes':{name:digest(ROOT/'scripts'/name) for name in ('create_exr_fixture.py','prepare_exr_measurement.py','exr_measurement.py','ValidateExrFixture.java')}}
    scope=None;primary=None;deadline=time.monotonic()+880
    try:
        scope=WindowsScope()
        receipt['processes'].append(run_child(scope,path,'blender',[str(args.blender),'--background','--factory-startup','--disable-autoexec','--python-exit-code','20','-t','1','--python',str(ROOT/'scripts/create_exr_fixture.py'),'--',str(path),args.profile],120,deadline,record,'generation'))
        manifest=json.loads((path/'blender-manifest.json').read_text(encoding='utf-8'))
        inputs=[];hash_time=0
        for item in manifest['inputs']:
            file=path/item['logicalPath']
            if file.parent!=path or file.is_symlink() or not file.is_file() or file.stat().st_size>MAX_BYTES:raise ValueError('입력 경로 또는 크기가 유효하지 않습니다.')
            item['header']=inspect_exr(file);item['physicalFileBytes']=file.stat().st_size
            if item['physicalFileBytes']<settings['minimumFileBytes']:raise ValueError('고정 프로필의 실제 파일이 목표 최소 크기에 미달했습니다. 자동 확대하지 않습니다.')
            started=time.monotonic();item['sha256']=digest(file);hash_time+=time.monotonic()-started
            channels=item['header']['channels']
            if not any('Energy' in c['name'] for c in channels) or not any('Depth' in c['name'] for c in channels):raise ValueError('요청한 AOV 또는 깊이 패스가 없습니다.')
            inputs.append(file)
        measure(record,'hash','elapsed_ms',hash_time*1000)
        (path/'input-manifest.json').write_text(json.dumps(manifest,indent=2),encoding='utf-8')
        record['manifestSha256']=digest(path/'input-manifest.json')
        receipt['processes'].append(run_child(scope,path,'java-validator',[shutil.which('java') or 'java','-Xmx128m','-cp',str(ROOT/'output-validation/build/classes/java/main'),str(ROOT/'scripts/ValidateExrFixture.java'),*[str(f) for f in inputs]],45,deadline,record,'preflight'))
        record['outcome']='PASS'
    except BaseException as failure:
        primary=failure;receipt['failureType']=type(failure).__name__;record['outcome']='FAIL';raise
    finally:
        try:
            if scope is not None:scope.close();receipt['windowsJobClosed']=True
        except BaseException as cleanup:
            receipt['cleanupErrorType']=type(cleanup).__name__;record['outcome']='FAIL'
            if primary is not None:raise BaseExceptionGroup('원래 실패와 전용 자원 정리 실패',[primary,cleanup])
            raise
        finally:
            receipt['generatedBytesAtEnd']=generated_bytes(path)
            (path/'resource-receipt.json').write_text(json.dumps(receipt,indent=2),encoding='utf-8')
            write_record(record,path)
    print(json.dumps({'runId':args.run_id,'outcome':record['outcome'],'files':len(inputs)}))


if __name__=='__main__':main()
