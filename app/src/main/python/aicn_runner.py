"""Embedded Python command adapter for AI-CN's Chaquopy runtime."""
import importlib
import io
import json
import os
import runpy
import sys
import time
import traceback

def run_command(command, project, args_json, timeout_seconds=300):
    args = json.loads(args_json)
    output = io.StringIO()
    previous_cwd = os.getcwd()
    previous_argv = list(sys.argv)
    previous_path = list(sys.path)
    previous_stdout, previous_stderr = sys.stdout, sys.stderr
    previous_trace = sys.gettrace()
    exit_code = 0
    deadline = time.monotonic() + max(1, int(timeout_seconds))

    def time_limit(frame, event, arg):
        if time.monotonic() > deadline:
            raise TimeoutError("Python execution exceeded the configured time limit")
        return time_limit

    packages_dir = os.path.join(os.environ.get("HOME", project), "python-packages")
    os.makedirs(packages_dir, exist_ok=True)
    try:
        os.chdir(project)
        sys.path.insert(0, packages_dir)
        sys.path.insert(0, project)
        sys.stdout = output
        sys.stderr = output
        sys.settrace(time_limit)
        if command in ("pip", "pip3") or (len(args) >= 2 and args[0] == "-m" and args[1] == "pip"):
            from pip._internal.cli.main import main as pip_main
            pip_args = args[2:] if args[:2] == ["-m", "pip"] else args
            if pip_args and pip_args[0] == "install" and "--target" not in pip_args:
                pip_args = [pip_args[0], "--target", packages_dir] + pip_args[1:]
            exit_code = int(pip_main(pip_args) or 0)
            importlib.invalidate_caches()
        elif not args:
            output.write("Embedded Python 3.13 is ready. Run a script path, -c <code>, or -m <module>.\n")
        elif args[0] == "-c":
            if len(args) < 2:
                raise ValueError("python -c requires a code argument")
            sys.argv = ["-c"] + args[2:]
            exec(compile(args[1], "<string>", "exec"), {"__name__": "__main__", "__file__": "<string>"})
        elif args[0] == "-m":
            if len(args) < 2:
                raise ValueError("python -m requires a module name")
            sys.argv = args[1:]
            runpy.run_module(args[1], run_name="__main__", alter_sys=True)
        else:
            script = os.path.realpath(os.path.join(project, args[0]))
            root = os.path.realpath(project)
            if script != root and not script.startswith(root + os.sep):
                raise ValueError("Python script path must stay inside the selected project")
            if not os.path.isfile(script):
                raise FileNotFoundError("Python script not found: " + args[0])
            sys.argv = [script] + args[1:]
            runpy.run_path(script, run_name="__main__")
    except SystemExit as error:
        code = error.code
        exit_code = int(code) if isinstance(code, int) else (0 if code is None else 1)
        if code not in (None, 0):
            output.write(str(code) + "\n")
    except BaseException:
        exit_code = 124 if isinstance(sys.exc_info()[1], TimeoutError) else 1
        traceback.print_exc(file=output)
    finally:
        sys.settrace(previous_trace)
        sys.stdout, sys.stderr = previous_stdout, previous_stderr
        sys.argv = previous_argv
        sys.path[:] = previous_path
        os.chdir(previous_cwd)
    return json.dumps({"exit_code": exit_code, "output": output.getvalue()})
