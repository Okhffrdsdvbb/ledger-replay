"""Exact counts and branching choices for bounded, complete transfer histories."""
from copy import deepcopy

from history import real_time_edges, step


def order_graph(history):
    """Map subset masks to [number of valid suffixes, next bits, dead-end bits].

    Every reachable prefix of the same subset leaves the same state. Each
    original 201 contributes a fixed balance delta. Each original 201 or 422
    fixes the receipt of its key. The replay header identifies the original,
    and a second original for a key is illegal. All other responses leave both
    maps unchanged. This optimization depends on this particular response model.
    """
    calls = history["calls"]
    parents = real_time_edges(calls)
    full = (1 << len(calls)) - 1
    table = {}

    def visit(mask, balances, receipts):
        if mask in table:
            return table[mask][0]
        if mask == full:
            count = int(balances == history["after"])
            table[mask] = [count, 0, 0]
            return count
        count = choices = dead = 0
        for i, op in enumerate(calls):
            bit = 1 << i
            if mask & bit or parents[i] & ~mask:
                continue
            state = step(op, balances, receipts)
            if state is None:
                continue
            suffixes = visit(mask | bit, *state)
            if suffixes:
                choices |= bit
                count += suffixes
            else:
                dead |= bit
        table[mask] = [count, choices, dead]
        return count

    visit(0, history["before"], {})
    return {mask: node for mask, node in sorted(table.items()) if node[0] or mask == 0}


def contradict_replay(history):
    """Synthetic control. Move one original after every reply, preserving duration."""
    result = deepcopy(history)
    result.pop("witness", None)
    calls = result["calls"]
    for retry, call in enumerate(calls):
        if call["replay"] != "true":
            continue
        first = next(i for i, other in enumerate(calls)
                     if other["key"] == call["key"] and other["replay"] == "false")
        original = calls[first]
        duration = original["end"] - original["start"]
        gap = max(1, (max(x["end"] for x in calls) - min(x["start"] for x in calls)) // 15)
        original["start"] = max(op["end"] for op in calls) + gap
        original["end"] = original["start"] + duration
        return result, first, retry
    raise ValueError("counterexample requires a replay")
