"""실제 RenderGrid/Worker/Blender 없이 재시작 검증 proxy와 대행 차단을 검사한다."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import socket
import threading
import time
from types import SimpleNamespace
import unittest
import urllib.request

from verify_worker_restart_reuse import WorkerProxy, RestartRun, restart_budget
from verify_blender_recovery_e2e import Run, GateBlocked


class RestartHarnessTests(unittest.TestCase):
    def test_old_project_default_and_restart_project_are_separate(self):
        self.assertEqual('rendergrid-issue-128', Run.expected_db_project)
        self.assertEqual('rendergrid-issue-128-restart', RestartRun.expected_db_project)

    def test_budget_does_not_exceed_single_run_approval(self):
        self.assertEqual(180, restart_budget('180'))
        for value in ('181', '0', '-1', 'x'):
            with self.assertRaises(argparse.ArgumentTypeError): restart_budget(value)

    def test_harness_cannot_call_candidate_on_behalf_of_worker(self):
        run = RestartRun.__new__(RestartRun)
        run.summary = {'harnessCandidateApiGuard': {'enforced': True, 'blockedAttempts': 0}}
        for action in ('stopped', 'check', 'output', 'adopt'):
            with self.assertRaises(GateBlocked): run.api('/internal/attempts/1/candidate/' + action)
        self.assertEqual(4, run.summary['harnessCandidateApiGuard']['blockedAttempts'])

    def test_proxy_forwards_but_never_records_authentication_or_body(self):
        received = {}
        class Upstream(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_POST(self):
                received['authorization'] = self.headers.get('Authorization')
                received['secret'] = self.headers.get('X-Recovery-Secret')
                received['body'] = self.rfile.read(int(self.headers.get('Content-Length', '0')))
                payload = b'{"status":"UPLOAD","private":"response-secret-not-recorded"}'
                self.send_response(200); self.send_header('Content-Length', str(len(payload))); self.end_headers(); self.wfile.write(payload)
        server = ThreadingHTTPServer(('127.0.0.1', 0), Upstream)
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        proxy = WorkerProxy(SimpleNamespace(port=server.server_port, started=time.monotonic(), budget=20))
        try:
            request = urllib.request.Request(proxy.base + '/api/v1/internal/attempts/1/candidate/check',
                b'{"private":"request-body-not-recorded"}', headers={'Authorization': 'Bearer test-token-not-recorded', 'X-Recovery-Secret': 'test-secret-not-recorded'}, method='POST')
            with urllib.request.urlopen(request, timeout=5) as response: self.assertEqual(200, response.status)
            self.assertEqual('test-secret-not-recorded', received['secret'])
            self.assertIn(b'request-body-not-recorded', received['body'])
            events = proxy.snapshot(); self.assertEqual('UPLOAD', events[0]['decision'])
            text = json.dumps(events)
            for value in ('test-token-not-recorded', 'test-secret-not-recorded', 'request-body-not-recorded', 'response-secret-not-recorded'): self.assertNotIn(value, text)
        finally:
            proxy.close(); server.shutdown(); server.server_close(); thread.join(5)
        self.assertEqual(0, proxy.active)
        self.assertFalse(proxy.thread.is_alive())

    def test_partial_headers_are_tracked_until_socket_is_closed(self):
        proxy = WorkerProxy(SimpleNamespace(port=1, started=time.monotonic(), budget=20))
        client = socket.create_connection(('127.0.0.1', proxy.server.server_port), timeout=6)
        try:
            client.sendall(b'POST /api/v1/internal/attempts/1/candidate/check HTTP/1.1\r\nHost:')
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                with proxy.lock: count = len(proxy.connections)
                if count: break
                time.sleep(.01)
            self.assertEqual(1, count)
            self.assertEqual(0, proxy.active)
            proxy.close()
            self.assertFalse(proxy.thread.is_alive())
            self.assertEqual(0, len(proxy.connections))
        finally:
            client.close()
            if proxy.thread.is_alive(): proxy.close()

    def test_incomplete_client_body_times_out_and_does_not_block_close(self):
        proxy = WorkerProxy(SimpleNamespace(port=1, started=time.monotonic(), budget=20))
        client = socket.create_connection(('127.0.0.1', proxy.server.server_port), timeout=6)
        try:
            client.sendall(b'POST /api/v1/internal/attempts/1/candidate/check HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\n{')
            response = client.recv(1024)
            self.assertIn(b'502', response)
        finally: client.close(); proxy.close()
        self.assertEqual(0, proxy.active)
        self.assertFalse(proxy.thread.is_alive())


if __name__ == '__main__': unittest.main()
