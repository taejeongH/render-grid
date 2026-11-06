"""실제 프로세스 실행 전에 #93 검증 게이트의 전달과 자격 비노출을 확인한다."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import json
import os
import threading
from pathlib import Path
import tempfile
import unittest
from scripts.verify_result_recovery import Gateway, Verification, free_port, http
from scripts.verify_result_recovery_held import HeldVerification


class GatewayTest(unittest.TestCase):
    def test_native_log_observation_preserves_utf8_and_windows_original_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            verification = HeldVerification.__new__(HeldVerification)
            verification.root = Path(directory)
            verification.generations = {'worker': 1}
            file = Path(directory) / 'worker-1.log'
            for encoding in ('utf-8', 'cp949'):
                original = '보관 압력 기준에 도달했습니다.'.encode(encoding)
                file.write_bytes(original)
                self.assertTrue(verification.log_contains('worker', '보관 압력 기준'))
                self.assertEqual(original, file.read_bytes())

    @unittest.skipUnless(os.name == 'nt', 'Windows 실제 프로세스 조회 검사')
    def test_missing_process_is_an_observed_absence_without_command_failure(self):
        verification = Verification.__new__(Verification)
        self.assertFalse(verification.blender_alive(2147483647))

    def test_forwards_requests_without_recording_recovery_credentials(self):
        received = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                received.append(self.headers.get('X-Recovery-Secret'))
                self.rfile.read(int(self.headers.get('Content-Length', '0')))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"status":"UPLOAD"}')

            def log_message(self, *args):
                return

            do_PUT = do_POST

        upstream = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        thread.start()
        gateway = Gateway(free_port(), upstream.server_port, lambda *args, **kwargs: None)
        try:
            response = http(f'http://127.0.0.1:{gateway.server.server_port}', '/candidate/check',
                            {'fileSize': 3}, headers={'X-Recovery-Secret': 'private-test-secret'})
            self.assertEqual('UPLOAD', response['status'])
            self.assertEqual(['private-test-secret'], received)
            self.assertNotIn('private-test-secret', json.dumps(gateway.events))
            self.assertEqual(200, gateway.events[0]['status'])
            self.assertEqual(len(json.dumps({'fileSize': 3}).encode()), gateway.events[0]['requestBytes'])
            payload = b'PNG-result-test'
            http(f'http://127.0.0.1:{gateway.server.server_port}', '/attempts/1/candidate/output',
                 payload, method='PUT')
            self.assertEqual(len(payload), gateway.events[1]['requestBytes'])
            self.assertEqual(hashlib.sha256(payload).hexdigest(), gateway.events[1]['requestSha256'])
            self.assertEqual(len(b'{"status":"UPLOAD"}'), gateway.events[1]['responseBytes'])
        finally:
            gateway.close()
            upstream.shutdown()
            upstream.server_close()
            thread.join(5)


if __name__ == '__main__':
    unittest.main()
