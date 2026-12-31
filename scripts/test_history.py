"""Negative controls for the offline linearizability checker."""
from copy import deepcopy
import unittest

from history import witness


def call(key, start, end, a=1, b=2, amount=6, reason=None):
    cmd = [a, b, amount]
    status = "POSTED" if reason is None else "REJECTED"
    body = dict(id="r-" + key, transfer=dict(fromAccount=a, toAccount=b, amountCents=amount),
                status=status, reason=reason)
    return dict(key=key, command=cmd, start=start, end=end, code=201 if not reason else 422,
                body=body, replay="false")


class HistoryTests(unittest.TestCase):
    def test_order_can_differ_from_invocation_order(self):
        pay = call("pay", 0, 4)
        fund = call("fund", 1, 3, 2, 1, 10)
        h = dict(before={"1": 0, "2": 10}, after={"1": 4, "2": 6}, calls=[pay, fund])
        self.assertEqual([1, 0], witness(h))
        # Same balances, impossible timing. Funding starts after a payment
        # from an empty account already returned success.
        pay["end"] = 1
        fund["start"] = 2
        self.assertIsNone(witness(h))

    def test_double_spend_cannot_hide_behind_total_conservation(self):
        h = dict(before={"1": 10, "2": 0}, after={"1": 4, "2": 6},
                 calls=[call("x", 0, 2), call("y", 1, 3)])
        self.assertIsNone(witness(h))
        h["calls"][1] = call("y", 1, 3, reason="INSUFFICIENT_FUNDS")
        self.assertEqual([0, 1], witness(h))

    def test_replay_requires_the_entire_original_receipt(self):
        original = call("x", 0, 1)
        retry = deepcopy(original)
        retry.update(start=2, end=3, replay="true")
        h = dict(before={"1": 10, "2": 0}, after={"1": 4, "2": 6}, calls=[original, retry])
        self.assertEqual([0, 1], witness(h))
        retry["body"]["id"] = "new-id"
        self.assertIsNone(witness(h))

    def test_decline_is_sticky_after_funding(self):
        x = call("x", 0, 1, reason="INSUFFICIENT_FUNDS")
        retry = deepcopy(x)
        retry.update(start=4, end=5, replay="true")
        h = dict(before={"1": 0, "2": 10}, after={"1": 10, "2": 0},
                 calls=[x, call("y", 2, 3, 2, 1, 10), retry])
        self.assertEqual([0, 1, 2], witness(h))

    def test_conflict_cannot_precede_the_first_accepted_request(self):
        bad = dict(command=[1, 2, 4], key="x", start=0, end=1, code=409, replay=None,
                   body={"error": "KEY_REUSED_WITH_DIFFERENT_REQUEST"})
        h = dict(before={"1": 10, "2": 0}, after={"1": 4, "2": 6}, calls=[bad, call("x", 2, 3)])
        self.assertIsNone(witness(h))


if __name__ == "__main__":
    unittest.main()
