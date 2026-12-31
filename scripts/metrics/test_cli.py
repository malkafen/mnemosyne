import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


MAIN = Path("src/main/java")
TEST = Path("src/test/java")
METRICS = Path(__file__).resolve().parent


def method(name, parameter_count, body=""):
    parameters = ", ".join(f"int p{index}" for index in range(parameter_count))
    return f"    void {name}({parameters}) {{\n{body}    }}\n"


class MetricsCliTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="metrics-cli-", dir="/tmp")
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name)
        self.summary = self.repo / "summary.md"
        self.env = {
            key: value
            for key, value in os.environ.items()
            if not key.startswith("GIT_") and key != "METRICS_BASE"
        }
        self.env.update(
            GIT_CONFIG_GLOBAL=os.devnull,
            GIT_CONFIG_NOSYSTEM="1",
            GITHUB_ACTIONS="true",
            GITHUB_STEP_SUMMARY=str(self.summary),
        )
        shutil.copytree(METRICS, self.repo / "scripts/metrics")
        self.git("init", "-q", "--template=")
        self.write_java(MAIN / "App.java")
        self.write_java(TEST / "ExampleIT.java")

    def git(self, *args):
        return self.run_command("git", *args, check=True).stdout.strip()

    def run_command(self, *args, check=False, **env):
        return subprocess.run(
            args,
            cwd=self.repo,
            env=self.env | env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            encoding="utf-8",
            check=check,
            timeout=60,
        )

    def write_java(self, path, members="", tail=""):
        destination = self.repo / path
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(f"class {path.stem} {{\n{members}}}\n{tail}", "utf-8")

    def save_base(self):
        self.git("add", "--", "src")
        tree = self.git("write-tree")
        commit = self.git(
            "-c", "user.name=Metrics Fixture", "-c", "user.email=fixture@example.com",
            "commit-tree", tree, "-m", "Baseline",
        )
        self.git("update-ref", "HEAD", commit)
        self.git("update-ref", "refs/remotes/origin/main", commit)

    def check_metrics(self, *, status, wrapper=False, **env):
        command = ("scripts/metrics/check",) if wrapper else (
            "java", "-cp", str(self.classes), "Main"
        )
        result = self.run_command(*command, **env)
        self.assertEqual(result.returncode, 0 if status == "PASSED" else 1, result.stdout)
        self.assertIn(status, result.stdout)
        return result.stdout

    def findings(self, status, path=None):
        report = json.loads((self.repo / "target/metrics.json").read_text("utf-8"))
        self.assertEqual(report["status"], status)
        return [
            row for row in report["findings"]
            if path is None or row["path"] == path.as_posix()
        ]

    def test_all_errors_in_untracked_file(self):
        self.save_base()
        path = MAIN / 'special%,:\r\n"dir' / "BrokenMetrics.java"
        body = "        if (true) { if (true) { if (true) { if (true) {} } } }\n"
        body += "        if (true) {}\n" * 6 + "\n" * 42
        members = method("large", 6, body)
        members += "".join(method(f"small{index}", 0) for index in range(20))
        self.write_java(path, members, "\n" * 501)

        log = self.check_metrics(status="FAILED", wrapper=True)
        self.assertIn("scripts/metrics/check", log)
        errors = [row for row in self.findings("FAILED") if row["severity"] == "ERROR"]
        self.assertCountEqual(
            [row["metric"] for row in errors],
            ["FILE_LINES", "METHODS", "METHOD_LINES", "PARAMETERS", "NESTING", "COMPLEXITY"],
        )
        escaped_path = 'src/main/java/special%25%2C%3A%0D%0A"dir/BrokenMetrics.java'
        annotations = [line for line in log.splitlines() if line.startswith("::error ")]
        self.assertEqual(len(annotations), len(errors), log)
        for row in errors:
            with self.subTest(metric=row["metric"]):
                self.assertEqual(row["path"], path.as_posix())
                self.assertGreater(row["value"], row["limit"])
                self.assertTrue(row["symbol"])
                self.assertTrue(row["advice"])
                prefix = f'::error file={escaped_path},line={row["line"]}'
                self.assertTrue(any(line.startswith(prefix) for line in annotations), log)
        summary = self.summary.read_text("utf-8")
        self.assertIn("FAILED", summary)
        for row in errors:
            self.assertIn(row["metric"], summary)

    def test_existing_main_error_blocks(self):
        path = MAIN / "App.java"
        self.write_java(path, method("existing", 6))
        self.save_base()
        self.assertEqual(self.git("status", "--short", "--", "src"), "")
        self.check_metrics(status="FAILED")
        [row] = self.findings("FAILED", path)
        self.assertEqual((row["metric"], row["severity"]), ("PARAMETERS", "ERROR"))

    def test_warnings_pass(self):
        self.save_base()
        path = MAIN / "App.java"
        self.write_java(path, method("warning", 4))
        log = self.check_metrics(status="PASSED")
        self.assertIn("::warning file=src/main/java/App.java,line=", log)
        self.assertNotIn("::error", log)
        [row] = self.findings("PASSED", path)
        self.assertEqual(
            (row["metric"], row["severity"], row["value"]),
            ("PARAMETERS", "WARNING", 4),
        )
        self.assertIn("PASSED", self.summary.read_text("utf-8"))

    def test_long_test_and_excluded_directories(self):
        self.save_base()
        path = TEST / "LongIT.java"
        self.write_java(path, method("longTest", 0, "\n" * 500))
        for directory in ("generated", "vendor", "third_party"):
            self.write_java(MAIN / directory / "Ignored.java", "invalid syntax")
        self.check_metrics(status="PASSED")
        rows = self.findings("PASSED", path)
        self.assertEqual([row["metric"] for row in rows], ["FILE_LINES", "METHOD_LINES"])
        self.assertTrue(all(row["severity"] == "WARNING" for row in rows))

    def test_integration_test_baseline(self):
        path = TEST / "ExampleIT.java"

        def branching(name, complexity):
            return method(name, 0, "        if (true) {}\n" * (complexity - 1))

        names = ("unchanged", "reduced", "grown", "resolved")
        self.write_java(path, "".join(branching(name, 13) for name in names))
        self.save_base()
        cases = (("newViolation", 11), ("grown", 14), ("reduced", 12),
                 ("unchanged", 13), ("resolved", 7))
        self.write_java(path, "\n" + "".join(branching(*case) for case in cases))

        log = self.check_metrics(status="FAILED")
        rows = self.findings("FAILED", path)
        expected = {
            "newViolation": ("ERROR", 11, None, True),
            "grown": ("ERROR", 14, 13, True),
            "reduced": ("WARNING", 12, 13, False),
            "unchanged": ("WARNING", 13, 13, False),
        }
        self.assertEqual(len(rows), len(expected), rows)
        for name, outcome in expected.items():
            with self.subTest(method=name):
                [row] = [row for row in rows if f"{name}(" in row["symbol"]]
                self.assertEqual(row["metric"], "COMPLEXITY")
                self.assertEqual(
                    (row["severity"], row["value"], row["previous"], row["new"]), outcome
                )
        self.assertNotIn(f"::warning file={path.as_posix()}", log)
        self.assertIn("14 exceeds limit 10 (was 13 on base)", log)

    def test_invalid_base(self):
        self.save_base()
        blob = self.git("rev-parse", "HEAD:src/test/java/ExampleIT.java")
        for base in ("refs/heads/missing", blob):
            with self.subTest(base=base):
                log = self.check_metrics(status="FAILED", METRICS_BASE=base)
                self.assertIn(base, log)

    def test_missing_sources(self):
        self.save_base()
        for path in (MAIN / "App.java", TEST / "ExampleIT.java"):
            with self.subTest(path=path):
                (self.repo / path).unlink()
                log = self.check_metrics(status="FAILED")
                self.assertIn(path.parent.as_posix(), log)
                self.write_java(path)

    def test_unreadable_source(self):
        self.save_base()
        path = TEST / "ExampleIT.java"
        (self.repo / path).write_bytes(b"// invalid UTF-8: \xff")
        log = self.check_metrics(status="FAILED")
        self.assertIn(path.as_posix(), log)
        self.assertIn("UTF-8", log)
        self.save_base()
        self.write_java(path)
        log = self.check_metrics(status="FAILED")
        self.assertIn(path.as_posix(), log)
        self.assertIn("base", log)

    def test_empty_base_and_explicit_override(self):
        path = TEST / "ExampleIT.java"
        self.save_base()
        valid = self.git("rev-parse", "HEAD")
        (self.repo / path).unlink()
        self.save_base()
        self.write_java(path)
        self.assertIn(TEST.as_posix(), self.check_metrics(status="FAILED"))
        self.check_metrics(status="PASSED", METRICS_BASE=valid)
        self.assertEqual(self.git("rev-parse", "HEAD"), self.git("rev-parse", "origin/main"))

    def test_parse_error(self):
        self.save_base()
        path = MAIN / "App.java"
        self.write_java(path, "  void broken( { }\n")
        log = self.check_metrics(status="FAILED")
        self.assertIn(path.as_posix(), log)


if __name__ == "__main__":
    MetricsCliTest.classes = Path(sys.argv.pop(1)).resolve(strict=True)
    unittest.main()
