"""장애 주입 프록시의 전후 경계와 비밀값 비노출을 작은 HTTP 서버로 검증한다."""

from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
from types import SimpleNamespace
import unittest

from verify_central_recovery import Gateway, free_port, http, histogram_counts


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
        owner = self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_POST(self):
                self.rfile.read(int(self.headers.get('Content-Length', 0)))
                owner.requests += 1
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


if __name__ == '__main__': unittest.main()
