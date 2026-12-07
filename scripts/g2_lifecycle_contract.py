"""OS와 무관한 G2 차단 계약과 정리 판단 모델. native 실행 보증이 아니다."""


def execution_gate():
    # 인자나 승인 플래그로 해제할 수 없다. native 생성 소유권 설계가 먼저 필요하다.
    return {'status': 'BLOCKED', 'exitCode': 4, 'reason': 'G2_CREATE_OWNERSHIP_P1_UNRESOLVED',
            'g2Runs': 0, 'nativeSafety': 'NOT_TESTED'}


def ownership(outcome, assigned=False, returned_handles=False):
    """PID/부분 output만으로 소유권을 승격하지 않는다."""
    if outcome not in ('NOT_ATTEMPTED', 'RETURNED_FAILURE', 'UNKNOWN', 'SUCCESS_CONFIRMED'):
        raise ValueError('알 수 없는 생성 결과입니다.')
    confirmed = outcome == 'SUCCESS_CONFIRMED' and returned_handles
    return {'outcome': outcome, 'handleControlAllowed': confirmed,
            'possibleUnassignedChild': outcome == 'UNKNOWN' or confirmed and not assigned,
            'jobCloseProvesExit': False, 'pidReopenAllowed': False,
            'state': 'OWNED_ASSIGNED' if confirmed and assigned else
                     'OWNED_UNASSIGNED' if confirmed else
                     'UNKNOWN_OWNERSHIP' if outcome == 'UNKNOWN' or outcome == 'SUCCESS_CONFIRMED' else 'NO_CHILD_CONFIRMED'}


def failure(state, phase, code, cleanup=False):
    """최초 원인과 정리 실패를 분리한다. 원문/경로/stack은 받지 않는다."""
    row = {'phase': phase, 'code': code}
    if state['firstFailure'] is None:
        state['firstFailure'] = row
    else:
        state['secondaryErrors'].append(row)
    if cleanup:
        state['cleanupErrors'].append(row)
    state['status'] = 'FAIL'


def cleanup_model(api, writer, outcome, assigned=False, returned_handles=False, primary=None):
    """가짜 handle/API로만 시험하는 의도 계약. 실제 controller의 finally 실행이 아니다."""
    owned = ownership(outcome, assigned, returned_handles)
    state = {'status': 'MODEL_PENDING', 'firstFailure': None, 'secondaryErrors': [],
             'cleanupErrors': [], 'ownedExitConfirmed': False, 'closed': [], 'attempts': [],
             'ownership': owned, 'receiptWritten': False, 'exitCode': 1}
    if primary is not None:
        failure(state, primary[0], primary[1])
    if owned['possibleUnassignedChild'] and not owned['handleControlAllowed']:
        failure(state, 'CREATE', 'UNKNOWN_CREATE_OWNERSHIP')
    if outcome == 'SUCCESS_CONFIRMED' and not owned['handleControlAllowed']:
        failure(state, 'CREATE', 'CONFIRMED_RESULT_WITHOUT_HANDLE_CUSTODY')

    def attempt(name):
        # 같은 handle의 close/terminate 재시도를 모델에서도 허용하지 않는다.
        state['attempts'].append(name)
        try:
            value = api(name)
            if (name.startswith('CLOSE_') or name == 'TERMINATE_OWN_PROCESS') and value is not True:
                raise ValueError('정리 성공 반환이 확인되지 않았습니다.')
            return True, value
        except BaseException as error:
            failure(state, name, type(error).__name__, cleanup=True)
            return False, None

    if owned['handleControlAllowed']:
        ok, wait = attempt('WAIT_OWN_PROCESS')
        if ok and wait == 'EXITED':
            state['ownedExitConfirmed'] = True
        elif ok and wait == 'LIVE':
            if state['firstFailure'] is None:
                failure(state, 'CLEANUP', 'UNEXPECTED_LIVE_HELPER', cleanup=True)
            terminated, _ = attempt('TERMINATE_OWN_PROCESS')
            if terminated:
                waited, after = attempt('WAIT_AFTER_TERMINATE')
                state['ownedExitConfirmed'] = waited and after == 'EXITED'
        elif ok:
            failure(state, 'WAIT', 'UNKNOWN_WAIT_RESULT', cleanup=True)
        if not state['ownedExitConfirmed']:
            failure(state, 'EXIT', 'OWN_EXIT_UNCONFIRMED', cleanup=True)
        for role in ('THREAD', 'PROCESS'):
            ok, _ = attempt('CLOSE_'+role)
            if ok:
                state['closed'].append(role)
    ok, _ = attempt('CLOSE_JOB')
    if ok:
        state['closed'].append('JOB')
    # close 실패나 kill-on-close 설정만으로 자식 종료를 추정하지 않는다.
    if state['firstFailure'] is None:
        state['status'] = 'MODEL_CLEANUP_COMPLETE_ONLY'
    try:
        writer(state)
        state['receiptWritten'] = True
    except BaseException as error:
        failure(state, 'RECEIPT_WRITE', type(error).__name__)
    state['exitCode'] = 0 if state['status'] == 'MODEL_CLEANUP_COMPLETE_ONLY' and state['receiptWritten'] else 1
    return state
