"""서비스 없이 자기 Windows Job에서 승인된13MiB 저널 probe를 한 번만 실행한다."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid
from compare_transfer_tiny import checked_classpath,medium_source
from exr_measurement import digest
from measure_result_storage import rss_bytes
from prepare_exr_measurement import generated_bytes,free_memory
from windows_e2e_scope import WindowsScope

ROOT=Path(__file__).resolve().parents[1]


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--parent',type=Path,required=True);parser.add_argument('--source-root',type=Path,required=True)
    parser.add_argument('--classpath-file',type=Path,required=True);parser.add_argument('--run-id',required=True)
    args=parser.parse_args();run=args.run_id
    if uuid.UUID(hex=run).hex!=run or not args.parent.is_absolute() or args.parent.resolve()!=args.parent or args.parent.is_symlink():raise ValueError('새 소유 실행 루트가 유효하지 않습니다.')
    if subprocess.check_output(['git','status','--porcelain'],cwd=ROOT,text=True).strip():raise ValueError('실행 소스가 clean이 아닙니다.')
    cp=checked_classpath(args.classpath_file);source,manifest=medium_source(args.source_root)
    if source.stat().st_size!=13685571 or digest(source)!='b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c':raise ValueError('승인된 동일 원본이 아닙니다.')
    if free_memory()<4*1024**3 or shutil.disk_usage(args.parent).free<2*1024**3:raise RuntimeError('작은 probe의 여유가 부족합니다.')
    root=args.parent/('journal-hash-'+run)
    if root.exists():raise ValueError('이전 실행 루트를 재사용하지 않습니다.')
    root.mkdir();(root/'.journal-hash-owned').write_text(run,encoding='ascii')
    tools=['scripts/measure_multipart_journal_hash.py','scripts/journal_hash_cost_classpath.init.gradle',
        'server/src/test/java/io/rendergrid/worker/MultipartJournalHashCostProbe.java','server/src/test/java/io/rendergrid/worker/JournalHashReadSensor.java']
    ledger={'runId':run,'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),
        'toolHashes':{p:digest(ROOT/p) for p in tools},'sourceManifestSha256':digest(manifest),'inputBytes':source.stat().st_size,'inputSha256':digest(source),
        'budget':{'seconds':900,'hostBytes':128*1024**2,'windowsJobBytes':3*1024**3,'heapMiB':512,'payloadLogicalReadBytes':512*1024**2},'networkServicesStarted':False}
    (root/'execution-ledger.json').write_text(json.dumps(ledger,indent=2),encoding='utf-8')
    scope=None;process=None;errors=[];started=time.monotonic();receipt={'runId':run,'status':'NOT_RUN','windowsJobClosed':False,'sampledRssPeakBytes':0,'cpuSeconds':None}
    try:
        scope=WindowsScope()
        with (root/'private-probe.log').open('wb') as log:
            arguments=['-Xmx512m','-XX:ActiveProcessorCount=1','-XX:FlightRecorderOptions=stackdepth=128','-cp',cp,'io.rendergrid.worker.MultipartJournalHashCostProbe',str(root),str(source),run]
            argfile=root/'private-probe.args';argfile.write_text('\n'.join('"'+x.replace('\\','\\\\').replace('"','\\"')+'"' for x in arguments),encoding='utf-8')
            process,identity=scope.spawn([shutil.which('java') or 'java','@'+str(argfile)],os.environ.copy(),log,0);receipt['processIdentity']=identity
            while process.poll() is None:
                receipt['sampledRssPeakBytes']=max(receipt['sampledRssPeakBytes'],rss_bytes(process))
                if time.monotonic()-started>900 or generated_bytes(root)>128*1024**2:raise TimeoutError('사전 probe 자원 상한을 넘었습니다.')
                time.sleep(.05)
            receipt['cpuSeconds']=scope.cpu_seconds(ctypes.c_void_p(int(process._handle)));receipt['exitCode']=process.returncode
            if process.returncode:raise RuntimeError('저널 probe가 실패했습니다.')
            evidence=json.loads((root/'probe-evidence.json').read_text(encoding='utf-8'))
            if evidence['outcome']!='PASS':raise RuntimeError('probe 완료 근거가 PASS가 아닙니다.')
            receipt['status']='PASS'
    except BaseException as failure:errors.append(failure);receipt['status']='FAIL';receipt['failureType']=type(failure).__name__
    finally:
        if scope:
            try:scope.close();receipt['windowsJobClosed']=True
            except BaseException as failure:errors.append(failure)
        receipt['cleanupFailureTypes']=[type(e).__name__ for e in errors if receipt.get('failureType')!=type(e).__name__]
        receipt['elapsedSeconds']=time.monotonic()-started;receipt['hostBytesAtEnd']=generated_bytes(root)
        if errors:receipt['status']='FAIL'
        (root/'resource-receipt.json').write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    if errors:raise BaseExceptionGroup('저널 probe 또는 자기 프로세스 회수 실패',errors)
    print(json.dumps({'runId':run,'status':receipt['status'],'elapsedSeconds':receipt['elapsedSeconds']}))


if __name__=='__main__':main()
