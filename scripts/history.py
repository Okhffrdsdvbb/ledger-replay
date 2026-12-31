"""Record small concurrent HTTP histories and check them against a sequential model.

Run on an otherwise idle Ledger Replay lab. No external Python packages required.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import gzip
import json
from pathlib import Path
import random
import threading
import time
import urllib.error
import urllib.request
import uuid


class Client:
    def __init__(self, port: int):
        self.base = f"http://127.0.0.1:{port}/v1"
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def get(self, path):
        with self.http.open(self.base + path, timeout=10) as response:
            return json.load(response)

    def balances(self):
        return {str(a["id"]): a["balanceCents"] for a in self.get("/accounts")}

    def call(self, key, command, epoch, gate=None):
        payload = dict(zip(("fromAccount", "toAccount", "amountCents"), command))
        req = urllib.request.Request(self.base + "/transfers", data=json.dumps(payload).encode(),
                                     headers={"Content-Type": "application/json", "Idempotency-Key": key})
        if gate:
            gate.wait(timeout=10)
        start = time.perf_counter_ns() - epoch
        try:
            response = self.http.open(req, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            body = json.load(response)
            stop = time.perf_counter_ns() - epoch
            status = response.status
            replay = response.headers.get("Idempotency-Replayed")
        if status not in (201, 409, 422):
            raise RuntimeError(f"Unexpected status {status} for {key}: {body}")
        return dict(key=key, command=list(command), start=start, end=stop, code=status,
                    replay=replay, body=body)

    def converge(self, timeout=40):
        until = time.monotonic() + timeout
        while True:
            audit = self.get("/audit")
            if not audit["healthy"]:
                raise RuntimeError(f"Reconciliation failed: {audit}")
            if audit["converged"]:
                return audit
            if time.monotonic() >= until:
                raise TimeoutError(f"Consumer did not catch up: {audit}")
            time.sleep(0.1)


def step(op, balances, receipts):
    """Return a new state if the recorded HTTP response is legal at this position."""
    cmd, key = op["command"], op["key"]
    body, code, replay = op["body"], op["code"], op["replay"]
    if key in receipts:
        original, saved, saved_code = receipts[key]
        if cmd != original:
            if code == 409 and body == {"error": "KEY_REUSED_WITH_DIFFERENT_REQUEST"} and replay is None:
                return balances, receipts
        elif code == saved_code and body == saved and replay == "true":
            return balances, receipts
        return None

    a, b, amount = cmd
    source, target = str(a), str(b)
    if type(amount) is not int or amount <= 0 or a <= 0 or b <= 0 or a == b:
        raise ValueError("only well-formed commands are part of this model")
    reason = None
    if source not in balances or target not in balances:
        reason = "UNKNOWN_ACCOUNT"
    elif balances[source] < amount:
        reason = "INSUFFICIENT_FUNDS"
    elif balances[target] > 2**63 - 1 - amount:
        reason = "BALANCE_LIMIT"
    expected_code = 422 if reason else 201
    if replay != "false" or code != expected_code:
        return None
    rid = body.get("id")
    if not isinstance(rid, str) or not rid or any(r[1]["id"] == rid for r in receipts.values()):
        return None
    expected = dict(id=rid, transfer=dict(fromAccount=a, toAccount=b, amountCents=amount),
                    status="REJECTED" if reason else "POSTED", reason=reason)
    if body != expected:
        return None
    new = balances.copy()
    if not reason:
        new[source] -= amount
        new[target] += amount
    return new, {**receipts, key: (cmd, expected, code)}


def real_time_edges(ops):
    """Calls that strictly finished before another began must come first.

    Equal timestamps at the timer's resolution conservatively allow both orders.
    """
    if not 1 <= len(ops) <= 10 or any(o["start"] > o["end"] for o in ops):
        raise ValueError("expected 1..10 complete calls with ordered timestamps")
    return [sum(1 << j for j, other in enumerate(ops) if other["end"] < op["start"])
            for op in ops]


def witness(history):
    """Enumerate legal topological orders. Return one witness or None."""
    ops = history["calls"]
    prerequisites = real_time_edges(ops)
    full = (1 << len(ops)) - 1
    failed = set()

    def visit(mask, balances, receipts):
        if mask == full:
            return [] if balances == history["after"] else None
        # A key's first successful/rejected insertion fixes its entire receipt.
        state = (mask, tuple(sorted(balances.items())),
                 tuple(sorted((k, tuple(v[0]), v[1]["id"], v[2], v[1]["reason"]) for k, v in receipts.items())))
        if state in failed:
            return None
        for i, op in enumerate(ops):
            if mask & (1 << i) or prerequisites[i] & ~mask:
                continue
            next_state = step(op, balances, receipts)
            if next_state is None:
                continue
            tail = visit(mask | (1 << i), *next_state)
            if tail is not None:
                return [i, *tail]
        failed.add(state)
        return None

    return visit(0, history["before"], {})


def record(client, rounds, seed):
    rng = random.Random(seed)
    prefix = "history-" + uuid.uuid4().hex[:16]
    histories = []
    before = client.balances()
    with ThreadPoolExecutor(max_workers=5) as pool:
        for n in range(rounds):
            def key(i):
                return f"{prefix}-{n}-{i}"

            a, b, c = rng.sample([1, 2, 3, 4], 3)
            amount = rng.choice([1000, 30000, 60000, 90000])
            first = (a, b, amount)
            # Duplicate and conflicting keys may race their original request.
            # Two waves force real-time edges across the middle of every history.
            work = [(key(0), first), (key(0), first), (key(0), (a, b, amount + 1)),
                    (key(1), (a, c, 65000)), (key(2), (b, a, 30000)), (key(3), (c, b, 5000)),
                    (key(1), (a, c, 65000)), (key(4), (a, 999, 1) if n % 4 == 0 else (a, c, amount))]
            rng.shuffle(work)
            calls = []
            epoch = time.perf_counter_ns()
            for wave in (work[:5], work[5:]):
                gate = threading.Barrier(len(wave))
                pending = [pool.submit(client.call, k, cmd, epoch, gate) for k, cmd in wave]
                calls.extend(task.result() for task in pending)
            after = client.balances()
            history = dict(before=before, after=after, calls=calls)
            history["witness"] = witness(history)
            histories.append(history)
            if history["witness"] is None:
                break
            before = after
    return histories


def verify(histories):
    totals = dict(histories=0, calls=0, posted=0, rejected=0, replayed=0, conflicts=0)
    if not histories:
        raise ValueError("empty trace")
    seen_keys, seen_ids = set(), set()
    for i, history in enumerate(histories):
        if i and histories[i-1]["after"] != history["before"]:
            raise ValueError(f"discontinuity before history {i}")
        order = witness(history)
        if order is None:
            raise ValueError(f"no legal sequential order for history {i}")
        keys = {c["key"] for c in history["calls"]}
        if keys & seen_keys:
            raise ValueError("each round must use new keys")
        seen_keys.update(keys)
        totals["histories"] += 1
        for call in history["calls"]:
            totals["calls"] += 1
            if call["code"] == 409:
                totals["conflicts"] += 1
            elif call["replay"] == "true":
                totals["replayed"] += 1
            else:
                rid = call["body"]["id"]
                if rid in seen_ids:
                    raise ValueError("receipt ID reused")
                seen_ids.add(rid)
                totals["posted" if call["code"] == 201 else "rejected"] += 1
    return totals


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--port", type=int, default=8080)
    args.add_argument("--rounds", type=int, default=20)
    args.add_argument("--seed", type=int, default=911)
    args.add_argument("--save", type=Path)
    args.add_argument("--check", type=Path, help="check a .json.gz trace offline instead of making calls")
    options = args.parse_args()
    if options.check:
        with gzip.open(options.check, "rt", encoding="utf-8") as source:
            print(json.dumps(verify(json.load(source)["histories"]), indent=2))
        return
    if not 1 <= options.rounds <= 200:
        args.error("choose 1..200 rounds")
    client = Client(options.port)
    initial = client.converge()
    histories = record(client, options.rounds, options.seed)
    if options.save:
        options.save.parent.mkdir(parents=True, exist_ok=True)
        with gzip.open(options.save, "wt", encoding="utf-8") as out:
            json.dump(dict(seed=options.seed, histories=histories), out, separators=(",", ":"))
    result = verify(histories)
    final = client.converge()
    for name in ["posted", "rejected"]:
        if final[name] - initial[name] != result[name]:
            raise ValueError(f"unexpected {name} delta, check for another writer")
    print(json.dumps(dict(**result, audit=final), indent=2))


if __name__ == "__main__":
    main()
