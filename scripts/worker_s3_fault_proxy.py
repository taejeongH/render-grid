"""새 전용 S3 endpoint에만 붙고 서명 Host를 보존하는 테스트 전용 응답 유실 proxy다."""
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import threading
import time
from urllib.parse import urlsplit,parse_qs

class S3FaultProxy:
    def __init__(self, target_port, root, multipart_part_gate=False):
        self.root=Path(root);self.stop=threading.Event();self.lock=threading.Lock();self.puts=0;self.heads=0;self.gets=0;self.parts={}
        owner=self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self,*args):pass
            def handle_request(self):
                if self.path=='/__test_stats':
                    with owner.lock:body=json.dumps({'objectPut':owner.puts,'objectHead':owner.heads,'objectGet':owner.gets,'partForwardedPut':dict(owner.parts)}).encode()
                    self.send_response(200);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body);return
                if self.path=='/__test_reset':
                    with owner.lock:owner.puts=owner.heads=owner.gets=0
                    self.send_response(204);self.end_headers();return
                connection=http.client.HTTPConnection('127.0.0.1',target_port,timeout=10)
                try:
                    query=parse_qs(urlsplit(self.path).query)
                    part=int(query['partNumber'][0]) if self.command=='PUT' and 'uploadId' in query and 'partNumber' in query else None
                    if part is not None and not 1<=part<=10000:raise ValueError('part 번호가 안전 범위를 벗어났습니다.')
                    with owner.lock:
                        arm=owner.root/'block-part2.flag'
                        blocked=multipart_part_gate and part==2 and arm.exists()
                        if blocked:arm.unlink()
                    if blocked:
                        (owner.root/'part2-blocked.json').write_text(json.dumps({'partNumber':2,'forwarded':False}),encoding='utf-8')
                        end=time.monotonic()+20
                        while not owner.stop.wait(.02) and time.monotonic()<end:
                            if (owner.root/'release-part2.flag').exists():break
                        self.close_connection=True;return
                    limit=16*1024*1024 if multipart_part_gate else 65536
                    size=int(self.headers.get('Content-Length','0'))
                    if size<0 or size>limit:raise ValueError('전용 proxy 본문 상한 초과')
                    body=self.rfile.read(size)
                    connection.putrequest(self.command,self.path,skip_host=True,skip_accept_encoding=True)
                    for name,value in self.headers.items():
                        if name.lower() not in ('connection','transfer-encoding'):connection.putheader(name,value)
                    connection.endheaders();connection.send(body)
                    response=connection.getresponse();result=response.read(limit+1)
                    if len(result)>limit:raise ValueError('전용 proxy 응답 상한 초과')
                    is_object=len(self.path.split('?',1)[0].strip('/').split('/'))>=2
                    with owner.lock:
                        if is_object and self.command=='PUT':owner.puts+=1
                        if part is not None and response.status==200:owner.parts[str(part)]=owner.parts.get(str(part),0)+1
                        if is_object and self.command=='HEAD':owner.heads+=1
                        if is_object and self.command=='GET':owner.gets+=1
                        arm=owner.root/'drop-put.flag'
                        drop=is_object and self.command=='PUT' and response.status==200 and arm.exists()
                        if drop:arm.unlink()
                    if drop:
                        temporary=owner.root/'put-blocked.tmp'
                        temporary.write_text(json.dumps({'httpStatus':response.status,'versionId':response.getheader('x-amz-version-id'),'receivedBytes':len(body)}),encoding='utf-8')
                        temporary.replace(owner.root/'put-blocked.json')
                        end=time.monotonic()+20
                        while not owner.stop.wait(.02) and time.monotonic()<end:
                            if (owner.root/'release-put.flag').exists():break
                        self.close_connection=True;return
                    self.send_response(response.status)
                    for name,value in response.getheaders():
                        if name.lower() not in ('connection','transfer-encoding','content-length'):self.send_header(name,value)
                    self.send_header('Content-Length',response.getheader('Content-Length','0') if self.command=='HEAD' else str(len(result)));self.end_headers()
                    if self.command!='HEAD':self.wfile.write(result)
                finally:connection.close()
            do_GET=do_PUT=do_POST=do_DELETE=do_HEAD=handle_request
        self.server=ThreadingHTTPServer(('127.0.0.1',0),Handler);self.server.daemon_threads=True
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start()
    @property
    def port(self):return self.server.server_address[1]
    def close(self):self.stop.set();self.server.shutdown();self.server.server_close();self.thread.join(timeout=3)
