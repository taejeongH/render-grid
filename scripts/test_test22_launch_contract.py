"""TEST22 고정 요청·custody 데이터의 직접 영향 반례만 검사한다. 실제 파일·handle·API는 없다."""
from test22_launch_contract import fixed_test22_request, validate_test22_custody, LOCAL_FILES, IMPORT_POLICY
from controller_os_observation import copy_value


class Tests:
    def equal(self, expected, actual):
        if expected != actual:
            raise AssertionError('기대값과 실제값이 다릅니다.')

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
