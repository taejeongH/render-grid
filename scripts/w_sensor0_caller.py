"""W-SENSOR-0 준비와 주입식 receipt 저장을 담당한다. native 호출 경로는 없다."""
import json
from controller_os_observation import ObservationJournal, SensorError, check, copy_value, same_record, seconds_ns
from controller_self_windows import prepare_w_sensor0, static_abi, SensorInvocation


def prepare_caller(context, expected_context, clock, budget_clock, writer, *, now_unix_ms,
                   receipt_root, reserved_bytes):
    """binder 전에 Journal을 보유한다. writer=None은 파일 ack 없는 staging이며 binder는 부르지 않는다."""
    prepared = prepare_w_sensor0(context, expected_context, clock, budget_clock,
                                now_unix_ms=now_unix_ms, abi=static_abi())
    # opaque root는 주입 경계의 identity다. 실제 ACL/parent/reparse 검증을 뜻하지 않는다.
    check(type(receipt_root) is object, 'WRITE_UNCONFIRMED')
    check(type(reserved_bytes) is int and 0 < reserved_bytes <= 16*1024*1024, 'WRITE_UNCONFIRMED')
    return {'journal': ObservationJournal(writer), 'context': prepared['context'],
            '_receiptContext': copy_value(prepared['context']),
            'root': receipt_root, 'reservedBytes': reserved_bytes, 'receiptAttempted': False,
            'executionGate': 'BLOCKED', 'rootOwnershipVerified': False,
            'globalReservationVerified': False, 'admission': 'NOT_ADMITTED'}


def save_receipt(caller, storage):
    """기존 Journal을 한 번만 저장한다. storage는 명시 TEST-only 주입 경계다."""
    journal = caller['journal']
    check(type(journal) is ObservationJournal, 'WRITER')
    if caller['receiptAttempted']:
        journal.failure({'phase': 'RECEIPT', 'code': 'RECEIPT_REPLAY_DENIED', 'exceptionType': None})
        return {'storedClaimOnly': False, 'durabilityProven': False, 'admission': 'NOT_ADMITTED'}
    caller['receiptAttempted'] = True
    phase, handle, close_attempted, stored = 'RECEIPT_PREPARE', None, False, False
    def failure(error):
        if isinstance(error, SensorError) and error.code == 'INVOCATION_OWNER_MISMATCH':
            if any(row and row['code'] == error.code for row in [journal.firstFailure]+journal.secondary):
                return
        journal.failure({'phase': phase,
            'code': error.code if isinstance(error, SensorError) else 'WRITE_FAILED',
            'exceptionType': type(error).__name__})
    def journal_current():
        check(caller.get('journal') is journal, 'INVOCATION_OWNER_MISMATCH')
    def storage_call(name, *args):
        journal_current()
        value = storage[name](*args)
        journal_current()
        return value
    def root_current():
        check(storage_call('check_root', caller['root'], caller['context']['runId']) is True, 'WRITE_UNCONFIRMED')
    try:
        check(type(storage) is dict and storage.get('injected_only') is True, 'WRITE_UNCONFIRMED')
        context = caller['context']
        check(same_record(context, caller['_receiptContext']), 'WRITE_UNCONFIRMED')
        for key, length in (('runId', 32), ('sourceCommit', 40)):
            value = context.get(key)
            check(type(value) is str and len(value) == length
                  and all(char in '0123456789abcdef' for char in value), 'WRITE_UNCONFIRMED')
        check(type(caller['root']) is object and type(caller['reservedBytes']) is int
              and 0 < caller['reservedBytes'] <= 16*1024*1024, 'WRITE_UNCONFIRMED')
        # 이름은 검증된 runId에서만 만든다. caller가 임의 경로를 제공하지 않는다.
        temporary, final = context['runId']+'.partial.json', context['runId']+'.receipt.json'
        row = {'context': copy_value(context), 'firstFailure': copy_value(journal.firstFailure),
               'secondary': copy_value(journal.secondary), 'records': copy_value(journal.records),
               'complete': False, 'admission': 'NOT_ADMITTED', 'threadCount': None,
               'nativeExecutionProven': False, 'apiExecutionVerified': False,
               'sourceAttested': False, 'runtimeImageAttested': False,
               'durabilityProven': False, 'rootOwnershipVerified': False,
               'globalReservationVerified': False}
        # records의 writeClaim=None은 미영속 관측이다. 이 snapshot 저장도 기존 claim을 승격하지 않는다.
        chunks, size = [], 0
        for chunk in json.JSONEncoder(ensure_ascii=False, allow_nan=False, sort_keys=True,
                                      separators=(',', ':')).iterencode(row):
            encoded = chunk.encode('utf-8'); size += len(encoded)
            # staged+final 동시 존재를 보수적으로 두 배 예약한다. 전역 ledger는 별도 미검증이다.
            check(2*size <= caller['reservedBytes'], 'WRITE_UNCONFIRMED')
            chunks.append(encoded)
        payload = b''.join(chunks)
        phase = 'RECEIPT_ROOT'; root_current()
        phase = 'RECEIPT_CREATE'; journal_current()
        # 반환 handle을 먼저 보유한다. 콜백 중 참조 교체를 발견해도 확정 자원의 정리 책임은 남는다.
        handle = storage['create_new'](caller['root'], temporary)
        journal_current()
        check(type(handle) is object, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_WRITE'; root_current()
        written = storage_call('write', handle, payload)
        check(type(written) is int and written == size, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_FLUSH'; check(storage_call('flush', handle) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_FSYNC'; check(storage_call('fsync', handle) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_CLOSE'; close_attempted = True
        check(storage_call('close', handle) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_PUBLISH'; root_current()
        check(storage_call('publish_new', caller['root'], temporary, final) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_ACCEPT'; root_current()
        check(storage_call('accept', caller['root'], final, size) is True, 'WRITE_UNCONFIRMED')
        stored = True
    except BaseException as error:
        failure(error)
    finally:
        # 확정 handle만 한 번 닫는다. 부분 파일은 추측 삭제/재사용하지 않는다.
        if type(handle) is object and not close_attempted:
            close_attempted = True
            phase = 'RECEIPT_CLOSE'
            try:
                check(storage['close'](handle) is True, 'WRITE_UNCONFIRMED')
            except BaseException as error:
                failure(error)
        # 원래 콜백 예외를 먼저 기록한 뒤 identity 변경을 후속 오류로 남긴다.
        try:
            journal_current()
        except BaseException as error:
            stored = False
            failure(error)
    return {'storedClaimOnly': stored, 'durabilityProven': False,
            'rootOwnershipVerified': False, 'globalReservationVerified': False,
            'admission': 'NOT_ADMITTED', 'complete': False}


def consume_handoff(caller, handoff, storage, expected_context, clock, budget_clock,
                    *, now_unix_ms, phase='PREPARE', expected_bytes=None):
    """이미 준비된 Mock handoff만 한 번 소비한다. binder/owner 생성이나 root 준비는 하지 않는다."""
    check(type(caller) is dict and type(caller.get('journal')) is ObservationJournal, 'WRITER')
    journal = caller['journal']
    before_records = len(journal.records)
    error, failed_stage, receipt = None, None, None
    stage, context_ready, root_ready, clock_usable = 'HANDOFF', False, False, None
    capture_returned, elapsed_ns, receipt_changed, receipt_secondary = False, None, False, []

    def failed(failure):
        nonlocal error, failed_stage
        if error is None:
            error = failure
        if failed_stage is None:
            failed_stage = stage
        if isinstance(failure, SensorError) and failure.code == 'INVOCATION_OWNER_MISMATCH':
            if any(row and row['code'] == failure.code for row in [journal.firstFailure]+journal.secondary):
                return
        journal.failure({'phase': stage,
            'code': failure.code if isinstance(failure, SensorError) else 'OBSERVATION_UNKNOWN',
            'exceptionType': type(failure).__name__})

    def journal_current():
        check(caller.get('journal') is journal, 'INVOCATION_OWNER_MISMATCH')

    def budget(limit):
        nonlocal clock_usable, elapsed_ns
        clock_usable = False
        journal_current()
        value = clock()
        journal_current()
        check(type(value) is int and 0 <= value <= 2**63-1
              and value >= seconds_ns(caller['context']['startedSeconds']), 'CLOCK_WINDOW')
        elapsed_ns = value-seconds_ns(caller['context']['startedSeconds'])
        clock_usable = True
        check(elapsed_ns < limit*1_000_000_000, 'PERIOD_EXPIRED')

    def result():
        staged = bool(journal.records)
        return {'error': error, 'failureStage': failed_stage, 'captureReturned': capture_returned,
                'observationStaged': staged, 'receipt': copy_value(receipt),
                'narrowSuccess': staged and receipt is not None and receipt.get('storedClaimOnly') is True
                    and journal.firstFailure is None and not journal.secondary and failed_stage is None,
                'firstFailure': copy_value(journal.firstFailure), 'secondary': copy_value(journal.secondary),
                'receiptCallSecondary': copy_value(receipt_secondary), 'receiptCallJournalChanged': receipt_changed,
                'postSnapshotErrorsPersisted': False, 'rootPreparationCovered': False,
                'receiptCustodyVerified': False, 'durabilityProven': False,
                'nativeExecutionProven': False, 'apiExecutionVerified': False,
                'sourceAttested': False, 'runtimeImageAttested': False,
                'threadCount': None, 'complete': False, 'admission': 'NOT_ADMITTED',
                'canProceed': False, 'stop': True}

    if getattr(journal, '_handoff_consumed', False) is not False:
        failed(SensorError('CAPTURE_RETRY_DENIED'))
        return result()
    journal._handoff_consumed = True
    try:
        check(caller['receiptAttempted'] is False, 'RECEIPT_REPLAY_DENIED')
        check(type(handoff) is dict and set(handoff) ==
              {'owner', 'error', 'journal', 'ownerReturned', 'complete', 'admission'}, 'INVOCATION_OWNER_MISMATCH')
        check(handoff['journal'] is journal and getattr(journal, '_preowner_attempted', None) is True
              and type(handoff['ownerReturned']) is bool and handoff['complete'] is False
              and type(handoff['admission']) is str and handoff['admission'] == 'NOT_ADMITTED',
              'INVOCATION_OWNER_MISMATCH')
        owner = handoff['owner']
        if handoff['ownerReturned']:
            check(handoff['error'] is None and type(owner) is SensorInvocation
                  and owner._journal is journal and same_record(owner._context, caller['context']),
                  'INVOCATION_OWNER_MISMATCH')
            check(owner._binding_kind == 'MOCK_ONLY' and owner._binder_call_observed is False
                  and owner._sensor._binding_mode == 'FAKE_BINDING', 'WINDOWS_SENSOR_BIND_BLOCKED')
            check(owner._attempted is False, 'CAPTURE_RETRY_DENIED')
            check(owner._redeemed is False and owner._ticket is None and owner._issued_view is None
                  and owner._capture is None, 'RECEIPT_REPLAY_DENIED')
            check(journal.firstFailure is None and not journal.secondary and before_records == 0, 'RECORD_AFTER_FAILURE')
            check(owner._sensor.clock is clock, 'CLOCK_CALLABLE_MISMATCH')
        else:
            check(owner is None and isinstance(handoff['error'], BaseException)
                  and journal.firstFailure is not None, 'INVOCATION_OWNER_MISMATCH')
            error, failed_stage = handoff['error'], 'PREOWNER'
        check(same_record(caller['context'], caller['_receiptContext']), 'CONTEXT_MISMATCH')
        check(callable(now_unix_ms) and (journal.writer is None or callable(journal.writer)), 'WRITER')
        prepare_w_sensor0(caller['context'], expected_context, clock, budget_clock,
                         now_unix_ms=now_unix_ms(), abi=static_abi())
        journal_current()
        context_ready = True
        budget(100 if owner is not None else 120)
        stage = 'ROOT'
        check(type(storage) is dict and storage.get('injected_only') is True
              and storage['check_root'](caller['root'], caller['context']['runId']) is True, 'WRITE_UNCONFIRMED')
        journal_current()
        root_ready = True
        if owner is not None:
            stage = 'CAPTURE'; budget(100)
            current_unix_ms = now_unix_ms(); journal_current()
            ticket, view = owner.capture(phase, now_unix_ms=current_unix_ms)
            capture_returned = True
            journal_current()
            check(owner._journal is journal and owner._attempted is True and owner._redeemed is False
                  and ticket is owner._ticket and view is owner._issued_view, 'INVOCATION_OWNER_MISMATCH')
            # 수집 후 오류/기간 만료도 cleanup reserve 안에서 record 한 번으로 진단 staging한다.
            stage = 'RECORD'; budget(120)
            current_unix_ms = now_unix_ms(); journal_current()
            summary = owner.record(ticket, view, expected_context, now_unix_ms=current_unix_ms, expected_bytes=expected_bytes)
            journal_current()
            check(owner._journal is journal and owner._redeemed is True
                  and same_record(summary, SensorInvocation.summary(owner)), 'INVOCATION_OWNER_MISMATCH')
            if journal.firstFailure is None:
                check(len(journal.records) == before_records+1, 'OBSERVATION_ADMISSION_INVALID')
            else:
                failed_stage = 'RECORD'
            budget(100)
    except BaseException as failure:
        failed(failure)
    try:
        journal_current()
    except BaseException as failure:
        failed(failure)

    # root/clock가 불명확하면 저장을 추측 시도하지 않는다. cleanup은 이 함수가 소유하지 않는다.
    if context_ready and root_ready and clock_usable is True and caller.get('journal') is journal:
        stage = 'RECEIPT'
        previous = copy_value([journal.firstFailure, journal.secondary])
        secondary_count = len(journal.secondary)
        try:
            budget(120)
            journal_current()
            receipt = save_receipt(caller, storage)
            journal_current()
            check(type(receipt) is dict and type(receipt.get('storedClaimOnly')) is bool
                  and receipt.get('durabilityProven') is False and receipt.get('complete') is False
                  and receipt.get('admission') == 'NOT_ADMITTED', 'WRITE_UNCONFIRMED')
            if not receipt['storedClaimOnly'] and failed_stage is None:
                failed_stage = 'RECEIPT'
            budget(120)
        except BaseException as failure:
            failed(failure)
        receipt_secondary = copy_value(journal.secondary[secondary_count:])
        receipt_changed = not same_record(previous, [journal.firstFailure, journal.secondary])
    return result()
