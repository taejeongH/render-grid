"""S3 fault proxy를 실제 Storage 없이 작은 HTTP 대역으로 검증한다."""
import http.client
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import unittest
import time
from concurrent.futures import ThreadPoolExecutor
from scripts.worker_s3_fault_proxy import S3FaultProxy
class FaultProxyTest(unittest.TestCase):
    def test_part2_gate_is_consumed_before_storage_forwarding(self):
        seen=[]
        class Backend(BaseHTTPRequestHandler):
            def log_message(self,*args):pass
            def do_PUT(self):
                seen.append(self.rfile.read(int(self.headers['Content-Length'])))
                self.send_response(200);self.send_header('Content-Length','0');self.end_headers()
        backend=ThreadingHTTPServer(('127.0.0.1',0),Backend);thread=threading.Thread(target=backend.serve_forever,daemon=True);thread.start()
        try:
            with tempfile.TemporaryDirectory() as directory:
                root=Path(directory);proxy=S3FaultProxy(backend.server_address[1],root,multipart_part_gate=True)
                try:
                    (root/'block-part2.flag').write_text('owned')
                    def put_part2():
                        client=http.client.HTTPConnection('127.0.0.1',proxy.port,timeout=3)
                        try:client.request('PUT','/b/k?uploadId=owned&partNumber=2',body=b'abc');return client.getresponse().status
                        finally:client.close()
                    with ThreadPoolExecutor(max_workers=1) as executor:
                        future=executor.submit(put_part2);deadline=time.monotonic()+2
                        while not (root/'part2-blocked.json').exists() and time.monotonic()<deadline:time.sleep(.01)
                        self.assertTrue((root/'part2-blocked.json').exists());self.assertEqual([],seen)
                        (root/'release-part2.flag').write_text('owned')
                        with self.assertRaises(http.client.RemoteDisconnected):future.result(timeout=3)
                    self.assertEqual(200,put_part2());self.assertEqual([b'abc'],seen);self.assertEqual({'2':1},proxy.parts)
                finally:proxy.close()
        finally:backend.shutdown();backend.server_close();thread.join()

    def test_preserves_signed_host_and_body_and_counts_only_object_operations(self):
        seen=[]
        class Backend(BaseHTTPRequestHandler):
            def log_message(self,*args):pass
            def do_HEAD(self):
                self.send_response(200);self.send_header('Content-Length','1503');self.send_header('x-amz-version-id','owned-v');self.end_headers()
            def do_PUT(self):
                seen.append((self.headers.get('Host'),self.rfile.read(int(self.headers['Content-Length']))))
                self.send_response(200);self.send_header('x-amz-version-id','owned-v');self.send_header('Content-Length','0');self.end_headers()
        backend=ThreadingHTTPServer(('127.0.0.1',0),Backend);thread=threading.Thread(target=backend.serve_forever,daemon=True);thread.start()
        try:
            with tempfile.TemporaryDirectory() as directory:
                proxy=S3FaultProxy(backend.server_address[1],Path(directory))
                try:
                    client=http.client.HTTPConnection('127.0.0.1',proxy.port);client.request('PUT','/bucket/key',body=b'abc',headers={'Host':'signed-own-host'});self.assertEqual(200,client.getresponse().status);client.close()
                    self.assertEqual([('signed-own-host',b'abc')],seen)
                    client=http.client.HTTPConnection('127.0.0.1',proxy.port);client.request('HEAD','/bucket/key');head=client.getresponse();self.assertEqual('1503',head.getheader('Content-Length'));client.close()
                    client=http.client.HTTPConnection('127.0.0.1',proxy.port);client.request('GET','/__test_stats');stats=json.loads(client.getresponse().read());client.close();self.assertEqual(1,stats['objectPut'])
                    Path(directory,'drop-put.flag').write_text('owned')
                    def send_dropped():
                        connection=http.client.HTTPConnection('127.0.0.1',proxy.port,timeout=3)
                        try:
                            connection.request('PUT','/bucket/key',body=b'abc',headers={'Host':'signed-own-host'})
                            return connection.getresponse().status
                        finally:connection.close()
                    with ThreadPoolExecutor(max_workers=1) as executor:
                        waiting=executor.submit(send_dropped);deadline=time.monotonic()+2
                        while not Path(directory,'put-blocked.json').exists() and time.monotonic()<deadline:time.sleep(.01)
                        self.assertTrue(Path(directory,'put-blocked.json').exists())
                        event=json.loads(Path(directory,'put-blocked.json').read_text());self.assertEqual('owned-v',event['versionId'])
                        Path(directory,'release-put.flag').write_text('owned')
                        with self.assertRaises(http.client.RemoteDisconnected):waiting.result(timeout=3)
                    client=http.client.HTTPConnection('127.0.0.1',proxy.port);client.request('PUT','/bucket/key',body=b'abc',headers={'Host':'signed-own-host'});self.assertEqual(200,client.getresponse().status);client.close()
                finally:proxy.close()
        finally:backend.shutdown();backend.server_close();thread.join()
