"""검증 도구의 비동기 접수와 과거 동기 API 호환을 검증한다."""
import io
import json
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from metadata_client import ensure_metadata


def response(value):
    return io.BytesIO(json.dumps(value).encode())


class MetadataClientTest(unittest.TestCase):
    @patch('metadata_client.time.sleep')
    @patch('metadata_client.urllib.request.urlopen')
    def test_waits_without_reposting_and_encodes_selected_file(self, urlopen, sleep):
        urlopen.side_effect = [response({'status': 'PENDING'}), response({'status': 'ANALYZING', 'recoveryRequired': True}),
                               response({'status': 'READY', 'result': {'scenes': []}})]
        self.assertEqual({'scenes': []}, ensure_metadata('http://localhost/', 1, '폴더/a & b.blend'))
        requests = [call.args[0] for call in urlopen.call_args_list]
        self.assertEqual(['POST', 'GET', 'GET'], [request.method for request in requests])
        self.assertIn('blendFile=%ED%8F%B4%EB%8D%94%2Fa+%26+b.blend', requests[0].full_url)

    @patch('metadata_client.urllib.request.urlopen')
    def test_reuses_previous_success_even_during_failed_refresh(self, urlopen):
        urlopen.return_value = response({'status': 'FAILED', 'result': {'scenes': []}})
        self.assertEqual({'scenes': []}, ensure_metadata('http://localhost', 1, 'a.blend'))
        self.assertEqual(1, urlopen.call_count)

    @patch('metadata_client.urllib.request.urlopen')
    def test_failure_is_reported_without_retrying_mutation(self, urlopen):
        urlopen.return_value = response({'status': 'FAILED', 'errorCode': 'METADATA_INVALID_BLEND'})
        with self.assertRaisesRegex(RuntimeError, 'METADATA_INVALID_BLEND'):
            ensure_metadata('http://localhost', 1, 'a.blend')
        self.assertEqual(1, urlopen.call_count)

    @patch('metadata_client.urllib.request.urlopen')
    def test_legacy_server_falls_back_only_when_endpoint_is_absent(self, urlopen):
        urlopen.side_effect = [HTTPError('http://localhost', 404, '없음', {}, None), response({'scenes': []})]
        self.assertEqual({'scenes': []}, ensure_metadata('http://localhost', 1, 'a.blend'))
        self.assertIn('/scenes?', urlopen.call_args.args[0].full_url)

    @patch('metadata_client.urllib.request.urlopen')
    def test_server_failure_does_not_trigger_legacy_fallback(self, urlopen):
        urlopen.side_effect = HTTPError('http://localhost', 503, '실패', {}, None)
        with self.assertRaises(HTTPError):
            ensure_metadata('http://localhost', 1, 'a.blend')
        self.assertEqual(1, urlopen.call_count)

    @patch('metadata_client.time.monotonic', side_effect=[0, 2])
    @patch('metadata_client.urllib.request.urlopen')
    def test_client_timeout_does_not_cancel_server_request(self, urlopen, monotonic):
        urlopen.return_value = response({'status': 'PENDING'})
        with self.assertRaises(TimeoutError):
            ensure_metadata('http://localhost', 1, 'a.blend', timeout=1)
        self.assertEqual(1, urlopen.call_count)


if __name__ == '__main__':
    unittest.main()
