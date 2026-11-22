"""검증 모드 사이의 DB 및 파일 저장소 충돌을 방지한다."""
import tempfile
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import verify_memory_isolation as verification


class MemoryVerificationTest(unittest.TestCase):
    def test_startup_readiness_503_is_not_treated_as_a_completed_failure(self):
        probe = object.__new__(verification.Verification)
        observed = []
        probe.http = lambda path, **kwargs: observed.append(kwargs) or {'status': 'OUT_OF_SERVICE'}
        self.assertFalse(probe.healthy())
        self.assertEqual({'expected': None}, observed[0])

    def test_modes_use_separate_database_schemas_and_storage_paths(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            jar = root / 'server/build/libs/server-SNAPSHOT.jar'
            jar.parent.mkdir(parents=True)
            jar.touch()
            probe = object.__new__(verification.Verification)
            probe.args = SimpleNamespace(server_port=8081, db_container='test-postgres', db_password='test-password', image='test-image')
            probe.prefix, probe.root, probe.token = 'test', root, 'test-token'
            recorded = []
            probe.run_container = lambda name, options, image: recorded.append(options)
            with patch.object(verification, 'REPOSITORY', root):
                for mode in ('PULL', 'CENTRAL_LONG_POLL'):
                    probe.start_server(mode)
            for setting in ('PROJECTS_DIRECTORY', 'OUTPUTS_DIRECTORY', 'ANALYSIS_DIRECTORY',
                            'SPRING_DATASOURCE_HIKARI_SCHEMA', 'SPRING_FLYWAY_DEFAULT_SCHEMA',
                            'SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA'):
                a, b = [next(item for item in options if item.startswith(setting + '=')) for options in recorded]
                self.assertNotEqual(a, b, setting)


if __name__ == '__main__':
    unittest.main()
