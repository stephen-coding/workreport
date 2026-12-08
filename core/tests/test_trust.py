"""Workspace trust: host authority, epochs, and what each state allows."""

import unittest

from agent_core.agent.trust import (
    RESTRICTED,
    REVOKED,
    TRUSTED,
    TrustRequired,
    TrustService,
)
from agent_core.protocol import ErrorCode


class TestTrustStates(unittest.TestCase):

    def test_defaults_to_restricted(self):
        trust = TrustService("D:/work/app")
        self.assertEqual(trust.state, RESTRICTED)
        self.assertFalse(trust.is_trusted())
        self.assertFalse(trust.can_auto_command())
        self.assertFalse(trust.can_index())
        self.assertFalse(trust.can_inline_complete())

    def test_trusted_grants_and_reports_epoch(self):
        trust = TrustService("D:/work/app")
        result = trust.apply({"state": TRUSTED, "epoch": 3})
        self.assertTrue(result["accepted"])
        self.assertEqual(trust.state, TRUSTED)
        self.assertEqual(trust.epoch, 3)
        self.assertTrue(trust.can_auto_command())
        self.assertTrue(trust.can_execute())
        self.assertTrue(trust.can_index())

    def test_stale_epoch_cannot_change_state(self):
        trust = TrustService("D:/work/app")
        trust.apply({"state": TRUSTED, "epoch": 5})
        stale = trust.apply({"state": RESTRICTED, "epoch": 4})
        self.assertFalse(stale["accepted"])
        self.assertEqual(stale["reason"], "stale epoch")
        self.assertEqual(trust.state, TRUSTED)

    def test_root_mismatch_is_rejected(self):
        trust = TrustService("D:/work/app")
        result = trust.apply({"state": TRUSTED, "epoch": 1, "root": "D:/work/other"})
        self.assertFalse(result["accepted"])
        self.assertEqual(result["reason"], "root mismatch")
        self.assertEqual(trust.state, RESTRICTED)

    def test_unknown_state_is_rejected(self):
        trust = TrustService("D:/work/app")
        result = trust.apply({"state": "yes-please", "epoch": 1})
        self.assertFalse(result["accepted"])
        self.assertEqual(trust.state, RESTRICTED)

    def test_revoke_moves_state_and_bumps_epoch(self):
        trust = TrustService("D:/work/app")
        trust.apply({"state": TRUSTED, "epoch": 2})
        revoked = trust.revoke()
        self.assertTrue(revoked["accepted"])
        self.assertEqual(trust.state, REVOKED)
        self.assertEqual(trust.epoch, 3)
        self.assertFalse(trust.can_execute())

    def test_legacy_shell_cannot_get_automatic_commands(self):
        trust = TrustService("D:/work/app")
        trust.mark_unmanaged()
        trust.apply({"state": TRUSTED, "epoch": 1})
        # Reading is allowed; automatic command authority is not.
        self.assertTrue(trust.can_read_project())
        self.assertFalse(trust.can_auto_command())
        self.assertTrue(trust.payload()["unmanaged"])


class TestRequire(unittest.TestCase):

    def test_restricted_raise_carries_the_contract_code(self):
        trust = TrustService("D:/work/app")
        with self.assertRaises(TrustRequired) as caught:
            trust.require("chat")
        self.assertEqual(caught.exception.code, ErrorCode.TRUST_REQUIRED)
        self.assertIn("受限模式", str(caught.exception))

    def test_revoked_message_names_the_reason(self):
        trust = TrustService("D:/work/app")
        trust.apply({"state": TRUSTED, "epoch": 1})
        trust.revoke()
        with self.assertRaises(TrustRequired) as caught:
            trust.require("index")
        self.assertIn("撤销", str(caught.exception))

    def test_trusted_passes_through(self):
        trust = TrustService("D:/work/app")
        trust.apply({"state": TRUSTED, "epoch": 1})
        trust.require("chat")
        trust.require("execute")
        trust.require("assets")


if __name__ == "__main__":
    unittest.main()
