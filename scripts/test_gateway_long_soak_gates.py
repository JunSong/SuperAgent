#!/usr/bin/env python3
"""Offline negative tests for gateway-long-soak gates (round-11 M01/M02, round-13 O01)."""
from __future__ import annotations

import importlib.util
import json
import sys
import threading
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import urlopen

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

    def _turn(self, index, turn_id, attempt_id, status="SETTLED", ok=True):
        attempts = [{"id": attempt_id, "status": status, "turnId": turn_id}] if attempt_id else []
        return {"index": index, "ok": ok, "turnId": turn_id, "attempts": attempts}

    def _rs(self, attempt_id, reserve=30, settle=20):
        return [
            {
                "operationId": f"reserve:{attempt_id}",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": -reserve,
                "deltaReserved": reserve,
                "deltaSettled": 0,
                "reason": "RESERVE",
                "attemptId": attempt_id,
            },
            {
                "operationId": f"settle:{attempt_id}",
                "entryNo": 1,
                "ownerId": "u1",
                "accountType": "EMPLOYEE",
                "deltaAvailable": reserve - settle,
                "deltaReserved": -reserve,
                "deltaSettled": settle,
                "reason": "SETTLE",
                "attemptId": attempt_id,
            },
        ]

    def test_unchanged_balance_with_ok_turns_fails(self):
        before = self._bal()
        after = self._bal()
        turns = [self._turn(0, "t0", "a0")]
        ok, detail = mod.live_balance_conserved(before, after, self._rs("a0"), turns)
        self.assertFalse(ok)
        self.assertIn("ledger", detail["reason"])

    def test_n01_three_ok_turns_one_settle_fails(self):
        """Round-12 N01: 3 SSE successes but only turn0 metered must not pass."""
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, settled=20)
        turns = [
            self._turn(0, "t0", "a0"),
            self._turn(1, "t1", None),  # ok SSE but no attempt
            self._turn(2, "t2", None),
        ]
        # Mark turns 1/2 as ok without settlements (simulates old bug accepting them).
        turns[1]["ok"] = True
        turns[2]["ok"] = True
        ok, detail = mod.live_balance_conserved(before, after, self._rs("a0"), turns)
        self.assertFalse(ok, detail)
        self.assertTrue(
            "settled attempts" in detail["reason"] or "not gateway-settled" in detail["reason"],
            detail,
        )

    def test_n01_other_session_settle_does_not_count(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, settled=20)
        # Our soak turn claims success but attempts list is empty; ledger is from another session.
        turns = [self._turn(0, "t-ours", None)]
        turns[0]["ok"] = True
        ok, detail = mod.live_balance_conserved(before, after, self._rs("other-session"), turns)
        self.assertFalse(ok, detail)

    def test_n02_truncated_ledger_page_must_not_be_required(self):
        """Attributed ledger for our attempts still matches even if a homepage would truncate."""
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, settled=20)
        turns = [self._turn(0, "t0", "a0")]
        full = self._rs("a0")
        ok_full, _ = mod.live_balance_conserved(before, after, full, turns)
        self.assertTrue(ok_full)
        # Truncated homepage (empty new rows) must fail — caller must use attempt-scoped ledger.
        ok_trunc, detail = mod.live_balance_conserved(before, after, [], turns)
        self.assertFalse(ok_trunc)
        self.assertIn("ledger", detail["reason"])

    def test_unattributed_available_increase_fails(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=150, settled=20)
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
                "attemptId": "a",
            }
        ]
        turns = [self._turn(0, "t0", "a")]
        ok, detail = mod.live_balance_conserved(before, after, ledger, turns)
        self.assertFalse(ok)
        self.assertIn("ledger", detail["reason"])

    def test_leftover_reserved_fails(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, reserved=20, settled=0)
        ok, _ = mod.live_balance_conserved(before, after, [], [])
        self.assertFalse(ok)

    def test_settle_and_matching_ledger_passes(self):
        before = self._bal(available=100, settled=0)
        after = self._bal(available=80, settled=20)
        turns = [self._turn(0, "t0", "a")]
        ok, detail = mod.live_balance_conserved(before, after, self._rs("a"), turns)
        self.assertTrue(ok, detail)

    def test_float_claim_explained_by_ledger_passes(self):
        before = self._bal(available=0, settled=100)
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
                "attemptId": None,
            },
            *self._rs("a"),
        ]
        turns = [self._turn(0, "t", "a")]
        ok, detail = mod.live_balance_conserved(before, after, ledger, turns)
        self.assertTrue(ok, detail)


class LedgerBatchingTest(unittest.TestCase):
    """Round-13 O01: never emit a GET query that blows Tomcat's header budget."""

    def _ids(self, n: int) -> tuple[list[str], list[str]]:
        attempts = [uuid.uuid4().hex for _ in range(n)]
        operations = [f"float-claim:{uuid.uuid4()}" for _ in range(n)]
        return attempts, operations

    def test_unbatched_hundred_exceeds_tomcat_default_budget(self):
        attempts, operations = self._ids(100)
        q = mod.ledger_query_string(attempt_ids=attempts, operation_ids=operations)
        self.assertGreater(len(q.encode()), 8_000)

    def test_batched_hundred_stays_under_budget(self):
        attempts, operations = self._ids(100)
        batches = mod.iter_ledger_batches(attempts, operations)
        self.assertGreater(len(batches), 1)
        for batch_a, batch_o in batches:
            q = mod.ledger_query_string(attempt_ids=batch_a, operation_ids=batch_o)
            self.assertLessEqual(len(q.encode()), mod.LEDGER_GET_MAX_QUERY_BYTES)

    def test_multi_attempt_turn_ids_all_covered(self):
        # One turn with 3 attempts + float op must not drop ids across batches.
        attempts = [f"a{i:032d}" for i in range(3)]
        operations = [f"float-claim:{uuid.uuid4()}"]
        covered_a: set[str] = set()
        covered_o: set[str] = set()
        for batch_a, batch_o in mod.iter_ledger_batches(attempts, operations, max_query_bytes=180):
            covered_a.update(batch_a)
            covered_o.update(batch_o)
            q = mod.ledger_query_string(attempt_ids=batch_a, operation_ids=batch_o)
            self.assertLessEqual(len(q.encode()), 180)
        self.assertEqual(covered_a, set(attempts))
        self.assertEqual(covered_o, set(operations))

    def test_merge_dedupes_attempt_and_operation_hits(self):
        line = {
            "operationId": "settle:a",
            "entryNo": 1,
            "ownerId": "u1",
            "reason": "SETTLE",
            "deltaAvailable": 0,
            "deltaReserved": 0,
            "deltaSettled": 10,
        }
        merged = mod.merge_ledger_lines([line, dict(line)])
        self.assertEqual(len(merged), 1)

    def test_http_server_rejects_oversized_unbatched_path(self):
        attempts, operations = self._ids(100)
        huge = mod.ledger_request_path(attempt_ids=attempts, operation_ids=operations)

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                # Approximate Tomcat maxHttpHeaderSize on the request line + Host.
                header_bytes = len(self.raw_requestline) + sum(len(k) + len(v) + 4 for k, v in self.headers.items())
                if header_bytes > 8_192 or len(self.path.encode()) > 8_000:
                    self.send_error(400, "Request header is too large")
                    return
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"data":{"lines":[]}}')

            def log_message(self, fmt, *args):  # silence
                return

        server = HTTPServer(("127.0.0.1", 0), Handler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with self.assertRaises(HTTPError) as ctx:
                urlopen(f"http://127.0.0.1:{port}{huge}", timeout=5)
            self.assertEqual(ctx.exception.code, 400)

            # Batched paths must succeed against the same limit.
            for batch_a, batch_o in mod.iter_ledger_batches(attempts, operations):
                path = mod.ledger_request_path(attempt_ids=batch_a, operation_ids=batch_o)
                with urlopen(f"http://127.0.0.1:{port}{path}", timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
        finally:
            server.shutdown()


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromModule(sys.modules[__name__])
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    sys.exit(0 if result.wasSuccessful() else 1)
