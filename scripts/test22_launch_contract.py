"""TEST22 요청과 생성 후 fake custody 기록만 검사한다. 실행기·OS capability가 아니다."""
from g2_job_list_contract import CREATE_FLAGS, JOB_LIST_ATTRIBUTE, MAX_ATTRIBUTE_BYTES, ContractError, require
from controller_os_observation import copy_value, same_record


LOCAL_FILES = ('test_w_sensor0_preparation.py', 'w_sensor0_caller.py',
               'controller_self_windows.py', 'controller_os_observation.py')
IMPORT_POLICY = 'SOURCE_REVIEWED_LOCAL_CLOSURE_UNATTESTED'
# 아래 값은 순수 입력 형식/탐색 비용의 상한이다. P/M 예산이나 Windows 운영 허용치가 아니다.
MAX_INPUT_NODES = 2048
MAX_INPUT_DEPTH = 12
MAX_TOTAL_UTF16 = 65536
MAX_STRING_UTF16 = 4096
MAX_KEY_UTF16 = 64
MAX_PATH_UTF16 = 2048
MAX_ENV_VALUE_UTF16 = 2048
MAX_ID_UTF16 = 64
MAX_FAKE_REF_UTF16 = 128
MAX_COMMAND_UTF16 = 32767
MAX_INTEGER_BITS = 64


def _utf16_units(value, maximum):
    """인코딩 사본 없이 센다. 비BMP는 두 단위이며 NUL·직접 surrogate codepoint는 거부한다."""
    require(type(value) is str and len(value) <= maximum, 'TEST22_STRING_SIZE')
    units = 0
    for char in value:
        point = ord(char)
        require(point != 0 and not 0xd800 <= point <= 0xdfff, 'TEST22_UTF16')
        units += 2 if point > 0xffff else 1
        require(units <= maximum, 'TEST22_STRING_SIZE')
    return units


def _plain(*documents):
    """모든 인자의 합산 크기를 복사/비교 전에 제한한다. alias/cycle과 OS 객체도 거부한다."""
    nodes, total_units = 0, 0
    for document in documents:
        nodes += 1
        require(nodes <= MAX_INPUT_NODES, 'TEST22_INPUT_SIZE')
        pending, seen = [(document, 0)], set()
        while pending:
            item, depth = pending.pop()
            require(depth <= MAX_INPUT_DEPTH, 'TEST22_INPUT_DEPTH')
            if type(item) in (dict, list):
                require(id(item) not in seen, 'TEST22_DATA')
                seen.add(id(item))
                children = 2*len(item) if type(item) is dict else len(item)
                # 큰 폭의 container를 pending에 넣기 전에 O(1) 길이로 거부한다.
                require(nodes+children <= MAX_INPUT_NODES, 'TEST22_INPUT_SIZE')
                require(not children or depth < MAX_INPUT_DEPTH, 'TEST22_INPUT_DEPTH')
                nodes += children
                if type(item) is dict:
                    for key, value in item.items():
                        _utf16_units(key, MAX_KEY_UTF16)
                        pending.append((key, depth+1)); pending.append((value, depth+1))
                else:
                    pending.extend((value, depth+1) for value in item)
            elif type(item) is str:
                total_units += _utf16_units(item, MAX_STRING_UTF16)
                require(total_units <= MAX_TOTAL_UTF16, 'TEST22_INPUT_SIZE')
            else:
                require(type(item) in (int, bool, type(None)), 'TEST22_DATA')
                if type(item) is int:
                    require(item.bit_length() <= MAX_INTEGER_BITS, 'TEST22_INTEGER_SIZE')


def _command_units(image, script):
    """고정 argv의 모든 인자를 인용할 때 길이만 센다. 실행 문자열은 만들지 않는다."""
    units = 1  # 종결 NUL을 포함한다.
    for index, argument in enumerate((image, '-B', '-S', '-E', script, '--precreate-only')):
        _utf16_units(argument, MAX_COMMAND_UTF16)
        units += (1 if index else 0)+2  # 구분 공백과 양끝 따옴표.
        slashes = 0
        for char in argument:
            if char == '\\':
                slashes += 1
            elif char == '"':
                units += 2*slashes+2
                slashes = 0
            else:
                units += slashes+(2 if ord(char) > 0xffff else 1)
                slashes = 0
        units += 2*slashes  # 닫는 따옴표 직전의 backslash는 두 배가 된다.
        require(units <= MAX_COMMAND_UTF16, 'TEST22_COMMAND_SIZE')
    return units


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
        _plain(binding, expected_binding)
        for document in (binding, expected_binding):
            require(type(document) is dict and set(document) == {
                'origin', 'image', 'script', 'workingDirectory', 'environment', 'imageSha256',
                'sourceCommit', 'runId', 'toolHashes', 'importPolicy', 'affinityMask',
                'ownerId', 'jobRef', 'clockId', 'startedNs'}, 'TEST22_FIELDS')
            require(document['origin'] == 'SYNTHETIC_FAKE' and document['importPolicy'] == IMPORT_POLICY,
                    'TEST22_ORIGIN')
            for name in ('image', 'script', 'workingDirectory'):
                path = document[name]
                _utf16_units(path, MAX_PATH_UTF16)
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
            for name, value in document['environment'].items():
                _utf16_units(name, MAX_KEY_UTF16)
                _utf16_units(value, MAX_ENV_VALUE_UTF16)
            require(type(document['toolHashes']) is dict and set(document['toolHashes']) == set(LOCAL_FILES), 'HASH_BINDING')
            for value, size in [(document['imageSha256'], 64), (document['sourceCommit'], 40),
                                (document['runId'], 32)]+[(value, 64) for value in document['toolHashes'].values()]:
                require(type(value) is str and len(value) == size
                        and all(char in '0123456789abcdef' for char in value), 'HASH_BINDING')
            for name in ('ownerId', 'clockId'):
                value = document[name]
                _utf16_units(value, MAX_ID_UTF16)
                require(type(value) is str and 0 < len(value)
                        and all(c.isascii() and (c.isalnum() or c in '_-') for c in value)
                        and value.upper() not in ('UNKNOWN', 'PENDING'), 'TEST22_OWNER')
            require(type(document['jobRef']) is str and document['jobRef'].startswith('fake:')
                    and len(document['jobRef']) > 5, 'TEST22_FAKE_REFERENCE')
            _utf16_units(document['jobRef'], MAX_FAKE_REF_UTF16)
            affinity, started = document['affinityMask'], document['startedNs']
            require(type(affinity) is int and 0 < affinity < 2**64 and affinity & (affinity-1) == 0, 'ONE_CPU_REQUIRED')
            require(type(started) is int and 0 <= started <= 2**63-1-120*10**9, 'TEST22_CLOCK')
        require(same_record(binding, expected_binding), 'TEST22_BINDING_DRIFT')
        command_units = _command_units(binding['image'], binding['script'])
        result.update(status='MODEL_INPUT_VALID', nextStage='MODEL_ONLY_FIXED_REQUEST',
                      custodyObligation='NO_CREATE_OBSERVED', request={
                          'binding': copy_value(binding),
                          'argv': [binding['image'], '-B', '-S', '-E', binding['script'], '--precreate-only'],
                          'commandLineUtf16UnitsIncludingNul': command_units,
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
        _plain(request, expected_request, evidence)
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
        for value in refs:
            _utf16_units(value, MAX_FAKE_REF_UTF16)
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


def validate_test22_storage_transition(request, expected_request, previous, following):
    """합성 수명 기록 두 개만 대조한다. 해제·Close 권한이나 원자적 시도 소비가 아니다."""
    result = _result()
    result.update(retainedState=None, modelState=None, firstFailure=None, secondary=[], storageReleaseActuallyVerified=False,
                  handleCloseAllowed=False, processControlAllowed=False,
                  cleanupActuallyVerified=False, receiptActuallyVerified=False)
    try:
        # following에 접근하기 전에 독립 검증 가능한 이전 기록을 먼저 보존한다.
        _plain(request, expected_request, previous)
        # 인자 사이의 container 공유도 거부한다. 문자열·정수 공유는 상태 alias가 아니다.
        pending, seen = [request, expected_request, previous], set()
        while pending:
            item = pending.pop()
            if type(item) in (dict, list):
                require(id(item) not in seen, 'TEST22_DATA')
                seen.add(id(item))
                pending.extend(item.values() if type(item) is dict else item)
        normalized = fixed_test22_request(request['binding'], expected_request['binding'])
        require(normalized['status'] == 'MODEL_INPUT_VALID'
                and same_record(request, normalized['request']) and same_record(request, expected_request),
                'TEST22_BINDING_DRIFT')
        binding = request['binding']
        fields = {'origin', 'runId', 'sourceCommit', 'ownerId', 'clockId', 'startedNs', 'attempt',
                  'jobRef', 'processRef', 'threadRef', 'backingRef', 'arrayRef', 'handleOrigin',
                  'sequence', 'observedNs', 'event', 'updateOutcome', 'createOutcome', 'deleteOutcome',
                  'nativePending', 'backingHeld', 'jobArrayHeld', 'jobBorrowed', 'jobHandleOpen',
                  'firstFailure', 'secondary'}
        # 이전 기록도 인증된 사실이 아니다. 형식 검사를 마친 사본만 거부 결과에 보존한다.
        for index, state in enumerate((previous, following)):
            if index == 1:
                # 단계 분리로 전체 누적 한도를 우회할 수 없다. 실패해도 이전 사본은 유지한다.
                _plain(request, expected_request, previous, following)
                pending = [following]
                while pending:
                    item = pending.pop()
                    if type(item) in (dict, list):
                        require(id(item) not in seen, 'TEST22_DATA')
                        seen.add(id(item))
                        pending.extend(item.values() if type(item) is dict else item)
            require(type(state) is dict and set(state) == fields, 'TEST22_LIFETIME_FIELDS')
            require(state['origin'] == 'SYNTHETIC_FAKE', 'TEST22_ORIGIN')
            for name in ('runId', 'sourceCommit', 'ownerId', 'clockId', 'startedNs', 'jobRef'):
                require(same_record(state[name], binding[name]), 'TEST22_BINDING_DRIFT')
            require(type(state['attempt']) is int and state['attempt'] == 1, 'TEST22_REPLAY')
            require(state['handleOrigin'] == 'ORIGINAL_CREATE_RETURN', 'TEST22_PARTIAL_CUSTODY')
            refs = [state[name] for name in ('jobRef', 'processRef', 'threadRef', 'backingRef', 'arrayRef')]
            require(all(type(ref) is str and ref.startswith('fake:') and len(ref) > 5 for ref in refs)
                    and len(set(refs)) == 5, 'TEST22_FAKE_REFERENCE')
            for ref in refs:
                _utf16_units(ref, MAX_FAKE_REF_UTF16)
            require(type(state['sequence']) is int and 0 <= state['sequence'] < 2**63,
                    'TEST22_REPLAY')
            require(type(state['observedNs']) is int
                    and binding['startedNs'] <= state['observedNs'] < request['cleanupDeadlineNs'],
                    'TEST22_CLOCK')
            require(state['updateOutcome'] in ('RETURNED_TRUE', 'UNKNOWN')
                    and state['createOutcome'] in ('TRUE_COMPLETE', 'UNKNOWN', 'PARTIAL')
                    and state['deleteOutcome'] in ('NOT_ATTEMPTED', 'RETURN_OBSERVED', 'UNKNOWN'),
                    'TEST22_LIFETIME_OUTCOME')
            require(state['event'] in ('HOLD', 'DELETE_RETURN', 'DELETE_UNKNOWN', 'STORAGE_RELEASE'),
                    'TEST22_LIFETIME_EVENT')
            require(all(type(state[name]) is bool for name in
                        ('nativePending', 'backingHeld', 'jobArrayHeld', 'jobBorrowed', 'jobHandleOpen'))
                    and state['jobBorrowed'] is True and state['jobHandleOpen'] is True,
                    'TEST22_BORROWED_JOB_HOLD')
            require(state['backingHeld'] is state['jobArrayHeld'], 'TEST22_STORAGE_LIFETIME')
            require(type(state['secondary']) is list, 'TEST22_FAILURE_ORDER')
            errors = ([state['firstFailure']] if state['firstFailure'] is not None else []) + state['secondary']
            require(state['firstFailure'] is not None or not state['secondary'], 'TEST22_FAILURE_ORDER')
            for error in errors:
                require(type(error) is dict and set(error) == {'phase', 'code', 'exceptionType'}
                        and all(type(value) is str and 0 < len(value) <= MAX_ID_UTF16
                                and all(c.isascii() and (c.isalnum() or c == '_') for c in value)
                                for value in error.values()), 'TEST22_FAILURE_ORDER')
            require(all(not same_record(error, other) for index, error in enumerate(errors)
                        for other in errors[:index]), 'TEST22_FAILURE_DUPLICATE')
            if state['event'] == 'HOLD':
                require(state['deleteOutcome'] == 'NOT_ATTEMPTED' and state['backingHeld'],
                        'TEST22_STORAGE_LIFETIME')
            elif state['event'] == 'DELETE_UNKNOWN':
                require(state['deleteOutcome'] == 'UNKNOWN' and state['backingHeld'],
                        'TEST22_STORAGE_LIFETIME')
            else:
                require(state['deleteOutcome'] == 'RETURN_OBSERVED'
                        and state['backingHeld'] is (state['event'] == 'DELETE_RETURN'),
                        'TEST22_STORAGE_LIFETIME')
                require(state['updateOutcome'] == 'RETURNED_TRUE'
                        and state['createOutcome'] == 'TRUE_COMPLETE' and state['nativePending'] is False,
                        'TEST22_UNKNOWN_STORAGE_HOLD')
            if index == 0:
                result['retainedState'] = copy_value(state)
                result['firstFailure'] = copy_value(state['firstFailure'])
                result['secondary'] = copy_value(state['secondary'])
        for name in fields - {'sequence', 'observedNs', 'event', 'deleteOutcome', 'backingHeld',
                              'jobArrayHeld', 'firstFailure', 'secondary'}:
            require(same_record(previous[name], following[name]), 'TEST22_LIFETIME_DRIFT')
        require(following['sequence'] == previous['sequence']+1
                and following['observedNs'] >= previous['observedNs'], 'TEST22_REPLAY')
        # 최초 원인은 교체하지 않고, 후속 오류는 중복 없는 접미부 한 건만 허용한다.
        if previous['firstFailure'] is not None:
            require(same_record(previous['firstFailure'], following['firstFailure'])
                    and following['secondary'][:len(previous['secondary'])] == previous['secondary']
                    and len(following['secondary']) in (len(previous['secondary']), len(previous['secondary'])+1),
                    'TEST22_FAILURE_ORDER')
        else:
            require(not following['secondary'], 'TEST22_FAILURE_ORDER')
        # UNKNOWN으로 전이를 거부해도 검증된 최초/후속 오류 기록은 별도로 인수한다.
        result['firstFailure'] = copy_value(following['firstFailure'])
        result['secondary'] = copy_value(following['secondary'])
        require(previous['event'] in ('HOLD', 'DELETE_RETURN'), 'TEST22_LIFETIME_ORDER')
        require((previous['event'], following['event']) in
                (('HOLD', 'HOLD'), ('HOLD', 'DELETE_RETURN'), ('HOLD', 'DELETE_UNKNOWN'),
                 ('DELETE_RETURN', 'STORAGE_RELEASE')), 'TEST22_LIFETIME_ORDER')
        require(previous['updateOutcome'] == 'RETURNED_TRUE'
                and previous['createOutcome'] == 'TRUE_COMPLETE'
                and previous['nativePending'] is False and following['deleteOutcome'] != 'UNKNOWN',
                'TEST22_UNKNOWN_STORAGE_HOLD')
        result.update(status='MODEL_INPUT_VALID', nextStage='MODEL_ONLY_STORAGE_TRANSITION',
                      modelState=copy_value(following),
                      custodyObligation=('STORAGE_RELEASE_RECORDED_JOB_STILL_BORROWED_NO_CLOSE_PERMISSION'
                                         if following['event'] == 'STORAGE_RELEASE'
                                         else 'HOLD_ORIGINAL_REFERENCES_NO_RELEASE_PERMISSION'))
    except ContractError as error:
        result['failureReason'] = error.code
    except (KeyError, TypeError, ValueError, OverflowError):
        result['failureReason'] = 'TEST22_LIFETIME_FIELDS'
    return result
