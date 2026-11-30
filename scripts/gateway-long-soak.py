#!/usr/bin/env python3
"""Gateway long-stability soak: ledger conservation waves + optional soft DeepSeek chat turns.

Usage:
  python3 scripts/gateway-long-soak.py                  # ledger-only, ~10 min default
  python3 scripts/gateway-long-soak.py --live-turns 12  # also hit :18080 soft DeepSeek
  python3 scripts/gateway-long-soak.py --minutes 30 --live-turns 20

Env:
  SUPERAGENT_BASE_URL (default http://127.0.0.1:18080)
  SUPERAGENT_ORG / SUPERAGENT_USER / SUPERAGENT_PASSWORD
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def run(cmd: list[str], env: dict | None = None, timeout: int | None = None) -> subprocess.CompletedProcess:
    merged = os.environ.copy()
    if env:
        merged.update(env)
    print("+", " ".join(cmd), flush=True)
    return subprocess.run(cmd, cwd=ROOT, env=merged, text=True, capture_output=True, timeout=timeout)


def mvn_cmd(extra: list[str]) -> list[str]:
    return [
        "mvn",
        "-pl",
        "superagent-storage",
        "-am",
        "test",
        "-Dsurefire.failIfNoSpecifiedTests=false",
        *extra,
    ]


def mvn_mysql_concurrency(waves: int, threads: int) -> None:
    cp = run(
        mvn_cmd([
            "-Dtest=MysqlGatewayLedgerConcurrencyIT,MysqlAnalyticsSchemaUpgradeAcceptanceIT,MysqlGatewayLedgerAcceptanceIT",
            f"-Dgateway.mysql.concurrency.waves={waves}",
            f"-Dgateway.mysql.concurrency.threads={threads}",
        ]),
        env={"SUPERAGENT_MYSQL_ACCEPTANCE": "1"},
        timeout=900,
    )
    sys.stdout.write(cp.stdout[-4000:] if cp.stdout else "")
    sys.stderr.write(cp.stderr[-2000:] if cp.stderr else "")
    if cp.returncode != 0:
        raise SystemExit(f"MySQL acceptance/concurrency failed rc={cp.returncode}")


def login(base: str, org: str, user: str, password: str) -> CookieJar:
    jar = CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    body = urllib.parse.urlencode({"org": org, "username": user, "password": password}).encode()
    req = urllib.request.Request(
        f"{base}/api/v1/auth/login",
        data=body,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    with opener.open(req, timeout=30) as resp:
        data = json.loads(resp.read().decode())
        if "userId" not in data and data.get("code") not in (None, "ok"):
            raise RuntimeError(f"login failed: {data}")
    return jar


def api(jar: CookieJar, method: str, url: str, payload: dict | None = None, stream: bool = False, timeout: int = 300):
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    data = None
    headers = {}
    if payload is not None:
        data = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    if stream:
        headers["Accept"] = "text/event-stream"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with opener.open(req, timeout=timeout) as resp:
        return resp.read().decode(errors="replace"), resp.status


def balance(jar: CookieJar, base: str) -> dict:
    raw, _ = api(jar, "GET", f"{base}/api/v1/gateway/me/balance")
    return json.loads(raw)["data"]


def my_ledger(jar: CookieJar, base: str, limit: int = 200) -> list[dict]:
    raw, _ = api(jar, "GET", f"{base}/api/v1/gateway/me/ledger?limit={limit}")
    page = json.loads(raw)["data"]
    return list(page.get("lines") or page.get("entries") or [])


def pick_deepseek_agent(jar: CookieJar, base: str) -> tuple[str, str]:
    raw, _ = api(jar, "GET", f"{base}/api/v1/agents")
    body = json.loads(raw)
    agents = body.get("data") or body
    preferred = None
    fallback = None
    for a in agents:
        name = (a.get("name") or "")
        model = (a.get("model") or "").lower()
        if name == "GW Acc DeepSeek" or "gw acc deepseek" in name.lower():
            preferred = a["id"]
        elif fallback is None and (model.startswith("deepseek") or "deepseek" in name.lower()):
            fallback = a["id"]
    aid = preferred or fallback
    if not aid:
        raise RuntimeError("no deepseek agent found")
    return aid, "deepseek"


def _parse_sse_events(sse: str) -> list[tuple[str, str]]:
    events: list[tuple[str, str]] = []
    cur_event = "message"
    data_lines: list[str] = []
    for line in sse.splitlines():
        if line.startswith("event:"):
            cur_event = line[6:].strip() or "message"
        elif line.startswith("data:"):
            data_lines.append(line[5:].lstrip())
        elif line == "":
            if data_lines:
                events.append((cur_event, "\n".join(data_lines)))
            cur_event = "message"
            data_lines = []
    if data_lines:
        events.append((cur_event, "\n".join(data_lines)))
    return events


def _event_payload_text(raw: str) -> str | None:
    """Decode StreamEventDto JSON payload; fall back to raw only when not JSON."""
    try:
        obj = json.loads(raw)
    except json.JSONDecodeError:
        return raw
    if isinstance(obj, dict):
        if "payload" in obj:
            p = obj.get("payload")
            return "" if p is None else str(p)
        return None
    return str(obj)


def sse_terminal_ok(sse: str, expected_token: str) -> tuple[bool, str]:
    """HTTP 200 already checked. Require a terminal done whose payload equals the token.

    Round-11 M01: do not scan thinking/text/tool blobs for a substring. ChatService emits
    StreamEventDto("done", -1, attempt.text()) as the authoritative final reply.
    """
    events = _parse_sse_events(sse)
    for ev, raw in events:
        typ = ev
        try:
            obj = json.loads(raw)
            if isinstance(obj, dict) and obj.get("type"):
                typ = str(obj["type"])
        except json.JSONDecodeError:
            pass
        if typ == "error" or ev == "error":
            return False, f"sse error event: {raw[:160]}"
    done_payloads: list[str] = []
    for ev, raw in events:
        typ = ev
        try:
            obj = json.loads(raw)
            if isinstance(obj, dict) and obj.get("type"):
                typ = str(obj["type"])
        except json.JSONDecodeError:
            obj = None
        if typ != "done" and ev != "done":
            continue
        text = _event_payload_text(raw)
        if text is None:
            return False, f"done event missing payload: {raw[:160]}"
        done_payloads.append(text)
    if not done_payloads:
        return False, "missing done event"
    final = done_payloads[-1]
    if final != expected_token:
        return False, f"done payload {final!r} != expected {expected_token!r}"
    return True, "ok"


def _ledger_key(line: dict) -> tuple:
    return (line.get("operationId"), line.get("entryNo"))


def _employee_delta(lines: list[dict], owner: str) -> tuple[int, int, int]:
    da = dr = ds = 0
    for line in lines:
        if line.get("ownerId") != owner:
            continue
        if (line.get("accountType") or "EMPLOYEE") != "EMPLOYEE":
            continue
        da += int(line.get("deltaAvailable") or 0)
        dr += int(line.get("deltaReserved") or 0)
        ds += int(line.get("deltaSettled") or 0)
    return da, dr, ds


def live_balance_conserved(before: dict, after: dict, new_ledger: list[dict], ok_turns: int) -> tuple[bool, dict]:
    """Round-11 M02: attribute balance change to ledger; require settlement when turns succeed."""
    owner = before.get("owner")
    da, dr, ds = _employee_delta(new_ledger, owner)
    bal_da = int(after["available"]) - int(before["available"])
    bal_dr = int(after["reserved"]) - int(before["reserved"])
    bal_ds = int(after["settled"]) - int(before["settled"])
    detail = {
        "balance_delta": {"available": bal_da, "reserved": bal_dr, "settled": bal_ds},
        "ledger_delta": {"available": da, "reserved": dr, "settled": ds},
        "settle_ops": sum(1 for L in new_ledger if L.get("reason") == "SETTLE" and L.get("ownerId") == owner),
        "float_claim_ops": sum(
            1 for L in new_ledger if L.get("reason") == "FLOAT_CLAIM" and L.get("ownerId") == owner
        ),
    }
    if after["available"] < 0 or after["reserved"] < 0 or after["settled"] < 0:
        return False, {**detail, "reason": "negative balance field"}
    if after["reserved"] != 0:
        return False, {**detail, "reason": "leftover reserved freeze"}
    if (bal_da, bal_dr, bal_ds) != (da, dr, ds):
        return False, {**detail, "reason": "balance delta != employee ledger delta"}
    if ok_turns > 0:
        if bal_ds <= 0:
            return False, {**detail, "reason": "ok turns but settled did not increase"}
        if detail["settle_ops"] <= 0:
            return False, {**detail, "reason": "ok turns but no SETTLE ledger lines"}
        if bal_da == 0 and bal_dr == 0 and bal_ds == 0:
            return False, {**detail, "reason": "balance unchanged despite ok turns"}
    return True, detail


def live_soft_turns(base: str, org: str, user: str, password: str, turns: int) -> dict:
    jar = login(base, org, user, password)
    api(jar, "PUT", f"{base}/api/v1/settings", {"agentDefaultModel": "deepseek-flash"})
    agent_id, agent_type = pick_deepseek_agent(jar, base)
    before = balance(jar, base)
    ledger_before = {_ledger_key(L) for L in my_ledger(jar, base)}
    ok = 0
    errors = []
    for i in range(turns):
        expected = f"OK{i}"
        raw, _ = api(
            jar,
            "POST",
            f"{base}/api/v1/sessions",
            {"agentId": agent_id, "agentType": agent_type, "title": f"soak-{i}"},
        )
        sid = json.loads(raw)["data"]["id"]
        try:
            sse, status = api(
                jar,
                "POST",
                f"{base}/api/v1/sessions/{sid}/messages",
                {"content": f"Reply with exactly {expected}."},
                stream=True,
                timeout=300,
            )
            if status != 200:
                errors.append(f"turn {i}: http status={status} snippet={sse[:200]!r}")
                print(f"live turn {i + 1}/{turns} FAIL status={status}", flush=True)
                continue
            passed, reason = sse_terminal_ok(sse, expected)
            if not passed:
                errors.append(f"turn {i}: {reason} snippet={sse[:200]!r}")
                print(f"live turn {i + 1}/{turns} FAIL {reason}", flush=True)
                continue
            mid = balance(jar, base)
            if mid["reserved"] != 0:
                errors.append(f"turn {i}: leftover reserved={mid['reserved']} after success")
                print(f"live turn {i + 1}/{turns} FAIL leftover reserved", flush=True)
                continue
            ok += 1
            print(f"live turn {i + 1}/{turns} ok", flush=True)
        except Exception as e:
            errors.append(f"turn {i}: {e}")
            print(f"live turn {i + 1}/{turns} FAIL {e}", flush=True)
        time.sleep(1)
    after = balance(jar, base)
    new_ledger = [L for L in my_ledger(jar, base) if _ledger_key(L) not in ledger_before]
    conserved, conservation = live_balance_conserved(before, after, new_ledger, ok)
    return {
        "before": before,
        "after": after,
        "ok": ok,
        "errors": errors,
        "agentId": agent_id,
        "conserved": conserved,
        "conservation": conservation,
    }


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--minutes", type=float, default=10.0, help="target wall time for ledger waves")
    p.add_argument("--threads", type=int, default=24)
    p.add_argument("--live-turns", type=int, default=0)
    p.add_argument("--skip-unit", action="store_true")
    args = p.parse_args()

    started = time.time()
    started_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    report: dict = {
        "produced_by": "scripts/gateway-long-soak.py",
        "started": started_iso,
        "threads": args.threads,
        "minutes": args.minutes,
        "live_turns_requested": args.live_turns,
    }

    if not args.skip_unit:
        # Full-repo gateway-related regression once at the start.
        # Split modules: storage has no Mockito inline agent; gateway needs a JVM that allows
        # dynamic ByteBuddy attach (fails under some sandboxes when batched with -T).
        gates = run(["python3", str(ROOT / "scripts" / "test_gateway_long_soak_gates.py")], timeout=60)
        report["unit_soak_gates_rc"] = gates.returncode
        if gates.returncode != 0:
            sys.stderr.write(gates.stdout or "")
            sys.stderr.write(gates.stderr or "")
            raise SystemExit("soak gate offline negatives failed")
        storage = run(
            [
                "mvn", "-pl", "superagent-storage", "-am", "test",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "-Dtest=GatewayMeteringTest,GatewayFloatMeteringTest,UsageStoreTest",
            ],
            timeout=600,
        )
        gateway = run(
            [
                "mvn", "-pl", "superagent-gateway", "-am", "test",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "-Dtest=ReviewEighthPassTest,ReviewNinthPassTest,ReviewTenthPassTest,UpstreamProxyCountGateTest,UpstreamProxySettleTest",
            ],
            timeout=600,
        )
        report["unit_storage_rc"] = storage.returncode
        report["unit_gateway_rc"] = gateway.returncode
        if storage.returncode != 0 or gateway.returncode != 0:
            sys.stderr.write((storage.stdout or "")[-2000:])
            sys.stderr.write((storage.stderr or "")[-1000:])
            sys.stderr.write((gateway.stdout or "")[-2000:])
            sys.stderr.write((gateway.stderr or "")[-1000:])
            raise SystemExit("unit regression failed")

    # Keep running concurrency waves until minutes budget (minus live turns reserve).
    # Always attempt at least one pack when MySQL acceptance is intended — a large
    # live-turn reserve must not starve concurrency to zero waves (R14 C-1).
    reserve = max(0, args.live_turns) * 45  # rough seconds per live turn
    deadline = started + args.minutes * 60 - reserve
    waves_done = 0
    ran_once = False
    while time.time() < deadline or not ran_once:
        remaining = max(30, deadline - time.time()) if time.time() < deadline else 30
        pack = max(2, min(12, int(remaining / 20)))
        mvn_mysql_concurrency(waves=pack, threads=args.threads)
        waves_done += pack
        ran_once = True
        print(f"concurrency pack done waves={waves_done} elapsed={time.time() - started:.0f}s", flush=True)
        if time.time() >= deadline:
            break

    report["concurrency_waves"] = waves_done
    report["concurrency"] = {
        "waves": waves_done,
        "threads": args.threads,
        "elapsed_sec": round(time.time() - started, 1),
    }

    if args.live_turns > 0:
        base = os.environ.get("SUPERAGENT_BASE_URL", "http://127.0.0.1:18080")
        org = os.environ.get("SUPERAGENT_ORG", "demo")
        user = os.environ.get("SUPERAGENT_USER", "demo")
        password = os.environ.get("SUPERAGENT_PASSWORD", "SuperAgent2026!")
        report["live"] = live_soft_turns(base, org, user, password, args.live_turns)
        if report["live"]["ok"] < args.live_turns:
            raise SystemExit(f"live soak incomplete: {report['live']}")
        if not report["live"]["conserved"]:
            raise SystemExit(f"balance conservation broken: {report['live']}")

    report["finished"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    report["elapsed_sec"] = round(time.time() - started, 1)
    report["ok"] = True
    out = ROOT / "docs/prd/g0-evidence/gateway-long-soak-report.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))
    print(f"wrote {out}")


if __name__ == "__main__":
    try:
        main()
    except urllib.error.URLError as e:
        print("URL error:", e, file=sys.stderr)
        sys.exit(2)
