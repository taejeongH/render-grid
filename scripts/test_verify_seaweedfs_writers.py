"""#217 보존 기록과 실패 조건을 네트워크 없이 검증한다."""
import io
import json
from pathlib import Path
import unittest
from unittest.mock import patch

import verify_seaweedfs_writers as probe


FINAL_SHA = "6bc4234042985e45d65bd42dc792fa256100f695678907ad787f47fb386446fc"


class GuardTest(unittest.TestCase):
    def test_previous_runs(self):
        base = Path(__file__).resolve().parents[1] / "docs/verification"
        original = (base / "seaweedfs-writers-217-evidence.json").read_bytes().replace(b"\r\n", b"\n")
        self.assertEqual(probe.digest(original), "275a13d2c2bcd06e1c0388df6900cc1383c2aa876e4dba9c4130acfcc94a4cee")
        previous = json.loads((base / "seaweedfs-writers-217-rerun.json").read_text(encoding="utf-8"))
        probe.verify(previous, "88d30483e530470e620319cf2f86c630bb5a409a1526572c81cd15e67b31734e")

    def test_timeout(self):
        with probe.TimedSocket() as sock:
            sock.deadline = probe.time.monotonic() - 1
            for operation, arg in ((sock.sendall, b"a"), (sock.recv, 1), (sock.recv_into, bytearray(1))):
                with self.assertRaises(RuntimeError):
                    operation(arg)
        client = probe.Probe(1, "", "", {"run": "test"})
        client.deadline = 10
        with patch.object(probe.time, "monotonic", side_effect=[9, 10]), patch.object(probe.time, "sleep") as sleep:
            with self.assertRaises(RuntimeError):
                client.wait(5)
            sleep.assert_called_once_with(1)

    def test_error_codes(self):
        error = b"<Error><Code>AccessDenied</Code><Message>Request has expired.</Message></Error>"
        self.assertEqual(probe.expiry_code(error), "AccessDenied")
        for body in (error.replace(b"AccessDenied", b"SignatureDoesNotMatch"),
                     error.replace(b"Request has expired", b"Expired token")):
            with self.assertRaises(RuntimeError):
                probe.expiry_code(body)
        with self.assertRaises(RuntimeError):
            probe.missing_upload(b"<Error><Code>NoSuchKey</Code></Error>")

    def test_incomplete(self):
        for extra in ("<DeleteMarker/>", "<NextKeyMarker>x</NextKeyMarker>", "<IsTruncated>true</IsTruncated>"):
            root = probe.xml("<List><IsTruncated>false</IsTruncated>" + extra + "</List>")
            with self.assertRaises(RuntimeError):
                probe.complete_list(root, "List")
        with self.assertRaises(RuntimeError):
            probe.complete_list(probe.xml("<List><IsTruncated>true</IsTruncated></List>"), "List")

    def test_lost_create(self):
        identifier = "b" * 64
        info = {"Id": identifier, "Name": "/rendergrid-issue217-test", "Image": probe.PIN,
                "Config": {"Labels": {"io.rendergrid.issue": "217", "io.rendergrid.run": "test",
                                      "io.rendergrid.disposable": "true"}}, "Mounts": []}
        for cleanup in (identifier, RuntimeError("회수 실패")):
            with patch.dict(probe.os.environ, {}, clear=True), patch.object(probe, "docker") as docker:
                docker.side_effect = ["unix:///docker.sock", probe.PIN, TimeoutError(), json.dumps([info]), cleanup]
                report = {"run": "test"}
                if cleanup == identifier:
                    with self.assertRaises(TimeoutError):
                        probe.launch(report)
                    self.assertTrue(report["removed"])
                else:
                    with self.assertRaises(ExceptionGroup) as caught:
                        probe.launch(report)
                    self.assertEqual(list(map(type, caught.exception.exceptions)), [TimeoutError, RuntimeError])
                self.assertEqual(docker.call_args_list[-2].args, ("inspect", "rendergrid-issue217-test"))
                docker.assert_called_with("rm", "-f", identifier)


class WritersTest(unittest.TestCase):
    def setUp(self):
        path = Path(__file__).resolve().parents[1] / "docs/verification/seaweedfs-writers-217-final.json"
        self.report = json.loads(path.read_text(encoding="utf-8"))
        self.rows = self.report["cases"]

    def test_evidence(self):
        probe.verify(self.report, FINAL_SHA)
        for token in ("X-Amz-", "accessKey", "secretKey", "http://", "uploadId"):
            self.assertNotIn(token, json.dumps(self.report))

    def test_client_send_is_insufficient(self):
        self.rows[2]["continue100"] = self.rows[2]["expiry"]
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_rejection_requires_expiry(self):
        self.rows[3]["replayCode"] = "Forbidden"
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_version_content(self):
        snapshot = self.rows[3]["completed"]
        snapshot["versions"][snapshot["latest"]]["matches"] = False
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_response_version(self):
        self.rows[0]["version"] = "different"
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_race_order(self):
        self.rows[4]["actionEnd"] = self.rows[4]["end"]
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_after_abort(self):
        self.rows[5]["later"]["uploads"] = [True]
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_missing_control(self):
        self.rows.pop(0)
        with self.assertRaises(RuntimeError):
            probe.verify(self.report, FINAL_SHA)

    def test_invalid_evidence(self):
        for obj, key, value in ((self.report, "run", ""), (self.report, "container", "bad"),
                                (self.report, "version", "wrong"), (self.report, "scriptSha256", "a" * 64),
                                (self.rows[5], "version", "a" * 32), (self.rows[4], "resumeCode", "NoSuchKey"),
                                (self.rows[2], "freshStatus", 403), (self.rows[3], "etag", "secret"),
                                (self.rows[2]["after"], "url", "secret"),
                                (self.rows[5]["later"], "at", self.rows[5]["after"]["end"] + 0.49)):
            with self.subTest(key=key), patch.dict(obj, {key: value}), self.assertRaises(RuntimeError):
                probe.verify(self.report, FINAL_SHA)


class ProtocolTest(unittest.TestCase):
    def test_interim(self):
        class Stream(io.BytesIO):
            recv = io.BytesIO.read

        stream = Stream(b"HTTP/1.1 100 Continue\r\n\r\nnext")
        probe.interim(stream)
        self.assertEqual(stream.read(), b"next")
        for data in (b"", b"HTTP/1.1 403 Forbidden\r\n\r\n", b"x" * 4096):
            with self.assertRaises(RuntimeError):
                probe.interim(Stream(data))

    def test_foreign_container(self):
        identifier = "a" * 64
        info = {"Id": identifier, "Name": "/rendergrid-issue217-run", "Image": probe.PIN,
                "Config": {"Labels": {"io.rendergrid.issue": "217", "io.rendergrid.run": "run",
                                      "io.rendergrid.disposable": "true"}}, "Mounts": [{"Type": "tmpfs"}]}
        self.assertTrue(probe.owned(info, identifier, "run"))
        self.assertFalse(probe.owned(info, identifier, "other"))
        self.assertFalse(probe.owned(info, "b" * 64, "run"))
        info["Mounts"].append({"Type": "volume"})
        self.assertFalse(probe.owned(info, identifier, "run"))

    def test_cleanup_after_failure(self):
        identifier = "a" * 64
        with patch.dict(probe.os.environ, {}, clear=True), patch.object(probe, "docker") as docker, \
                patch.object(probe, "owned", return_value=True):
            docker.side_effect = ["unix:///docker.sock", probe.PIN, identifier, "[{}]",
                                  RuntimeError("시작 실패"), "[{}]", identifier]
            report = {"run": "test"}
            with self.assertRaisesRegex(RuntimeError, "시작 실패"):
                probe.launch(report)
            self.assertTrue(report["removed"])
            docker.assert_called_with("rm", "-f", identifier)


if __name__ == "__main__":
    unittest.main()
