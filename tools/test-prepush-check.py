#!/usr/bin/env python3
"""Exercise the history guard against disposable Git repositories."""

import os
import html
import json
from pathlib import Path
import subprocess
import tempfile
import unittest


HOOK = Path(__file__).resolve().with_name("prepush-check.sh")
PRIVATE_FIXTURE = "Inert_Camwich_Fixture_737"


class HistoryGuard(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.git("init", "-q")
        self.git("config", "user.name", "Camwich fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("commit", "-qm", "Initialize", "--allow-empty")
        private_values = self.root / "private-fixture"
        private_values.write_text(PRIVATE_FIXTURE)
        self.env = dict(os.environ, CAMWICH_PRIVATE_VALUES_FILE=str(private_values))

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True, stderr=subprocess.DEVNULL)

    def add_then_remove(self, name, contents):
        (self.root / name).write_text(contents)
        self.git("add", name)
        self.git("commit", "-qm", "Add fixture")
        self.git("rm", name)
        self.git("commit", "-qm", "Remove fixture")

    def push(self):
        head = self.git("rev-parse", "HEAD").strip()
        return self.guard(input=f"refs/heads/main {head} refs/heads/main {'0' * 40}\n")

    def guard(self, *args, input=None):
        return subprocess.run(
            [HOOK, *args], cwd=self.root, env=self.env, input=input,
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )

    def test_a_protected_file_in_an_earlier_outgoing_commit_blocks_the_push(self):
        self.add_then_remove("fixture.jks", "This is an inert fixture.")
        self.assertIn("protected path", self.push().stderr)
        self.assertIn("protected path", self.guard("--all").stderr)

    def test_a_credential_in_an_earlier_outgoing_commit_blocks_the_push(self):
        self.add_then_remove("notes.md", PRIVATE_FIXTURE)
        for result in [self.push(), self.guard("--all")]:
            self.assertNotEqual(0, result.returncode)
            self.assertIn("credential", result.stderr)
            self.assertNotIn(PRIVATE_FIXTURE, result.stderr)

    def test_public_draft_validation_rejects_a_configured_credential_without_printing_it(self):
        body = self.root / "pr-draft"
        body.write_text(PRIVATE_FIXTURE)
        result = self.guard("--text", body)
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn(PRIVATE_FIXTURE, result.stderr)
        body.write_text("Camwich records video.")
        self.assertEqual(0, self.guard("--text", body).returncode)

    def test_pairing_records_are_rejected_without_a_configured_private_values_file(self):
        self.env.pop("CAMWICH_PRIVATE_VALUES_FILE")
        record = json.dumps(dict(pair="0123abcd", name="Fixture {Camera}", ssid="DIRECT-Z9-Camwich", **{"pass": "a" * 16}))
        self.add_then_remove("fixture.txt", html.escape(record))
        body = self.root / "pr-draft"
        body.write_text(record)
        for result in (self.push(), self.guard("--all"), self.guard("--text", body)):
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn(record, result.stderr)

    def test_labelled_fixture_is_blocked_in_history_commit_messages_and_drafts(self):
        value = "inert_public_guard_sample"
        line = "pass" + "phrase: " + value
        self.add_then_remove("fixture.txt", line)
        body = self.root / "pr-draft"
        body.write_text(line)
        history = self.push()
        draft = self.guard("--text", body)
        self.git("checkout", "--orphan", "message-fixture")
        self.git("commit", "--allow-empty", "-qm", line)
        message = self.push()
        for result in (history, draft, message):
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn(value, result.stderr)

    def test_a_quoted_pairing_passphrase_blocks_pushes_for_files_or_commit_messages_and_fails_pr_draft_checks(self):
        self.env.pop("CAMWICH_PRIVATE_VALUES_FILE")
        value = "b" * 16
        fragment = json.dumps("pass") + ": " + json.dumps(value)
        self.add_then_remove("fixture.txt", html.escape(fragment))
        body = self.root / "pr-draft"
        body.write_text(json.dumps(fragment))
        history = self.push()
        draft = self.guard("--text", body)
        self.git("checkout", "--orphan", "fragment-fixture")
        self.git("commit", "--allow-empty", "-qm", fragment)
        message = self.push()
        for result in (history, draft, message):
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn(value, result.stderr)
            self.assertNotIn(value, result.stdout)
        body.write_text('"pass": true')
        self.assertEqual(0, self.guard("--text", body).returncode)

    def test_guard_rejects_unrecognized_signing_property_syntax(self):
        signing = self.root / "local-signing"
        signing.mkdir()
        self.env["CAMWICH_SIGNING_DIR"] = str(signing)
        props = signing / "keystore.properties"
        props.write_text("keyPassword" + ": " + PRIVATE_FIXTURE + "\n")
        result = self.push()
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn(PRIVATE_FIXTURE, result.stderr)


if __name__ == "__main__":
    unittest.main()
