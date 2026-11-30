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


def live_soft_turns(base: str, org: str, user: str, password: str, turns: int) -> dict:
    jar = login(base, org, user, password)
    api(jar, "PUT", f"{base}/api/v1/settings", {"agentDefaultModel": "deepseek-flash"})
    agent_id, agent_type = pick_deepseek_agent(jar, base)
    before = balance(jar, base)
    ok = 0
    errors = []
    for i in range(turns):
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
                {"content": f"Reply with exactly OK{i}."},
                stream=True,
                timeout=300,
            )
            if status != 200 or "error" in sse.lower() and "OK" not in sse:
                # Soft: count as error only if no OK-ish assistant text.
                if f"OK{i}" not in sse and "OK" not in sse:
                    errors.append(f"turn {i}: status={status} snippet={sse[:200]!r}")
                    continue
            ok += 1
            print(f"live turn {i + 1}/{turns} ok", flush=True)
        except Exception as e:
            errors.append(f"turn {i}: {e}")
            print(f"live turn {i + 1}/{turns} FAIL {e}", flush=True)
        time.sleep(1)
    after = balance(jar, base)
    # Float claims can raise available+settled above baseQuota; require settled never shrinks
    # without a reclaim, reserved is non-negative, and no silent negative available.
    conserved = (
        after["settled"] >= before["settled"]
        and after["available"] >= 0
        and after["reserved"] >= 0
        and after["available"] + after["reserved"] + after["settled"]
        >= before["available"] + before["reserved"] + before["settled"]
    )
    return {
        "before": before,
        "after": after,
        "ok": ok,
        "errors": errors,
        "agentId": agent_id,
        "conserved": conserved,
    }


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--minutes", type=float, default=10.0, help="target wall time for ledger waves")
    p.add_argument("--threads", type=int, default=24)
    p.add_argument("--live-turns", type=int, default=0)
    p.add_argument("--skip-unit", action="store_true")
    args = p.parse_args()

    started = time.time()
    report: dict = {"started": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}

    if not args.skip_unit:
        # Full-repo gateway-related regression once at the start.
        # Split modules: storage has no Mockito inline agent; gateway needs a JVM that allows
        # dynamic ByteBuddy attach (fails under some sandboxes when batched with -T).
        storage = run(
            [
                "mvn", "-pl", "superagent-storage", "-am", "test",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "-Dtest=GatewayMeteringTest,GatewayFloatMeteringTest",
            ],
            timeout=600,
        )
        gateway = run(
            [
                "mvn", "-pl", "superagent-gateway", "-am", "test",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "-Dtest=ReviewEighthPassTest,ReviewNinthPassTest,UpstreamProxyCountGateTest,UpstreamProxySettleTest",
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
    reserve = max(0, args.live_turns) * 45  # rough seconds per live turn
    deadline = started + args.minutes * 60 - reserve
    waves_done = 0
    while time.time() < deadline:
        # One wave pack ≈ a few seconds; scale waves by remaining time.
        remaining = max(30, deadline - time.time())
        pack = max(2, min(12, int(remaining / 20)))
        mvn_mysql_concurrency(waves=pack, threads=args.threads)
        waves_done += pack
        print(f"concurrency pack done waves={waves_done} elapsed={time.time() - started:.0f}s", flush=True)

    report["concurrency_waves"] = waves_done

    if args.live_turns > 0:
        base = os.environ.get("SUPERAGENT_BASE_URL", "http://127.0.0.1:18080")
        org = os.environ.get("SUPERAGENT_ORG", "demo")
        user = os.environ.get("SUPERAGENT_USER", "demo")
        password = os.environ.get("SUPERAGENT_PASSWORD", "SuperAgent2026!")
        report["live"] = live_soft_turns(base, org, user, password, args.live_turns)
        if report["live"]["ok"] < max(1, args.live_turns // 2):
            raise SystemExit(f"live soak too many failures: {report['live']}")
        if not report["live"]["conserved"]:
            raise SystemExit(f"balance conservation broken: {report['live']}")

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
