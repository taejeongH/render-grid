"""W-SENSOR-0 준비와 주입식 receipt 저장을 담당한다. native 호출 경로는 없다."""
import json
from controller_os_observation import ObservationJournal, SensorError, check, copy_value, same_record
from controller_self_windows import prepare_w_sensor0, static_abi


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
        journal.failure({'phase': phase,
            'code': error.code if isinstance(error, SensorError) else 'WRITE_FAILED',
            'exceptionType': type(error).__name__})
    def root_current():
        check(storage['check_root'](caller['root'], caller['context']['runId']) is True, 'WRITE_UNCONFIRMED')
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
        phase = 'RECEIPT_CREATE'; handle = storage['create_new'](caller['root'], temporary)
        check(type(handle) is object, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_WRITE'; root_current()
        written = storage['write'](handle, payload)
        check(type(written) is int and written == size, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_FLUSH'; check(storage['flush'](handle) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_FSYNC'; check(storage['fsync'](handle) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_CLOSE'; close_attempted = True
        check(storage['close'](handle) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_PUBLISH'; root_current()
        check(storage['publish_new'](caller['root'], temporary, final) is True, 'WRITE_UNCONFIRMED')
        phase = 'RECEIPT_ACCEPT'; root_current()
        check(storage['accept'](caller['root'], final, size) is True, 'WRITE_UNCONFIRMED')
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
    return {'storedClaimOnly': stored, 'durabilityProven': False,
            'rootOwnershipVerified': False, 'globalReservationVerified': False,
            'admission': 'NOT_ADMITTED', 'complete': False}
