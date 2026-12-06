"""Embedded Python command adapter for Oreshnik's serialized Chaquopy runtime."""

import importlib
import io
import json
import os
import runpy
import sys
import time
import traceback


class _ExecutionTimeout(BaseException):
    """Not swallowed by ordinary application-level except Exception handlers."""


class _ExecutionCancelled(BaseException):
    """Cooperative stop signal raised at the next traced Python line."""


def _is_inside(path, root):
    if not path:
        return False
    try:
        resolved = os.path.realpath(path)
    except (OSError, TypeError, ValueError):
        return False
    return resolved == root or resolved.startswith(root + os.sep)


def _invalidate_project_modules(project_root):
    """Drop modules loaded from project files so edits are visible on the next run."""
    for name, module in list(sys.modules.items()):
        if name in (__name__, "__main__") or module is None:
            continue
        module_paths = [getattr(module, "__file__", None)]
        package_paths = getattr(module, "__path__", None)
        if package_paths:
            try:
                module_paths.extend(list(package_paths))
            except TypeError:
                pass
        if any(_is_inside(path, project_root) for path in module_paths):
            cached_bytecode = getattr(module, "__cached__", None)
            if cached_bytecode and _is_inside(cached_bytecode, project_root):
                try:
                    os.remove(cached_bytecode)
                except OSError:
                    pass
            sys.modules.pop(name, None)

    for cached_path in list(sys.path_importer_cache):
        if _is_inside(cached_path, project_root):
            sys.path_importer_cache.pop(cached_path, None)
    importlib.invalidate_caches()


def run_command(command, project, args_json, timeout_seconds=300, cancel_flag=None, extra_package_dirs_json=None, stdin_text=None):
    args = json.loads(args_json)
    output = io.StringIO()
    root = os.path.realpath(project)
    previous_cwd = os.getcwd()
    previous_argv = list(sys.argv)
    previous_path = list(sys.path)
    previous_stdout, previous_stderr, previous_stdin = sys.stdout, sys.stderr, sys.stdin
    previous_trace = sys.gettrace()
    previous_sleep = time.sleep
    previous_dont_write_bytecode = sys.dont_write_bytecode
    exit_code = 0
    deadline = time.monotonic() + max(1, int(timeout_seconds))
    sleep_active = False

    def time_limit(frame, event, arg):
        if cancel_flag is not None and cancel_flag.get():
            suffix = " during time.sleep" if sleep_active else ""
            raise _ExecutionCancelled("Python execution was cancelled" + suffix)
        if time.monotonic() > deadline:
            suffix = " during time.sleep" if sleep_active else ""
            raise _ExecutionTimeout("Python execution exceeded the configured time limit" + suffix)
        return time_limit

    def interruptible_sleep(seconds=0):
        nonlocal sleep_active
        duration = float(seconds)
        if duration < 0:
            raise ValueError("sleep length must be non-negative")
        sleep_deadline = time.monotonic() + duration
        sleep_active = True
        try:
            while True:
                if cancel_flag is not None and cancel_flag.get():
                    raise _ExecutionCancelled("Python execution was cancelled during time.sleep")
                if time.monotonic() > deadline:
                    raise _ExecutionTimeout("Python execution exceeded the configured time limit during time.sleep")
                remaining = sleep_deadline - time.monotonic()
                if remaining <= 0:
                    return
                # Poll cancellation and timeout while Python is inside this native blocking call.
                try:
                    previous_sleep(min(remaining, 0.1))
                except (InterruptedError, OSError):
                    if cancel_flag is not None and cancel_flag.get():
                        raise _ExecutionCancelled("Python execution was cancelled during time.sleep")
                    if time.monotonic() > deadline:
                        raise _ExecutionTimeout("Python execution exceeded the configured time limit during time.sleep")
                    raise
        finally:
            sleep_active = False

    packages_dir = os.path.join(os.environ.get("HOME", project), "python-packages")
    os.makedirs(packages_dir, exist_ok=True)
    try:
        _invalidate_project_modules(root)
        os.chdir(root)
        sys.path.insert(0, packages_dir)
        # Bundled app-owned packages (including pip and the vendored scanner dependencies)
        # are loaded from the extracted security-tools payload, not from the build host.
        for package_dir in reversed(json.loads(extra_package_dirs_json or "[]")):
            if os.path.isdir(package_dir) and package_dir not in sys.path:
                sys.path.insert(0, package_dir)
        sys.path.insert(0, root)
        sys.stdout = output
        sys.stderr = output
        sys.stdin = io.StringIO(stdin_text or "")
        sys.settrace(time_limit)
        time.sleep = interruptible_sleep

        # Accept standard CPython interpreter switches before the program selector.
        # -B is enforced; -u is naturally unbuffered into this in-memory capture stream.
        if command not in ("pip", "pip3"):
            while args and args[0] in ("-u", "-B"):
                option = args.pop(0)
                if option == "-B":
                    sys.dont_write_bytecode = True

        if command in ("pip", "pip3") or (len(args) >= 2 and args[0] == "-m" and args[1] == "pip"):
            from pip._internal.cli.main import main as pip_main
            pip_args = args[2:] if args[:2] == ["-m", "pip"] else args
            if pip_args and pip_args[0] == "install" and "--target" not in pip_args:
                pip_args = [pip_args[0], "--target", packages_dir] + pip_args[1:]
            exit_code = int(pip_main(pip_args) or 0)
            importlib.invalidate_caches()
        elif not args:
            output.write(
                "Embedded Python 3.13 is ready. Run a script path, -c <code>, or -m <module>.\n"
            )
        elif args[0] in ("-V", "--version", "-VV"):
            # These are interpreter options, not script paths. Return the actual
            # Chaquopy interpreter version without trying to resolve "-V" in the project.
            output.write("Python " + sys.version.splitlines()[0] + "\n")
        elif args[0] in ("-h", "--help"):
            output.write(
                "Embedded Python 3.13 command usage:\n"
                "  python [script.py] [args ...]\n"
                "  python -c <code> [args ...]\n"
                "  python -m module [args ...]\n"
                "  python -V | --version\n"
                "  python -h | --help\n"
                "Python runs inside Oreshnik through Chaquopy. Child-shell commands such as "
                "nohup python3 are not standalone executables; invoke the Python tool directly.\n"
            )
        elif args[0] == "-":
            # Standard Python CLI behavior: execute source supplied through the explicit
            # workspace_command_run stdin field; an absent value behaves like EOF.
            sys.argv = ["-"] + args[1:]
            source = sys.stdin.read()
            exec(
                compile(source, "<stdin>", "exec"),
                {"__name__": "__main__", "__file__": "<stdin>"},
            )
        elif args[0] == "-c":
            if len(args) < 2:
                raise ValueError("python -c requires a code argument")
            sys.argv = ["-c"] + args[2:]
            exec(
                compile(args[1], "<string>", "exec"),
                {"__name__": "__main__", "__file__": "<string>"},
            )
        elif args[0] == "-m":
            if len(args) < 2:
                raise ValueError("python -m requires a module name")
            sys.argv = args[1:]
            runpy.run_module(args[1], run_name="__main__", alter_sys=True)
        else:
            script = os.path.realpath(os.path.join(root, args[0]))
            if not _is_inside(script, root):
                raise ValueError("Python script path must stay inside the selected project")
            if not os.path.isfile(script):
                raise FileNotFoundError("Python script not found: " + args[0])
            sys.argv = [script] + args[1:]
            runpy.run_path(script, run_name="__main__")
    except _ExecutionTimeout as error:
        exit_code = 124
        output.write(str(error) + "\n")
    except _ExecutionCancelled as error:
        exit_code = 130
        output.write(str(error) + "\n")
    except SystemExit as error:
        code = error.code
        exit_code = int(code) if isinstance(code, int) else (0 if code is None else 1)
        if code not in (None, 0):
            output.write(str(code) + "\n")
    except BaseException:
        exit_code = 1
        traceback.print_exc(file=output)
    finally:
        sys.settrace(previous_trace)
        time.sleep = previous_sleep
        sys.dont_write_bytecode = previous_dont_write_bytecode
        sys.stdout, sys.stderr, sys.stdin = previous_stdout, previous_stderr, previous_stdin
        sys.argv = previous_argv
        sys.path[:] = previous_path
        os.chdir(previous_cwd)
    return json.dumps({"exit_code": exit_code, "output": output.getvalue()})
