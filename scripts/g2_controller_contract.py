"""G2 controller와 fake owner가 공유하는 OS 비의존 수명 절차다. native 실행 허가가 아니다."""
from copy import deepcopy
from g2_job_list_contract import ContractError, create_suspended, record_failure, require
from windows_job_model import process_queries_allowed
from g2_safety_contract import CustodyLease


def check_snapshot(row, phase, pid, affinity, creation):
    require(row.get('phase') == phase and row.get('atomicSnapshot') is False, 'SNAPSHOT_PHASE')
    empty = phase == 'FRESH_EMPTY'
    after = phase == 'AFTER_HANDLES'
    exited = phase == 'EXIT_WITH_HANDLE'
    for key in (('limits',) if after else ('limitsBefore', 'limitsAfter')):
        value = row[key]
        require(not value['queryFailure'] and value['returnLengthBytes'] == value['expectedBytes'] == 144
                and value['flags'] == 0x2218 and value['activeProcessLimit'] == 1
                and value['jobMemoryLimitBytes'] == 512*1024**2 and value['affinityMask'] == affinity
                and value['peakJobCommitBytes'] <= 512*1024**2, 'LIMITS_UNCONFIRMED')
    for key in (('accounting',) if after else ('accountingBefore', 'accountingAfter')):
        value = row[key]
        require(not value['queryFailure'] and value['returnLengthBytes'] == 48, 'ACCOUNTING_LENGTH_OR_QUERY')
        expected_active = (0,) if empty or after else (0, 1) if exited else (1,)
        require(value['totalProcesses'] == (0 if empty else 1) and value['activeProcesses'] in expected_active
                and value['totalTerminatedProcesses'] == 0, 'ACCOUNTING_ANOMALY')
    listing = row['pidList']
    require(not listing.get('queryFailure') and process_queries_allowed(listing), 'PID_RETURN_UNCONFIRMED')
    permitted = ([],) if empty or after else ([], [pid]) if exited else ([pid],)
    require(listing['rawPids'] in permitted, 'UNEXPECTED_JOB_MEMBER_LIST')
    if not empty and not after:
        actor = row['actor']
        require(actor['pid'] == pid and actor['imageMatchesExpected'] is True
                and type(actor['creationFileTime']) is int and actor['creationFileTime'] > 0
                and (creation is None or actor['creationFileTime'] == creation), 'IDENTITY_MISMATCH')
        require(actor['waitBefore'] == actor['waitAfter'] == (0 if exited else 258), 'EXIT_RACE_OR_EARLY_EXIT')
        require(type(actor['inOwnedJob']) is bool and (actor['inOwnedJob'] is True or exited), 'MEMBERSHIP_UNCONFIRMED')
        require(actor['exitTimeValid'] is exited and (exited or actor['exitFileTime'] is None), 'EXIT_TIME_NOT_VALID')
        if exited:
            require(type(actor['exitFileTime']) is int and actor['exitFileTime'] > 0, 'EXIT_TIME_NOT_VALID')
    return row


def run_controller(owner):
    """owner는 IO 경계를 제공한다. 실제 owner의 모든 native 경계에는 별도 BLOCKED gate가 있다."""
    result = {'schemaVersion': 2, 'scope': 'G2_JOB_LIST_CONTROLLER', 'origin': owner.origin,
              'status': 'INCONCLUSIVE', 'firstFailure': None, 'secondaryErrors': [], 'cleanupErrors': [],
              'snapshots': [], 'creation': None, 'resumed': False,
              'resumeOutcome': 'NOT_ATTEMPTED', 'normalSequenceComplete': False,
              'cleanup': {'ownedHelperExitConfirmed': False, 'threadHandleClosed': False,
                          'processHandleClosed': False, 'jobHandleClosed': False, 'referencesPinned': False},
              'nativeHardTimeoutGuaranteed': False, 'controllerOutsideThisJob': True,
              'payloadReadBytes': 0, 'javaRuns': 0, 'junitRuns': 0,
              'limits': {'activeProcesses': 1, 'jobCommitBytes': 512*1024**2, 'cpuCores': 1,
                         'javaHeapBytesUnused': 128*1024**2, 'hostBytes': 16*1024**2,
                         'cooperativeSeconds': 120, 'cleanupReserveSeconds': 20, 'handshakeSeconds': 5}}
    phase, pid, creation, confirmed = 'PREPARE', None, None, False
    backend = cached_lease = None

    def normal(current, action):
        owner.budget.normal(current, 'before')
        try:
            value = action()
        except BaseException:
            owner.budget.observe_normal(current, 'after_exception')
            raise
        owner.budget.normal(current, 'after')
        return value

    def snapshot(current, filename):
        nonlocal phase
        phase = current
        try:
            owner.budget.normal(current, 'before')
            observed, error = owner.snapshot(current)
        except BaseException as caught:
            observed, error = {'phase': current, 'atomicSnapshot': False, 'failureType': type(caught).__name__}, caught
        if error is None:
            try:
                check_snapshot(observed, current, pid, owner.affinity, creation)
            except BaseException as caught:
                error = caught
        if error is not None:
            # 이미 관측한 원인부터 보존한다. 진단 복사 실패가 원인을 대신하면 안 된다.
            record_failure(result, current, error)
        try:
            owner.budget.normal(current, 'after')
        except BaseException as caught:
            record_failure(result, current, caught)
            if error is None:
                error = caught
        try:
            captured = deepcopy(observed)
            result['snapshots'].append(captured)
            if error is not None:
                result.setdefault('firstAnomaly', captured)
        except BaseException as caught:
            result['snapshotCaptureIncomplete'] = True
            record_failure(result, 'SNAPSHOT_CAPTURE', caught)
            if error is None:
                error = caught
        try:
            owner.write(filename, observed)
        except BaseException as caught:
            record_failure(result, 'SNAPSHOT_WRITE', caught)
            if error is None:
                error = caught
        if error is not None:
            raise ContractError('SNAPSHOT_REJECTED')
        return observed

    def cleanup_step(current, action):
        owner.budget.cleanup(current, 'before')
        try:
            return True, action()
        except BaseException as caught:
            record_failure(result, current, caught, cleanup=True)
            return False, None
        finally:
            owner.budget.cleanup(current, 'after')

    def pin():
        if not result['cleanup'].get('pinAttempted'):
            result['cleanup']['pinAttempted'] = True
            ok, value = cleanup_step('PIN_REFERENCES', owner.pin_references)
            result['cleanup']['referencesPinned'] = ok and value is True
            if ok and value is not True:
                record_failure(result, 'PIN_REFERENCES', ContractError('PIN_UNCONFIRMED'), cleanup=True)

    def custody_checked(row):
        require(type(row['confirmed']) is bool, 'CUSTODY_OBSERVATION_INVALID')
        if row['confirmed']:
            require(type(row['pid']) is int and 0 < row['pid'] <= 0xffffffff, 'CUSTODY_PID_INVALID')
            proof = row.get('_lease')
            require(isinstance(proof, CustodyLease) and proof.valid_values() and proof.backend is backend
                    and proof.pid == row['pid'], 'CUSTODY_LEASE_INVALID')
        else:
            proof = None
        public = {key: row[key] for key in ('confirmed', 'pid', 'createOutcome') if key in row}
        return public, proof

    def wait_exit(cleanup, lease=None):
        require(owner.wait_exit(cleanup, lease) is True, 'OWN_EXIT_UNCONFIRMED')
        return True

    def binding_checked(message, expected_phase):
        require(message.get('phase') == expected_phase and all(message.get(k) == v for k, v in owner.binding().items()),
                'HELPER_BINDING_MISMATCH')
        return message

    def resume_recorded():
        # 반환 직후 예산이 만료돼도 관측값을 잃지 않는다. 불명 반환은 재개 성공/미실행으로 추정하지 않는다.
        result['resumeOutcome'] = 'RETURN_UNKNOWN'
        previous = owner.resume()
        result['resumePreviousCount'] = previous
        result['resumed'] = type(previous) is int and previous == 1
        result['resumeOutcome'] = 'RETURN_OBSERVED'
        return previous

    try:
        normal('PREPARE', lambda: owner.prepare(result))
        phase = 'SETUP_JOB'
        normal('SETUP_JOB', owner.setup_job)
        snapshot('FRESH_EMPTY', 'empty.json')
        phase = 'CREATE_LEASE'
        backend = normal('NEW_CREATION_BACKEND', owner.new_creation_backend)
        lease = create_suspended(backend, owner.request, owner.budget)
        result['creation'] = lease
        if lease['firstFailure'] is not None:
            result['firstFailure'] = dict(lease['firstFailure'])
            result['secondaryErrors'].extend(lease['secondaryErrors'])
            result['cleanupErrors'].extend(lease['cleanupErrors'])
        # 생성이 확정된 경우만 본문에서 초기 custody를 봉인한다. finally는 권한을 새로 만들지 않는다.
        if lease['createOutcome'] == 'SUCCESS_RETURN_OBSERVED' and lease['confirmedHandleCustody']:
            owner.budget.cleanup('INITIAL_CUSTODY', 'before')
            try:
                custody, cached_lease = custody_checked(owner.custody())
                require(custody['confirmed'] is True, 'RETURNED_HANDLE_CUSTODY_UNCONFIRMED')
                confirmed, pid = True, custody['pid']
            finally:
                owner.budget.cleanup('INITIAL_CUSTODY', 'after')
        require(lease['status'] == 'CREATED_SUSPENDED_LEASE_ONLY' and lease['storageReleased']
                and cached_lease is not None, 'CREATION_LEASE_FAILED')
        initial = snapshot('SUSPENDED', 'suspended.json')
        creation = initial['actor']['creationFileTime']
        phase = 'RESUME'
        previous = normal('RESUME', resume_recorded)
        require(type(previous) is int and previous == 1, 'UNEXPECTED_SUSPEND_COUNT')
        snapshot('POST_RESUME', 'running.json')
        phase = 'READY'
        result['ready'] = binding_checked(normal('READY', owner.ready), 'READY')
        require(result['ready']['runtimeFlags'] == {'isolated': True, 'noSite': True, 'noBytecode': True}, 'HELPER_RUNTIME_FLAGS')
        phase = 'RELEASE'
        require(normal('RELEASE', owner.release) is True, 'RELEASE_UNCONFIRMED')
        phase = 'EXIT_WAIT'
        normal('EXIT_WAIT', lambda: wait_exit(False))
        final = snapshot('EXIT_WITH_HANDLE', 'finished.json')
        require(final['actor']['exitCode'] == 0, 'HELPER_EXIT_FAILED')
        phase = 'HELPER_RESULT'
        result['helperResult'] = binding_checked(normal('HELPER_RESULT', owner.helper_result), 'RELEASED')
        result['normalSequenceComplete'] = True
    except BaseException as caught:
        record_failure(result, phase, caught)
    finally:
        # 초기 봉인 lease를 검증한다. 재조회 성공처럼 보여도 초기 UNKNOWN/FALSE를 승격하지 않는다.
        result['cleanup']['custodyObservationUnavailable'] = False
        def requery():
            try:
                row = owner.custody()
            except BaseException:
                # 조회 자체의 불능만 cache fallback 후보이며, 반환된 데이터의 검증 실패는 별개다.
                result['cleanup']['custodyObservationUnavailable'] = True
                raise
            return custody_checked(row)
        ok, custody = cleanup_step('CUSTODY', requery)
        if ok:
            public, refreshed = custody
            result['cleanup']['custody'] = public
        confirmed = False
        if cached_lease is not None:
            current, same = cleanup_step('LEASE_CURRENT', lambda: owner.lease_current(cached_lease))
            unavailable = not ok and result['cleanup']['custodyObservationUnavailable']
            if current and same is True and (unavailable or (ok and public['confirmed'] and cached_lease.matches(refreshed))):
                confirmed = True
                result['cleanup']['usedCachedCustody'] = not ok
            else:
                record_failure(result, 'LEASE_CURRENT', ContractError('CACHED_LEASE_MISMATCH'), cleanup=True)
        result['cleanup']['initialLeaseAvailable'] = cached_lease is not None
        if confirmed:
            ok, wait = cleanup_step('CLEANUP_WAIT', lambda: owner.wait_now(cached_lease))
            if ok and type(wait) is int and wait == 258:
                if result['normalSequenceComplete']:
                    record_failure(result, 'CLEANUP_WAIT', ContractError('UNEXPECTED_LIVE_HELPER'), cleanup=True)
                terminated, _ = cleanup_step('TERMINATE', lambda: owner.terminate(cached_lease))
                if terminated:
                    waited, _ = cleanup_step('CLEANUP_EXIT_WAIT', lambda: wait_exit(True, cached_lease))
                    result['cleanup']['ownedHelperExitConfirmed'] = waited
            elif ok and type(wait) is int and wait == 0:
                result['cleanup']['ownedHelperExitConfirmed'] = True
            elif ok:
                record_failure(result, 'CLEANUP_WAIT', ContractError('WAIT_VALUE_UNKNOWN'), cleanup=True)
            if not result['cleanup']['ownedHelperExitConfirmed']:
                record_failure(result, 'CLEANUP_EXIT', ContractError('OWN_EXIT_UNCONFIRMED'), cleanup=True)
            else:
                ok, code = cleanup_step('CLEANUP_EXIT_CODE', lambda: owner.exit_code(cached_lease))
                if ok:
                    result['cleanup']['ownedHelperExitCode'] = code
                    if type(code) is not int or not 0 <= code <= 0xffffffff or result['normalSequenceComplete'] and code != 0:
                        record_failure(result, 'CLEANUP_EXIT_CODE', ContractError('EXIT_CODE_UNCONFIRMED'), cleanup=True)
            for role in ('thread', 'process'):
                ok, _ = cleanup_step('CLOSE_'+role.upper(), lambda r=role: owner.close_child_handle(r, cached_lease))
                result['cleanup'][role+'HandleClosed'] = ok
        elif result['creation'] is not None and result['creation']['childCleanupRequired']:
            record_failure(result, 'CUSTODY', ContractError('UNKNOWN_CHILD_NO_HANDLE_CONTROL'), cleanup=True)

        # 불명 storage/handle은 owner에 유지하고 Job close를 exit 관측으로 대체하지 않는다.
        pending = (result['creation'] is None or not result['creation']['storageReleased']
                   or result['creation']['childCleanupRequired'] and not confirmed)
        has_backend, backend_present = cleanup_step('BACKEND_CUSTODY', owner.has_creation_backend)
        if not has_backend or backend_present and pending:
            pin()
        if result['cleanup']['ownedHelperExitConfirmed']:
            cleanup_step('HELPER_FILES', lambda: owner.helper_files(result))
        if (result['normalSequenceComplete'] and result['firstFailure'] is None
                and result['cleanup']['threadHandleClosed'] and result['cleanup']['processHandleClosed']):
            try:
                snapshot('AFTER_HANDLES', 'after-handles.json')
            except BaseException as caught:
                record_failure(result, 'AFTER_HANDLES', caught, cleanup=True)
        has_job, job_present = cleanup_step('JOB_CUSTODY', owner.has_job)
        if has_job and job_present:
            # 값 배열뿐 아니라 그 배열이 가리키는 Job handle도 Delete/해제 확정 전에는 보존한다.
            attributes_released = (result['creation'] is not None and result['creation']['storageReleased'])
            no_backend = has_backend and not backend_present
            if not attributes_released and not no_backend:
                pin()
                result['cleanup']['jobCloseDeferred'] = True
                record_failure(result, 'CLOSE_JOB_DEFERRED', ContractError('ATTRIBUTE_LIFETIME_UNKNOWN'), cleanup=True)
            else:
                ok, _ = cleanup_step('CLOSE_JOB', owner.close_job)
                result['cleanup']['jobHandleClosed'] = ok
                if not ok:
                    pin()
        elif not has_job:
            pin()
        if (confirmed and (not result['cleanup']['ownedHelperExitConfirmed']
                          or not result['cleanup']['threadHandleClosed'] or not result['cleanup']['processHandleClosed'])):
            pin()
        cleanup_step('FINAL_METADATA', lambda: owner.final_metadata(result))
        result['budget'] = owner.budget.summary()
        if owner.budget.cleanup_expired or owner.budget.clock_errors or owner.budget.normal_expired:
            record_failure(result, 'FINAL_BUDGET', ContractError('BUDGET_EXCEEDED_OR_UNCONFIRMED'), cleanup=True)

    success = (result['normalSequenceComplete'] and result['firstFailure'] is None
               and result['cleanup']['jobHandleClosed'] and result['cleanup']['ownedHelperExitConfirmed'])
    result['status'] = ('PASS_SYNTHETIC_ONLY' if owner.origin == 'FAKE' else 'PASS_G2_HELPER_LIFECYCLE_ONLY') if success else 'FAIL'
    result['receiptAuthoritativeOnlyWithMatchingSuccessfulSummary'] = True
    sha = None
    try:
        owner.budget.cleanup('RECEIPT', 'before')
        sha = owner.write_receipt(result)
        owner.budget.cleanup('RECEIPT', 'after')
        result['budget'] = owner.budget.summary()
        require(not owner.budget.cleanup_expired and not owner.budget.clock_errors, 'FINAL_CLEANUP_BUDGET_EXCEEDED')
        require(isinstance(sha, str) and len(sha) == 64 and all(c in '0123456789abcdef' for c in sha), 'RECEIPT_SHA_UNCONFIRMED')
        owner.check_final_deadline()
    except BaseException as caught:
        record_failure(result, 'RECEIPT_OR_FINAL_DEADLINE', caught)
        sha = None
    result['receiptSha256'], result['receiptFinalized'] = sha, sha is not None
    result['exitCode'] = 0 if success and result['firstFailure'] is None and sha else 1
    if result['exitCode']:
        result['status'] = 'FAIL'
    return result
