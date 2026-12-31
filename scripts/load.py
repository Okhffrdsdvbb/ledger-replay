"""Small closed-loop HTTP workload with balance and receipt verification."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import argparse
import json
import math
import random
import time
import uuid

from history import Client


def run(port, keys, workers, seed):
    client = Client(port)
    baseline = client.converge()
    expected = client.balances()
    prefix = "load-" + uuid.uuid4().hex[:16]
    rng = random.Random(seed)
    work = [(*rng.sample(range(5, 17), 2), rng.randint(1, 250)) for _ in range(keys)]
    epoch = time.perf_counter_ns()

    def submit(i):
        cmd = work[i]
        key = f"{prefix}-{i}"
        first = client.call(key, cmd, epoch)
        calls = [first]
        if first["replay"] != "false" or first["code"] not in (201, 422):
            raise RuntimeError("First request did not produce a fresh receipt")
        if i % 4 == 0:
            repeat = client.call(key, cmd, epoch)
            if repeat["body"] != first["body"] or repeat["code"] != first["code"] or repeat["replay"] != "true":
                raise RuntimeError("Replay changed receipt")
            calls.append(repeat)
        if i % 8 == 0:
            conflict = client.call(key, (cmd[0], cmd[1], cmd[2] + 1), epoch)
            if conflict["code"] != 409:
                raise RuntimeError("Changed request was accepted with the original key")
            calls.append(conflict)
        return calls

    with ThreadPoolExecutor(max_workers=workers) as pool:
        completed = list(pool.map(submit, range(keys)))
    elapsed = (time.perf_counter_ns() - epoch) / 1e9
    latencies = []
    fresh_ids = set()
    posted = 0
    for i, calls in enumerate(completed):
        rid = calls[0]["body"]["id"]
        if rid in fresh_ids:
            raise RuntimeError("New keys shared a receipt")
        fresh_ids.add(rid)
        if calls[0]["code"] == 201:
            a, b, amount = work[i]
            expected[str(a)] -= amount
            expected[str(b)] += amount
            posted += 1
        latencies.extend((c["end"] - c["start"]) / 1e6 for c in calls)

    audit = client.converge(timeout=120)
    drained = (time.perf_counter_ns() - epoch) / 1e9 - elapsed
    if client.balances() != expected or min(expected.values()) < 0:
        raise ValueError("Final balances disagree with the receipt log")
    if audit["posted"] - baseline["posted"] != posted or audit["rejected"] - baseline["rejected"] != keys - posted:
        raise ValueError("Unexpected audit delta. Use an idle, dedicated instance.")
    latencies.sort()

    def quantile(p):
        return round(latencies[math.ceil(p * len(latencies)) - 1], 3)

    return dict(seed=seed, keys=keys, workers=workers, calls=len(latencies), posted=posted,
                rejected=keys-posted, duplicate_retries=len(range(0, keys, 4)), conflicts=len(range(0, keys, 8)),
                wall_seconds=round(elapsed, 3), drain_and_verification_seconds=round(drained, 3),
                calls_per_second=round(len(latencies) / elapsed, 2),
                p50_ms=quantile(.5), p95_ms=quantile(.95), p99_ms=quantile(.99),
                healthy=audit["healthy"], converged=audit["converged"], balances_match=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--keys", type=int, default=1000)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--seed", type=int, default=204)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if not 1 <= args.keys <= 10000 or not 1 <= args.workers <= 32:
        parser.error("Use 1..10000 keys and 1..32 workers")
    report = run(args.port, args.keys, args.workers, args.seed)
    text = json.dumps(report, indent=2)
    print(text)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text + "\n", encoding="utf-8", newline="\n")
