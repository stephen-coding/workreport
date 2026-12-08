"""Index discovery policy: privacy before ranking, and mandatory rules win."""

import os
import shutil
import tempfile
import unittest

from agent_core.codeindex.policy import IgnorePolicy, iter_eligible


class PolicyCase(unittest.TestCase):

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="policy-")

    def tearDown(self):
        shutil.rmtree(self.root, ignore_errors=True)

    def write(self, relative, text=""):
        path = os.path.join(self.root, relative)
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        return path


class TestMandatoryExclusions(PolicyCase):

    def test_generated_and_vcs_directories_are_never_indexed(self):
        policy = IgnorePolicy(self.root)
        for path in ("node_modules/pkg/index.js", ".git/config", "build/out.js",
                     "target/classes/A.class", "__pycache__/m.pyc"):
            self.assertIsNotNone(policy.exclusion_reason(path), path)

    def test_credential_files_are_never_indexed(self):
        policy = IgnorePolicy(self.root)
        for path in (".env", "config/.env.local", "certs/server.pem",
                     "keys/id_rsa", "local.sqlite"):
            self.assertIsNotNone(policy.exclusion_reason(path), path)

    def test_user_rules_cannot_re_enable_mandatory_patterns(self):
        self.write(".gitignore", "!.env\n!node_modules/\n")
        policy = IgnorePolicy(self.root)
        self.assertEqual(policy.exclusion_reason(".env"), "credential-or-database")
        self.assertEqual(policy.exclusion_reason("node_modules/a.js"),
                         "vcs-or-generated:node_modules")

    def test_ordinary_source_is_eligible(self):
        policy = IgnorePolicy(self.root)
        self.assertIsNone(policy.exclusion_reason("src/main/java/A.java"))
        self.assertTrue(policy.is_eligible("src/main/java/A.java"))


class TestIgnoreFiles(PolicyCase):

    def test_root_gitignore_excludes_and_negation_restores(self):
        self.write(".gitignore", "*.log\n!keep.log\n")
        policy = IgnorePolicy(self.root)
        self.assertIsNotNone(policy.exclusion_reason("debug.log"))
        self.assertIsNone(policy.exclusion_reason("keep.log"))

    def test_agentignore_is_applied(self):
        self.write(".agentignore", "private/\n")
        policy = IgnorePolicy(self.root)
        self.assertIsNotNone(policy.exclusion_reason("private/notes.md"))
        self.assertEqual(policy.summary()["bySource"][".agentignore"], 1)

    def test_nested_rules_only_apply_inside_their_directory(self):
        self.write("sub/.gitignore", "local.txt\n")
        policy = IgnorePolicy(self.root)
        self.assertIsNotNone(policy.exclusion_reason("sub/local.txt"))
        self.assertIsNotNone(policy.exclusion_reason("sub/deep/local.txt"))
        self.assertIsNone(policy.exclusion_reason("local.txt"))

    def test_directory_rule_covers_everything_below_it(self):
        self.write(".gitignore", "build-out/\n")
        policy = IgnorePolicy(self.root)
        self.assertIsNotNone(policy.exclusion_reason("build-out/a.js"))
        self.assertIsNotNone(policy.exclusion_reason("build-out/nested/deep.js"))

    def test_extra_rules_from_settings_are_honoured(self):
        policy = IgnorePolicy(self.root, extra_rules=["*.generated.cs"])
        self.assertIsNotNone(policy.exclusion_reason("src/Model.generated.cs"))
        self.assertIsNotNone(policy.exclusion_reason("Model.generated.cs"))
        self.assertEqual(policy.summary()["bySource"]["<user>"], 1)

    def test_bare_pattern_matches_at_any_depth(self):
        self.write(".gitignore", "*.min.js\n")
        policy = IgnorePolicy(self.root)
        # A pattern without a slash is not anchored to the project root.
        self.assertIsNotNone(policy.exclusion_reason("assets/vendor/app.min.js"))
        self.assertIsNotNone(policy.exclusion_reason("app.min.js"))
        self.assertIsNone(policy.exclusion_reason("assets/app.js"))


class TestContainment(PolicyCase):

    def test_paths_outside_the_project_are_ineligible(self):
        policy = IgnorePolicy(self.root)
        self.assertEqual(policy.exclusion_reason("../secrets.txt"), "outside-project")
        self.assertEqual(policy.exclusion_reason("/etc/passwd"), "outside-project")

    def test_contained_file_is_accepted(self):
        path = self.write("src/A.java", "class A {}")
        policy = IgnorePolicy(self.root)
        self.assertTrue(policy.contained(path))

    def test_symlink_cannot_escape_the_project(self):
        outside = tempfile.mkdtemp(prefix="outside-")
        try:
            target = os.path.join(outside, "secret.txt")
            with open(target, "w", encoding="utf-8") as handle:
                handle.write("secret")
            link = os.path.join(self.root, "link.txt")
            try:
                os.symlink(target, link)
            except (OSError, NotImplementedError):
                self.skipTest("symlinks are unavailable in this environment")
            policy = IgnorePolicy(self.root)
            self.assertFalse(policy.contained(link))
        finally:
            shutil.rmtree(outside, ignore_errors=True)


class TestIterEligible(PolicyCase):

    def test_scan_reports_what_was_skipped_and_why(self):
        self.write("src/A.java", "class A {}")
        self.write(".env", "TOKEN=1")
        self.write("debug.log", "noise")
        self.write(".gitignore", "*.log\n")
        files, report = iter_eligible(self.root, lambda name: name.endswith((".java", ".log", ".env")))
        self.assertEqual(files, ["src/A.java"])
        self.assertEqual(report["skipped"], 2)
        self.assertIn("credential-or-database", report["reasons"])
        self.assertTrue(any(key.startswith(".gitignore:") and key.endswith("*.log")
                            for key in report["reasons"]), report["reasons"])
        self.assertFalse(report["truncated"])

    def test_file_ceiling_is_reported_as_partial_coverage(self):
        for index in range(5):
            self.write("src/F%d.java" % index, "class F%d {}" % index)
        files, report = iter_eligible(self.root, lambda name: name.endswith(".java"),
                                      max_files=2)
        self.assertEqual(len(files), 2)
        self.assertTrue(report["truncated"])

    def test_missing_root_yields_an_empty_report(self):
        files, report = iter_eligible(os.path.join(self.root, "nope"), lambda name: True)
        self.assertEqual(files, [])
        self.assertFalse(report["truncated"])


if __name__ == "__main__":
    unittest.main()
