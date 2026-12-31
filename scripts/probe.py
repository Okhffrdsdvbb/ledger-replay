"""Readiness and restart probe for the simulated transfer service on localhost."""
import argparse
import json
import time
import urllib.error

from history import Client


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--port", type=int, default=8080)
    p.add_argument("--key", help="also submit a 7-cent simulated transfer with this key")
    p.add_argument("--expect-replay", action="store_true")
    p.add_argument("--paused", action="store_true", help="require a pending event while the relay is disabled")
    args = p.parse_args()
    if args.expect_replay and not args.key:
        p.error("--expect-replay requires --key")
    api = Client(args.port)
    deadline = time.monotonic() + 75
    while True:
        try:
            if not api.get("/audit")["healthy"]:
                raise RuntimeError("Database reconciliation failed")
            break
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            if time.monotonic() >= deadline:
                raise
            time.sleep(1)
    if args.key:
        reply = api.call(args.key, [15, 16, 7], time.perf_counter_ns())
        if reply["code"] != 201 or (args.expect_replay and reply["replay"] != "true"):
            raise ValueError(f"Unexpected receipt: {reply}")
        if api.get("/transfers/" + args.key) != reply["body"]:
            raise ValueError("Receipt lookup disagrees with original response")
        print("Receipt", reply["body"]["id"], "replayed", reply["replay"])
    if args.paused:
        audit = api.get("/audit")
        if not audit["healthy"] or audit["converged"] or not audit["unapplied"]:
            raise RuntimeError("Expected healthy balances and a lagging projection")
    else:
        audit = api.converge()
    print(json.dumps(audit, indent=2))


if __name__ == "__main__":
    main()
