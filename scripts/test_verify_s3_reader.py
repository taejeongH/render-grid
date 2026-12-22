"""Reader 검증 도구의 자원 식별과 SeaweedFS 인자를 실행 없이 확인한다."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
from scripts import verify_s3_reader as reader
from scripts.verify_s3_reader import owned, SEAWEED_ARGS

class ReaderRunnerTest(unittest.TestCase):
    def test_cleanup_requires_exact_identity_and_ownership_without_volumes(self):
        info={'Id':'id','Name':'/name','Config':{'Labels':{'io.rendergrid.run':'run','io.rendergrid.issue':'159','io.rendergrid.disposable':'true'}},'Mounts':[]}
        self.assertTrue(owned(info,'id','name','run'))
        self.assertFalse(owned(info,'other','name','run'))
        self.assertFalse(owned(info,'id','name','other'))
        info['Mounts']=[{'Type':'volume'}]
        self.assertFalse(owned(info,'id','name','run'))
    def test_dotted_values_are_complete_individual_arguments(self):
        self.assertIn('-ip=127.0.0.1',SEAWEED_ARGS)
        self.assertIn('-s3.config=/config/s3.json',SEAWEED_ARGS)
        self.assertIn('-volume.max=2',SEAWEED_ARGS)

@unittest.skipUnless(os.name == "nt", "Windows Job 전용")
class ReaderProcessTest(unittest.TestCase):
    def test_normal_exit_waits_for_child(self):
        with tempfile.TemporaryDirectory(dir=reader.ROOT) as folder:
            root = Path(folder)
            evidence = {}
            child = "import time,sys,pathlib; time.sleep(.3); pathlib.Path(sys.argv[1]).touch()"
            launcher = "import subprocess,sys; subprocess.Popen([sys.executable,'-c',*sys.argv[1:]])"
            code = reader.run_owned([sys.executable, "-c", launcher, child, str(root/"done")],
                                    os.environ.copy(), subprocess.DEVNULL, root, time.monotonic()+10, evidence)
            self.assertEqual(code, 0)
            self.assertTrue(evidence["treeExited"])
            self.assertTrue((root/"done").exists())
            self.assertFalse((root/"STOP").exists())

    def test_timeout_signals_before_stopping_remaining_descendants(self):
        child = """import sys,time,pathlib
root = pathlib.Path(sys.argv[1])
while not (root/'STOP').exists():
    time.sleep(.02)
(root/'seen').touch()
time.sleep(30)
"""
        launcher = "import subprocess,sys; subprocess.Popen([sys.executable,'-c',*sys.argv[1:]])"
        with tempfile.TemporaryDirectory(dir=reader.ROOT) as folder:
            root = Path(folder)
            evidence = {}
            with self.assertRaises(TimeoutError):
                reader.run_owned([sys.executable, "-c", launcher, child, folder], os.environ.copy(),
                                 subprocess.DEVNULL, root, time.monotonic()+1, evidence, grace=1)
            self.assertTrue((root/"seen").exists())
            self.assertTrue(evidence["beforeForcedStop"])
            self.assertTrue(evidence["treeExited"])

    def test_measurement_keeps_input_until_exit_confirmed(self):
        from scripts import measure_large_exr as measurement

        with tempfile.TemporaryDirectory(dir=reader.ROOT) as folder:
            source = Path(folder)/"input.exr"
            source.touch()
            identity = source.stat()
            for exited in (False, True):
                measurement.cleanup_source(source, identity, {"treeExited": exited, "monitorExited": True})
                self.assertEqual(source.exists(), not exited)

    def test_unconfirmed_exit_preserves_credentials_and_containers(self):
        def docker(*args):
            if args[1] == "inspect":
                return reader.json.dumps([{"Config":{"Cmd": reader.SEAWEED_ARGS}}])
            self.assertIn(args[1], ("create", "start"))
            return "id"

        with tempfile.TemporaryDirectory(dir=reader.ROOT) as folder:
            root = Path(folder)
            evidence = {}
            with (patch.object(reader, "new_root", return_value=root),
                  patch.object(reader, "command", side_effect=docker) as command,
                  patch.object(reader.socket, "create_connection"),
                  patch.object(reader.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)),
                  patch.object(reader, "WindowsScope") as scope):
                job = scope.return_value
                job.spawn.return_value = (subprocess.CompletedProcess([], 0), {"pid": 1})
                job.members.return_value = []
                job.close.side_effect = TimeoutError("종료 미확인")
                (root/"STOP").touch()
                with self.assertRaises(ExceptionGroup):
                    reader.main(evidence=evidence)
                self.assertFalse(any(call.args[1] == "rm" for call in command.call_args_list))
                self.assertFalse(evidence["treeExited"])
                self.assertTrue((root/"credentials.json").exists())
                self.assertEqual(len(evidence["retainedContainers"]), 2)
                self.assertTrue((root/"resource-receipt.json").exists())


if __name__ == '__main__': unittest.main()
