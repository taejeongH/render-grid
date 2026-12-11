"""OS import 없는 생성 시 Job 할당 절차. native backend와 fake가 공유하는 TEST 계약이다."""

JOB_LIST_ATTRIBUTE = 0x0002000D
CREATE_FLAGS = 0x08080004
MAX_ATTRIBUTE_BYTES = 65536
EXPECTED_ABI = {'pointer': 8, 'size_t': 8, 'wchar': 2, 'startup': 104,
                'startup_ex': 112, 'attribute_offset': 104, 'process_info': 24}


class ContractError(Exception):
    def __init__(self, code):
        super().__init__('생성 시 Job 할당 계약을 확인할 수 없습니다.')
        self.code = code


def require(condition, code):
    if not condition:
        raise ContractError(code)


def descriptor(image, helper, root, run_id, source, python_sha, helper_sha, windows_build, affinity):
    """고정 helper 외 임의 실행 인자를 받지 않는다. 경로 존재/소유권은 실제 승인 전 별도 검증이다."""
    for value in (image, helper, root):
        require(isinstance(value, str) and len(value) > 3 and value[1:3] == ':\\'
                and not value.endswith('\\') and not any(c in value for c in ('"', '\0', '\n', '\r')), 'PATH_ARGUMENT')
    require(image.lower().endswith('\\python.exe') and helper.endswith('\\g2_marker_helper.py'), 'FIXED_HELPER')
    for value, count in ((run_id, 32), (source, 40), (python_sha, 64), (helper_sha, 64)):
        require(isinstance(value, str) and len(value) == count and all(c in '0123456789abcdef' for c in value), 'HASH_BINDING')
    require(type(windows_build) is int and windows_build >= 22000, 'TARGET_WINDOWS11_REQUIRED')
    require(type(affinity) is int and 0 < affinity < 2**64 and affinity & (affinity-1) == 0, 'ONE_CPU_REQUIRED')
    argv = [image, '-I', '-S', '-B', helper, '--root', root, '--run-id', run_id,
            '--source-commit', source, '--helper-sha256', helper_sha, '--python-sha256', python_sha]
    command = ' '.join('"'+value+'"' for value in argv)
    require(len(command.encode('utf-16-le'))//2+1 <= 32767, 'COMMAND_LENGTH')
    return {'image': image, 'root': root, 'command': command, 'runId': run_id, 'sourceCommit': source,
            'helper': helper, 'pythonSha256': python_sha, 'helperSha256': helper_sha,
            'flags': CREATE_FLAGS, 'inheritHandles': False, 'jobHandleCount': 1, 'attribute': JOB_LIST_ATTRIBUTE,
            'startupCb': 112, 'expectedBuild': windows_build, 'affinity': affinity,
            'limits': {'flags': 0x2218, 'activeProcessLimit': 1, 'jobMemoryLimitBytes': 512*1024**2}}


def record_failure(state, phase, error, cleanup=False):
    winerror = getattr(error, 'winerror', None)
    row = {'phase': getattr(error, 'phase', phase), 'type': type(error).__name__,
           'code': getattr(error, 'code', getattr(error, 'reason', 'UNEXPECTED_EXCEPTION')),
           'winerror': winerror if type(winerror) is int else None}
    if state['firstFailure'] is None:
        state['firstFailure'] = row
    else:
        state['secondaryErrors'].append(row)
    if cleanup:
        state['cleanupErrors'].append(row)
    state['status'] = 'FAIL'


def create_suspended(api, request, budget):
    """할당은 Create의 JOB_LIST만 사용한다. 호출자 Job은 빌려 쓰며 절대 여기서 닫지 않는다."""
    state = {'status': 'PENDING', 'phase': 'PRECHECK', 'firstFailure': None, 'secondaryErrors': [],
             'cleanupErrors': [], 'createOutcome': 'NOT_ATTEMPTED', 'attributeState': 'NOT_ATTEMPTED',
             'updateOutcome': 'NOT_ATTEMPTED',
             'deleteAttempted': False, 'storageReleased': False, 'confirmedHandleCustody': False,
             'membershipVerified': False, 'jobBorrowed': True, 'childCleanupRequired': False,
             'nativeSafety': 'NOT_TESTED', 'unsafeFallback': False, 'replies': {}}
    initialized = False
    try:
        budget.normal('PRECHECK', 'before')
        require(api.precheck(request) == EXPECTED_ABI, 'ABI_OR_LIMITS_UNCONFIRMED')
        budget.normal('PRECHECK', 'after')
        state['phase'] = 'SIZE_QUERY'
        budget.normal('SIZE_QUERY', 'before')
        reply = api.size_query()
        state['replies']['sizeQuery'] = dict(reply)
        require(reply['ok'] is False and reply['error'] == 122, 'SIZE_QUERY_EXPECTED_122')
        size = reply['bytes']
        require(type(size) is int and 0 < size <= MAX_ATTRIBUTE_BYTES, 'ATTRIBUTE_SIZE_BOUNDARY')
        budget.normal('SIZE_QUERY', 'after')
        state['phase'] = 'ALLOCATE'
        budget.normal('ALLOCATE', 'before')
        require(api.allocate(size) is True, 'ALIGNED_STORAGE_UNCONFIRMED')
        budget.normal('ALLOCATE', 'after')
        state['phase'] = 'INITIALIZE'
        budget.normal('INITIALIZE', 'before')
        state['attributeState'] = 'INITIALIZATION_OUTCOME_UNKNOWN'
        reply = api.initialize(size)
        state['replies']['initialize'] = dict(reply)
        if reply['ok'] is True:
            initialized, state['attributeState'] = True, 'INITIALIZED'
        if reply['ok'] is False:
            state['attributeState'] = 'INITIALIZE_RETURNED_FALSE'
        require(reply['ok'] is True and 0 < reply['bytes'] <= size, 'INITIALIZE_FAILED_OR_SIZE_CHANGED')
        budget.normal('INITIALIZE', 'after')
        state['phase'] = 'UPDATE'
        budget.normal('UPDATE', 'before')
        state['updateOutcome'] = 'UNKNOWN_NATIVE_BOUNDARY'
        reply = api.update()
        state['replies']['update'] = dict(reply)
        if reply['ok'] is True:
            state['updateOutcome'] = 'RETURNED_TRUE'
        if reply['ok'] is False:
            state['updateOutcome'] = 'RETURNED_FALSE'
        require(reply['ok'] is True and reply == {'ok': True, 'error': None}, 'UPDATE_FAILED')
        budget.normal('UPDATE', 'after')
        state['phase'] = 'CREATE'
        budget.normal('CREATE', 'before')
        state['createOutcome'] = 'UNKNOWN_NATIVE_BOUNDARY'
        reply = api.create(request)
        state['replies']['create'] = dict(reply)
        if reply['ok'] is False:
            state['createOutcome'] = 'RETURNED_FALSE'
        require(reply['ok'] is True, 'CREATE_RETURNED_FALSE')
        state['createOutcome'] = 'SUCCESS_RETURN_OBSERVED'
        state['childCleanupRequired'] = True
        require(reply['handlesComplete'] is True, 'RETURNED_HANDLES_INCOMPLETE')
        state['confirmedHandleCustody'], state['childCleanupRequired'] = True, True
        budget.normal('CREATE', 'after')
        state['phase'] = 'MEMBERSHIP'
        budget.normal('MEMBERSHIP', 'before')
        require(api.membership() is True, 'MEMBERSHIP_UNCONFIRMED')
        state['membershipVerified'] = True
        budget.normal('MEMBERSHIP', 'after')
        state['status'] = 'CREATED_SUSPENDED_LEASE_ONLY'
    except BaseException as error:
        if state['phase'] == 'CREATE' and getattr(error, 'operation_not_started', None) == 'CreateProcessW':
            state['createOutcome'] = 'NOT_DISPATCHED_BUDGET'
        if state['phase'] == 'UPDATE' and getattr(error, 'operation_not_started', None) == 'UpdateProcThreadAttribute':
            state['updateOutcome'] = 'NOT_DISPATCHED_BUDGET'
        record_failure(state, state['phase'], error)
        budget.observe_normal(state['phase'], 'after_exception')
    finally:
        if (initialized and state['createOutcome'] != 'UNKNOWN_NATIVE_BOUNDARY'
                and state['updateOutcome'] != 'UNKNOWN_NATIVE_BOUNDARY'):
            state['deleteAttempted'] = True
            try:
                budget.cleanup('DELETE', 'before')
                # Delete는 VOID다. BOOL/last-error 성공으로 재해석하지 않는다.
                api.delete()
                state['attributeState'] = 'DELETE_RETURN_OBSERVED'
            except BaseException as error:
                state['attributeState'] = 'DELETE_OUTCOME_UNKNOWN'
                record_failure(state, 'DELETE', error, cleanup=True)
            finally:
                budget.cleanup('DELETE', 'after')
        elif initialized:
            if state['createOutcome'] == 'UNKNOWN_NATIVE_BOUNDARY':
                state['attributeState'] = 'CREATE_UNKNOWN_STORAGE_RETAINED'
                reason = 'CREATE_OUTCOME_UNKNOWN'
            else:
                # Update 완료를 모르면 인자 배열·backing과 borrowed Job을 조기에 해제하지 않는다.
                state['attributeState'] = 'UPDATE_UNKNOWN_STORAGE_RETAINED'
                reason = 'UPDATE_OUTCOME_UNKNOWN'
            record_failure(state, 'DELETE_DEFERRED', ContractError(reason), cleanup=True)
        # 초기화/삭제 반환 자체가 불명일 때 buffer 수명을 조기에 끝내지 않는다.
        if state['attributeState'] in ('NOT_ATTEMPTED', 'INITIALIZE_RETURNED_FALSE', 'DELETE_RETURN_OBSERVED'):
            try:
                budget.cleanup('RELEASE_STORAGE', 'before')
                api.release_storage()
                state['storageReleased'] = True
            except BaseException as error:
                record_failure(state, 'RELEASE_STORAGE', error, cleanup=True)
            finally:
                budget.cleanup('RELEASE_STORAGE', 'after')
        if state['createOutcome'] == 'UNKNOWN_NATIVE_BOUNDARY':
            state['childCleanupRequired'] = True
        state['phase'] = 'RETURN_TO_JOB_OWNER'
        state['budget'] = budget.summary()
        if budget.cleanup_expired or budget.clock_errors:
            record_failure(state, 'FACTORY_CLEANUP_BUDGET', ContractError('CLEANUP_BUDGET_UNCONFIRMED'), cleanup=True)
    return state
