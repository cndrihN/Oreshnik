import importlib.util
import json
import os
import pathlib
import sys
import tempfile
import threading
import time
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
RUNNER_PATH = ROOT / "main" / "python" / "oreshnik_python_runner.py"
SPEC = importlib.util.spec_from_file_location("oreshnik_python_runner_tested", RUNNER_PATH)
RUNNER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUNNER)


class _Flag:
    def __init__(self):
        self.value = False

    def get(self):
        return self.value


class PythonRunnerRegressionTest(unittest.TestCase):
    def run_command(self, project, args, timeout=5, cancel=None, stdin=None):
        payload = RUNNER.run_command(
            "python",
            str(project),
            json.dumps(args),
            timeout,
            cancel,
            "[]",
            stdin,
        )
        return json.loads(payload)

    def test_unbuffered_and_no_bytecode_switches_are_options(self):
        with tempfile.TemporaryDirectory() as directory:
            project = pathlib.Path(directory)
            (project / "hello.py").write_text("print('hello')\n", encoding="utf-8")
            old_flag = sys.dont_write_bytecode
            result = self.run_command(project, ["-u", "-B", "hello.py"])
            self.assertEqual(0, result["exit_code"], result["output"])
            self.assertIn("hello", result["output"])
            self.assertEqual(old_flag, sys.dont_write_bytecode)

    def test_dash_executes_supplied_stdin_and_accepts_eof_without_script_lookup(self):
        with tempfile.TemporaryDirectory() as directory:
            project = pathlib.Path(directory)
            result = self.run_command(project, ["-"], stdin="print('stdin-ready')\\n")
            self.assertEqual(0, result["exit_code"], result["output"])
            self.assertIn("stdin-ready", result["output"])
            empty = self.run_command(project, ["-"])
            self.assertEqual(0, empty["exit_code"], empty["output"])
            self.assertNotIn("Python script not found: -", empty["output"])

    def test_timeout_interrupts_time_sleep(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.run_command(
                pathlib.Path(directory),
                ["-c", "import time; time.sleep(5)"],
                timeout=1,
            )
            self.assertEqual(124, result["exit_code"])
            self.assertIn("during time.sleep", result["output"])

    def test_cancel_interrupts_time_sleep_and_returns_promptly(self):
        with tempfile.TemporaryDirectory() as directory:
            flag = _Flag()
            timer = threading.Timer(0.25, setattr, args=(flag, "value", True))
            timer.start()
            started = time.monotonic()
            try:
                result = self.run_command(
                    pathlib.Path(directory),
                    ["-c", "import time; time.sleep(10)"],
                    timeout=10,
                    cancel=flag,
                )
            finally:
                timer.cancel()
            self.assertEqual(130, result["exit_code"])
            self.assertIn("during time.sleep", result["output"])
            self.assertLess(time.monotonic() - started, 2.0)


if __name__ == "__main__":
    unittest.main()
