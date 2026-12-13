"""생성자가 반환되기 전 실패하면 이미 획득한 검증 전용 자원만 역순으로 정리한다."""
from functools import wraps


def initialization_safe(constructor):
    """상속된 생성자 중 가장 바깥 생성자가 성공할 때까지 정리 책임을 유지한다."""
    @wraps(constructor)
    def guarded(owner, *args, **kwargs):
        depth = getattr(owner, '_initialization_depth', 0)
        outermost = depth == 0
        if outermost: owner._initialization_cleanups = []
        owner._initialization_depth = depth + 1
        try:
            result = constructor(owner, *args, **kwargs)
        except BaseException as original:
            if outermost:
                failures = [original]
                callbacks = owner._initialization_cleanups
                owner._initialization_cleanups = []
                for cleanup in reversed(callbacks):
                    try: cleanup()
                    except BaseException as failure: failures.append(failure)
                if len(failures) > 1:
                    raise BaseExceptionGroup('부분 초기화 원인과 소유 자원 정리 실패를 함께 보존합니다.', failures) from original
            raise
        else:
            # 정상 생성 뒤에는 각 하네스의 기존 close가 자원 수명을 관리한다.
            if outermost: owner._initialization_cleanups = []
            return result
        finally:
            owner._initialization_depth = depth
    return guarded


def on_initialization_failure(owner, cleanup):
    owner._initialization_cleanups.append(cleanup)


def close_initialization_handles(handles):
    failures = []
    for handle in reversed(handles):
        try: handle.close()
        except BaseException as failure: failures.append(failure)
    if failures: raise BaseExceptionGroup('부분 초기화 중 로그 핸들 정리에 실패했습니다.', failures)


def stop_initialization_thread(thread, stop_event=None, shutdown=None):
    """시작되지 않은 스레드에는 join을 호출하지 않고, 시작된 전용 스레드는 종료를 확인한다."""
    failures = []
    if stop_event is not None:
        try: stop_event.set()
        except BaseException as failure: failures.append(failure)
    started = getattr(thread, 'ident', None) is not None
    try: alive = thread.is_alive(); started = started or alive
    except BaseException as failure: failures.append(failure); alive = False
    if started:
        if shutdown is not None and alive:
            try: shutdown()
            except BaseException as failure: failures.append(failure)
        try:
            thread.join(5)
            if thread.is_alive(): failures.append(RuntimeError('부분 초기화 중 검증 전용 스레드 종료를 확인하지 못했습니다.'))
        except BaseException as failure: failures.append(failure)
    if failures: raise BaseExceptionGroup('부분 초기화 중 검증 스레드 정리에 실패했습니다.', failures)
