#!/usr/bin/env python3
"""Verify fixture packet selection before exercising an emulator."""

import base64
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch


Device = runpy.run_path(str(Path(__file__).with_name("local-session-check.py")))["Device"]


class PacketSelection(unittest.TestCase):
    def test_handling_a_command_answer_leaves_the_clip_list_request_queued_from_the_same_batch(self):
        class Peer(Device):
            def __init__(self):
                super().__init__("emulator-0", None)
                self.drain = [
                    dict(type="ANSWER", body=dict(id=7, ok=True)),
                    dict(type="LIST", body=dict(before=None, limit=100)),
                ]

            def hook(self, action, **extras):
                self.assert_drain(action)
                batch, self.drain = self.drain, []
                return base64.b64encode(json.dumps(batch).encode())

            @staticmethod
            def assert_drain(action):
                if action != "virtual-outgoing":
                    raise AssertionError(action)

        def find_once(description, predicate):
            reply = predicate()
            self.assertIsNotNone(reply, description)
            return reply

        peer = Peer()
        with patch.dict(Device.outgoing.__globals__, wait=find_once):
            self.assertEqual(7, peer.outgoing("ANSWER")["body"]["id"])
            self.assertEqual(100, peer.outgoing("LIST")["body"]["limit"])


if __name__ == "__main__":
    unittest.main()
