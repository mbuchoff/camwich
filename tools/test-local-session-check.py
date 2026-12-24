#!/usr/bin/env python3
"""Check that the virtual acceptance runner tears down after an evidence error."""

import os
from pathlib import Path
import runpy
import sys
import unittest
from unittest.mock import Mock, patch


class AcceptanceTeardown(unittest.TestCase):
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
