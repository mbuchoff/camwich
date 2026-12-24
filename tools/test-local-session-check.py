#!/usr/bin/env python3
"""Check that the virtual acceptance runner tears down after an evidence error."""

from io import StringIO
import os
from pathlib import Path
import runpy
import sys
import unittest
from unittest.mock import Mock, patch
from local_session_cases import capture_recovery


class AcceptanceTeardown(unittest.TestCase):
    def test_failed_assertion_after_session_stop_relaunches_camwich_and_attempts_each_registered_clip_deletion(self):
        device = Mock()
        active = False
        removed = []

        def start():
            nonlocal active
            active = True

        def hook(operation, **extras):
            if operation == "virtual-recording-release":
                return
            self.assertEqual("delete-test-clip", operation)
            self.assertTrue(active, "The deletion hook needs the running Camwich service")
            removed.append(extras["clip"])
            if extras["clip"] == "1000-1":
                raise OSError("Inert first deletion fault")

        def fail_after_stop(_, recorded):
            recorded.extend(("1000-1", "1000-2"))
            raise AssertionError("Inert post-stop assertion")

        device.launch.side_effect = start
        device.hook.side_effect = hook
        with patch("local_session_cases.capture_delayed_recordings", side_effect=fail_after_stop):
            with patch("sys.stderr", new_callable=StringIO) as diagnostics:
                with self.assertRaisesRegex(AssertionError, "Inert post-stop assertion"):
                    capture_recovery(device)
        device.launch.assert_called_once()
        self.assertEqual(["1000-1", "1000-2"], removed)
        self.assertIn("delete fixture clip 1000-1 (OSError)", diagnostics.getvalue())

    def test_failure_to_write_test_evidence_closes_the_fixture_and_stops_camwich(self):
        runner = Path(os.environ.get("CAMWICH_RUNNER_UNDER_TEST", Path(__file__).with_name("local-session-check.py")))
        main = runpy.run_path(str(runner))["main"]
        device = Mock()
        device.events.return_value = "Inert fixture evidence"
        args = [str(runner), "--serial", "emulator-5570", "--output", str(runner.parent)]
        with patch.dict(main.__globals__, {"Device": Mock(return_value=device), "CASES": {"fixture": Mock()}}):
            with patch.object(sys, "argv", args), patch.object(Path, "write_text", side_effect=OSError("Fixture evidence write")):
                with self.assertRaisesRegex(OSError, "Fixture evidence write"):
                    main()
        device.close_fixture.assert_called_once()
        self.assertIn(("am", "force-stop", "com.mbuchoff.camwich"), [call.args for call in device.shell.call_args_list])


if __name__ == "__main__":
    unittest.main()
