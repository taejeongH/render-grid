"""TEST22 고정 요청·custody 데이터의 직접 영향 반례만 검사한다. 실제 파일·handle·API는 없다."""
from test22_launch_contract import fixed_test22_request, validate_test22_custody, LOCAL_FILES, IMPORT_POLICY
from test22_launch_contract import (ContractError, _plain, _utf16_units, _command_units,
                                    MAX_INPUT_NODES, MAX_INPUT_DEPTH, MAX_TOTAL_UTF16,
                                    MAX_STRING_UTF16, MAX_KEY_UTF16, MAX_PATH_UTF16,
                                    MAX_ENV_VALUE_UTF16, MAX_ID_UTF16, MAX_FAKE_REF_UTF16,
                                    MAX_COMMAND_UTF16, MAX_INTEGER_BITS)
from controller_os_observation import copy_value
from test22_launch_contract import validate_test22_storage_transition


class Tests:
    def equal(self, expected, actual):
        if expected != actual:
            raise AssertionError('기대값과 실제값이 다릅니다.')

    def rejected(self, action):
        try:
            action()
        except ContractError:
            return
        raise AssertionError('형식 상한 위반을 거부해야 합니다.')

    def binding(self):
        # 존재하지 않는 합성 경로와 hash다. 로컬 사용자 이미지·운영 예산을 선언하지 않는다.
        return {'origin': 'SYNTHETIC_FAKE', 'image': 'X:\\synthetic\\python.exe',
                'script': 'X:\\synthetic\\repo\\scripts\\test_w_sensor0_preparation.py',
                'workingDirectory': 'X:\\synthetic\\repo',
                'environment': {'SystemRoot': 'X:\\Windows', 'TEMP': 'X:\\synthetic\\tmp', 'TMP': 'X:\\synthetic\\tmp'},
                'imageSha256': 'a'*64, 'sourceCommit': 'b'*40, 'runId': 'c'*32,
                'toolHashes': {name: 'd'*64 for name in LOCAL_FILES}, 'importPolicy': IMPORT_POLICY,
                'affinityMask': 1, 'ownerId': 'creator', 'jobRef': 'fake:job',
                'clockId': 'shared-clock', 'startedNs': 10_000_000_000}

    def request(self):
        binding = self.binding()
        result = fixed_test22_request(binding, copy_value(binding))
        self.equal('MODEL_INPUT_VALID', result['status'])
        return result['request']

    def evidence(self, request, post=False):
        binding = request['binding']
        value = {'origin': 'SYNTHETIC_FAKE', 'stage': 'PRE_CREATE',
                 'runId': binding['runId'], 'sourceCommit': binding['sourceCommit'], 'ownerId': binding['ownerId'],
                 'attempt': 1, 'previouslyAttempted': False, 'duplicate': False,
                 'clockId': binding['clockId'], 'startedNs': binding['startedNs'],
                 'observedNs': binding['startedNs']+100, 'creation': None, 'membership': None,
                 'storage': None, 'cleanupOutcome': 'NOT_ATTEMPTED'}
        if post:
            value.update(stage='POST_CREATE_SUSPENDED', creation={
                'outcome': 'TRUE_COMPLETE', 'origin': 'ORIGINAL_CREATE_RETURN',
                'processRef': 'fake:process', 'threadRef': 'fake:thread', 'jobRef': binding['jobRef'],
                'ownerId': binding['ownerId'], 'pid': 41, 'tid': 42, 'creation100ns': 1000, 'suspended': True},
                membership={'origin': 'BIRTH_JOB_LIST_RECORD', 'jobRef': binding['jobRef'],
                            'processRef': 'fake:process', 'pid': 41, 'creation100ns': 1000,
                            'associatedAtCreation': True, 'member': True, 'limitsRequeried': True,
                            'outerJobReviewed': True, 'breakawayAllowed': False, 'activeProcesses': 1,
                            'jobCommitBytes': 512*1024**2, 'affinityMask': binding['affinityMask']},
                storage={'state': 'INITIALIZED_RETAINED', 'jobRef': binding['jobRef'], 'allocatedBytes': 64, 'backingHeld': True,
                         'jobArrayHeld': True, 'jobBorrowed': True, 'jobHandleOpen': True})
        return value

    def safe(self, result):
        self.equal('BLOCKED', result['executionGate']); self.equal('NOT_ADMITTED', result['admission'])
        self.equal(False, result['canProceed']); self.equal(True, result['stop']); self.equal(False, result['complete'])
        for key in ('nativeExecutionProven', 'osResourceCapProven', 'custodyActuallyVerified',
                    'sourceAttested', 'runtimeImageAttested', 'pathIdentityProven', 'attributeAlignmentProven',
                    'apiExecutionVerified', 'rootOwnershipVerified', 'globalReservationVerified', 'monotonicTimeProven', 't0Proven'):
            self.equal(False, result[key])

    def check_record(self, request, evidence, deny=False, expected=None):
        expected = copy_value(request) if expected is None else expected
        before = copy_value([request, evidence, expected])
        result = validate_test22_custody(request, expected, evidence)
        self.equal(before, [request, evidence, expected]); self.safe(result)
        if deny:
            self.equal('MODEL_DENY', result['status']); self.equal('STOP', result['nextStage'])
            self.equal('UNKNOWN_HOLD_NO_GUESSED_CLEANUP', result['custodyObligation'])
            self.equal(True, type(result['failureReason']) is str)
        else:
            self.equal('MODEL_INPUT_VALID', result['status'])
        return result

    def lifetime(self, request):
        binding = request['binding']
        return dict(origin='SYNTHETIC_FAKE', runId=binding['runId'], sourceCommit=binding['sourceCommit'],
                    ownerId=binding['ownerId'], clockId=binding['clockId'], startedNs=binding['startedNs'],
                    attempt=1, jobRef=binding['jobRef'], processRef='fake:process', threadRef='fake:thread',
                    backingRef='fake:backing', arrayRef='fake:array', handleOrigin='ORIGINAL_CREATE_RETURN',
                    sequence=0, observedNs=binding['startedNs']+100, event='HOLD', updateOutcome='RETURNED_TRUE',
                    createOutcome='TRUE_COMPLETE', deleteOutcome='NOT_ATTEMPTED', nativePending=False,
                    backingHeld=True, jobArrayHeld=True, jobBorrowed=True, jobHandleOpen=True,
                    firstFailure=None, secondary=[])

    def next_lifetime(self, previous, event='DELETE_RETURN'):
        following = copy_value(previous)
        following.update(sequence=previous['sequence']+1, observedNs=previous['observedNs']+1, event=event)
        following['deleteOutcome'] = {'HOLD': 'NOT_ATTEMPTED', 'DELETE_RETURN': 'RETURN_OBSERVED',
                                      'DELETE_UNKNOWN': 'UNKNOWN', 'STORAGE_RELEASE': 'RETURN_OBSERVED'}[event]
        following['backingHeld'] = following['jobArrayHeld'] = event != 'STORAGE_RELEASE'
        return following

    def check_lifetime(self, request, previous, following, deny=False):
        expected = copy_value(request)
        before = copy_value([request, expected, previous, following])
        result = validate_test22_storage_transition(request, expected, previous, following)
        self.equal(before, [request, expected, previous, following]); self.safe(result)
        for key in ('storageReleaseActuallyVerified', 'handleCloseAllowed', 'processControlAllowed',
                    'cleanupActuallyVerified', 'receiptActuallyVerified'):
            self.equal(False, result[key])
        self.equal('MODEL_DENY' if deny else 'MODEL_INPUT_VALID', result['status'])
        if deny:
            self.equal('STOP', result['nextStage'])
            self.equal('UNKNOWN_HOLD_NO_GUESSED_CLEANUP', result['custodyObligation'])
            self.equal(None, result['modelState'])
        return result

    def test_storage_lifetime_delete_then_release(self):
        request = self.request(); held = self.lifetime(request)
        deleted = self.next_lifetime(held)
        result = self.check_lifetime(request, held, deleted)
        self.equal(deleted, result['modelState'])
        released = self.next_lifetime(deleted, 'STORAGE_RELEASE')
        result = self.check_lifetime(request, deleted, released)
        self.equal(True, result['modelState']['jobHandleOpen'])
        self.equal(True, result['modelState']['jobBorrowed'])
        self.equal('STORAGE_RELEASE_RECORDED_JOB_STILL_BORROWED_NO_CLOSE_PERMISSION', result['custodyObligation'])

    def test_storage_lifetime_unknown_or_pending_keeps_hold(self):
        request = self.request()
        for key, value in (('updateOutcome', 'UNKNOWN'), ('createOutcome', 'UNKNOWN'),
                           ('createOutcome', 'PARTIAL'), ('nativePending', True)):
            previous = self.lifetime(request); previous[key] = value
            result = self.check_lifetime(request, previous, self.next_lifetime(previous), deny=True)
            self.equal(previous, result['retainedState'])
            self.equal(True, result['retainedState']['backingHeld'])
        previous = self.lifetime(request)
        self.check_lifetime(request, previous, self.next_lifetime(previous, 'DELETE_UNKNOWN'), deny=True)
        previous = self.next_lifetime(previous, 'DELETE_UNKNOWN')
        self.check_lifetime(request, previous, self.next_lifetime(previous), deny=True)

    def test_storage_lifetime_premature_release_and_order(self):
        request = self.request(); previous = self.lifetime(request)
        self.check_lifetime(request, previous, self.next_lifetime(previous, 'STORAGE_RELEASE'), deny=True)
        deleted = self.next_lifetime(previous)
        self.check_lifetime(request, deleted, self.next_lifetime(deleted, 'HOLD'), deny=True)
        released = self.next_lifetime(deleted, 'STORAGE_RELEASE')
        self.check_lifetime(request, released, self.next_lifetime(released, 'STORAGE_RELEASE'), deny=True)
        for key, value in (('deleteOutcome', 'NOT_ATTEMPTED'), ('deleteOutcome', True),
                           ('backingHeld', False), ('jobArrayHeld', False)):
            following = self.next_lifetime(previous); following[key] = value
            self.check_lifetime(request, previous, following, deny=True)

    def test_storage_lifetime_job_close_and_identity_drift(self):
        request = self.request(); previous = self.lifetime(request)
        for key, value in (('jobHandleOpen', False), ('jobBorrowed', False), ('ownerId', 'other'),
                           ('runId', 'e'*32), ('sourceCommit', 'e'*40), ('clockId', 'other'),
                           ('startedNs', previous['startedNs']+1), ('jobRef', 'fake:other'),
                           ('processRef', 'fake:other'), ('threadRef', 'fake:other'),
                           ('backingRef', 'fake:other'), ('arrayRef', 'fake:other'),
                           ('handleOrigin', 'PID_REOPEN'), ('threadRef', None)):
            following = self.next_lifetime(previous); following[key] = value
            result = self.check_lifetime(request, previous, following, deny=True)
            self.equal(previous, result['retainedState'])

    def test_storage_lifetime_replay_and_deadline(self):
        request = self.request(); previous = self.lifetime(request)
        for key, value in (('sequence', 0), ('sequence', 2), ('sequence', True), ('attempt', 2),
                           ('observedNs', previous['observedNs']-1),
                           ('observedNs', request['cleanupDeadlineNs'])):
            following = self.next_lifetime(previous); following[key] = value
            self.check_lifetime(request, previous, following, deny=True)
        following = self.next_lifetime(previous)
        # 같은 비교를 반복해도 원자적 소비를 수행한 것은 아니다.
        self.equal(self.check_lifetime(request, previous, following),
                   self.check_lifetime(request, previous, following))

    def test_storage_lifetime_first_failure_and_secondary(self):
        request = self.request(); previous = self.lifetime(request)
        first = {'phase': 'CREATE', 'code': 'PRIMARY', 'exceptionType': 'OSError'}
        cleanup = {'phase': 'DELETE', 'code': 'CLEANUP', 'exceptionType': 'RuntimeError'}
        previous['firstFailure'] = first
        following = self.next_lifetime(previous); following['secondary'].append(cleanup)
        result = self.check_lifetime(request, previous, following)
        self.equal(first, result['modelState']['firstFailure'])
        self.equal([cleanup], result['modelState']['secondary'])
        unknown = self.next_lifetime(previous, 'DELETE_UNKNOWN'); unknown['secondary'].append(copy_value(cleanup))
        result = self.check_lifetime(request, previous, unknown, deny=True)
        self.equal(first, result['firstFailure']); self.equal([cleanup], result['secondary'])
        self.equal(previous, result['retainedState'])
        following['firstFailure'] = copy_value(cleanup)
        self.check_lifetime(request, previous, following, deny=True)
        following = self.next_lifetime(previous); following['secondary'].append(copy_value(first))
        self.check_lifetime(request, previous, following, deny=True)
        previous['secondary'] = [cleanup]; following = self.next_lifetime(previous)
        following['secondary'] = []
        self.check_lifetime(request, previous, following, deny=True)

    def test_storage_lifetime_delete_void_not_boolean(self):
        request = self.request(); previous = self.lifetime(request)
        for key, value in (('deleteReturn', True), ('lastError', 0), ('closePermission', True)):
            following = self.next_lifetime(previous); following[key] = value
            self.check_lifetime(request, previous, following, deny=True)

    def test_storage_lifetime_malformed_bounded_and_unsafe_data(self):
        request = self.request(); previous = self.lifetime(request)
        following = self.next_lifetime(previous)
        for bad in (None, [], {'extra': [None]*MAX_INPUT_NODES}, {'extra': 'x'*(MAX_STRING_UTF16+1)}):
            self.check_lifetime(request, previous, bad, deny=True)
        for value in (object(), lambda: None):
            bad = self.next_lifetime(previous); bad['extra'] = value
            result = validate_test22_storage_transition(request, copy_value(request), previous, bad)
            self.equal('MODEL_DENY', result['status']); self.safe(result)
            self.equal(previous, result['retainedState'])
        shared = []; bad = self.next_lifetime(previous); bad['extra'] = [shared, shared]
        self.equal('MODEL_DENY', validate_test22_storage_transition(request, copy_value(request), previous, bad)['status'])
        bad = self.next_lifetime(previous); bad['secondary'] = previous['secondary']
        self.equal('MODEL_DENY', validate_test22_storage_transition(request, copy_value(request), previous, bad)['status'])
        cycle = []; cycle.append(cycle); bad['extra'] = cycle
        self.equal('MODEL_DENY', validate_test22_storage_transition(request, copy_value(request), previous, bad)['status'])
        self.equal(True, cycle[0] is cycle)

    def check_retained_previous(self, request, previous, following):
        before = copy_value([request, previous])
        result = validate_test22_storage_transition(request, copy_value(request), previous, following)
        self.safe(result)
        self.equal('MODEL_DENY', result['status']); self.equal('STOP', result['nextStage'])
        self.equal('UNKNOWN_HOLD_NO_GUESSED_CLEANUP', result['custodyObligation'])
        self.equal(None, result['modelState']); self.equal(previous, result['retainedState'])
        self.equal(previous['firstFailure'], result['firstFailure'])
        self.equal(previous['secondary'], result['secondary'])
        self.equal(False, result['retainedState'] is previous)
        self.equal(before, [request, previous])
        for key in ('storageReleaseActuallyVerified', 'handleCloseAllowed', 'processControlAllowed',
                    'cleanupActuallyVerified', 'receiptActuallyVerified'):
            self.equal(False, result[key])
        return result

    def test_p2_retains_previous_for_malformed_following(self):
        request = self.request(); previous = self.lifetime(request)
        previous['firstFailure'] = {'phase': 'CREATE', 'code': 'PRIMARY', 'exceptionType': 'OSError'}
        previous['secondary'] = [{'phase': 'WAIT', 'code': 'SECONDARY', 'exceptionType': 'RuntimeError'}]
        for following in (None, [], {}, {'extra': [None]*MAX_INPUT_NODES},
                          {'extra': 'x'*(MAX_STRING_UTF16+1)}):
            before = copy_value(following)
            result = self.check_retained_previous(request, previous, following)
            self.equal(before, following)
            # 반환 사본의 수정이 원본 오류·secondary에 전파되지 않는다.
            result['retainedState']['secondary'][0]['code'] = 'CHANGED'
            self.equal('SECONDARY', previous['secondary'][0]['code'])

    def test_p2_retains_previous_for_following_alias_cycle(self):
        request = self.request(); previous = self.lifetime(request)
        following = self.next_lifetime(previous); cycle = []; cycle.append(cycle)
        following['extra'] = cycle
        self.check_retained_previous(request, previous, following)
        self.equal(True, following['extra'] is cycle); self.equal(True, cycle[0] is cycle)
        shared = []; following = self.next_lifetime(previous); following['extra'] = [shared, shared]
        self.check_retained_previous(request, previous, following)
        self.equal(True, following['extra'][0] is following['extra'][1])
        following = self.next_lifetime(previous); following['secondary'] = previous['secondary']
        self.check_retained_previous(request, previous, following)
        self.check_retained_previous(request, previous, previous)

    def test_p2_combined_limits_still_apply_after_retention(self):
        binding = self.binding()
        binding['environment'] = {name: 'x'*MAX_ENV_VALUE_UTF16 for name in ('SystemRoot', 'TEMP', 'TMP')}
        request = fixed_test22_request(binding, copy_value(binding))['request']
        previous = self.lifetime(request)
        for following in ({'padding': [None]*(MAX_INPUT_NODES-3)},
                          {'padding': ['x'*MAX_STRING_UTF16]*(MAX_TOTAL_UTF16//MAX_STRING_UTF16-1)}):
            # 개별 입력은 상한 이내여도 전체 인자 합계로 거부한다. 합성 데이터만 사용한다.
            _plain(request, copy_value(request), previous); _plain(following)
            result = self.check_retained_previous(request, previous, following)
            self.equal('TEST22_INPUT_SIZE', result['failureReason'])

    def test_p2_retains_previous_for_unknown_drift_replay_and_error_tamper(self):
        request = self.request(); previous = self.lifetime(request)
        previous['firstFailure'] = {'phase': 'CREATE', 'code': 'PRIMARY', 'exceptionType': 'OSError'}
        for key, value in (('updateOutcome', 'UNKNOWN'), ('createOutcome', 'UNKNOWN'),
                           ('deleteOutcome', 'UNKNOWN'), ('nativePending', True), ('ownerId', 'other'),
                           ('backingRef', 'fake:foreign'), ('sequence', 0), ('clockId', 'other'),
                           ('firstFailure', None), ('secondary', [{}])):
            following = self.next_lifetime(previous); following[key] = value
            before = copy_value(following)
            self.check_retained_previous(request, previous, following)
            self.equal(before, following)
        self.check_retained_previous(request, previous, self.next_lifetime(previous, 'DELETE_UNKNOWN'))

    def test_p2_invalid_previous_never_reconstructed(self):
        request = self.request(); valid = self.lifetime(request); following = self.next_lifetime(valid)
        bad_ref = copy_value(valid); bad_ref['jobRef'] = 'fake:foreign'
        bad_outcome = copy_value(valid); bad_outcome['updateOutcome'] = 'INVALID'
        bad_error = copy_value(valid); bad_error['secondary'] = [{}]
        bad_alias = copy_value(valid); shared = []; bad_alias['extra'] = [shared, shared]
        bad_cross_alias = copy_value(valid); bad_cross_alias['secondary'] = request['argv']
        cycle = []; cycle.append(cycle)
        bad_cycle = copy_value(valid); bad_cycle['extra'] = cycle
        for previous in (None, {}, {'extra': [None]*MAX_INPUT_NODES},
                         {'extra': 'x'*(MAX_STRING_UTF16+1)}, bad_ref, bad_outcome,
                         bad_error, bad_alias, bad_cross_alias, bad_cycle):
            result = validate_test22_storage_transition(request, copy_value(request), previous, following)
            self.safe(result); self.equal('MODEL_DENY', result['status'])
            self.equal('STOP', result['nextStage']); self.equal(None, result['retainedState'])
            self.equal(None, result['firstFailure']); self.equal([], result['secondary'])
        self.equal(True, cycle[0] is cycle)

    def test_p2_released_previous_not_replaced_with_invented_hold(self):
        request = self.request(); held = self.lifetime(request)
        deleted = self.next_lifetime(held); released = self.next_lifetime(deleted, 'STORAGE_RELEASE')
        result = self.check_retained_previous(request, released, None)
        self.equal(False, result['retainedState']['backingHeld'])
        self.equal(False, result['retainedState']['jobArrayHeld'])
        self.equal(True, result['retainedState']['jobHandleOpen'])
        for key, value in (('updateOutcome', 'UNKNOWN'), ('createOutcome', 'PARTIAL'), ('nativePending', True)):
            invalid = copy_value(released); invalid[key] = value
            result = validate_test22_storage_transition(request, copy_value(request), invalid, None)
            self.equal(None, result['retainedState']); self.equal('MODEL_DENY', result['status'])

    def test_fixed_request_is_data_only(self):
        binding = self.binding(); expected = copy_value(binding); before = copy_value([binding, expected])
        result = fixed_test22_request(binding, expected); self.safe(result)
        self.equal(before, [binding, expected]); request = result['request']
        self.equal([binding['image'], '-B', '-S', '-E', binding['script'], '--precreate-only'], request['argv'])
        self.equal(False, request['inheritHandles']); self.equal(False, request['inheritEnvironment'])
        self.equal({'activeProcessLimit': 1, 'jobCommitBytes': 512*1024**2, 'affinityMask': 1}, request['limits'])

    def test_binding_drift(self):
        for key, value in (('image', 'X:\\other\\python.exe'), ('imageSha256', 'e'*64),
                           ('sourceCommit', 'e'*40), ('runId', 'e'*32), ('ownerId', 'other'),
                           ('importPolicy', 'UNKNOWN'), ('clockId', 'other')):
            binding = self.binding(); expected = copy_value(binding); binding[key] = value
            self.equal('MODEL_DENY', fixed_test22_request(binding, expected)['status'])
        binding = self.binding(); expected = copy_value(binding); binding['toolHashes'][LOCAL_FILES[0]] = 'e'*64
        self.equal('MODEL_DENY', fixed_test22_request(binding, expected)['status'])

    def test_path_environment_and_missing_hash(self):
        for key, value in (('script', 'X:\\synthetic\\repo\\scripts\\g2_marker_helper.py'),
                           ('workingDirectory', 'X:\\synthetic\\other'),
                           ('image', 'X:\\WindowsApps\\python.exe'), ('image', 'X:\\..\\python.exe'),
                           ('image', 'X:\\NUL\\python.exe')):
            binding = self.binding(); binding[key] = value
            self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])
        binding = self.binding(); binding['environment']['PYTHONPATH'] = 'X:\\other'
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])
        binding = self.binding(); del binding['toolHashes'][LOCAL_FILES[0]]
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])

    def test_precreate_has_no_birth_evidence(self):
        request = self.request(); result = self.check_record(request, self.evidence(request))
        self.equal('MODEL_ONLY_PRE_CREATE', result['nextStage'])
        for name in ('creation', 'membership', 'storage'):
            evidence = self.evidence(request); evidence[name] = {'claimed': True}
            self.check_record(request, evidence, deny=True)

    def test_postcreate_holds_fake_references_only(self):
        request = self.request(); result = self.check_record(request, self.evidence(request, True))
        self.equal('MODEL_ONLY_SUSPENDED_CUSTODY_RECORD', result['nextStage'])
        self.equal('HOLD_ORIGINAL_REFERENCES_NO_RELEASE_PERMISSION', result['custodyObligation'])
        self.equal(4, len(result['releaseObligations']))

    def test_unknown_and_partial_creation(self):
        request = self.request()
        for key, value in (('outcome', 'UNKNOWN'), ('outcome', 'FALSE'), ('processRef', None),
                           ('threadRef', None), ('pid', 0), ('creation100ns', True), ('suspended', False)):
            evidence = self.evidence(request, True); evidence['creation'][key] = value
            self.check_record(request, evidence, deny=True)

    def test_pid_reopen_wrong_owner_and_alias_handle(self):
        request = self.request()
        for key, value in (('origin', 'PID_REOPEN'), ('ownerId', 'other'), ('processRef', 123),
                           ('processRef', 'fake:thread'), ('jobRef', 'fake:foreign')):
            evidence = self.evidence(request, True); evidence['creation'][key] = value
            self.check_record(request, evidence, deny=True)

    def test_birth_membership_outer_job_limits(self):
        request = self.request()
        for key, value in (('origin', 'ASSIGN_AFTER_CREATE'), ('associatedAtCreation', False), ('member', None),
                           ('limitsRequeried', False), ('outerJobReviewed', 'UNKNOWN'), ('breakawayAllowed', True),
                           ('activeProcesses', True), ('jobCommitBytes', 1), ('affinityMask', 3),
                           ('processRef', 'fake:foreign'), ('pid', 43), ('creation100ns', 999)):
            evidence = self.evidence(request, True); evidence['membership'][key] = value
            self.check_record(request, evidence, deny=True)

    def test_attribute_backing_and_job_lifetime(self):
        request = self.request()
        for key, value in (('state', 'DELETE_UNKNOWN'), ('backingHeld', False), ('jobArrayHeld', False),
                           ('jobBorrowed', False), ('jobHandleOpen', False), ('allocatedBytes', 0), ('jobRef', 'fake:foreign')):
            evidence = self.evidence(request, True); evidence['storage'][key] = value
            self.check_record(request, evidence, deny=True)

    def test_replay_cleanup_and_unknown_origin(self):
        request = self.request()
        for key, value in (('attempt', 2), ('attempt', True), ('previouslyAttempted', True), ('duplicate', True),
                           ('cleanupOutcome', 'UNKNOWN'), ('origin', 'OS_PROVEN'), ('stage', 'RUNNING')):
            evidence = self.evidence(request, True); evidence[key] = value
            self.check_record(request, evidence, deny=True)
        evidence = self.evidence(request, True)
        # 반복 대조가 같다는 뜻일 뿐 원자적 시도 소비/실제 one-shot 집행은 아니다.
        self.equal(self.check_record(request, evidence), self.check_record(request, evidence))

    def test_clock_epoch_and_deadline(self):
        request = self.request()
        for key, value in (('clockId', 'other'), ('startedNs', 0), ('observedNs', True),
                           ('observedNs', request['normalDeadlineNs']), ('observedNs', request['cleanupDeadlineNs'])):
            evidence = self.evidence(request); evidence[key] = value
            self.check_record(request, evidence, deny=True)

    def test_request_tamper_and_missing_custody(self):
        for key, value in (('argv', ['other']), ('flags', 0), ('inheritHandles', True)):
            request = self.request(); expected = copy_value(request); request[key] = value
            self.check_record(request, self.evidence(request), deny=True, expected=expected)
        request = self.request(); evidence = self.evidence(request, True); del evidence['creation']['threadRef']
        self.check_record(request, evidence, deny=True)

    def test_os_object_callback_cycle_rejected(self):
        request = self.request(); expected = copy_value(request); called = []
        evidence = self.evidence(request, True); evidence['creation']['processRef'] = lambda: called.append(True)
        result = validate_test22_custody(request, expected, evidence)
        self.equal('MODEL_DENY', result['status']); self.equal([], called)
        evidence = self.evidence(request, True); evidence['creation']['processRef'] = object()
        self.equal('MODEL_DENY', validate_test22_custody(request, expected, evidence)['status'])
        evidence = self.evidence(request); evidence['storage'] = evidence
        self.equal('MODEL_DENY', validate_test22_custody(request, expected, evidence)['status'])
        self.equal(True, evidence['storage'] is evidence)

    def test_format_path_bounds(self):
        binding = self.binding(); suffix = '\\python.exe'
        binding['image'] = 'X:\\'+'p'*(MAX_PATH_UTF16-3-len(suffix))+suffix
        self.equal('MODEL_INPUT_VALID', fixed_test22_request(binding, copy_value(binding))['status'])
        binding['image'] = binding['image'][:3]+'p'+binding['image'][3:]
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])
        binding = self.binding(); suffix = '\\scripts\\test_w_sensor0_preparation.py'
        binding['workingDirectory'] = 'X:\\'+'p'*(MAX_PATH_UTF16-3-len(suffix))
        binding['script'] = binding['workingDirectory']+suffix
        self.equal('MODEL_INPUT_VALID', fixed_test22_request(binding, copy_value(binding))['status'])
        binding['workingDirectory'] += 'p'; binding['script'] = binding['workingDirectory']+suffix
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])

    def test_format_environment_and_key_bounds(self):
        binding = self.binding(); binding['environment']['TEMP'] = 'x'*MAX_ENV_VALUE_UTF16
        self.equal('MODEL_INPUT_VALID', fixed_test22_request(binding, copy_value(binding))['status'])
        binding['environment']['TEMP'] += 'x'
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])
        _plain({'k'*MAX_KEY_UTF16: None})
        self.rejected(lambda: _plain({'k'*(MAX_KEY_UTF16+1): None}))
        binding = self.binding(); binding['environment']['k'*(MAX_KEY_UTF16+1)] = 'x'
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])

    def test_format_identity_reference_bounds(self):
        for name in ('ownerId', 'clockId'):
            binding = self.binding(); binding[name] = 'a'*MAX_ID_UTF16
            self.equal('MODEL_INPUT_VALID', fixed_test22_request(binding, copy_value(binding))['status'])
            binding[name] += 'a'
            self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])
        binding = self.binding(); binding['jobRef'] = 'fake:'+'j'*(MAX_FAKE_REF_UTF16-5)
        self.equal('MODEL_INPUT_VALID', fixed_test22_request(binding, copy_value(binding))['status'])
        binding['jobRef'] += 'j'
        self.equal('MODEL_DENY', fixed_test22_request(binding, copy_value(binding))['status'])
        request = self.request(); evidence = self.evidence(request, True)
        reference = 'fake:'+'p'*(MAX_FAKE_REF_UTF16-5)
        evidence['creation']['processRef'] = reference; evidence['membership']['processRef'] = reference
        self.check_record(request, evidence)
        evidence['creation']['processRef'] += 'p'; evidence['membership']['processRef'] += 'p'
        self.check_record(request, evidence, deny=True)

    def test_format_utf16_strings(self):
        self.equal(2, _utf16_units('\U0001f600', 2))
        _plain('x'*MAX_STRING_UTF16)
        self.rejected(lambda: _plain('x'*(MAX_STRING_UTF16+1)))
        _plain('\U0001f600'*(MAX_STRING_UTF16//2))
        self.rejected(lambda: _plain('\U0001f600'*(MAX_STRING_UTF16//2)+'x'))
        for value in ('\ud800', '\udfff', '\0'):
            self.rejected(lambda value=value: _utf16_units(value, MAX_STRING_UTF16))

    def test_format_command_quoting(self):
        base = _command_units('', '')
        self.equal(base+3, _command_units('a', '\U0001f600'))
        self.equal(base+7, _command_units('a\\', 'b"c'))
        self.equal(base+4, _command_units('\\\\', ''))

    def test_format_command_limit(self):
        base = _command_units('', '')
        # 경로별 제한이 더 작으므로 명령행 최후 방어의 경계는 순수 길이 함수에서 직접 검사한다.
        length = MAX_COMMAND_UTF16-base
        self.equal(MAX_COMMAND_UTF16, _command_units('a'*length, ''))
        self.rejected(lambda: _command_units('a'*(length+1), ''))
        self.rejected(lambda: _command_units('\ud800', ''))

    def test_format_tree_nodes_depth(self):
        _plain([None]*(MAX_INPUT_NODES-1))
        self.rejected(lambda: _plain([None]*MAX_INPUT_NODES))
        _plain([None]*(MAX_INPUT_NODES-2), None)
        self.rejected(lambda: _plain([None]*(MAX_INPUT_NODES-1), None))
        value = None
        for _ in range(MAX_INPUT_DEPTH): value = [value]
        _plain(value)
        self.rejected(lambda: _plain([value]))
        _plain((1 << MAX_INTEGER_BITS)-1)
        self.rejected(lambda: _plain(1 << MAX_INTEGER_BITS))

    def test_format_total_strings(self):
        chunk = 'x'*MAX_STRING_UTF16
        count = MAX_TOTAL_UTF16//MAX_STRING_UTF16
        left, right = [chunk]*(count//2), [chunk]*(count-count//2)
        _plain(left, right)
        self.rejected(lambda: _plain(left, right+['x']))

    def test_format_early_reject_and_alias(self):
        binding = self.binding(); binding['extra'] = [None]*MAX_INPUT_NODES
        result = fixed_test22_request(binding, self.binding())
        self.equal('MODEL_DENY', result['status']); self.equal('TEST22_INPUT_SIZE', result['failureReason'])
        self.equal(MAX_INPUT_NODES, len(binding['extra'])); self.safe(result)
        request = self.request(); evidence = self.evidence(request)
        evidence['extra'] = 'x'*(MAX_STRING_UTF16+1)
        result = validate_test22_custody(request, copy_value(request), evidence)
        self.equal('MODEL_DENY', result['status']); self.safe(result)
        shared = []
        self.rejected(lambda: _plain([shared, shared]))
        cycle = []; cycle.append(cycle)
        self.rejected(lambda: _plain(cycle))
        self.equal(True, cycle[0] is cycle)


if __name__ == '__main__':
    suite = Tests()
    names = sorted(name for name in dir(suite) if name.startswith('test_'))
    passed = 0
    for name in names:
        try:
            getattr(suite, name)()
            passed += 1
            print('PASS ' + name)
        except BaseException as failure:
            failed = int(isinstance(failure, AssertionError))
            print('FAIL ' + name + ' ' + type(failure).__name__)
            print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed) + ' fail=' + str(failed)
                  + ' errors=' + str(1-failed) + ' skip=0 not_run=' + str(len(names)-passed-1))
            raise SystemExit(1)
    print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed)
          + ' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')
