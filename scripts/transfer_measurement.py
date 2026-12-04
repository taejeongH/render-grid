"""v1 입력 기록과 분리된 v2 전송 관측 형식이다. 없는 센서는 null로 남긴다."""
from contextlib import contextmanager
import csv
import json
import math
import re
import time

ACTORS=('CLIENT','SERVER','STORAGE','HOST')
STAGES=('preparation','local_validation','hash','journal','part_plan','authorize','upload','verify','finalize_adopt','reader','route_total')
UNITS={'elapsed_ms':'ms','process_cpu_seconds':'s','sampled_rss_peak_bytes':'bytes','heap_used_bytes':'bytes',
       'wire_bytes':'bytes','physical_disk_bytes':'bytes','successful_payload_bytes':'bytes','application_retries':'count',
       'container_cpu_seconds':'s','container_memory_current_bytes':'bytes'}


def record(run,commit,config_hash,manifest_hash,route):
    if not re.fullmatch('[a-f0-9]{32}',run) or not re.fullmatch('[a-f0-9]{40}',commit):raise ValueError('실행 식별자가 유효하지 않습니다.')
    if any(not re.fullmatch('[a-f0-9]{64}',h) for h in (config_hash,manifest_hash)):raise ValueError('근거 해시가 유효하지 않습니다.')
    if route not in ('HTTP_DISK','S3_PUT','S3_MULTIPART'):raise ValueError('이번 관측 경로가 유효하지 않습니다.')
    return {'schemaVersion':2,'runId':run,'commit':commit,'configSha256':config_hash,'manifestSha256':manifest_hash,
            'route':route,'warmup':False,'environment':{'topology':'LOCAL_LOOPBACK','serverClientSameJvm':False,
            'workerApplication':False,'workerApiClient':True,'database':'POSTGRESQL_17','storage':'SEAWEEDFS_4_55'},
            'outcome':'NOT_RUN','lastStage':None,'failureType':None,'rows':[]}


def row(actor,stage,metric,value=None,reason='NO_SENSOR'):
    if actor not in ACTORS or stage not in STAGES or metric not in UNITS:raise ValueError('측정 범위 또는 단위가 유효하지 않습니다.')
    if value is not None and (type(value) not in (int,float) or not math.isfinite(value) or value<0):raise ValueError('측정값이 유효하지 않습니다.')
    if value is None and reason not in ('NO_SENSOR','NOT_EXECUTED','NOT_APPLICABLE'):raise ValueError('미측정 사유가 유효하지 않습니다.')
    return {'actor':actor,'stage':stage,'metric':metric,'unit':UNITS[metric],
            'status':'UNMEASURED' if value is None else 'MEASURED','value':value,'reason':reason if value is None else None}


@contextmanager
def stage(result,name,sensor,clock=time.perf_counter_ns):
    # 원래 실패를 다시 던지되 종료 시각과 마지막 관측값은 반드시 남긴다.
    result['lastStage']=name;started=clock();primary=None
    try:yield
    except BaseException as failure:
        primary=failure;result['outcome']='FAIL';result['failureType']=type(failure).__name__;raise
    finally:
        result['rows'].append(row('CLIENT',name,'elapsed_ms',(clock()-started)/1e6))
        try:result['rows'].extend(sensor(name))
        except BaseException as observation:
            if primary is not None:raise BaseExceptionGroup('원래 실패와 관측 실패',[primary,observation])
            raise


def write(result,path):
    allowed={'schemaVersion','runId','commit','configSha256','manifestSha256','route','warmup','environment','outcome','lastStage','failureType','rows'}
    if set(result)!=allowed or result['schemaVersion']!=2:raise ValueError('v2 공개 필드가 유효하지 않습니다.')
    canonical=record(result['runId'],result['commit'],result['configSha256'],result['manifestSha256'],result['route'])
    environment=dict(result['environment']);sample=environment.pop('sample',None)
    if sample is not None and (set(sample)!={'sampleId','block','sequenceIndex','serverCpuIntervalStartUtc','serverCpuIntervalEndUtc'}
            or not re.fullmatch('(b[1-3]|w0)-(HTTP_DISK|S3_PUT|S3_MULTIPART)',sample['sampleId'])
            or sample['block'] not in (0,1,2,3) or sample['sequenceIndex'] not in range(1,13)
            or any(not re.fullmatch(r'[0-9TZ:.+\-]+',sample[key]) for key in ('serverCpuIntervalStartUtc','serverCpuIntervalEndUtc'))):
        raise ValueError('대응 표본 식별자가 유효하지 않습니다.')
    if sample is not None and (sample['sampleId'].startswith('w0-') != result['warmup'] or (sample['block']==0)!=result['warmup']):
        raise ValueError('warmup 표본과 블록이 다릅니다.')
    if environment!=canonical['environment'] or type(result['warmup']) is not bool:
        raise ValueError('검토되지 않은 실행 환경 필드입니다.')
    if result['outcome'] not in ('NOT_RUN','PASS','FAIL','BLOCKED') or result['lastStage'] not in (*STAGES,None):
        raise ValueError('실행 결과 또는 단계가 유효하지 않습니다.')
    if result['failureType'] is not None and not re.fullmatch('[A-Za-z_$][A-Za-z0-9_$]{0,95}',result['failureType']):
        raise ValueError('공개 오류 유형이 유효하지 않습니다.')
    seen=set()
    for item in result['rows']:
        expected=row(item['actor'],item['stage'],item['metric'],item['value'],item['reason'])
        if item!=expected:raise ValueError('측정 행이 유효하지 않습니다.')
        identity=(item['actor'],item['stage'],item['metric'])
        if identity in seen:raise ValueError('측정 행이 중복됐습니다.')
        seen.add(identity)
    path.write_text(json.dumps(result,indent=2),encoding='utf-8')
    with path.with_suffix('.csv').open('w',newline='',encoding='utf-8') as stream:
        fields=('actor','stage','metric','unit','status','value','reason')
        prefix={key:sample[key] for key in ('sampleId','block','sequenceIndex')} if sample else {}
        writer=csv.DictWriter(stream,fieldnames=(*prefix,*fields));writer.writeheader();writer.writerows({**prefix,**r} for r in result['rows'])
