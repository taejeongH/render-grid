from datetime import datetime, timezone
import unittest

from measure_lease_boundary27 import boundary_heartbeat, renewal_at
from measure_local import timestamp


class BoundaryHeartbeatTest(unittest.TestCase):
    def test_last_renewal_uses_the_database_lease_and_allows_rounding(self):
        rows = [{'renewed_leases': [{'attemptId': 2, 'leaseExpiresAt': '2026-11-08T00:01:00.915128628Z'}]},
                {'renewed_leases': [{'attemptId': 3, 'leaseExpiresAt': '2026-11-08T00:01:01.000000Z'}]}]
        target = {'id': 2, 'lease_expires_at': '2026-11-08T00:01:00.915129+00:00'}
        self.assertAlmostEqual(timestamp('2026-11-08T00:00:00.915128+00:00'), renewal_at(rows, target, 60), places=5)

    def test_first_response_after_reconnect_must_fit_between_both_deadlines(self):
        def row(start, finish, status=200, active=None):
            return {'worker_id': 1, 'path': '/internal/workers/1/heartbeat',
                    'event': 'response', 'status': status, 'active_attempt_ids': active or [],
                    'started_at': datetime.fromtimestamp(start, timezone.utc).isoformat(),
                    'at': datetime.fromtimestamp(finish, timezone.utc).isoformat()}

        rows = [row(40, 40), row(48, 48, 503), row(50, 51, active=[3]), row(55, 56)]
        result = boundary_heartbeat(rows, 1, 3, 47, 0)
        self.assertTrue(result['inside_window'])
        self.assertTrue(result['reported_attempt'])
        self.assertEqual([50, 51], result['from_renewal_seconds'])
        self.assertFalse(boundary_heartbeat([row(59, 60)], 1, 3, 47, 0)['inside_window'])
