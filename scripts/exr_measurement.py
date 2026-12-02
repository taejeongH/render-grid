"""전송 실험의 공개 허용 필드와 작은 EXR 헤더만 다룬다. 전송은 실행하지 않는다."""
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import struct

STAGES = ('generation', 'preflight', 'hash', 'authorize', 'transfer', 'verify', 'finalize_adopt', 'reader')
METRICS = {'elapsed_ms': 'ms', 'process_cpu_seconds': 's', 'sampled_rss_peak_bytes': 'bytes',
           'heap_peak_bytes': 'bytes', 'network_bytes': 'bytes', 'actual_body_bytes': 'bytes',
           'retry_count': 'count', 'timeout_count': 'count', 'disk_physical_bytes': 'bytes'}
STATUSES = ('MEASURED', 'UNMEASURED', 'UNSUPPORTED')


def fixture_settings(profile):
    if profile=='tiny':return {'resolution':32,'depths':['16','32'],'minimumFileBytes':1,'compression':'ZIP'}
    if profile=='medium':return {'resolution':512,'depths':['32'],'minimumFileBytes':1024*1024,'compression':'NONE'}
    raise ValueError('승인된 입력 프로필이 아닙니다.')


def digest(path):
    value = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(65536), b''):
            value.update(block)
    return value.hexdigest()


def inspect_exr(path):
    # 헤더 목록 관측일 뿐 chunk·픽셀 검증은 공통 Java 검증기와 Blender가 담당한다.
    with Path(path).open('rb') as stream:
        if stream.read(4) != struct.pack('<I', 20000630):
            raise ValueError('EXR 서명이 없습니다.')
        version = struct.unpack('<I', stream.read(4))[0]
        def string():
            result = bytearray()
            while True:
                item = stream.read(1)
                if not item or len(result) > 255:
                    raise ValueError('잘리거나 너무 긴 EXR 헤더입니다.')
                if item == b'\0': return result.decode('ascii')
                result.extend(item)
        parts=[]
        while True:
            attrs={}
            while True:
                name=string()
                if not name:break
                kind=string();size_bytes=stream.read(4)
                if len(size_bytes)!=4:raise ValueError('EXR 속성 크기가 없습니다.')
                size=struct.unpack('<I',size_bytes)[0]
                if size>1024*1024:raise ValueError('EXR 헤더 관측 상한을 넘었습니다.')
                value=stream.read(size)
                if len(value)!=size:raise ValueError('EXR 속성이 잘렸습니다.')
                attrs[name]=(kind,value)
            parts.append(attrs)
            if len(parts)>64:raise ValueError('EXR part 관측 상한을 넘었습니다.')
            if not (version & 0x1000):break
            next_byte=stream.read(1)
            if next_byte==b'\0':break
            if not next_byte:raise ValueError('EXR part 목록이 잘렸습니다.')
            stream.seek(-1,1)
        all_channels=[];part_records=[]
        for attrs in parts:
            channels = parse_channels(attrs['channels'][1])
            all_channels.extend(channels)
            part_records.append({'partName':attrs.get('name',('string',b''))[1].decode('ascii'),
                'channels':channels,'compressionCode':attrs['compression'][1][0],
                'dataWindow':list(struct.unpack('<iiii',attrs['dataWindow'][1]))})
        return {'exrVersionField':version,'parts':part_records,'channels':all_channels,
                'compressionCode':part_records[0]['compressionCode'],'dataWindow':part_records[0]['dataWindow']}


def parse_channels(data):
        channels = []
        offset = 0
        while offset < len(data) and data[offset] != 0:
            end = data.index(0, offset)
            name = data[offset:end].decode('ascii'); offset = end + 1
            if len(data) - offset < 16: raise ValueError('EXR 채널이 잘렸습니다.')
            pixel_type, linear, xs, ys = struct.unpack_from('<iB3xii', data, offset); offset += 16
            channels.append({'name': name, 'pixelType': {0: 'UINT', 1: 'HALF', 2: 'FLOAT'}.get(pixel_type, 'UNKNOWN'),
                             'xSampling': xs, 'ySampling': ys})
        return channels


def new_record(run_id, commit, config_hash, manifest_hash):
    if not re.fullmatch('[a-f0-9]{32}', run_id): raise ValueError('run ID가 유효하지 않습니다.')
    if not re.fullmatch('[a-f0-9]{40}', commit): raise ValueError('commit이 유효하지 않습니다.')
    if not all(re.fullmatch('[a-f0-9]{64}', h) for h in (config_hash, manifest_hash)):
        raise ValueError('설정 또는 manifest 해시가 유효하지 않습니다.')
    return {'schemaVersion': 1, 'runId': run_id, 'commit': commit, 'configSha256': config_hash,
            'manifestSha256': manifest_hash, 'route': 'FIXTURE_ONLY', 'warmup': False,
            'environment': {'topology': 'LOCAL_FIXTURE_ONLY', 'productionServicesStarted': False},
            'outcome': 'NOT_RUN', 'rows': [
                {'stage': stage, 'metric': metric, 'unit': unit, 'scope': 'OWN_CHILD_PROCESS' if metric.startswith('process_') or metric.startswith('sampled_') else 'STAGE',
                 'status': 'UNMEASURED', 'value': None, 'reason': 'NOT_EXECUTED'}
                for stage in STAGES for metric, unit in METRICS.items()]}


def measure(record, stage, metric, value):
    if isinstance(value, bool) or not isinstance(value, (float, int)) or not math.isfinite(value) or value < 0:
        raise ValueError('측정값은 유한한 음수 아닌 수여야 합니다.')
    row = next(r for r in record['rows'] if r['stage'] == stage and r['metric'] == metric)
    row.update(status='MEASURED', value=value, reason=None)


def write_record(record, root):
    # 자유 형식 URL·경로·오류 메시지를 받지 않고 정해진 projection만 출력한다.
    validate_record(record)
    root = Path(root)
    (root / 'measurement.json').write_text(json.dumps(record, indent=2), encoding='utf-8')
    with (root / 'measurement.csv').open('w', newline='', encoding='utf-8') as stream:
        writer = csv.DictWriter(stream, fieldnames=['stage', 'metric', 'unit', 'scope', 'status', 'value', 'reason'])
        writer.writeheader(); writer.writerows(record['rows'])


def validate_record(record):
    if set(record) != {'schemaVersion','runId','commit','configSha256','manifestSha256','route','warmup','environment','outcome','rows'}:
        raise ValueError('허용하지 않은 공개 필드입니다.')
    new_record(record['runId'],record['commit'],record['configSha256'],record['manifestSha256'])
    if record['schemaVersion'] != 1 or record['route'] not in ('FIXTURE_ONLY','HTTP_DISK','S3_PUT','S3_MULTIPART'):
        raise ValueError('스키마 또는 전송 경로가 유효하지 않습니다.')
    if type(record['warmup']) is not bool or record['environment'] != {'topology':'LOCAL_FIXTURE_ONLY','productionServicesStarted':False}:
        raise ValueError('환경 projection을 검토해야 합니다.')
    if record['outcome'] not in ('NOT_RUN','PASS','FAIL','BLOCKED'): raise ValueError('실행 결과가 유효하지 않습니다.')
    expected={(s,m) for s in STAGES for m in METRICS}; seen=set()
    for row in record['rows']:
        if set(row) != {'stage','metric','unit','scope','status','value','reason'}: raise ValueError('측정 행 필드가 유효하지 않습니다.')
        key=(row['stage'],row['metric'])
        if key not in expected or key in seen or row['unit'] != METRICS[row['metric']]: raise ValueError('측정 행 또는 단위가 유효하지 않습니다.')
        seen.add(key)
        if row['scope'] not in ('OWN_CHILD_PROCESS','STAGE') or row['status'] not in STATUSES: raise ValueError('측정 범위가 유효하지 않습니다.')
        if row['status']=='MEASURED':
            if row['reason'] is not None: raise ValueError('측정값의 이유 필드가 유효하지 않습니다.')
            value=row['value']
            if isinstance(value,bool) or not isinstance(value,(int,float)) or not math.isfinite(value) or value<0: raise ValueError('측정값이 유효하지 않습니다.')
        elif row['value'] is not None or row['reason'] not in ('NOT_EXECUTED','NO_SENSOR','NOT_APPLICABLE'):
            raise ValueError('미측정은 값 없이 정해진 사유를 남겨야 합니다.')
    if seen != expected: raise ValueError('필수 측정 행이 누락됐습니다.')
