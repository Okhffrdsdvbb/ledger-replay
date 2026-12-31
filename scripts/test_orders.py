"""Differential checks of the subset graph against direct permutation replay."""
import gzip
from itertools import permutations
import json
from math import factorial
from pathlib import Path
import unittest

from history import step, witness
from orders import contradict_replay, order_graph
from test_history import call


def exhaustive(h):
    """Treat each call as distinct and independently check real-time order."""
    calls = h["calls"]
    # A candidate violates precedence if its next invocation is later than
    # the earliest completion still waiting in the unchosen suffix.
    winners = set()
    for order in permutations(range(len(calls))):
        earliest = float("inf")
        for i in reversed(order):
            if calls[i]["start"] > earliest:
                break
            earliest = min(earliest, calls[i]["end"])
        else:
            state = h["before"], {}
            for i in order:
                state = step(calls[i], *state)
                if state is None:
                    break
            if state and state[0] == h["after"]:
                winners.add(order)
    return winners


def expand(graph, n):
    def visit(mask, path):
        count, choices, dead = graph[mask]
        assert not choices & (mask | dead)
        if len(path) == n:
            assert count == 1 and not choices
            yield path
            return
        children = [i for i in range(n) if choices & (1 << i)]
        assert count == sum(graph[mask | (1 << i)][0] for i in children)
        for i in children:
            yield from visit(mask | (1 << i), (*path, i))

    return set(visit(0, ()))


class OrderTests(unittest.TestCase):
    def test_exact_counts_and_paths_on_the_complete_corpus(self):
        src = Path(__file__).resolve().parents[1] / "evidence/history.json.gz"
        with gzip.open(src, "rt", encoding="utf-8") as stream:
            histories = json.load(stream)["histories"]
        examples = []
        for i, h in enumerate(histories):
            with self.subTest(index=i):
                graph = order_graph(h)
                orders = expand(graph, len(h["calls"]))
                self.assertEqual(orders, exhaustive(h))
                self.assertIn(tuple(witness(h)), orders)
                self.assertEqual(len(orders), graph[0][0])
                examples.append(len(orders))
                changed, first, retry = contradict_replay(h)
                self.assertLess(changed["calls"][retry]["end"], changed["calls"][first]["start"])
                self.assertIsNone(witness(changed))
                self.assertEqual(order_graph(changed)[0][0], 0)
                self.assertEqual(exhaustive(changed), set())
        self.assertEqual((len(examples), min(examples), max(examples), sum(examples)),
                         (50, 24, 720, 12788))

    def test_overlap_and_equal_timestamps(self):
        h = dict(before={"1": 100, "2": 0}, after={"1": 40, "2": 60},
                 calls=[call(str(i), 5, 5) for i in range(10)])
        graph = order_graph(h)
        self.assertEqual(graph[0][0], factorial(10))
        self.assertEqual(len(graph), 1024)

    def test_immediately_legal_step_can_be_a_dead_end(self):
        # Paying the previously empty account first is locally valid, but the
        # recorded rejection could no longer be explained in the next step.
        h = dict(before={"1": 0, "2": 10}, after={"1": 10, "2": 0}, calls=[
            call("decline", 1, 5, reason="INSUFFICIENT_FUNDS"), call("fund", 1, 5, 2, 1, 10)])
        self.assertEqual(order_graph(h)[0], [1, 1, 2])
        self.assertEqual(exhaustive(h), {(0, 1)})
        h["after"]["1"] = 9
        self.assertEqual(order_graph(h)[0][0], 0)

    def test_malformed_history_cannot_hide_as_zero_orders(self):
        for ops in ([], [call("invalid", 4, 1)], [call(str(i), 0, 1) for i in range(11)]):
            with self.assertRaises(ValueError):
                order_graph(dict(before={}, after={}, calls=ops))


if __name__ == "__main__":
    unittest.main()
