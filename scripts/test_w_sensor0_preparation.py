"""W-SENSOR-0 준비 경계의 직접 영향 subset. 실제 binder/WinAPI는 호출하지 않는다."""
import sys
import controller_self_windows as adapter
from controller_os_observation import (SensorError, ObservationJournal, prepared_observation,
                                       observation, seconds_ns, cpu_ns, copy_value)

# 명시한 독립 subset에서만 caller를 import한다. 일반 import/기존 subset에는 영향을 주지 않는다.
_precreate_subset = __name__ == '__main__' and sys.argv[1:] == ['--precreate-only']
if _precreate_subset:
    _json_before = {name: value for name, value in sys.modules.items()
                    if name == '_json' or name == 'json' or name.startswith('json.')}
    try:
        sys.modules['_json'] = None
        from w_sensor0_caller import prepare_caller, validate_precreate_admission
    finally:
        # 부재/None/기존 module 객체를 그대로 복원한다. 새 순수 JSON 캐시도 외부에 남기지 않는다.
        for _name in tuple(sys.modules):
            if _name == '_json' or _name == 'json' or _name.startswith('json.'):
                if _name not in _json_before:
                    del sys.modules[_name]
        sys.modules.update(_json_before)


def context():
    return {'runId': 'a'*32, 'sourceCommit': 'b'*40, 'clockId': 'caller-monotonic',
            'startedSeconds': 10.0, 'pythonImageSha256': 'c'*64,
            'observedBeforeUnixMs': 100_000, 'expiresUnixMs': 130_000}


def ok(data=None, value=1, error=0):
    return {'returnValue': value, 'lastError': error, 'data': {} if data is None else data}


def parts(value): return [value >> 32, value & 0xffffffff]


class Fake:
    def __init__(self):
        self.calls, self.failure_api = [], None
        self.times_count = self.pid_count = 0
        self.clock_values = [10_000_000_100, 10_000_000_200]
    def clock(self):
        value = self.clock_values.pop(0)
        if isinstance(value, BaseException): raise value
        return value
    def call(self, name, *args):
        self.calls.append((name, args))
        if self.failure_api == name: return ok(value=0, error=5)
        if name == 'GetCurrentProcess': return ok(value=2**64-1)
        if name == 'GetCurrentProcessId':
            self.pid_count += 1
            return ok(value=41)
        if name == 'GetProcessTimes':
            self.times_count += 1
            return ok({'creation': parts(1000), 'kernel': parts(10+self.times_count),
                       'user': parts(20+self.times_count)})
        if name == 'K32GetProcessMemoryInfo':
            return ok({'cb': 80, 'privateUsage': 50, 'workingSetSize': 90,
                       'peakPagefileUsage': 100, 'peakWorkingSetSize': 120})
        return ok({'count': 4})
    def table(self):
        return {name: (lambda *args, api=name: self.call(api, *args)) for name in adapter.APIS}
    def sensor(self): return adapter.SelfWindowsAdapter(self.table(), self.clock, fake_only=True)


class ExpectedError:
    def __enter__(self): return self
    def __exit__(self, kind, error, traceback):
        if kind is None: raise AssertionError('예외가 필요합니다.')
        return issubclass(kind, SensorError)


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def precreate_fixture(self):
        if not _precreate_subset:
            raise AssertionError('PRECHECK 테스트는 --precreate-only 독립 subset에서만 실행합니다.')
        fake = Fake(); clock = fake.clock; ctx = context()
        caller = prepare_caller(ctx, ctx, clock, clock, None, now_unix_ms=100_010,
                                receipt_root=object(), reserved_bytes=16000)
        units = {'userCpu': 'ns', 'kernelCpu': 'ns', 'cpuRate': 'basisPoints', 'affinity': 'bitmask',
                 'privateCommit': 'bytes', 'workingSet': 'bytes', 'virtualReservation': 'bytes',
                 'handles': 'count', 'threads': 'count', 'processes': 'count'}
        # 모든 수치는 형식 검증용 fixture다. 운영 상한 제안이나 승인값이 아니다.
        evidence = {'scope': 'TEST_ONLY_PRECHECK', 'stage': 'PRECHECK', 'context': copy_value(ctx),
                    'time': {'origin': 'CALLER_SUPPLIED_UNPROVEN', 'clockId': ctx['clockId'],
                             'startedNs': 10_000_000_000, 'observedNs': 10_000_000_100},
                    'review': {'origin': 'INDEPENDENT_PRESTART_REVIEW_RECORD', 'owner': 'reviewer',
                               'artifactId': 'review', 'pImageSha256': 'd'*64, 'conditionsSha256': 'e'*64,
                               'reviewedUnixMs': 99_000, 'pStartedUnixMs': 100_000},
                    'caps': {actor: {'owner': 'owner', 'contractId': actor+'-plan',
                                    'limits': {name: {'value': 1, 'unit': unit, 'enforcement': 'OBSERVE_STOP'}
                                               for name, unit in units.items()}} for actor in ('P', 'M')},
                    'boundary': {'owner': 'owner', 'parentPlanId': 'parent', 'outerJobPlanId': 'outer',
                                 'inheritancePlanId': 'inheritance', 'state': 'KNOWN_PLAN'},
                    'root': {'owner': 'owner', 'leaseId': 'lease', 'state': 'KNOWN_PLAN'},
                    'ledger': {'owner': 'owner', 'state': 'KNOWN_PLAN', 'logicalReservedBytes': 16000,
                               'logicalRequiredBytes': 100, 'logicalUnknownBytes': 0,
                               'readRemainingBytes': 16000, 'readRequiredBytes': 100},
                    'receipt': {'owner': 'receiver', 'deathCustodyOwner': 'parent',
                                'planId': 'receipt', 'state': 'KNOWN_PLAN'}, 'attempts': {'M': 0, 'T': 0}}
        return caller, evidence, copy_value(evidence), fake
    def precreate_result(self, fixture, *, elapsed_ns=100, now_unix_ms=100_010):
        caller, evidence, expected, fake = fixture
        before = (copy_value(caller['context']), copy_value(evidence), copy_value(expected),
                  copy_value(vars(caller['journal'])), dict(caller), list(fake.clock_values))
        result = validate_precreate_admission(caller, evidence, expected, now_unix_ms=now_unix_ms, elapsed_ns=elapsed_ns)
        after = (caller['context'], evidence, expected, vars(caller['journal']), caller, fake.clock_values)
        self.equal(before, after); self.equal([], fake.calls)
        self.equal(False, result['canProceed']); self.equal('BLOCKED', result['executionGate'])
        self.equal('NOT_ADMITTED', result['admission'])
        for key in ('nativeExecutionProven', 'apiExecutionVerified', 'sourceAttested',
                    'runtimeImageAttested', 'provenanceAuthenticated',
                    'rootOwnershipVerified', 'globalReservationVerified',
                    't0Proven', 'monotonicTimeProven', 'osResourceCapProven'):
            self.equal(False, result[key])
        return result
    def precreate_denied(self, fixture, **kwargs):
        row = self.precreate_result(fixture, **kwargs)
        self.equal(False, row['allowInTestModel']); self.equal('STOP', row['nextStage'])
        self.equal(True, type(row['failureReason']) is str)
        self.equal('UNKNOWN', row['custodyObligation'])
    def test_precreate_model_only(self):
        fx = self.precreate_fixture(); row = self.precreate_result(fx)
        self.equal(True, row['allowInTestModel']); self.equal('MODEL_ONLY_INPUT_VALID', row['nextStage'])
        self.equal(None, row['failureReason']); self.equal('MODEL_NO_CREATE_ATTEMPT', row['custodyObligation'])
        # 입력을 바꾸지 않아 같은 결과일 뿐 실행용 one-shot capability를 발급하지 않는다.
        self.equal(row, self.precreate_result(fx))
    def test_precreate_missing_records(self):
        for key in ('review', 'caps', 'boundary', 'root', 'ledger', 'receipt', 'attempts'):
            fx = self.precreate_fixture(); del fx[1][key]; self.precreate_denied(fx)
    def test_precreate_self_review_rejected(self):
        fx = self.precreate_fixture(); fx[1]['review']['origin'] = 'SELF_HASH_ONLY'; self.precreate_denied(fx)
        fx = self.precreate_fixture(); fx[1]['review']['reviewedUnixMs'] = 100_001; self.precreate_denied(fx)
    def test_precreate_context_mismatch(self):
        for key, value in (('sourceCommit', 'f'*40), ('clockId', 'other'), ('startedSeconds', 11.0)):
            fx = self.precreate_fixture(); fx[1]['context'][key] = value; self.precreate_denied(fx)
    def test_precreate_stale(self):
        fx = self.precreate_fixture(); fx[1]['context']['expiresUnixMs'] = 100_010; self.precreate_denied(fx)
    def test_precreate_elapsed(self):
        for value in (-1, True, 100*1_000_000_000, 120*1_000_000_000):
            self.precreate_denied(self.precreate_fixture(), elapsed_ns=value)
    def test_precreate_time_missing(self):
        fx = self.precreate_fixture(); del fx[1]['time']; self.precreate_denied(fx)
    def test_precreate_time_binding(self):
        for key, value in (('clockId', 'other'), ('startedNs', 0), ('observedNs', 10_000_000_101),
                           ('observedNs', True), ('origin', 'OS_PROVEN')):
            fx = self.precreate_fixture()
            fx[1]['time'][key] = value; fx[2]['time'][key] = value
            self.precreate_denied(fx)
    def test_precreate_time_domains_separate(self):
        fx = self.precreate_fixture()
        row = self.precreate_result(fx, now_unix_ms=100_020)
        self.equal(True, row['allowInTestModel']); self.equal(False, row['t0Proven'])
        self.equal(False, row['monotonicTimeProven'])
    def test_precreate_observe_stop_is_not_ready(self):
        fx = self.precreate_fixture()
        row = self.precreate_result(fx)
        self.equal(True, row['allowInTestModel']); self.equal('MODEL_ONLY_INPUT_VALID', row['nextStage'])
        self.equal(False, row['osResourceCapProven']); self.equal(False, row['canProceed'])
        for document in (fx[1], fx[2]):
            for plan in document['caps'].values():
                for limit in plan['limits'].values(): limit['enforcement'] = 'OS_HARD'
        row = self.precreate_result(fx)
        self.equal('MODEL_ONLY_INPUT_VALID', row['nextStage']); self.equal(False, row['osResourceCapProven'])
    def test_precreate_json_cache_restored(self):
        current = {name: value for name, value in sys.modules.items()
                   if name == '_json' or name == 'json' or name.startswith('json.')}
        self.equal(set(_json_before), set(current))
        for name, value in _json_before.items(): self.equal(True, current[name] is value)
    def test_precreate_caps_unspecified(self):
        for actor in ('P', 'M'):
            for value in (None, 0, -1, True, 'pending'):
                fx = self.precreate_fixture(); fx[1]['caps'][actor]['limits']['privateCommit']['value'] = value
                self.precreate_denied(fx)
            fx = self.precreate_fixture(); del fx[1]['caps'][actor]; self.precreate_denied(fx)
    def test_precreate_cap_unit_owner(self):
        fx = self.precreate_fixture(); fx[1]['caps']['M']['limits']['privateCommit']['unit'] = 'RSS'
        self.precreate_denied(fx)
        fx = self.precreate_fixture(); fx[1]['caps']['P']['owner'] = 'UNKNOWN'; self.precreate_denied(fx)
    def test_precreate_responsibility_unknown(self):
        for key in ('boundary', 'root', 'ledger', 'receipt'):
            fx = self.precreate_fixture(); fx[1][key]['state'] = 'UNKNOWN'; self.precreate_denied(fx)
            fx = self.precreate_fixture(); fx[1][key]['owner'] = ''; self.precreate_denied(fx)
    def test_precreate_global_reservation(self):
        for key, value in (('logicalReservedBytes', 1), ('logicalUnknownBytes', 1),
                           ('readRemainingBytes', 0), ('logicalReservedBytes', 16*1024*1024+1)):
            fx = self.precreate_fixture(); fx[1]['ledger'][key] = value; self.precreate_denied(fx)
    def test_precreate_attempt_replay(self):
        for actor in ('M', 'T'):
            fx = self.precreate_fixture(); fx[1]['attempts'][actor] = 1; self.precreate_denied(fx)
        for key in ('_preowner_attempted', '_handoff_consumed'):
            fx = self.precreate_fixture(); setattr(fx[0]['journal'], key, True); self.precreate_denied(fx)
        fx = self.precreate_fixture(); fx[0]['receiptAttempted'] = True; self.precreate_denied(fx)
    def test_precreate_postcreate_out_of_scope(self):
        for key in ('originalHandles', 'partialCreate', 'membership', 'nestedJob', 'breakaway',
                    'mReadiness', 'resumeResult'):
            fx = self.precreate_fixture(); fx[1][key] = 'UNKNOWN'; self.precreate_denied(fx)
        fx = self.precreate_fixture(); fx[1]['stage'] = 'FINAL_ADMISSION'; self.precreate_denied(fx)
    def test_precreate_expected_binding(self):
        fx = self.precreate_fixture(); fx[2]['review']['pImageSha256'] = 'f'*64; self.precreate_denied(fx)
        fx = self.precreate_fixture(); fx[2]['receipt']['deathCustodyOwner'] = 'other'; self.precreate_denied(fx)
    def test_precreate_type_confusion(self):
        fx = self.precreate_fixture(); fx[1]['attempts']['T'] = False; self.precreate_denied(fx)
        fx = self.precreate_fixture(); fx[1]['root']['leaseId'] = object()
        row = validate_precreate_admission(fx[0], fx[1], fx[2], now_unix_ms=100_010, elapsed_ns=100)
        self.equal(False, row['allowInTestModel'])
    def test_precreate_alias_rejected_unchanged(self):
        fx = self.precreate_fixture(); fx[1]['caps']['M'] = fx[1]['caps']['P']
        row = validate_precreate_admission(fx[0], fx[1], fx[2], now_unix_ms=100_010, elapsed_ns=100)
        self.equal(False, row['allowInTestModel']); self.equal(True, fx[1]['caps']['M'] is fx[1]['caps']['P'])
        self.equal(None, fx[0]['journal'].firstFailure); self.equal([], fx[3].calls)
    def test_precreate_error_staging_untouched(self):
        fx = self.precreate_fixture(); original = {'code': 'ORIGINAL'}
        fx[0]['journal'].firstFailure = original; fx[0]['journal'].records.append({'partial': True})
        self.precreate_denied(fx); self.equal(True, fx[0]['journal'].firstFailure is original)
    def test_precreate_no_native_imports(self):
        self.test_no_native_imports()
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in adapter.bind_windows.__code__.co_consts)
    def pair(self):
        fake = Fake(); sensor = fake.sensor()
        return fake, sensor.collect_baseline(), sensor.collect()
    def result(self, raw=None, baseline=None, ctx=None, expected=None):
        if raw is None or baseline is None:
            _, baseline, raw = self.pair()
        return prepared_observation(raw, baseline, ctx or context(), expected or context(),
                                    'PREPARE', now_unix_ms=100_010)
    def error(self, code, **kwargs):
        row = self.result(**kwargs)
        self.equal(True, code in [error['code'] for error in row['errors']])
        self.equal(False, row['complete']); self.equal('NOT_ADMITTED', row['admission'])
        return row
    def ack(self, **changes):
        row = {'accepted': True, 'writtenBytes': 100, 'flushConfirmed': True, 'fsyncConfirmed': True}
        row.update(changes)
        return row
    def test_static_x64_sizes(self):
        abi = adapter.static_abi(); self.equal(8, abi['pointerBytes']); self.equal(4, abi['boolBytes'])
        self.equal(8, abi['filetime']['size']); self.equal(80, abi['memory']['size'])
        self.equal(False, abi['runtimeVerified'])
    def test_static_offsets(self):
        abi = adapter.static_abi()
        self.equal({'low': 0, 'high': 4}, abi['filetime']['offsets'])
        self.equal(8, abi['memory']['offsets']['peakWorkingSet'])
        self.equal(72, abi['memory']['offsets']['private'])
    def test_32bit_unsupported(self):
        with ExpectedError(): adapter.static_abi(4)
    def test_bool_pointer_rejected(self):
        with ExpectedError(): adapter.static_abi(True)
    def test_signature_allowlist(self):
        self.equal(set(adapter.APIS), set(adapter.SIGNATURES))
        self.equal(('BOOL', ('HANDLE', 'MEMORY*', 'DWORD')), adapter.SIGNATURES['K32GetProcessMemoryInfo'])
    def test_prep_no_calls_and_gate(self):
        f = Fake(); clock = f.clock
        row = adapter.prepare_w_sensor0(context(), context(), clock, clock, now_unix_ms=100_010, abi=adapter.static_abi())
        self.equal([], f.calls); self.equal(0, f.pid_count)
        self.equal([10_000_000_100, 10_000_000_200], f.clock_values)
        self.equal('BLOCKED', row['executionGate']); self.equal(10, row['maxDirectCalls'])
    def test_abi_mismatch(self):
        f = Fake(); clock = f.clock; abi = adapter.static_abi(); abi['memory']['size'] = 72
        with ExpectedError(): adapter.prepare_w_sensor0(context(), context(), clock, clock, now_unix_ms=100_010, abi=abi)
    def test_clock_callable_mismatch(self):
        f = Fake()
        with ExpectedError(): adapter.prepare_w_sensor0(context(), context(), f.clock, lambda: 0, now_unix_ms=100_010, abi=adapter.static_abi())
    def test_source_mismatch(self):
        ctx = context(); ctx['sourceCommit'] = 'd'*40; self.error('CONTEXT_MISMATCH', ctx=ctx)
    def test_run_mismatch(self):
        ctx = context(); ctx['runId'] = 'd'*32; self.error('CONTEXT_MISMATCH', ctx=ctx)
    def test_image_mismatch(self):
        ctx = context(); ctx['pythonImageSha256'] = 'd'*64; self.error('CONTEXT_MISMATCH', ctx=ctx)
    def test_clock_epoch_mismatch(self):
        ctx = context(); ctx['startedSeconds'] = 0; self.error('CONTEXT_MISMATCH', ctx=ctx)
    def test_clock_identity_mismatch(self):
        ctx = context(); ctx['clockId'] = 'another'; self.error('CONTEXT_MISMATCH', ctx=ctx)
    def test_context_missing(self):
        ctx = context(); del ctx['clockId']; self.error('CONTEXT_FIELDS', ctx=ctx)
    def test_bad_source_format(self):
        ctx = context(); ctx['sourceCommit'] = 'wrong'; self.error('CONTEXT_IDENTITY', ctx=ctx, expected=ctx)
    def test_expired_not_reset_by_sample(self):
        ctx = context(); ctx['observedBeforeUnixMs'] = 69_000; ctx['expiresUnixMs'] = 99_000
        self.error('SOURCE_FRESHNESS', ctx=ctx, expected=ctx)
    def test_more_than_30s(self):
        ctx = context(); ctx['expiresUnixMs'] = 140_000; self.error('SOURCE_FRESHNESS', ctx=ctx, expected=ctx)
    def test_seconds_epoch_preserved(self): self.equal(10_000_000_000, seconds_ns(10.0))
    def test_seconds_overflow(self):
        with ExpectedError(): seconds_ns(2**63)
    def test_seconds_nonfinite(self):
        with ExpectedError(): seconds_ns(float('inf'))
    def test_cpu_high_low(self): self.equal(((1 << 32)+2)*100, cpu_ns([1, 2]))
    def test_cpu_overflow(self):
        with ExpectedError(): cpu_ns(parts((2**63-1)//100+1))
    def test_baseline_three_and_sample_seven(self):
        f = Fake(); sensor = f.sensor(); baseline = sensor.collect_baseline()
        self.equal(3, len(f.calls)); self.equal(0, len(f.clock_values)-2)
        raw = sensor.collect(); self.equal(10, len(f.calls))
        row = self.result(raw, baseline); self.equal([], row['errors'])
        self.equal(1000, row['values']['startIdentity']); self.equal(200, row['values']['elapsedNs'])
    def test_pseudo_handle_no_ownership(self):
        f, baseline, raw = self.pair(); row = self.result(raw, baseline)
        self.equal('BORROWED_SELF_PSEUDO_NO_CLOSE', row['handleOwnership'])
        self.equal(False, any(name in ('CloseHandle', 'OpenProcess') for name, _ in f.calls))
    def test_baseline_partial_preserves_first(self):
        f = Fake(); f.failure_api = 'GetProcessTimes'; baseline = f.sensor().collect_baseline()
        _, _, raw = self.pair(); row = self.error('BASELINE_PARTIAL', raw=raw, baseline=baseline)
        self.equal('API_RETURNED_FALSE', row['errors'][0]['code'])
    def test_baseline_order(self):
        _, baseline, raw = self.pair(); baseline['events'].reverse(); self.error('BASELINE_ORDER', raw=raw, baseline=baseline)
    def test_baseline_pseudo_mismatch(self):
        _, baseline, raw = self.pair(); baseline['events'][0]['result']['returnValue'] = 99
        self.error('SELF_HANDLE_MISMATCH', raw=raw, baseline=baseline)
    def test_baseline_pid_mismatch(self):
        _, baseline, raw = self.pair(); baseline['events'][1]['result']['returnValue'] = 42
        self.error('PID_IDENTITY_CHANGED', raw=raw, baseline=baseline)
    def test_baseline_pid_reuse(self):
        _, baseline, raw = self.pair(); baseline['events'][2]['result']['data']['creation'] = parts(1001)
        self.error('START_IDENTITY_CHANGED', raw=raw, baseline=baseline)
    def test_baseline_mode_mismatch(self):
        _, baseline, raw = self.pair(); baseline['bindingMode'] = 'OS_REPORTED_UNATTESTED'
        self.error('BASELINE_FIELDS', raw=raw, baseline=baseline)
    def test_os_declaration_not_attestation(self):
        _, baseline, raw = self.pair()
        baseline['bindingMode'] = raw['bindingMode'] = 'OS_REPORTED_UNATTESTED'
        row = self.result(raw, baseline); self.equal([], row['errors'])
        for key in ('apiExecutionVerified', 'sourceAttested', 'runtimeImageAttested', 'trustedSensorProven', 'osResourceCapProven'):
            self.equal(False, row[key])
        self.equal(False, row['complete']); self.equal('NOT_ADMITTED', row['admission'])
    def test_legacy_fake_boundary_stays_fake(self):
        _, baseline, raw = self.pair(); raw['bindingMode'] = 'OS_REPORTED_UNATTESTED'
        row = observation(raw, {'pid': 41, 'startIdentity': 1000, 'runId': 'a'*32}, 10_000_000_000, 'PREPARE')
        self.equal(True, 'BINDING_MODE_NOT_APPROVED' in [x['code'] for x in row['errors']])
    def test_memory_units_distinct(self):
        row = self.result(); self.equal(50, row['values']['committedBytes']); self.equal(90, row['values']['workingSetBytes'])
        self.equal('bytes', row['units']['memory']); self.equal('nanoseconds', row['units']['cpu'])
    def test_thread_and_budget_unsupported(self):
        row = self.result(); self.equal(None, row['threadCount']); self.equal(None, row['fileLedger'])
        self.equal(True, 'globalFileReservation' in row['unavailable'])
    def test_false_and_stale_error(self):
        f = Fake(); sensor = f.sensor(); baseline = sensor.collect_baseline()
        f.failure_api = 'K32GetProcessMemoryInfo'; raw = sensor.collect()
        row = self.error('API_RETURNED_FALSE', raw=raw, baseline=baseline)
        self.equal(5, row['rawObservation']['events'][-1]['result']['lastError'])
    def test_success_stale_error(self):
        _, baseline, raw = self.pair(); raw['events'][3]['result']['lastError'] = 123
        self.equal([], self.result(raw, baseline)['errors'])
    def test_short_receipt(self):
        journal = ObservationJournal(lambda row: self.ack(writtenBytes=99))
        self.equal(False, journal.record_partial(self.result(), 100)); self.equal('WRITE_UNCONFIRMED', journal.firstFailure['code'])
    def test_rejected_receipt(self):
        journal = ObservationJournal(lambda row: self.ack(accepted=False))
        self.equal(False, journal.record_partial(self.result(), 100))
    def test_fsync_unconfirmed(self):
        journal = ObservationJournal(lambda row: self.ack(fsyncConfirmed=None))
        self.equal(False, journal.record_partial(self.result(), 100)); self.equal('WRITE_UNCONFIRMED', journal.firstFailure['code'])
    def test_flush_unconfirmed(self):
        journal = ObservationJournal(lambda row: self.ack(flushConfirmed=False))
        self.equal(False, journal.record_partial(self.result(), 100))
    def test_missing_receipt(self):
        journal = ObservationJournal(lambda row: None)
        self.equal(False, journal.record_partial(self.result(), 100))
    def test_partial_receipt_is_not_durable(self):
        journal = ObservationJournal(lambda row: self.ack())
        self.equal(True, journal.record_partial(self.result(), 100))
        for key in ('durabilityProven', 'reservationVerified', 'globalBudgetVerified'):
            self.equal(False, journal.records[0][key])
        self.equal(False, journal.records[0]['observation']['complete'])
    def test_writer_exception(self):
        def broken(row): raise OSError('비공개 fake writer 오류')
        journal = ObservationJournal(broken); self.equal(False, journal.record_partial(self.result(), 100))
        self.equal('WRITE_FAILED', journal.firstFailure['code']); self.equal('OSError', journal.firstFailure['exceptionType'])
    def test_api_clock_writer_cleanup_first_failure(self):
        f = Fake(); sensor = f.sensor(); baseline = sensor.collect_baseline()
        f.failure_api = 'K32GetProcessMemoryInfo'; f.clock_values = [10_000_000_100, MemoryError()]
        raw = sensor.collect(); row = self.result(raw, baseline)
        def broken(value): raise MemoryError()
        journal = ObservationJournal(broken); journal.record_partial(row, 100)
        journal.failure({'code': 'CLEANUP_FAILED', 'exceptionType': 'OSError'})
        self.equal('API_RETURNED_FALSE', journal.firstFailure['code'])
        codes = [x['code'] for x in journal.secondary]
        self.equal(True, 'CLOCK_UNKNOWN' in codes); self.equal(True, 'WRITE_FAILED' in codes)
        self.equal('CLEANUP_FAILED', codes[-1])
    def test_no_receipt_retry(self):
        calls = []
        def broken(row): calls.append(1); return self.ack(writtenBytes=1)
        journal = ObservationJournal(broken); journal.record_partial(self.result(), 100)
        journal.record_partial(self.result(), 100); self.equal(1, len(calls))
        self.equal('RECORD_AFTER_FAILURE', journal.secondary[-1]['code'])
    def test_incomplete_cannot_admit(self):
        row = self.result(); row['complete'] = True
        journal = ObservationJournal(lambda row: self.ack()); self.equal(False, journal.record_partial(row, 100))
    def test_no_new_file_budget(self):
        journal = ObservationJournal(lambda row: self.ack())
        self.equal(False, journal.record_partial(self.result(), 16*1024*1024+1))
    def test_no_native_imports(self):
        for name in ('ctypes', 'psutil', 'subprocess', 'g1_empty_job', 'g2_single_helper', 'g2_job_list_native'):
            self.equal(False, name in sys.modules)
        self.equal(False, 'C' in vars(adapter)); self.equal(False, 'kernel' in vars(adapter))
    def test_binder_static_guard(self):
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in adapter.bind_windows.__code__.co_consts)
        self.equal(0, adapter.bind_windows.__code__.co_argcount)


if __name__ == '__main__':
    suite = Tests()
    names = sorted(name for name in dir(suite) if name.startswith('test_'))
    if sys.argv[1:] == ['--precreate-only']:
        names = [name for name in names if name.startswith('test_precreate_')]
    elif sys.argv[1:]:
        raise SystemExit('지원하지 않는 테스트 선택 인자입니다.')
    else:
        names = [name for name in names if not name.startswith('test_precreate_')]
    passed = 0
    for name in names:
        try:
            getattr(suite, name)()
            passed += 1
            print('PASS ' + name)
        except BaseException as failure:
            failed = int(isinstance(failure, AssertionError)); errors = 1-failed
            print('FAIL ' + name + ' ' + type(failure).__name__)
            print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed) + ' fail=' + str(failed)
                  + ' errors=' + str(errors) + ' skip=0 not_run=' + str(len(names)-passed-1))
            raise SystemExit(1)
    print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed)
          + ' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')
