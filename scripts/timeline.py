"""Compile recorded HTTP histories and their legal continuations into an offline page."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
from pathlib import Path

from history import real_time_edges, verify
from orders import contradict_replay, order_graph

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "timeline"


def example(h):
    if any(c["start"] < 0 for c in h["calls"]):
        raise ValueError("relative times must be nonnegative")
    graph = order_graph(h)
    if not graph[0][0]:
        raise ValueError("expected a verified recording")
    altered, first, retry = contradict_replay(h)
    if order_graph(altered)[0][0]:
        raise ValueError("synthetic contradiction did not invalidate the graph")
    # Keep only the fields needed for the diagram. The checker has already
    # verified every complete receipt, including its ID, body and response code.
    calls = []
    keys = {}
    for c in h["calls"]:
        key = keys.setdefault(c["key"], len(keys) + 1)
        kind = ("conflict" if c["code"] == 409 else "replay" if c["replay"] == "true"
                else "posted" if c["code"] == 201 else "rejected")
        calls.append(dict(cmd=c["command"], key=key, start=c["start"], end=c["end"],
                          kind=kind, code=c["code"], reason=c["body"].get("reason")))
    moved = altered["calls"][first]
    return dict(calls=calls, before=h["before"], after=h["after"], states=graph,
                parents=real_time_edges(h["calls"]),
                control=dict(first=first, retry=retry, start=moved["start"], end=moved["end"]))


def render(histories):
    totals = verify(histories)
    data = dict(totals=totals, rounds=[example(h) for h in histories])

    # Do not silently lose precision when the model is reused with larger amounts.
    def check_numbers(value):
        if isinstance(value, int) and abs(value) > 2**53 - 1:
            raise ValueError("timeline only supports JavaScript-safe integers")
        if isinstance(value, dict):
            for v in value.values():
                check_numbers(v)
        if isinstance(value, (tuple, list)):
            for v in value:
                check_numbers(v)

    check_numbers(data)
    for r in data["rounds"]:
        check_numbers(sum(r["before"].values()))
    payload = json.dumps(data, separators=(",", ":"), allow_nan=False).replace("<", r"\u003c")
    html = (ASSETS / "index.html").read_text(encoding="utf-8")
    for token, text in (("{{STYLE}}", (ASSETS / "style.css").read_text(encoding="utf-8")),
                        ("{{SCRIPT}}", (ASSETS / "app.js").read_text(encoding="utf-8")),
                        ("{{DATA}}", payload)):
        if html.count(token) != 1:
            raise ValueError("inconsistent timeline template")
        html = html.replace(token, text)
    return html.encode("utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trace", type=Path, default=ROOT / "evidence/history.json.gz")
    parser.add_argument("--out", type=Path, default=ROOT / "target/ledger-timeline.html")
    args = parser.parse_args()
    with gzip.open(args.trace, "rt", encoding="utf-8") as stream:
        histories = json.load(stream)["histories"]
    content = render(histories)
    path = args.out.resolve()
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content)
    digest = hashlib.sha256(content).hexdigest()
    path.with_name(path.name + ".sha256").write_text(f"{digest}  {path.name}\n", encoding="ascii", newline="\n")
    print(f"{path.name}  {len(content):,} bytes  SHA-256 {digest}")


if __name__ == "__main__":
    main()
