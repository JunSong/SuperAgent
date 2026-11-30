#!/usr/bin/env python3
"""Offline negative tests for gateway-long-soak gates (round-11 M01 / M02)."""
from __future__ import annotations

import importlib.util
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "gateway_long_soak", ROOT / "scripts" / "gateway-long-soak.py"
)
mod = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(mod)


def sse(*chunks: tuple[str, str]) -> str:
    parts = []
    for ev, payload in chunks:
        if isinstance(payload, dict):
            payload = json.dumps(payload, separators=(",", ":"))
        parts.append(f"event:{ev}\ndata:{payload}\n\n")
    return "".join(parts)


class SseTerminalOkTest(unittest.TestCase):
    def test_ok10_must_not_match_ok1(self):
        body = sse(
            ("text", {"type": "text", "seq": 1, "payload": "OK10"}),
            ("done", {"type": "done", "seq": -1, "payload": "OK10"}),
        )
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertFalse(ok, reason)

    def test_thinking_only_must_fail(self):
        body = sse(("thinking", {"type": "thinking", "seq": 1, "payload": "I should say OK1"}))
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertFalse(ok, reason)
        self.assertIn("missing done", reason)

    def test_text_without_done_must_fail(self):
        body = sse(("text", {"type": "text", "seq": 1, "payload": "OK1"}))
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertFalse(ok, reason)

    def test_done_exact_payload_passes_even_if_thinking_mentions_token(self):
        body = sse(
            ("thinking", {"type": "thinking", "seq": 0, "payload": "I should say OK1 then stop"}),
            ("text", {"type": "text", "seq": 1, "payload": "OK"}),
            ("text", {"type": "text", "seq": 2, "payload": "1"}),
            ("done", {"type": "done", "seq": -1, "payload": "OK1"}),
        )
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertTrue(ok, reason)

    def test_done_with_extra_reply_text_fails(self):
        body = sse(("done", {"type": "done", "seq": -1, "payload": "OK1 sure"}))
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertFalse(ok, reason)

    def test_error_event_fails(self):
        body = sse(
            ("error", {"type": "error", "seq": -1, "payload": "boom"}),
            ("done", {"type": "done", "seq": -1, "payload": "OK1"}),
        )
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertFalse(ok, reason)

    def test_json_whitespace_tolerant(self):
        body = (
            'event:done\n'
            'data:{"type": "done", "seq": -1, "payload": "OK1"}\n\n'
        )
        ok, reason = mod.sse_terminal_ok(body, "OK1")
        self.assertTrue(ok, reason)


class LiveBalanceConservedTest(unittest.TestCase):
    def _bal(self, available=100, reserved=0, settled=0, owner="u1"):
        return {
            "owner": owner,
            "available": available,
            "reserved": reserved,
            "settled": settled,
            "baseQuota": 1000,
        }

    def test_unchanged_balance_with_ok_turns_fails(self):
        before = self._bal()
        after = self._bal()
        ok, detail = mod.live_balance_conserved(before, after, [], ok_turns=1)
        self.assertFalse(ok)
        self.assertIn("settled", detail["reason"])

    def test_unattributed_available_increase_fails(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=150, settled=20)
        # ledger only explains settle, not the +50 available mint
        ledger = [
            {
                "operationId": "settle:a",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": -20,
                "deltaReserved": 0,
                "deltaSettled": 20,
                "reason": "SETTLE",
            }
        ]
        ok, detail = mod.live_balance_conserved(before, after, ledger, ok_turns=1)
        self.assertFalse(ok)
        self.assertIn("ledger", detail["reason"])

    def test_leftover_reserved_fails(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, reserved=20, settled=0)
        ok, _ = mod.live_balance_conserved(before, after, [], ok_turns=0)
        self.assertFalse(ok)

    def test_settle_and_matching_ledger_passes(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, settled=20)
        ledger = [
            {
                "operationId": "reserve:a",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": -30,
                "deltaReserved": 30,
                "deltaSettled": 0,
                "reason": "RESERVE",
            },
            {
                "operationId": "settle:a",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": 10,
                "deltaReserved": -30,
                "deltaSettled": 20,
                "reason": "SETTLE",
            },
        ]
        ok, detail = mod.live_balance_conserved(before, after, ledger, ok_turns=1)
        self.assertTrue(ok, detail)

    def test_float_claim_explained_by_ledger_passes(self):
        before = self._bal(available=0, settled=100)
        after = self._bal(available=40, settled=120)  # +50 float, then settle 20 net -10 avail? 
        # Float +50 avail; reserve/settle: avail 50-30+10=30? Let's set exact:
        # before 0/0/100; float +50 → 50/0/100; reserve 30 → 20/30/100; settle charge 20 refund 10 → 30/0/120
        after = self._bal(available=30, settled=120)
        ledger = [
            {
                "operationId": "float-claim:t",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": 50,
                "deltaReserved": 0,
                "deltaSettled": 0,
                "reason": "FLOAT_CLAIM",
            },
            {
                "operationId": "reserve:a",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": -30,
                "deltaReserved": 30,
                "deltaSettled": 0,
                "reason": "RESERVE",
            },
            {
                "operationId": "settle:a",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": 10,
                "deltaReserved": -30,
                "deltaSettled": 20,
                "reason": "SETTLE",
            },
        ]
        ok, detail = mod.live_balance_conserved(before, after, ledger, ok_turns=1)
        self.assertTrue(ok, detail)


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromModule(sys.modules[__name__])
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    sys.exit(0 if result.wasSuccessful() else 1)
