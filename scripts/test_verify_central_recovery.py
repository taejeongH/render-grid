"""장애 주입 프록시의 전후 경계와 비밀값 비노출을 작은 HTTP 서버로 검증한다."""

from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
import time
from types import SimpleNamespace
import unittest

from verify_central_recovery import Gateway, free_port, http, histogram_counts, completed_empty_heartbeat


class HistogramParsingTest(unittest.TestCase):
    def test_helper_lambda_is_not_counted_as_a_live_request(self):
        result = histogram_counts('''
  1: 1 24 org.springframework.web.context.request.async.DeferredResult$$Lambda/0x123
  2: 2 48 java.lang.Object (java.base@21)
Total 3 72
''')
        self.assertEqual(0, result['deferred'])
        self.assertEqual(0, result['waiting'])
        self.assertEqual(1, result['deferredHelpers'])


class GatewayBoundaryTest(unittest.TestCase):
    def setUp(self):
        self.requests = 0
        self.claim_payload = None
        self.before_reply = lambda: None
        owner = self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_POST(self):
                self.rfile.read(int(self.headers.get('Content-Length', 0)))
                owner.requests += 1
                owner.before_reply()
                if owner.claim_payload is None:
                    self.send_response(204)
                    self.end_headers()
                else:
                    payload = json.dumps(owner.claim_payload).encode()
                    self.send_response(200)
                    self.send_header('Content-Length', str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
        self.upstream = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=self.upstream.serve_forever, daemon=True).start()
        self.owner = SimpleNamespace(server_port=self.upstream.server_port, gateway_port=free_port())
        self.gateway = Gateway(self.owner)
        self.base = f'http://127.0.0.1:{self.owner.gateway_port}'

    def tearDown(self):
        self.gateway.close()
        self.upstream.shutdown()
        self.upstream.server_close()

    def request(self):
        return http(self.base, '/api/v1/internal/attempts/2/received', {'executionRound': 1}, expected=204,
                    headers={'X-Worker-Id': '7', 'X-Recovery-Secret': 's' * 43})

    def test_before_and_after_barriers_preserve_the_actual_forwarding_boundary(self):
        for phase in ('before', 'after'):
            rule = self.gateway.barrier('/received', phase)
            baseline = self.requests
            with ThreadPoolExecutor(1) as pool:
                pending = pool.submit(self.request)
                try:
                    self.assertTrue(rule.seen.wait(2))
                    self.assertFalse(pending.done())
                    self.assertEqual(baseline + (phase == 'after'), self.requests)
                finally:
                    rule.release.set()
                self.assertEqual(b'', pending.result(2))
            self.assertEqual(baseline + 1, self.requests)

    def test_drop_after_commit_closes_connection_and_rule_is_consumed_once(self):
        rule = self.gateway.barrier('/received', 'after')
        with ThreadPoolExecutor(1) as pool:
            pending = pool.submit(self.request)
            self.assertTrue(rule.seen.wait(2))
            self.assertEqual(1, self.requests)
            rule.drop = True
            rule.release.set()
            with self.assertRaises(OSError): pending.result(2)
        self.assertEqual(b'', self.request())
        self.assertEqual(2, self.requests)
        self.assertNotIn('s' * 43, json.dumps(self.gateway.events))
        self.assertEqual('s' * 43, self.gateway.credentials[2])

    def test_candidate_requests_without_worker_header_are_partitioned_by_attempt_owner(self):
        self.gateway.owners[2] = 7
        self.gateway.blocked.add(7)
        with self.assertRaises(OSError):
            http(self.base, '/api/v1/internal/attempts/2/candidate/stopped', b'', expected=204,
                 headers={'X-Recovery-Secret': 's' * 43})
        self.assertEqual(0, self.requests)

        self.gateway.blocked.clear()
        self.gateway.blocked_paths.add((7, '/candidate/stopped'))
        with self.assertRaises(OSError):
            http(self.base, '/api/v1/internal/attempts/2/candidate/stopped', b'', expected=204)
        self.assertEqual(0, self.requests)

    def test_delivery_after_barrier_ignores_normal_204_and_holds_only_assigned_200(self):
        rule = self.gateway.barrier('/tasks/claim', 'after')
        self.assertEqual(b'', http(self.base, '/api/v1/internal/tasks/claim', {'workerId': 7}, expected=204))
        self.assertFalse(rule.seen.is_set())
        self.claim_payload = {'attemptId': 2}
        with ThreadPoolExecutor(1) as pool:
            pending = pool.submit(http, self.base, '/api/v1/internal/tasks/claim', {'workerId': 7})
            try:
                self.assertTrue(rule.seen.wait(2))
                self.assertFalse(pending.done())
            finally: rule.release.set()
            self.assertEqual({'attemptId': 2}, pending.result(2))

    def assert_one_held(self, futures):
        deadline = time.monotonic() + 2
        while not any(f.done() for f in futures) and time.monotonic() < deadline: time.sleep(.01)
        self.assertEqual(1, sum(f.done() for f in futures), '같은 Barrier에는 요청 하나만 보류되어야 합니다.')

    def test_empty_heartbeat_requires_completed_successful_server_response(self):
        replying, release = threading.Event(), threading.Event()
        def hold_response():
            replying.set()
            if not release.wait(3): raise AssertionError('Heartbeat 응답 재개 실패')
        self.before_reply = hold_response
        self.claim_payload = {'ok': True}
        assigned_at = datetime.now(timezone.utc)
        with ThreadPoolExecutor(1) as pool:
            pending = pool.submit(http, self.base, '/api/v1/internal/workers/7/heartbeat',
                                  {'availableSlots': 1, 'activeAttemptIds': []})
            try:
                self.assertTrue(replying.wait(2))
                self.assertTrue(self.gateway.events)
                self.assertIsNone(completed_empty_heartbeat(self.gateway.events, 7, assigned_at))
            finally: release.set()
            self.assertEqual({'ok': True}, pending.result(2))
        success = completed_empty_heartbeat(self.gateway.events, 7, assigned_at)
        self.assertEqual(200, success['status'])
        self.assertGreaterEqual(datetime.fromisoformat(success['responseReceivedAt']), datetime.fromisoformat(success['at']))

    def test_two_before_requests_cannot_consume_the_same_barrier(self):
        rule = self.gateway.barrier('/received')
        original_is_set = rule.seen.is_set
        both_checked = threading.Barrier(2)
        def concurrent_check():
            seen = original_is_set()
            if not seen:
                try: both_checked.wait(.3)
                except threading.BrokenBarrierError: pass
            return seen
        # 기존 코드의 미소비 검사와 set 사이에 두 요청이 함께 도착하도록 제어한다.
        rule.seen.is_set = concurrent_check
        with ThreadPoolExecutor(2) as pool:
            futures = [pool.submit(self.request) for _ in range(2)]
            try: self.assert_one_held(futures)
            finally: rule.release.set()
            for future in futures: self.assertEqual(b'', future.result(2))

    def test_concurrent_after_204_does_not_consume_and_only_one_200_is_held(self):
        rule = self.gateway.barrier('/tasks/claim', 'after')
        with ThreadPoolExecutor(2) as pool:
            for status in (204, 200):
                both_at_upstream = threading.Barrier(2)
                self.before_reply = lambda: both_at_upstream.wait(2)
                self.claim_payload = None if status == 204 else {'attemptId': 2}
                futures = [pool.submit(http, self.base, '/api/v1/internal/tasks/claim', {'workerId': 7}, expected=status)
                           for _ in range(2)]
                try:
                    if status == 204:
                        for future in futures: self.assertEqual(b'', future.result(2))
                        self.assertFalse(rule.seen.is_set())
                    else:
                        self.assertTrue(rule.seen.wait(2))
                        self.assert_one_held(futures)
                finally:
                    if status == 200: rule.release.set()
                for future in futures: future.result(2)


if __name__ == '__main__': unittest.main()
