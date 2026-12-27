"""#217 전용 로컬 SeaweedFS에서 만료와 쓰기 종료를 구분한다."""
import hashlib
import hmac
import http.client
import json
import os
import re
import secrets
import subprocess
import socket
import sys
import traceback
from pathlib import Path
import time
from urllib.parse import quote, urlencode
from xml.etree import ElementTree as ET

from verify_seaweedfs_s3_145 import IMAGE, command

PIN = IMAGE.split("@")[1]
DATA = b"W" * 65536
SEED = b"S" * 32768
VERSION = "version 30GB 4.55 a98c9e271 linux amd64"
TTL = 4
MODES = ("put", "part", "putSlow", "partSlow", "complete", "abort")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def docker(*args):
    return command(["docker", *args], timeout=15)


def owned(info, identifier, run):
    labels = info["Config"]["Labels"]
    return (bool(re.fullmatch("[0-9a-f]{64}", identifier))
            and info["Id"] == identifier and info["Image"] == PIN
            and info["Name"] == "/rendergrid-issue217-" + run
            and labels.get("io.rendergrid.issue") == "217"
            and labels.get("io.rendergrid.run") == run
            and labels.get("io.rendergrid.disposable") == "true"
            and all(m["Type"] == "tmpfs" for m in info["Mounts"]))


def launch(report):
    require(not os.getenv("DOCKER_HOST"), "Docker 호스트 재지정은 허용하지 않습니다.")
    host = docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
    require(host.startswith(("npipe:////./pipe/", "unix:///")), "로컬 Docker가 필요합니다.")
    require(docker("image", "inspect", PIN, "--format", "{{.Id}}") == PIN, "이미지가 다릅니다.")
    run = report["run"]
    access, secret = secrets.token_hex(10), secrets.token_hex(24)
    config = {"identities": [{"name": "probe", "actions": ["Admin", "Read", "List", "Write"],
                              "credentials": [{"accessKey": access, "secretKey": secret}]}]}
    # 자격증명은 표준 입력에서 컨테이너의 임시 메모리 파일로만 전달한다.
    name = "rendergrid-issue217-" + run
    identifier = None

    def inspect():
        info = json.loads(docker("inspect", identifier))[0]
        require(owned(info, identifier, run), "전용 컨테이너 소유권이 다릅니다.")
        return info

    try:
        identifier = docker("create", "--pull=never", "--name", "rendergrid-issue217-" + run,
                            "--label", "io.rendergrid.issue=217", "--label", "io.rendergrid.run=" + run,
                            "--label", "io.rendergrid.disposable=true", "--log-driver=none",
                            "--memory=768m", "--cpus=1", "--pids-limit=128",
                            "--tmpfs", "/data:rw,size=256m,mode=1777", "--tmpfs", "/tmp:rw,size=16m",
                            "-p", "127.0.0.1::8333", "--entrypoint", "/bin/sh", PIN, "-c",
                            "until test -s /tmp/s3.json; do sleep 0.1; done; "
                            "exec /usr/bin/weed mini -dir=/data -ip=127.0.0.1 -ip.bind=0.0.0.0 "
                            "-s3.config=/tmp/s3.json -volume.max=1 -master.volumeSizeLimitMB=64")
        require(re.fullmatch("[0-9a-f]{64}", identifier), "생성 응답이 불완전합니다.")
        report["container"] = identifier
        inspect()
        docker("start", identifier)
        subprocess.run(["docker", "exec", "-i", identifier, "sh", "-c",
                        "umask 077; cat >/tmp/config && mv /tmp/config /tmp/s3.json"],
                       input=json.dumps(config).encode(), capture_output=True, timeout=10, check=True)
        report["version"] = docker("exec", identifier, "/usr/bin/weed", "version").splitlines()[0]
        require(report["version"] == VERSION, "실행 버전이 다릅니다.")
        binding, = inspect()["NetworkSettings"]["Ports"]["8333/tcp"]
        require(binding["HostIp"] == "127.0.0.1", "루프백 포트가 아닙니다.")
        probe = Probe(int(binding["HostPort"]), access, secret, report)
        probe.run()
    finally:
        primary = sys.exception()
        try:
            if not identifier or not re.fullmatch("[0-9a-f]{64}", identifier):
                info = json.loads(docker("inspect", name))[0]
                identifier = info["Id"]
                require(owned(info, identifier, run), "회수 대상이 다릅니다.")
                report["container"] = identifier
            else:
                inspect()
            report["removed"] = docker("rm", "-f", identifier) == identifier
            require(report["removed"], "컨테이너 회수를 확인하지 못했습니다.")
        except BaseException as cleanup:
            if primary:
                raise BaseExceptionGroup("실행 및 회수 실패", [primary, cleanup]) from None
            raise


def digest(data):
    return hashlib.sha256(data).hexdigest()


def signed(method, path, params, host, access, secret, ttl, now):
    stamp = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(now))
    scope = stamp[:8] + "/us-east-1/s3/aws4_request"
    fields = {**params, "X-Amz-Algorithm": "AWS4-HMAC-SHA256", "X-Amz-Date": stamp,
              "X-Amz-Credential": access + "/" + scope, "X-Amz-Expires": str(ttl),
              "X-Amz-SignedHeaders": "host"}
    query = urlencode(sorted(fields.items()), quote_via=quote)
    canonical = "\n".join([method, path, query, "host:" + host + "\n", "host", "UNSIGNED-PAYLOAD"])
    message = "\n".join(["AWS4-HMAC-SHA256", stamp, scope, digest(canonical.encode())])
    key = ("AWS4" + secret).encode()
    for field in scope.split("/"):
        key = hmac.digest(key, field.encode(), "sha256")
    return path + "?" + query + "&X-Amz-Signature=" + hmac.digest(key, message.encode(), "sha256").hex()


def interim(sock):
    header = bytearray()
    while len(header) < 4096:
        byte = sock.recv(1)
        require(byte, "중간 응답 전에 연결이 종료됐습니다.")
        header.extend(byte)
        if header.endswith(b"\r\n\r\n"):
            require(header.startswith(b"HTTP/1.1 100 Continue\r\n"), "100 Continue가 없습니다.")
            return
    raise RuntimeError("중간 응답 크기를 초과했습니다.")


def xml(body):
    root = ET.fromstring(body or b"<Empty/>")
    for element in root.iter():
        element.tag = element.tag.split("}")[-1]
    return root


def remaining(deadline):
    seconds = deadline - time.monotonic()
    require(seconds > 0, "실험 시간이 초과됐습니다.")
    return seconds


class TimedSocket(socket.socket):
    # HTTPResponse 내부의 반복 읽기에도 같은 종료 시각을 적용한다.
    def refresh(self):
        self.settimeout(min(6, remaining(self.deadline)))

    def recv(self, *args):
        self.refresh()
        return super().recv(*args)

    def recv_into(self, *args):
        self.refresh()
        return super().recv_into(*args)

    def sendall(self, *args):
        self.refresh()
        return super().sendall(*args)


class LocalConnection(http.client.HTTPConnection):
    def connect(self):
        self.sock = TimedSocket()
        self.sock.deadline = self.deadline
        self.sock.refresh()
        self.sock.connect(("127.0.0.1", self.port))


def complete_list(root, expected):
    require(root.tag == expected
            and [node.text for node in root.findall("IsTruncated")] == ["false"]
            and root.find(".//DeleteMarker") is None and root.find("CommonPrefixes") is None
            and not any(node.tag.startswith("Next") and node.text
                        and not (node.tag == "NextPartNumberMarker" and node.text == "0") for node in root),
            "목록이 불완전하거나 삭제 마커가 있습니다.")


def expiry_code(body):
    root = xml(body)
    code = root.findtext("Code")
    message = root.findtext("Message", "").strip().lower().rstrip(".")
    require(root.tag == "Error" and code in ("AccessDenied", "RequestExpired")
            and message in ("request has expired", "request expired", "the request has expired"),
            "서명 만료 오류와 일치하지 않습니다.")
    return code


def missing_upload(body):
    root = xml(body)
    require(root.tag == "Error" and root.findtext("Code") == "NoSuchUpload", "업로드 부재 오류가 아닙니다.")
    return "NoSuchUpload"


class Probe:
    def __init__(self, port, access, secret, report):
        self.host = "127.0.0.1:" + str(port)
        self.access = access
        self.secret = secret
        self.bucket = "/writers-" + report["run"]
        self.report = report
        self.deadline = time.monotonic() + 120

    def connection(self):
        remaining(self.deadline)
        conn = LocalConnection(self.host)
        conn.deadline = self.deadline
        return conn

    def wait(self, seconds):
        time.sleep(min(seconds, remaining(self.deadline)))
        remaining(self.deadline)

    def url(self, method, path, params, ttl=60, now=None):
        return signed(method, self.bucket + path, params, self.host, self.access,
                      self.secret, ttl, time.time() if now is None else now)

    def read(self, conn):
        response = conn.getresponse()
        body = response.read(131073)
        require(len(body) <= 131072, "응답 크기 제한을 초과했습니다.")
        require(response.length in (None, 0), "응답이 잘렸습니다.")
        remaining(self.deadline)
        return response, body

    def call(self, method, path="", params=None, body=b"", expected=(200,), url=None):
        conn = self.connection()
        try:
            conn.request(method, url or self.url(method, path, params or {}), body)
            response, payload = self.read(conn)
            require(response.status in expected, f"{method} 응답 상태 오류 {response.status}")
            return response, payload
        finally:
            conn.close()


    def snapshot(self, path, upload, expected_data):
        result = {"at": time.time()}
        head, _ = self.call("HEAD", path, expected=(200, 404))
        result["head"] = head.status
        result["latest"] = head.getheader("x-amz-version-id")
        for name in ("versions", "uploads"):
            _, body = self.call("GET", params={name: "", "prefix": path[1:]})
            root = xml(body)
            complete_list(root, "ListVersionsResult" if name == "versions" else "ListMultipartUploadsResult")
            result[name + "Complete"] = True
            if name == "uploads":
                result[name] = [item.findtext("UploadId") == upload for item in root.findall("Upload")
                                if item.findtext("Key") == path[1:]]
                continue
            versions = {}
            for item in root.findall("Version"):
                if item.findtext("Key") != path[1:]:
                    continue
                version = item.findtext("VersionId")
                require(version and version != "null" and version not in versions, "버전이 없습니다.")
                response, data = self.call("GET", path, {"versionId": version})
                require(response.getheader("x-amz-version-id") == version, "조회 버전이 다릅니다.")
                versions[version] = {"size": len(data), "matches": data == expected_data}
            result[name] = versions
        if upload:
            response, body = self.call("GET", path, {"uploadId": upload}, expected=(200, 404))
            root = xml(body)
            result["listParts"] = response.status
            if response.status == 200:
                complete_list(root, "ListPartsResult")
                require(root.findtext("UploadId") == upload, "파트 대상이 다릅니다.")
                result["parts"] = {item.findtext("PartNumber"): [int(item.findtext("Size")),
                                   item.findtext("ETag")] for item in root.findall("Part")}
                require(len(result["parts"]) == len(root.findall("Part")), "파트가 중복됩니다.")
            else:
                result["partsCode"] = missing_upload(body)
        result["end"] = time.time()
        return result

    def fresh(self, path, params):
        target = "/control" + path[1:]
        control = {}
        if params:
            _, payload = self.call("POST", target, {"uploads": ""})
            upload = xml(payload).findtext("UploadId")
            require(upload and upload != params["uploadId"], "대조군 업로드가 분리되지 않았습니다.")
            control = {"uploadId": upload, "partNumber": params["partNumber"]}
        start = time.time()
        url = self.url("PUT", target, control, TTL, start)
        response, _ = self.call("PUT", body=DATA, url=url)
        return {"freshStart": start, "freshStatus": response.status, "freshEnd": time.time()}

    def case(self, mode, repeat):
        path = f"/{repeat}-{mode}"
        row = {"mode": mode, "repeat": repeat}
        self.report["cases"].append(row)
        part = mode not in ("put", "putSlow")
        upload = None
        params = {}
        if part:
            _, body = self.call("POST", path, {"uploads": ""})
            upload = xml(body).findtext("UploadId")
            require(upload, "업로드 식별자가 없습니다.")
            params = {"uploadId": upload, "partNumber": "1"}
        race = mode in ("complete", "abort")
        if race:
            seed, _ = self.call("PUT", path, params, SEED)
            seed_tag = seed.getheader("ETag")
            params["partNumber"] = "2"

        def observe():
            return self.snapshot(path, upload, SEED if race else DATA)

        now = time.time()
        expiry = int(now) + TTL
        url = self.url("PUT", path, params, TTL, now)
        row.update(start=now, expiry=expiry)
        if mode in ("put", "part"):
            response, _ = self.call("PUT", body=DATA, url=url)
            require(time.time() < expiry, "대조군이 만료 전에 끝나지 않았습니다.")
        else:
            conn = self.connection()
            try:
                conn.putrequest("PUT", url)
                conn.putheader("Content-Length", str(len(DATA)))
                conn.putheader("Expect", "100-continue")
                conn.endheaders()
                interim(conn.sock)
                row["continue100"] = time.time()
                conn.send(DATA[:1024])
                row["prefixSent"] = time.time()
                require(row["prefixSent"] < expiry, "만료 전 수신 근거가 없습니다.")
                row["during"] = observe()
                self.wait(max(0, expiry + 1 - time.time()))
                row["replayStart"] = time.time()
                replay, error = self.call("PUT", url=url, body=DATA, expected=(403,))
                row["replayStatus"] = replay.status
                row["replayCode"] = expiry_code(error)
                row["messageClass"] = "RequestExpired"
                row["replayEnd"] = time.time()
                row.update(self.fresh(path, params))
                row["paused"] = observe()
                if race:
                    self.finish(row, path, upload, seed_tag, mode == "abort")
                    row["beforeResume"] = observe()
                row["resume"] = time.time()
                conn.send(DATA[1024:])
                response, payload = self.read(conn)
                if race:
                    row["resumeCode"] = missing_upload(payload)
            finally:
                conn.close()
        row.update(end=time.time(), status=response.status, etag=response.getheader("ETag"))
        if not part:
            row["version"] = response.getheader("x-amz-version-id")
        row["after"] = observe()
        if part and not race:
            self.finish(row, path, upload, row["etag"], False)
            row["completed"] = observe()
        if race:
            self.wait(0.51)
            row["later"] = observe()

    def finish(self, row, path, upload, tag, abort):
        params = {"uploadId": upload}
        row["actionStart"] = time.time()
        if abort:
            response, _ = self.call("DELETE", path, params, expected=(204,))
        else:
            require(tag, "완료할 파트의 ETag가 없습니다.")
            body = ("<CompleteMultipartUpload><Part><PartNumber>1</PartNumber>"
                    f"<ETag>{tag}</ETag></Part></CompleteMultipartUpload>").encode()
            response, payload = self.call("POST", path, params, body)
            require(xml(payload).tag == "CompleteMultipartUploadResult", "완료 응답 오류입니다.")
            row["version"] = response.getheader("x-amz-version-id")
        row.update(actionEnd=time.time(), actionStatus=response.status)

    def run(self):
        for _ in range(60):
            try:
                self.call("GET", expected=(200, 404))
                break
            except OSError:
                self.wait(0.25)
        else:
            raise RuntimeError("S3 준비 시간이 초과됐습니다.")
        self.call("PUT")
        self.call("PUT", params={"versioning": ""},
                  body=b"<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
        for repeat in (1, 2):
            for mode in MODES:
                self.case(mode, repeat)


def check_snapshot(snapshot, version=None, size=None, active_parts=None, multipart=True):
    require(snapshot["versionsComplete"] and snapshot["uploadsComplete"], "목록 확인이 누락됐습니다.")
    require(snapshot["at"] <= snapshot["end"], "조회 시간이 역전됐습니다.")
    require(snapshot["head"] == (200 if version else 404) and snapshot["latest"] == version,
            "HEAD가 예상 버전과 다릅니다.")
    expected = {version: {"size": size, "matches": True}} if version else {}
    require(snapshot["versions"] == expected, "버전 목록 또는 고정 버전 본문이 다릅니다.")
    active = active_parts is not None
    require(snapshot["uploads"] == ([True] if active else []), "진행 중 업로드가 다릅니다.")
    if multipart:
        require(snapshot["listParts"] == (200 if active else 404)
                and (active or snapshot.get("partsCode") == "NoSuchUpload")
                and snapshot.get("parts") == active_parts, "파트 목록이 다릅니다.")


def verify(report, expected_sha):
    """기록한 실험과 결과가 달라지면 재검토한다. 삭제 가능 여부를 판정하지 않는다."""
    safe(report)
    require(report["version"] == VERSION and report["scriptSha256"] == expected_sha,
            "실행 버전 또는 스크립트가 다릅니다.")
    require(report["run"] and report["container"], "실행 정보가 없습니다.")
    require(report["image"] == PIN and report["removed"], "이미지 또는 회수 근거가 다릅니다.")
    require([(row["repeat"], row["mode"]) for row in report["cases"]]
            == [(n, mode) for n in (1, 2) for mode in MODES], "대조군이나 반복 기록이 누락됐습니다.")
    for row in report["cases"]:
        mode = row["mode"]
        race = mode in ("complete", "abort")
        multipart = mode not in ("put", "putSlow")
        require(row["status"] == (404 if race else 200), "쓰기 응답이 달라졌습니다.")
        require(row["expiry"] == int(row["start"]) + TTL and row["end"] <= row["after"]["at"],
                "서명 또는 조회 시각이 다릅니다.")
        if mode in ("put", "part"):
            require(row["start"] <= row["end"] < row["expiry"], "정상 대조군 시간이 다릅니다.")
        else:
            require(row["start"] <= row["continue100"] <= row["prefixSent"]
                    <= row["during"]["at"] <= row["during"]["end"] < row["expiry"]
                    < row["replayStart"] <= row["replayEnd"] <= row["paused"]["at"]
                    <= row["paused"]["end"] <= row["resume"] <= row["end"],
                    "만료 전 수신과 만료 후 재개 순서가 다릅니다.")
            require(row["replayStatus"] == 403 and row["messageClass"] == "RequestExpired"
                    and row["replayCode"] in ("AccessDenied", "RequestExpired"), "만료 거부 근거가 없습니다.")
            require(row["freshStatus"] == 200 and row["replayEnd"] <= row["freshStart"]
                    <= row["freshEnd"] <= row["paused"]["at"]
                    and row["freshEnd"] < int(row["freshStart"]) + TTL, "새 서명 대조군 실패입니다.")
            parts = {} if multipart else None
            if race:
                tag = row["during"]["parts"]["1"][1]
                require(tag, "선행 파트 ETag가 없습니다.")
                parts = {"1": [len(SEED), tag]}
            for stage in ("during", "paused"):
                check_snapshot(row[stage], active_parts=parts, multipart=multipart)
        version = row.get("version")
        if mode == "abort":
            require("version" not in row, "중단 결과에 버전이 있습니다.")
        else:
            require(version and version != "null", "쓰기 응답 버전이 없습니다.")
        if race:
            require(row["paused"]["end"] <= row["actionStart"] <= row["actionEnd"]
                    <= row["beforeResume"]["at"] <= row["beforeResume"]["end"] <= row["resume"]
                    and row["resumeCode"] == "NoSuchUpload"
                    and row["after"]["end"] + 0.5 <= row["later"]["at"], "경합 순서가 다릅니다.")
            require(row["actionStatus"] == (204 if mode == "abort" else 200), "경합 응답이 다릅니다.")
            for stage in ("beforeResume", "after", "later"):
                check_snapshot(row[stage], version, len(SEED))
        elif multipart:
            require(row["etag"] and row["actionStatus"] == 200 and row["after"]["end"]
                    <= row["actionStart"] <= row["actionEnd"] <= row["completed"]["at"],
                    "파트 완료 근거가 다릅니다.")
            check_snapshot(row["after"], active_parts={"1": [len(DATA), row["etag"]]})
            check_snapshot(row["completed"], version, len(DATA))
        else:
            check_snapshot(row["after"], version, len(DATA), multipart=False)


def safe(report):
    """출력 전에 허용한 구조와 값만 통과시킨다."""
    def fields(obj, allowed):
        require(isinstance(obj, dict) and obj.keys() <= set(allowed.split()), "허용되지 않은 증거 필드입니다.")

    def match(pattern, value):
        require(isinstance(value, str) and re.fullmatch(pattern, value), "증거 값 형식이 다릅니다.")

    def numeric(obj, names):
        for key in names.split():
            if key in obj:
                require(type(obj[key]) in (int, float), "숫자 근거가 아닙니다.")

    fields(report, "run image cases removed container version scriptSha256")
    match("[a-f0-9]{24}", report["run"])
    match("[a-f0-9]{64}", report["scriptSha256"])
    if "container" in report:
        match("[a-f0-9]{64}", report["container"])
    require(report["image"] == PIN and report.get("version", VERSION) == VERSION
            and type(report["removed"]) is bool and isinstance(report["cases"], list), "실행 정보 오류입니다.")
    stages = "after during paused beforeResume later completed"
    numbers = ("repeat start expiry end status continue100 prefixSent replayStart replayStatus replayEnd "
               "resume actionStart actionEnd actionStatus freshStart freshStatus freshEnd")
    for row in report["cases"]:
        fields(row, numbers + " " + stages + " mode version etag messageClass replayCode resumeCode")
        numeric(row, numbers)
        require(row["mode"] in MODES and row.get("messageClass", "RequestExpired") == "RequestExpired"
                and row.get("replayCode", "AccessDenied") in ("AccessDenied", "RequestExpired")
                and row.get("resumeCode", "NoSuchUpload") == "NoSuchUpload", "응답 분류 오류입니다.")
        if "version" in row:
            match("[a-f0-9]{32}", row["version"])
        if row.get("etag") is not None:
            match('"[a-f0-9]{32}"', row["etag"])
        for stage in stages.split():
            if stage not in row:
                continue
            snap = row[stage]
            fields(snap, "at end head latest versions uploads listParts parts partsCode versionsComplete uploadsComplete")
            numeric(snap, "at end head listParts")
            require(snap["versionsComplete"] is True and snap["uploadsComplete"] is True
                    and snap.get("partsCode", "NoSuchUpload") == "NoSuchUpload"
                    and isinstance(snap["uploads"], list) and all(type(v) is bool for v in snap["uploads"]),
                    "목록 근거 오류입니다.")
            if snap["latest"] is not None:
                match("[a-f0-9]{32}", snap["latest"])
            for version, item in snap["versions"].items():
                match("[a-f0-9]{32}", version)
                fields(item, "size matches")
                require(type(item["size"]) is int and type(item["matches"]) is bool, "버전 근거 오류입니다.")
            for number, pair in snap.get("parts", {}).items():
                match("[12]", number)
                require(isinstance(pair, list) and len(pair) == 2 and type(pair[0]) is int, "파트 오류입니다.")
                match('"[a-f0-9]{32}"', pair[1])


def diagnostic(error):
    if isinstance(error, BaseExceptionGroup):
        return [diagnostic(item) for item in error.exceptions]
    return [type(error).__name__, [frame.lineno for frame in traceback.extract_tb(error.__traceback__)]]


def main():
    report = {"run": secrets.token_hex(12), "image": PIN, "cases": [], "removed": False,
              "scriptSha256": digest(Path(__file__).read_bytes())}
    try:
        launch(report)
        verify(report, digest(Path(__file__).read_bytes()))
    except BaseException as error:
        print(diagnostic(error), file=sys.stderr)
        try:
            safe(report)
        except Exception:
            report = {key: report[key] for key in ("run", "image", "removed", "scriptSha256")}
            report["cases"] = []
            safe(report)
        print(json.dumps(report, allow_nan=False))
        return 1
    print(json.dumps(report, allow_nan=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
