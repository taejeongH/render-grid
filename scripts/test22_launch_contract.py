"""TEST22 요청과 생성 후 fake custody 기록만 검사한다. 실행기·OS capability가 아니다."""
from g2_job_list_contract import CREATE_FLAGS, JOB_LIST_ATTRIBUTE, MAX_ATTRIBUTE_BYTES, ContractError, require
from controller_os_observation import copy_value, same_record


LOCAL_FILES = ('test_w_sensor0_preparation.py', 'w_sensor0_caller.py',
               'controller_self_windows.py', 'controller_os_observation.py')
IMPORT_POLICY = 'SOURCE_REVIEWED_LOCAL_CLOSURE_UNATTESTED'


def _plain(value):
    """호출 가능한 값·OS 객체·사용자 정의 비교·순환/공유 container를 거부한다."""
    pending, seen = [value], set()
    while pending:
        item = pending.pop()
        if type(item) is dict:
            require(id(item) not in seen and all(type(key) is str for key in item), 'TEST22_DATA')
            seen.add(id(item)); pending.extend(item.values())
        elif type(item) is list:
            require(id(item) not in seen, 'TEST22_DATA')
            seen.add(id(item)); pending.extend(item)
        else:
            require(type(item) in (str, int, bool, type(None)), 'TEST22_DATA')


def _result():
    return {'status': 'MODEL_DENY', 'nextStage': 'STOP', 'failureReason': None,
            'custodyObligation': 'UNKNOWN_HOLD_NO_GUESSED_CLEANUP', 'request': None,
            'executionGate': 'BLOCKED', 'admission': 'NOT_ADMITTED', 'canProceed': False, 'stop': True,
            'nativeExecutionProven': False, 'osResourceCapProven': False, 'custodyActuallyVerified': False,
            'apiExecutionVerified': False, 'rootOwnershipVerified': False, 'globalReservationVerified': False,
            'monotonicTimeProven': False, 't0Proven': False,
            'sourceAttested': False, 'runtimeImageAttested': False, 'pathIdentityProven': False,
            'attributeAlignmentProven': False, 'complete': False}


def fixed_test22_request(binding, expected_binding):
    """별도 expected 기록과 데이터만 대조한다. 실제 파일·서명·출처 인증은 하지 않는다."""
    result = _result()
    try:
        for document in (binding, expected_binding):
            _plain(document)
            require(type(document) is dict and set(document) == {
                'origin', 'image', 'script', 'workingDirectory', 'environment', 'imageSha256',
                'sourceCommit', 'runId', 'toolHashes', 'importPolicy', 'affinityMask',
                'ownerId', 'jobRef', 'clockId', 'startedNs'}, 'TEST22_FIELDS')
            require(document['origin'] == 'SYNTHETIC_FAKE' and document['importPolicy'] == IMPORT_POLICY,
                    'TEST22_ORIGIN')
            for name in ('image', 'script', 'workingDirectory'):
                path = document[name]
                require(type(path) is str and len(path) > 3 and path[0].isascii() and path[0].isalpha()
                        and path[1:3] == ':\\' and ':' not in path[2:]
                        and not any(char in path for char in '/"\0\r\n<>|?*'), 'PATH_ARGUMENT')
                for part in path[3:].split('\\'):
                    require(part not in ('', '.', '..') and part == part.strip() and not part.endswith('.')
                            and part.split('.')[0].upper() not in ('CON', 'PRN', 'AUX', 'NUL')
                            and part.split('.')[0].upper() not in tuple('COM'+str(i) for i in range(1, 10))
                            and part.split('.')[0].upper() not in tuple('LPT'+str(i) for i in range(1, 10)), 'PATH_ARGUMENT')
            require(document['image'].lower().endswith('\\python.exe')
                    and '\\windowsapps\\' not in document['image'].lower()
                    and document['script'] == document['workingDirectory']+'\\scripts\\test_w_sensor0_preparation.py',
                    'TEST22_FIXED_SCRIPT')
            require(type(document['environment']) is dict
                    and set(document['environment']) == {'SystemRoot', 'TEMP', 'TMP'}
                    and all(type(value) is str and bool(value) and not any(c in value for c in '\0\r\n')
                            for value in document['environment'].values()), 'TEST22_ENVIRONMENT')
            require(type(document['toolHashes']) is dict and set(document['toolHashes']) == set(LOCAL_FILES), 'HASH_BINDING')
            for value, size in [(document['imageSha256'], 64), (document['sourceCommit'], 40),
                                (document['runId'], 32)]+[(value, 64) for value in document['toolHashes'].values()]:
                require(type(value) is str and len(value) == size
                        and all(char in '0123456789abcdef' for char in value), 'HASH_BINDING')
            for name in ('ownerId', 'clockId'):
                value = document[name]
                require(type(value) is str and 0 < len(value) <= 64
                        and all(c.isascii() and (c.isalnum() or c in '_-') for c in value)
                        and value.upper() not in ('UNKNOWN', 'PENDING'), 'TEST22_OWNER')
            require(type(document['jobRef']) is str and document['jobRef'].startswith('fake:')
                    and len(document['jobRef']) > 5, 'TEST22_FAKE_REFERENCE')
            affinity, started = document['affinityMask'], document['startedNs']
            require(type(affinity) is int and 0 < affinity < 2**64 and affinity & (affinity-1) == 0, 'ONE_CPU_REQUIRED')
            require(type(started) is int and 0 <= started <= 2**63-1-120*10**9, 'TEST22_CLOCK')
        require(same_record(binding, expected_binding), 'TEST22_BINDING_DRIFT')
        result.update(status='MODEL_INPUT_VALID', nextStage='MODEL_ONLY_FIXED_REQUEST',
                      custodyObligation='NO_CREATE_OBSERVED', request={
                          'binding': copy_value(binding),
                          'argv': [binding['image'], '-B', '-S', '-E', binding['script'], '--precreate-only'],
                          'inheritEnvironment': False, 'inheritHandles': False, 'flags': CREATE_FLAGS,
                          'attribute': JOB_LIST_ATTRIBUTE, 'jobHandleCount': 1,
                          'limits': {'activeProcessLimit': 1, 'jobCommitBytes': 512*1024**2,
                                     'affinityMask': binding['affinityMask']},
                          'normalDeadlineNs': binding['startedNs']+100*10**9,
                          'cleanupDeadlineNs': binding['startedNs']+120*10**9})
    except ContractError as error:
        result['failureReason'] = error.code
    except (KeyError, TypeError, ValueError, OverflowError):
        result['failureReason'] = 'TEST22_FIELDS'
    return result


def validate_test22_custody(request, expected_request, evidence):
    """pre-create와 post-create 기록을 구별한다. 실제 handle·API·정리 작업은 받지 않는다."""
    result = _result()
    try:
        for document in (request, expected_request, evidence):
            _plain(document)
        normalized = fixed_test22_request(request['binding'], expected_request['binding'])
        require(normalized['status'] == 'MODEL_INPUT_VALID' and same_record(request, normalized['request'])
                and same_record(request, expected_request), 'TEST22_BINDING_DRIFT')
        binding = request['binding']
        require(type(evidence) is dict and set(evidence) == {
            'origin', 'stage', 'runId', 'sourceCommit', 'ownerId', 'attempt', 'previouslyAttempted',
            'duplicate', 'clockId', 'startedNs', 'observedNs', 'creation', 'membership', 'storage',
            'cleanupOutcome'}, 'TEST22_FIELDS')
        require(evidence['origin'] == 'SYNTHETIC_FAKE', 'TEST22_ORIGIN')
        for name in ('runId', 'sourceCommit', 'ownerId', 'clockId', 'startedNs'):
            require(same_record(evidence[name], binding[name]), 'TEST22_BINDING_DRIFT')
        require(type(evidence['attempt']) is int and evidence['attempt'] == 1
                and evidence['previouslyAttempted'] is False and evidence['duplicate'] is False, 'TEST22_REPLAY')
        require(type(evidence['observedNs']) is int
                and binding['startedNs'] <= evidence['observedNs'] < request['normalDeadlineNs'], 'TEST22_CLOCK')
        require(evidence['cleanupOutcome'] == 'NOT_ATTEMPTED', 'TEST22_CLEANUP_UNKNOWN')
        if evidence['stage'] == 'PRE_CREATE':
            require(all(evidence[name] is None for name in ('creation', 'membership', 'storage')), 'TEST22_STAGE')
            result.update(status='MODEL_INPUT_VALID', nextStage='MODEL_ONLY_PRE_CREATE',
                          custodyObligation='NO_CREATE_OBSERVED')
            return result
        require(evidence['stage'] == 'POST_CREATE_SUSPENDED', 'TEST22_STAGE')
        creation, membership, storage = evidence['creation'], evidence['membership'], evidence['storage']
        require(type(creation) is dict and set(creation) == {
            'outcome', 'origin', 'processRef', 'threadRef', 'jobRef', 'ownerId',
            'pid', 'tid', 'creation100ns', 'suspended'}, 'TEST22_PARTIAL_CUSTODY')
        require(creation['outcome'] == 'TRUE_COMPLETE' and creation['origin'] == 'ORIGINAL_CREATE_RETURN'
                and creation['ownerId'] == binding['ownerId'] and creation['jobRef'] == binding['jobRef']
                and creation['suspended'] is True, 'TEST22_PARTIAL_CUSTODY')
        refs = [creation[name] for name in ('processRef', 'threadRef', 'jobRef')]
        require(all(type(value) is str and value.startswith('fake:') and len(value) > 5 for value in refs)
                and len(set(refs)) == 3, 'TEST22_FAKE_REFERENCE')
        require(all(type(creation[key]) is int and 0 < creation[key] <= 2**64-1
                    for key in ('pid', 'tid', 'creation100ns')), 'TEST22_PARTIAL_CUSTODY')
        require(type(membership) is dict and set(membership) == {
            'origin', 'jobRef', 'associatedAtCreation', 'member', 'limitsRequeried',
            'outerJobReviewed', 'breakawayAllowed', 'activeProcesses', 'jobCommitBytes', 'affinityMask',
            'processRef', 'pid', 'creation100ns'}, 'TEST22_MEMBERSHIP')
        require(membership['origin'] == 'BIRTH_JOB_LIST_RECORD' and membership['jobRef'] == binding['jobRef']
                and all(membership[key] is True for key in ('associatedAtCreation', 'member', 'limitsRequeried', 'outerJobReviewed'))
                and membership['breakawayAllowed'] is False, 'TEST22_MEMBERSHIP')
        for key in ('processRef', 'pid', 'creation100ns'):
            require(same_record(membership[key], creation[key]), 'TEST22_MEMBERSHIP')
        for key, expected in (('activeProcesses', 1), ('jobCommitBytes', 512*1024**2), ('affinityMask', binding['affinityMask'])):
            require(type(membership[key]) is int and membership[key] == expected, 'ABI_OR_LIMITS_UNCONFIRMED')
        require(type(storage) is dict and set(storage) == {
            'state', 'jobRef', 'allocatedBytes', 'backingHeld', 'jobArrayHeld', 'jobBorrowed', 'jobHandleOpen'}
                and storage['state'] == 'INITIALIZED_RETAINED'
                and storage['jobRef'] == binding['jobRef']
                and type(storage['allocatedBytes']) is int and 0 < storage['allocatedBytes'] <= MAX_ATTRIBUTE_BYTES
                and all(storage[key] is True for key in ('backingHeld', 'jobArrayHeld', 'jobBorrowed', 'jobHandleOpen')),
                'TEST22_STORAGE_LIFETIME')
        result.update(status='MODEL_INPUT_VALID', nextStage='MODEL_ONLY_SUSPENDED_CUSTODY_RECORD',
                      custodyObligation='HOLD_ORIGINAL_REFERENCES_NO_RELEASE_PERMISSION')
        # 아래는 의무 설명이며 close/delete/terminate를 실행하거나 허가하는 capability가 아니다.
        result['releaseObligations'] = ['BACKING_AFTER_CONFIRMED_DELETE_AND_NO_PENDING_NATIVE',
                                        'THREAD_AFTER_LAST_RESUME_USE', 'PROCESS_AFTER_CONFIRMED_WAIT_AND_LAST_USE',
                                        'BORROWED_JOB_ONLY_BY_OWNER_AFTER_LAST_ATTRIBUTE_AND_CHILD_CLEANUP']
    except ContractError as error:
        result['failureReason'] = error.code
    except (KeyError, TypeError, ValueError, OverflowError):
        result['failureReason'] = 'TEST22_FIELDS'
    return result
