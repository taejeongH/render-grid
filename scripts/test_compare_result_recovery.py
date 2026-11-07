"""실패한 DB 준비 경로를 실제 Job 없이 재현한다."""

import unittest
from unittest.mock import Mock, patch

from scripts.compare_result_recovery import Comparison, wait_database


class DatabaseReadinessTest(unittest.TestCase):
    def setUp(self):
        self.context = {'container': 'test-comparison', 'username': 'rendergrid',
                        'deadline': '2099-01-01T00:00:00+00:00'}

    @patch('scripts.compare_result_recovery.time.sleep')
    @patch('scripts.compare_result_recovery.verification.command')
    def test_temporary_socket_server_does_not_pass_tcp_readiness(self, command, sleep):
        command.side_effect = [RuntimeError('TCP 연결 거부'), '연결 준비 완료']
        wait_database(self.context)
        self.assertEqual(2, command.call_count)
        for call in command.call_args_list:
            self.assertEqual(('docker', 'exec', 'test-comparison', 'pg_isready', '-h', '127.0.0.1',
                              '-U', 'rendergrid', '-d', 'before'), call.args)
        sleep.assert_called_once_with(0.5)

    @patch('scripts.compare_result_recovery.time.sleep')
    @patch('scripts.compare_result_recovery.verification.command', side_effect=RuntimeError('TCP 연결 거부'))
    def test_unready_database_fails_before_creating_jobs(self, command, sleep):
        with self.assertRaisesRegex(RuntimeError, 'TCP 연결 준비'):
            wait_database(self.context)
        self.assertEqual(60, command.call_count)

    @patch('scripts.compare_result_recovery.verification.command')
    def test_overall_deadline_prevents_database_probe(self, command):
        self.context['deadline'] = '2000-01-01T00:00:00+00:00'
        with self.assertRaisesRegex(RuntimeError, '시간 상한'):
            wait_database(self.context)
        command.assert_not_called()

    @patch('scripts.compare_result_recovery.verification.command')
    def test_cleanup_targets_only_the_owned_worker_process_tree(self, command):
        comparison = Comparison.__new__(Comparison)
        process = Mock(pid=12345)
        process.poll.return_value = None
        comparison.processes = {'worker-1': process}
        comparison.record = Mock()
        comparison.stop('worker-1')
        command.assert_called_once_with('taskkill', '/PID', '12345', '/T', '/F')
        process.wait.assert_called_once_with(10)


if __name__ == '__main__':
    unittest.main()
