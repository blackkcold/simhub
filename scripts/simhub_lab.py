#!/usr/bin/env python3
"""SIM Hub local lab CLI: isolated Relay, regressions, emulator and acceptance orchestration.

This tool is intentionally local-only: it never deploys services, pushes branches,
or talks to production. All state, logs, credentials and generated fixtures live
under an isolated lab directory (default: ~/.cache/simhub-lab/<repo-name>).
"""
from __future__ import annotations

import argparse
import contextlib
import fcntl
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ("python3", "node", "npm", "java", "javac", "gradle", "adb", "emulator", "sdkmanager", "uv", "brew", "flock")
DEFAULT_GRADLE_VERSION = "9.6.0"
SYNTHETIC_ADMIN_TOKEN = "simhub-lab-synthetic-administrator-token-not-for-production"
SYNTHETIC_DEVICE_TOKEN = "simhub-lab-synthetic-device-token-not-for-production"


def lab_dir() -> Path:
    raw = os.environ.get("SIMHUB_LAB_DIR", "").strip()
    path = Path(raw).expanduser() if raw else Path.home() / ".cache" / "simhub-lab" / ROOT.name
    path.mkdir(parents=True, exist_ok=True)
    try:
        path.chmod(0o700)
    except OSError:
        pass
    return path


def venv_python() -> Path:
    override = os.environ.get("SIMHUB_LAB_VENV", "").strip()
    if override:
        return Path(override).expanduser() / "bin" / "python"
    return lab_dir() / "venv" / "bin" / "python"


def tool_env(extra: dict[str, str] | None = None) -> dict[str, str]:
    env = os.environ.copy()
    paths = [env.get("PATH", "")]
    for candidate in (
        str(lab_dir() / "tools" / "gradle" / f"gradle-{DEFAULT_GRADLE_VERSION}" / "bin"),
        str(lab_dir() / "tools" / "bin"),
        "/opt/homebrew/bin",
        "/usr/local/bin",
    ):
        if Path(candidate).is_dir() and candidate not in paths[0].split(os.pathsep):
            paths.insert(0, candidate)
    env["PATH"] = os.pathsep.join(p for p in paths if p)
    sdk = None if os.environ.get("SIMHUB_LAB_ISOLATE") == "1" else find_android_sdk()
    if sdk:
        env["ANDROID_HOME"] = str(sdk)
        env["ANDROID_SDK_ROOT"] = str(sdk)
        env["PATH"] = str(sdk / "platform-tools") + os.pathsep + str(sdk / "emulator") + os.pathsep + env["PATH"]
    if extra:
        env.update(extra)
    return env


def find_android_sdk() -> Path | None:
    candidates = [os.environ.get("ANDROID_HOME", ""), os.environ.get("ANDROID_SDK_ROOT", ""),
                  str(Path.home() / "Library/Android/sdk"),
                  "/opt/homebrew/share/android-commandlinetools",
                  "/usr/local/share/android-commandlinetools"]
    for raw in candidates:
        if raw:
            path = Path(raw).expanduser()
            if path.is_dir():
                return path
    return None


def find_tool(name: str) -> str | None:
    if os.environ.get("SIMHUB_LAB_ISOLATE") == "1":
        candidate = lab_dir() / "tools" / "gradle" / f"gradle-{DEFAULT_GRADLE_VERSION}" / "bin" / "gradle"
        return str(candidate) if name == "gradle" and candidate.is_file() else None
    if name == "gradle":
        candidate = lab_dir() / "tools" / "gradle" / f"gradle-{DEFAULT_GRADLE_VERSION}" / "bin" / "gradle"
        if candidate.is_file():
            return str(candidate)
    if name in {"adb", "emulator", "sdkmanager", "avdmanager"}:
        sdk = find_android_sdk()
        if sdk:
            for sub in ("platform-tools", "emulator", "cmdline-tools/latest/bin", "cmdline-tools/bin", "tools/bin"):
                candidate = sdk / sub / name
                if candidate.is_file():
                    return str(candidate)
    return shutil.which(name, path=tool_env().get("PATH"))


def command_version(path: str) -> str:
    try:
        out = subprocess.run([path, "--version"], capture_output=True, text=True, timeout=15, env=tool_env())
        lines = (out.stdout or out.stderr).strip().splitlines()
        return lines[0][:160] if lines else "present"
    except Exception as error:
        return f"unavailable: {type(error).__name__}"


def doctor_report() -> dict[str, Any]:
    tools = {}
    for name in TOOLS:
        path = find_tool(name)
        tools[name] = {"found": bool(path), "path": path or "", "version": command_version(path) if path and name in {"java", "javac", "node", "npm", "gradle", "python3", "uv", "brew"} else ""}
    sdk = find_android_sdk()
    return {
        "ok": bool(tools["python3"]["found"] and tools["node"]["found"]),
        "repository": str(ROOT),
        "labDir": str(lab_dir()),
        "venvPython": str(venv_python()),
        "venvReady": venv_python().is_file(),
        "androidSdk": str(sdk) if sdk else "",
        "tools": tools,
        "blockers": [name for name, state in tools.items() if not state["found"] and name in {"python3", "node", "npm", "gradle", "adb", "emulator", "sdkmanager", "flock"}],
    }


def emit(payload: Any, as_json: bool = False) -> None:
    if as_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    else:
        print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))


def allocate_port() -> int:
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def relay_paths() -> dict[str, Path]:
    base = lab_dir() / "relay"
    return {"base": base, "db": base / "simhub.db", "log": base / "relay.log", "state": base / "state.json",
            "enrollment": base / "enrollment.json", "web": ROOT / "web"}


@contextlib.contextmanager
def lab_lock(name: str = "relay"):
    """Serialize lifecycle operations against concurrent CLI/agent calls."""
    base = lab_dir() / "locks"
    base.mkdir(parents=True, exist_ok=True)
    path = base / f"{name}.lock"
    handle = open(path, "a+")
    try:
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
        yield
    finally:
        try:
            fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        finally:
            handle.close()


def relay_state() -> dict[str, Any] | None:
    path = relay_paths()["state"]
    if not path.is_file():
        return None
    try:
        return json.loads(path.read_text("utf-8"))
    except (OSError, ValueError):
        return None


def process_alive(pid: int) -> bool:
    try:
        os.kill(pid, 0)
        return True
    except (OSError, ValueError):
        return False


def process_command(pid: int) -> str:
    try:
        return subprocess.run(["ps", "-p", str(pid), "-o", "command="],
                              capture_output=True, text=True, timeout=5).stdout.strip()
    except Exception:
        return ""


def owned_relay_state(state: dict[str, Any] | None) -> bool:
    if not state or not isinstance(state.get("pid"), int) or not process_alive(state["pid"]):
        return False
    pid = state["pid"]
    command = process_command(pid)
    if "simhub_server.py" not in command:
        return False
    try:
        return os.getpgid(pid) == pid
    except OSError:
        return False


def owned_emulator_state(state: dict[str, Any] | None,
                         requested_avd: str | None = None) -> bool:
    if not state or not isinstance(state.get("pid"), int) or not process_alive(state["pid"]):
        return False
    avd = str(state.get("avd", ""))
    if requested_avd is not None and avd != requested_avd:
        return False
    command = process_command(int(state["pid"]))
    if "qemu-system" not in command and "emulator" not in command:
        return False
    if avd and f"-avd {avd}" not in command and f"--avd {avd}" not in command:
        return False
    return True


def relay_status() -> dict[str, Any]:
    state = relay_state()
    paths = relay_paths()
    running = owned_relay_state(state)
    result = {"running": running, "db": str(paths["db"]), "log": str(paths["log"]),
              "state": state if running else None}
    if running:
        result["url"] = f"http://127.0.0.1:{state['port']}"
        result["readyz"] = state.get("readyz", False)
    return result


def http_json(url: str, method: str = "GET", body: dict[str, Any] | None = None,
               headers: dict[str, str] | None = None, timeout: float = 5.0) -> tuple[int, Any]:
    data = None if body is None else json.dumps(body).encode("utf-8")
    candidates = [url]
    host = os.environ.get("SIMHUB_LAB_PROXY_HOST", "")
    if host:
        candidates = [host + (url.split("//", 1)[-1].split("/", 1)[-1].join(["/", ""]) if False else ""), url]
    request_headers = {"Content-Type": "application/json"}
    if headers:
        request_headers.update(headers)
    last_error: Exception | None = None
    for candidate in (candidates[-1],):
        req = urllib.request.Request(candidate, data=data, headers=request_headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as response:
                raw = response.read()
                return response.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as error:
            raw = error.read()
            try:
                parsed = json.loads(raw) if raw else {}
            except ValueError:
                parsed = {"raw": raw.decode("utf-8", "replace")}
            return error.code, parsed
        except Exception as error:
            last_error = error
    raise RuntimeError(f"HTTP request failed: {url}: {last_error}")


def relay_start(port: int = 0, json_output: bool = False, locked: bool = False,
                silent: bool = False) -> dict[str, Any]:
    if not locked:
        with lab_lock("relay"):
            return relay_start(port, json_output, locked=True, silent=silent)
    current = relay_status()
    if current["running"]:
        if not silent:
            emit(current, json_output)
        return current
    python = venv_python()
    if not python.is_file():
        raise SystemExit("Python lab venv is missing. Run: python3 scripts/simhub_lab.py bootstrap")
    paths = relay_paths()
    paths["base"].mkdir(parents=True, exist_ok=True)
    try:
        paths["base"].chmod(0o700)
    except OSError:
        pass
    port = int(port or allocate_port())
    env = tool_env({"SIMHUB_ADMIN_TOKEN": SYNTHETIC_ADMIN_TOKEN, "SIMHUB_BIND": "127.0.0.1",
                    "SIMHUB_PORT": str(port), "SIMHUB_DB": str(paths["db"]), "SIMHUB_WEB_ROOT": str(paths["web"]),
                    "SIMHUB_SESSION_TTL": "3600", "SIMHUB_REQUIRE_TOTP": "false",
                    "PYTHONUNBUFFERED": "1"})
    log = open(paths["log"], "ab")
    proc = subprocess.Popen([str(python), str(ROOT / "server/simhub_server.py")], cwd=str(ROOT),
                            env=env, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    log.close()
    url = f"http://127.0.0.1:{port}"
    ready = False
    for _ in range(120):
        if proc.poll() is not None:
            break
        try:
            status, _body = http_json(url + "/readyz", timeout=0.5)
            if status == 200:
                ready = True
                break
        except Exception:
            pass
        time.sleep(0.1)
    if not ready:
        try:
            os.killpg(proc.pid, signal.SIGTERM)
        except OSError:
            pass
        tail = ""
        try:
            tail = "\n".join(paths["log"].read_text("utf-8", "replace").splitlines()[-20:])
        except OSError:
            pass
        raise SystemExit(f"lab Relay failed to become ready on {url}\n{tail}")
    state = {"pid": proc.pid, "port": port, "url": url, "adminToken": SYNTHETIC_ADMIN_TOKEN,
             "startedAt": int(time.time()), "readyz": True, "db": str(paths["db"])}
    paths["state"].write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    try:
        paths["state"].chmod(0o600)
    except OSError:
        pass
    pub_state = {**relay_status(), "url": url}
    if not silent:
        emit(pub_state, json_output)
    return pub_state


def relay_stop(json_output: bool = False, locked: bool = False,
               silent: bool = False) -> dict[str, Any]:
    if not locked:
        with lab_lock("relay"):
            return relay_stop(json_output, locked=True, silent=silent)
    state = relay_state()
    if not owned_relay_state(state):
        try:
            relay_paths()["state"].unlink()
        except OSError:
            pass
        result = {"running": False, "stopped": False}
        if not silent:
            emit(result, json_output)
        return result
    pid = state["pid"]
    try:
        os.killpg(pid, signal.SIGTERM)
    except OSError:
        try:
            os.kill(pid, signal.SIGTERM)
        except OSError:
            pass
    deadline = time.time() + 5
    while time.time() < deadline and process_alive(pid):
        time.sleep(0.1)
    if process_alive(pid):
        try:
            os.killpg(pid, signal.SIGKILL)
        except OSError:
            pass
    try:
        relay_paths()["state"].unlink()
    except OSError:
        pass
    result = {"running": False, "stopped": True, "pid": pid}
    if not silent:
        emit(result, json_output)
    return result


def relay_enroll(json_output: bool = False) -> dict[str, Any]:
    with lab_lock("relay"):
        return _relay_enroll_locked(json_output)


def _relay_enroll_locked(json_output: bool = False) -> dict[str, Any]:
    current = relay_status()
    if not current["running"] or not current.get("state"):
        current = relay_start(0, False, locked=True, silent=True)
    state = current["state"]
    url = f"http://127.0.0.1:{state['port']}"
    auth = {"Authorization": "Bearer " + state["adminToken"]}
    status, created = http_json(url + "/api/v1/enrollments", "POST", {}, auth)
    if status != 201 or "token" not in created:
        raise SystemExit(f"Enrollment token creation failed: {status} {created}")
    status, enrolled = http_json(url + "/api/v1/enroll", "POST",
                                 {"token": created["token"], "name": "SIM Hub Lab Emulator", "model": "Lab"},
                                 {"Content-Type": "application/json"})
    if status != 201 or "deviceId" not in enrolled:
        raise SystemExit(f"Synthetic enrollment failed: {status} {enrolled}")
    result = {"deviceId": enrolled["deviceId"], "deviceToken": enrolled["deviceToken"],
              "adminToken": state["adminToken"], "origin": f"http://127.0.0.1:{state['port']}", "createdAt": int(time.time())}
    path = relay_paths()["enrollment"]
    path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    try:
        path.chmod(0o600)
    except OSError:
        pass
    emit(result, json_output)
    return result


def run_stage(name: str, command: list[str], *, cwd: Path | None = None, env: dict[str, str] | None = None,
              timeout: int | None = None) -> dict[str, Any]:
    started = time.time()
    try:
        proc = subprocess.run(command, cwd=str(cwd or ROOT), env=env or tool_env(), text=True,
                              capture_output=True, timeout=timeout)
        return {"name": name, "command": command, "exitCode": proc.returncode, "ok": proc.returncode == 0,
                "durationSeconds": round(time.time() - started, 2), "stdout": proc.stdout[-12000:], "stderr": proc.stderr[-8000:]}
    except subprocess.TimeoutExpired as error:
        return {"name": name, "command": command, "exitCode": 124, "ok": False,
                "durationSeconds": round(time.time() - started, 2), "stdout": (error.stdout or "")[-8000:],
                "stderr": (error.stderr or "")[-8000:] if isinstance(error.stderr, str) else ""}
    except FileNotFoundError as error:
        return {"name": name, "command": command, "exitCode": 127, "ok": False,
                "durationSeconds": round(time.time() - started, 2), "stdout": "", "stderr": str(error)}


def ensure_venv(install: bool = True) -> Path:
    python = venv_python()
    if python.is_file() or not install:
        return python
    uv = find_tool("uv")
    base = python.parent.parent
    if uv:
        result = subprocess.run([uv, "venv", "--python", "3.13", "--seed", str(base)], capture_output=True, text=True)
        if result.returncode != 0:
            raise SystemExit(f"uv venv failed: {result.stderr[-1000:]}")
        install_result = subprocess.run([uv, "pip", "install", "--python", str(python),
                                         "-r", str(ROOT / "modem_agent/requirements.txt"),
                                         "-r", str(ROOT / "server/requirements.txt")], capture_output=True, text=True)
        if install_result.returncode != 0:
            raise SystemExit(f"Lab Python requirements install failed: {install_result.stderr[-1000:]}")
    else:
        result = subprocess.run([sys.executable, "-m", "venv", str(base)], capture_output=True, text=True)
        if result.returncode != 0:
            raise SystemExit(f"python -m venv failed: {result.stderr[-1000:]}")
        pip = python.parent / "pip"
        result = subprocess.run([str(pip), "install", "-r", str(ROOT / "server/requirements.txt")], capture_output=True, text=True)
        if result.returncode != 0:
            raise SystemExit(f"Lab Python requirements install failed: {result.stderr[-1000:]}")
    return python


def bootstrap(args: argparse.Namespace) -> None:
    actions: dict[str, Any] = {}
    if not args.dry_run:
        actions["venv"] = str(ensure_venv(True))
    else:
        actions["venv"] = f"would ensure {venv_python()}"
    if args.install_flock and not find_tool("flock"):
        if args.dry_run:
            actions["flock"] = "would run brew install flock"
        else:
            brew = find_tool("brew")
            if not brew:
                actions["flock"] = "skipped: brew unavailable"
            else:
                result = subprocess.run([brew, "install", "flock"], capture_output=True, text=True)
                actions["flock"] = {"exitCode": result.returncode, "tail": (result.stdout + result.stderr)[-800:]}
    if args.with_gradle and not find_tool("gradle"):
        target_dir = lab_dir() / "tools" / "gradle" / f"gradle-{DEFAULT_GRADLE_VERSION}"
        if args.dry_run:
            actions["gradle"] = f"would download Gradle {DEFAULT_GRADLE_VERSION} to {target_dir}"
        else:
            try:
                import urllib.request
                target_dir.parent.mkdir(parents=True, exist_ok=True)
                archive = target_dir.parent / f"gradle-{DEFAULT_GRADLE_VERSION}-bin.zip"
                urllib.request.urlretrieve(f"https://services.gradle.org/distributions/gradle-{DEFAULT_GRADLE_VERSION}-bin.zip", archive)
                subprocess.run(["unzip", "-q", str(archive), "-d", str(target_dir.parent)], check=True)
                actions["gradle"] = str(target_dir / "bin" / "gradle")
            except Exception as error:
                actions["gradle"] = f"failed: {type(error).__name__}: {error}"
    if args.with_playwright:
        if args.dry_run:
            actions["playwright"] = "would npm install playwright@1.56.1 and chromium"
        else:
            result = subprocess.run(["npm", "install", "--no-save", "playwright@1.56.1"], cwd=str(ROOT), capture_output=True, text=True, timeout=300)
            actions["playwrightInstall"] = {"exitCode": result.returncode, "tail": (result.stdout + result.stderr)[-800:]}
            if result.returncode == 0:
                result2 = subprocess.run(["npx", "playwright", "install", "chromium"], cwd=str(ROOT), capture_output=True, text=True, timeout=600)
                actions["playwrightBrowser"] = {"exitCode": result2.returncode, "tail": (result2.stdout + result2.stderr)[-800:]}
    if args.with_emulator:
        if args.dry_run:
            actions["emulator"] = "would install Android cmdline-tools/emulator/system image and create simhub-api35 AVD"
        else:
            actions["emulator"] = bootstrap_android(args)
    emit({"actions": actions, "doctor": doctor_report()}, args.json)


def bootstrap_android(args: argparse.Namespace) -> dict[str, Any]:
    sdk = find_android_sdk()
    sdkmanager = find_tool("sdkmanager")
    if not sdkmanager:
        brew = find_tool("brew")
        if brew:
            result = subprocess.run([brew, "install", "--cask", "android-commandlinetools"], capture_output=True, text=True)
            sdk = find_android_sdk()
            sdkmanager = find_tool("sdkmanager")
            if result.returncode != 0 or not sdkmanager:
                return {"ok": False, "error": "sdkmanager missing", "detail": (result.stdout + result.stderr)[-1200:]}
        else:
            return {"ok": False, "error": "sdkmanager missing and Homebrew unavailable"}
    assert sdkmanager is not None
    if not sdk:
        sdk = Path.home() / "Library/Android/sdk"
        sdk.mkdir(parents=True, exist_ok=True)
    packages = ["platform-tools", "emulator", "platforms;android-37.0", "build-tools;37.0.0"]
    api = str(args.api or "35").split(",")
    image_results = {}
    env = tool_env({"ANDROID_HOME": str(sdk), "ANDROID_SDK_ROOT": str(sdk)})
    sdk_root = f"--sdk_root={sdk}"
    subprocess.run([sdkmanager, sdk_root, "--licenses"], input="y\n" * 20, text=True, env=env, capture_output=True, timeout=180)
    for image_api in api:
        candidates = [f"system-images;android-{image_api};google_apis;arm64-v8a",
                      f"system-images;android-{image_api};google_apis_playstore;arm64-v8a"]
        chosen = None
        listing = subprocess.run([sdkmanager, sdk_root, "--list"], capture_output=True, text=True, env=env, timeout=120)
        for candidate in candidates:
            if candidate in listing.stdout:
                chosen = candidate
                break
        if not chosen:
            image_results[image_api] = "image unavailable for arm64-v8a; leave for CI"
            continue
        packages.append(chosen)
        image_results[image_api] = chosen
    install = subprocess.run([sdkmanager, sdk_root, *packages], input="y\n" * 40, text=True, env=env, capture_output=True, timeout=1800)
    avd = find_tool("avdmanager")
    created = {}
    if avd:
        for image_api in api:
            image = image_results.get(image_api, "")
            if not isinstance(image, str) or not image.startswith("system-images;"):
                continue
            avd_name = f"simhub-api{image_api}"
            existing = subprocess.run([avd, "list", "avd"], capture_output=True, text=True, env=env)
            if avd_name not in existing.stdout:
                subprocess.run([avd, "create", "avd", "-n", avd_name, "-k", image, "-d", "pixel_6", "--force"],
                               input="no\n", text=True, capture_output=True, env=env, timeout=120)
            created[image_api] = avd_name
    return {"ok": install.returncode == 0, "sdk": str(sdk), "installExit": install.returncode,
            "tail": (install.stdout + install.stderr)[-1200:], "images": image_results, "avds": created}


def android_environment_ok(args: argparse.Namespace) -> tuple[bool, str]:
    gradle = find_tool("gradle")
    sdk = find_android_sdk()
    missing = []
    if not gradle:
        missing.append("gradle")
    if not sdk:
        missing.append("androidSdk")
    if not find_tool("java"):
        missing.append("java")
    if missing:
        return False, "missing " + ",".join(missing) + "; run scripts/simhub_lab.py bootstrap --with-gradle --with-emulator"
    return True, ""


def run_emulator(api: str = "35", keep: bool = False) -> tuple[bool, str]:
    sdk = find_android_sdk()
    adb = find_tool("adb")
    emulator = find_tool("emulator")
    android_env_ok, reason = android_environment_ok(argparse.Namespace(json=False))
    if not adb or not emulator:
        return False, "adb/emulator unavailable; run bootstrap --with-emulator or use CI"
    avd_name = f"simhub-api{api}"
    serials = [line.split()[0] for line in subprocess.run([adb, "devices"], capture_output=True, text=True, env=tool_env()).stdout.splitlines() if "\tdevice" in line]
    if serials:
        state_path = lab_dir() / "emulator" / "emulator.json"
        try:
            state = json.loads(state_path.read_text("utf-8"))
        except Exception:
            state = {}
        if (state.get("serial") in serials and owned_emulator_state(state, avd_name)):
            return True, str(state["serial"])
        return False, ("unmanaged adb device is connected (" + ",".join(serials)
                       + "); stop it before running isolated lab acceptance")
    base = lab_dir() / "emulator"
    base.mkdir(parents=True, exist_ok=True)
    log_path = base / f"{avd_name}.log"
    log_handle = open(log_path, "wb")
    process = subprocess.Popen([emulator, "-avd", avd_name, "-no-window", "-no-audio", "-no-boot-anim",
                                "-gpu", "swiftshader_indirect", "-no-snapshot", "-memory", "3072",
                                "-no-metrics"], env=tool_env(), stdout=log_handle, stderr=subprocess.STDOUT,
                               start_new_session=True)
    log_handle.close()
    deadline = time.time() + 240
    serial = ""
    while time.time() < deadline:
        if process.poll() is not None:
            return False, f"emulator exited early; see {log_path}"
        devices = subprocess.run([adb, "devices"], capture_output=True, text=True, env=tool_env()).stdout
        serials = [line.split()[0] for line in devices.splitlines() if "\tdevice" in line and line.startswith("emulator-")]
        if serials:
            serial = serials[0]
            try:
                boot = subprocess.run([adb, "-s", serial, "shell", "getprop", "sys.boot_completed"], capture_output=True, text=True, timeout=10, env=tool_env()).stdout.strip()
            except Exception:
                boot = ""
            if boot == "1":
                state_path = base / "emulator.json"
                state_path.write_text(json.dumps({"pid": process.pid, "serial": serial, "avd": avd_name, "log": str(log_path)}), encoding="utf-8")
                return True, serial
        time.sleep(2)
    # A boot timeout must not leave an owned emulator process running.
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except OSError:
        try:
            process.terminate()
        except OSError:
            pass
    try:
        process.wait(timeout=5)
    except Exception:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except OSError:
            pass
    return False, f"emulator boot timeout; see {log_path}"


def _adb_serial_present(adb: str | None, serial: str) -> bool:
    if not adb or not serial:
        return False
    try:
        devices = subprocess.run([adb, "devices"], capture_output=True, text=True, timeout=10, env=tool_env()).stdout
    except Exception:
        return False
    return any((line.split() or [""])[0] == serial and "\tdevice" in line
               for line in devices.splitlines() if line.strip())


def stop_emulator() -> None:
    path = lab_dir() / "emulator" / "emulator.json"
    if not path.is_file():
        return
    state: dict[str, Any] = {}
    try:
        state = json.loads(path.read_text("utf-8"))
    except Exception:
        pass
    adb = find_tool("adb")
    serial = str(state.get("serial", ""))
    pid = state.get("pid")
    if not owned_emulator_state(state):
        # A stale state file must never kill an unowned emulator serial/PID
        # after a crash or PID reuse.
        try:
            path.unlink()
        except OSError:
            pass
        return
    if adb and serial:
        try:
            subprocess.run([adb, "-s", serial, "emu", "kill"], capture_output=True, text=True, timeout=10, env=tool_env())
        except Exception:
            pass
    if isinstance(pid, int) and process_alive(pid):
        try:
            os.killpg(pid, signal.SIGTERM)
        except OSError:
            try:
                os.kill(pid, signal.SIGTERM)
            except OSError:
                pass
    # Wait until both the process and its adb transport are gone. A following
    # lab run must not mistake a still-shutting-down owned emulator for an
    # unmanaged device or boot while the previous AVD holds resources.
    deadline = time.time() + 20
    while time.time() < deadline:
        alive = isinstance(pid, int) and process_alive(pid)
        if not alive and not _adb_serial_present(adb, serial):
            break
        time.sleep(0.25)
    if isinstance(pid, int) and process_alive(pid):
        try:
            os.killpg(pid, signal.SIGKILL)
        except OSError:
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass
    deadline = time.time() + 10
    while time.time() < deadline and _adb_serial_present(adb, serial):
        time.sleep(0.25)
    try:
        path.unlink()
    except OSError:
        pass


def stage_python(args: argparse.Namespace) -> list[dict[str, Any]]:
    python = venv_python()
    if not python.is_file():
        return [{"name": "python", "ok": False, "exitCode": 10, "stderr": "venv missing; run bootstrap", "stdout": ""}]
    return [run_stage("python-regressions", [str(python), "scripts/run_regressions.py", "--python-only"], env=tool_env({"PYTHONPATH": ":".join([str(ROOT), str(ROOT/"server"), str(ROOT/"modem_agent"), str(ROOT/"scripts")])}), timeout=args.timeout)]


def stage_web(args: argparse.Namespace) -> list[dict[str, Any]]:
    python = venv_python()
    stages: list[dict[str, Any]] = []
    if python.is_file():
        stages.append(run_stage("web-regressions", [str(python), "scripts/run_regressions.py", "--web-only"], env=tool_env({"PYTHONPATH": ":".join([str(ROOT), str(ROOT/"scripts")])}), timeout=args.timeout))
    else:
        stages.append({"name": "web-regressions", "ok": False, "exitCode": 10, "stderr": "venv missing; run bootstrap", "stdout": "", "command": []})
    if getattr(args, "ui", False) or getattr(args, "with_ui", False):
        install = run_stage("playwright-install", ["npm", "install", "--no-save", "playwright@1.56.1"], timeout=300)
        stages.append(install)
        if install["ok"]:
            stages.append(run_stage("playwright-browser", ["npx", "playwright", "install", "chromium"], timeout=600))
            stages.append(run_stage("web-ui", ["node", "web/test_ui.mjs"], timeout=args.timeout or 300,
                                    env=tool_env({"SIMHUB_PYTHON": str(venv_python())})))
    return stages


def stage_ops(args: argparse.Namespace) -> list[dict[str, Any]]:
    python = venv_python()
    if not python.is_file():
        return [{"name": "ops-smoke", "ok": False, "exitCode": 10, "stderr": "venv missing; run bootstrap", "stdout": "", "command": []}]
    env = tool_env({"PYTHONPATH": ":".join([str(ROOT), str(ROOT/"server"), str(ROOT/"modem_agent"), str(ROOT/"scripts")])})
    stages = []
    for name, script in (("ops-contract", "server/test_operations_contract.py"), ("ops-server", "server/test_operations_api.py")):
        stages.append(run_stage(name, [str(python), script], env=env, timeout=120))
    stages.append(run_stage("ops-web", ["node", "web/test_operations.mjs"], timeout=60))
    stages.append(run_stage("ops-web-center", ["node", "web/test_operations_center.mjs"], timeout=60))
    if getattr(args, "recover", False):
        stages.append(run_stage("ops-replay-stress", [str(python), "server/test_operations_api.py"], env=env, timeout=120))
    return stages


def resolve_min_api_apis(args: argparse.Namespace) -> list[str]:
    return [a.strip() for a in str(getattr(args, "api", "") or "29,30").split(",") if a.strip()]


def android_stage(args: argparse.Namespace, action: str) -> list[dict[str, Any]]:
    ok, reason = android_environment_ok(args)
    if not ok:
        return [{"name": f"android-{action}", "ok": False, "exitCode": 10, "stderr": reason, "stdout": "", "command": []}]
    gradle = find_tool("gradle")
    base = [gradle, "-p", "android", "-PcenterConfigFake=true"]
    timeout = getattr(args, "timeout", None) or 1200
    if action == "jvm":
        return [run_stage("android-jvm", [*base, ":peer-core:test", ":app:testDebugUnitTest", "--stacktrace"], timeout=timeout)]
    if action == "lint":
        return [run_stage("android-lint", [*base, ":app:lintDebug", "--stacktrace"], timeout=timeout)]
    if action == "build":
        variant = getattr(args, "variant", "debug")
        task = {"debug": ":app:assembleDebug", "devRelease": ":app:assembleDevRelease",
                "cloudAcceptance": ":app:assembleCloudAcceptance :app:assembleCloudAcceptanceAndroidTest",
                "p2pPreview": ":app:assembleP2pPreview :app:assembleStorePreview"}.get(variant, ":app:assembleDebug")
        return [run_stage("android-build-" + variant, [*base, *task.split(), f"-PsimhubDevSequence=1", "--stacktrace"], timeout=timeout)]
    if action == "min-api":
        apis = resolve_min_api_apis(args)
        avdmanager = find_tool("avdmanager")
        listing = ""
        if avdmanager:
            listing = subprocess.run([avdmanager, "list", "avd"], capture_output=True, text=True, env=tool_env()).stdout
        stage_list: list[dict[str, Any]] = []
        for api in apis:
            if f"simhub-api{api}" not in listing:
                stage_list.append({"name": f"android-min-api-{api}", "ok": None, "skipped": True,
                                   "exitCode": 0, "stderr": f"AVD simhub-api{api} unavailable locally; defer to CI",
                                   "stdout": "", "command": []})
                continue
            ok_emu, serial = run_emulator(api, bool(getattr(args, "keep", False)))
            if not ok_emu:
                stage_list.append({"name": f"android-min-api-{api}", "ok": False, "exitCode": 11,
                                   "stderr": serial, "stdout": "", "command": []})
                continue
            os.environ["ANDROID_SERIAL"] = serial
            env = tool_env({"ANDROID_SERIAL": serial})
            try:
                stage_list.append(run_stage(f"android-min-api-{api}", [*base, ":app:connectedDebugAndroidTest",
                    "-Pandroid.testInstrumentationRunnerArguments.class=com.blackkcold.simhub.NodeRecoveryInstrumentedTest",
                    "--stacktrace"], env=env, timeout=timeout))
            finally:
                if not getattr(args, "keep", False):
                    stop_emulator()
        return stage_list
    if action == "p2p":
        p2p_env = tool_env()
        stages = [run_stage("android-p2p-build", [*base, "-Pp2pAndroidSandbox=true", ":peer-core:test", ":app:testP2pPreviewUnitTest",
                ":app:assembleP2pPreview", ":app:assembleStorePreview", "--stacktrace"], env=p2p_env, timeout=timeout)]
        stages.append(run_stage("p2p-host-sandbox", [str(venv_python()), "scripts/test_p2p_sandbox.py"], env=p2p_env, timeout=timeout))
        if getattr(args, "turn", False) and shutil.which("turnserver", path=tool_env().get("PATH")):
            stages.append(run_stage("p2p-turn", [str(venv_python()), "scripts/test_p2p_turn.py", "--group", "p2p-integration"], env=p2p_env, timeout=timeout))
        else:
            stages.append({"name": "p2p-turn", "ok": None, "skipped": True, "exitCode": 0, "stderr": "coturn unavailable or --turn not set", "stdout": "", "command": []})
        return stages
    if action != "acceptance":
        return [{"name": f"android-{action}", "ok": False, "exitCode": 12, "stderr": "unknown Android action", "stdout": "", "command": []}]
    ok_emu, serial_or_reason = run_emulator("35", False)
    if not ok_emu:
        return [{"name": f"android-{action}", "ok": False, "exitCode": 11, "stderr": serial_or_reason, "stdout": "", "command": []}]
    os.environ["ANDROID_SERIAL"] = serial_or_reason
    env = tool_env({"ANDROID_SERIAL": serial_or_reason, "RUNNER_TEMP": str(lab_dir() / "cloud"),
                    "SIMHUB_ADMIN_TOKEN": SYNTHETIC_ADMIN_TOKEN, "SIMHUB_REQUIRE_TOTP": "false",
                    "SIMHUB_BIND": "127.0.0.1", "SIMHUB_PORT": "18443",
                    "SIMHUB_TRUST_DOCKER_GATEWAY": "false"})
    relay = None; relay_log = None; ca_dest = None
    raw_dir = ROOT / "android/app/src/cloudAcceptance/res/raw"
    try:
        cloud = lab_dir() / "cloud"; cloud.mkdir(parents=True, exist_ok=True)
        ci_temp = cloud / "simhub-ci"; ci_temp.mkdir(parents=True, exist_ok=True)
        # The Android cloudAcceptance build pins this loopback port; fail clearly
        # instead of silently enrolling into an unrelated service.
        probe = socket.socket()
        try:
            probe.bind(("127.0.0.1", 18443))
        except OSError:
            return [{"name": "android-acceptance", "ok": False, "exitCode": 13,
                     "stderr": "127.0.0.1:18443 is already in use; stop the conflicting service before lab acceptance",
                     "stdout": "", "command": []}]
        finally:
            probe.close()
        for stale in (cloud / "relay.db", cloud / "relay.db-wal", cloud / "relay.db-shm"):
            try:
                stale.unlink()
            except OSError:
                pass
        ca_key, ca_pem, relay_key, relay_pem, csr = cloud / "ca.key", cloud / "ca.pem", cloud / "relay.key", cloud / "relay.pem", cloud / "relay.csr"
        cert_script = r'''
import datetime, ipaddress, pathlib, sys
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
cloud = pathlib.Path(sys.argv[1])
now = datetime.datetime.now(datetime.timezone.utc)
ca_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
ca_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "SIM Hub Lab CA")])
ca_cert = (x509.CertificateBuilder().subject_name(ca_name).issuer_name(ca_name)
    .public_key(ca_key.public_key()).serial_number(x509.random_serial_number())
    .not_valid_before(now - datetime.timedelta(minutes=5))
    .not_valid_after(now + datetime.timedelta(days=1))
    .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
    .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False,
        key_encipherment=False, data_encipherment=False, key_agreement=False,
        key_cert_sign=True, crl_sign=True, encipher_only=False, decipher_only=False), critical=True)
    .add_extension(x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key()), critical=False)
    .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
    .sign(ca_key, hashes.SHA256()))
leaf_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
leaf_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "127.0.0.1")])
leaf_cert = (x509.CertificateBuilder().subject_name(leaf_name).issuer_name(ca_name)
    .public_key(leaf_key.public_key()).serial_number(x509.random_serial_number())
    .not_valid_before(now - datetime.timedelta(minutes=5))
    .not_valid_after(now + datetime.timedelta(days=1))
    .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]), critical=False)
    .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
    .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False,
        key_encipherment=True, data_encipherment=False, key_agreement=False,
        key_cert_sign=False, crl_sign=False, encipher_only=False, decipher_only=False), critical=True)
    .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
    .add_extension(x509.SubjectKeyIdentifier.from_public_key(leaf_key.public_key()), critical=False)
    .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
    .sign(ca_key, hashes.SHA256()))
def write_key(path, key):
    path.write_bytes(key.private_bytes(serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
def write_cert(path, cert):
    path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
write_key(cloud / "ca.key", ca_key); write_cert(cloud / "ca.pem", ca_cert)
write_key(cloud / "relay.key", leaf_key); write_cert(cloud / "relay.pem", leaf_cert)
'''
        subprocess.run([str(venv_python()), "-c", cert_script, str(cloud)], cwd=str(ROOT), env=env, check=True)
        raw_dir = ROOT / "android/app/src/cloudAcceptance/res/raw"; raw_dir.mkdir(parents=True, exist_ok=True)
        ca_dest = raw_dir / "simhub_ci_ca.pem"
        shutil.copyfile(ca_pem, ca_dest)
        relay_log = open(cloud / "relay.log", "wb")
        relay_env = tool_env({"SIMHUB_ADMIN_TOKEN": SYNTHETIC_ADMIN_TOKEN, "SIMHUB_REQUIRE_TOTP": "false",
                              "SIMHUB_BIND": "127.0.0.1", "SIMHUB_PORT": "18443", "SIMHUB_DB": str(cloud / "relay.db"),
                              "PYTHONUNBUFFERED": "1"})
        relay = subprocess.Popen([str(venv_python()), str(ROOT / "scripts/cloud_android_relay.py"), "serve",
                                  "--cert", str(relay_pem), "--key", str(relay_key)], cwd=str(ROOT), env=relay_env,
                                 stdout=relay_log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            relay_ready = False
            for _ in range(80):
                if relay.poll() is not None:
                    break
                try:
                    with socket.create_connection(("127.0.0.1", 18443), timeout=0.2):
                        relay_ready = True
                        break
                except OSError:
                    time.sleep(0.1)
            if not relay_ready:
                raise RuntimeError("isolated cloud Relay failed to start on 127.0.0.1:18443; see " + str(cloud / "relay.log"))
            enrollment_path = ci_temp / "enrollment.json"
            enrollment_path.unlink(missing_ok=True)
            enrolled = subprocess.run([str(venv_python()), str(ROOT / "scripts/cloud_android_relay.py"), "enroll",
                            "--ca", str(ca_pem), "--output", str(enrollment_path)], cwd=str(ROOT), env=relay_env, capture_output=True)
            if enrolled.returncode != 0:
                detail = (enrolled.stderr or enrolled.stdout or b"").decode("utf-8", "replace")[-600:]
                raise RuntimeError(f"isolated cloud Relay enrollment failed ({enrolled.returncode}): {detail}")
            stages = [run_stage("android-cloud-build", [*base, "-PcloudAndroidSandbox=true", ":app:assembleCloudAcceptance", ":app:assembleCloudAcceptanceAndroidTest", "--stacktrace"], env=env, timeout=timeout)]
            if stages[-1]["ok"]:
                stages.append(run_stage("android-cloud-acceptance", ["bash", "scripts/run_cloud_android_acceptance.sh"], env=env, timeout=timeout))
            return stages
        finally:
            try:
                os.killpg(relay.pid, signal.SIGTERM)
                relay.wait(timeout=5)
            except (OSError, subprocess.TimeoutExpired):
                try:
                    os.killpg(relay.pid, signal.SIGKILL)
                except OSError:
                    pass
            relay_log.close()
            # The ephemeral CA is regenerated on every run and must not linger in the tree.
            try:
                ca_dest.unlink()
            except OSError:
                pass
            try:
                raw_dir.rmdir()
            except OSError:
                pass
    finally:
        # Also covers failures that happen while copying/opening the ephemeral
        # CA or starting the Relay before the inner protected block begins.
        if relay is not None:
            try:
                os.killpg(relay.pid, signal.SIGTERM)
                relay.wait(timeout=5)
            except (OSError, subprocess.TimeoutExpired):
                try:
                    os.killpg(relay.pid, signal.SIGKILL)
                except OSError:
                    pass
        if relay_log is not None:
            try:
                relay_log.close()
            except OSError:
                pass
        if ca_dest is not None:
            try:
                ca_dest.unlink()
            except OSError:
                pass
        try:
            raw_dir.rmdir()
        except OSError:
            pass
        if not getattr(args, "keep", False):
            stop_emulator()


def clean_lab(dry_run: bool = True, yes: bool = False) -> dict[str, Any]:
    base = lab_dir()
    items = sorted(str(p.relative_to(base)) for p in base.rglob("*"))
    deleted = False
    if not dry_run and yes:
        relay_stop(False, silent=True)
        stop_emulator()
        shutil.rmtree(base, ignore_errors=True)
        # Also clear a lab-generated cloud CA if a previous run was interrupted.
        raw_dir = ROOT / "android/app/src/cloudAcceptance/res/raw"
        try:
            (raw_dir / "simhub_ci_ca.pem").unlink()
        except OSError:
            pass
        try:
            raw_dir.rmdir()
        except OSError:
            pass
        deleted = True
    return {"labDir": str(base), "dryRun": dry_run, "deleted": deleted, "items": items[:80], "itemCount": len(items)}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="machine-readable JSON output")
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("doctor"); p.add_argument("--json", action="store_true")
    p = sub.add_parser("bootstrap")
    p.add_argument("--with-emulator", action="store_true"); p.add_argument("--with-gradle", action="store_true")
    p.add_argument("--with-playwright", action="store_true"); p.add_argument("--install-flock", action="store_true")
    p.add_argument("--api", default="35"); p.add_argument("--dry-run", action="store_true"); p.add_argument("--json", action="store_true")
    p = sub.add_parser("relay"); p.add_argument("action", choices=["start", "stop", "status", "logs", "reset", "enroll"])
    p.add_argument("--port", type=int, default=0); p.add_argument("--json", action="store_true")
    p = sub.add_parser("python"); p.add_argument("--timeout", type=int, default=600); p.add_argument("--json", action="store_true")
    p = sub.add_parser("web"); p.add_argument("--ui", action="store_true"); p.add_argument("--timeout", type=int, default=600); p.add_argument("--json", action="store_true")
    p = sub.add_parser("ops"); p.add_argument("--recover", action="store_true"); p.add_argument("--json", action="store_true")
    p = sub.add_parser("android"); p.add_argument("action", choices=["build", "jvm", "lint", "min-api", "acceptance", "p2p"])
    p.add_argument("--variant", default="debug"); p.add_argument("--api", default=None); p.add_argument("--keep", action="store_true")
    p.add_argument("--turn", action="store_true"); p.add_argument("--timeout", type=int, default=1200); p.add_argument("--json", action="store_true")
    p = sub.add_parser("all"); p.add_argument("--no-emulator", action="store_true"); p.add_argument("--with-ui", action="store_true")
    p.add_argument("--with-p2p", action="store_true"); p.add_argument("--timeout", type=int, default=1200); p.add_argument("--json", action="store_true")
    p = sub.add_parser("clean"); p.add_argument("--yes", action="store_true"); p.add_argument("--json", action="store_true")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    json_output = bool(getattr(args, "json", False) or getattr(args, "json", False) or getattr(args, "json", False))
    try:
        if args.command == "doctor":
            report = doctor_report(); emit(report, getattr(args, "json", False)); return 0 if report["ok"] else 1
        if args.command == "bootstrap":
            bootstrap(args); return 0
        if args.command == "relay":
            if args.action == "start": relay_start(args.port, args.json)
            elif args.action == "stop": relay_stop(args.json)
            elif args.action == "status": emit(relay_status(), args.json)
            elif args.action == "logs":
                state = relay_status(); path = relay_paths()["log"]
                if path.is_file():
                    lines = path.read_text("utf-8", "replace").splitlines()[-120:]
                    if args.json: emit({"log": str(path), "lines": lines}, True)
                    else: print("\n".join(lines))
                else: emit({"log": str(path), "lines": []}, args.json)
            elif args.action == "reset":
                with lab_lock("relay"):
                    relay_stop(False, locked=True, silent=True)
                    base = relay_paths()["base"]
                    base.mkdir(parents=True, exist_ok=True)
                    for child in base.iterdir():
                        if child.is_dir(): shutil.rmtree(child, ignore_errors=True)
                        else: child.unlink(missing_ok=True)
                emit({"reset": True, "labDir": str(relay_paths()["base"])}, args.json)
            else: relay_enroll(args.json)
            return 0
        if args.command == "python":
            stages = stage_python(args); emit({"ok": all(s.get("ok") is not False for s in stages), "stages": stages}, args.json)
            return 0 if all(s.get("ok") is not False for s in stages) else 1
        if args.command == "web":
            stages = stage_web(args); emit({"ok": all(s.get("ok") is not False for s in stages), "stages": stages}, args.json)
            return 0 if all(s.get("ok") is not False for s in stages) else 1
        if args.command == "ops":
            stages = stage_ops(args); emit({"ok": all(s.get("ok") is not False for s in stages), "stages": stages}, args.json)
            return 0 if all(s.get("ok") is not False for s in stages) else 1
        if args.command == "android":
            stages = android_stage(args, args.action)
            ok = all(s.get("ok") is not False for s in stages)
            emit({"ok": ok, "stages": stages}, args.json); return 0 if ok else 1
        if args.command == "all":
            stages: list[dict[str, Any]] = [run_stage("doctor", [sys.executable, str(Path(__file__).resolve()), "doctor", "--json"], timeout=60)]
            stages += stage_python(args); stages += stage_web(args); stages += stage_ops(args)
            if not args.no_emulator:
                for action in ("jvm", "lint", "min-api", "acceptance"):
                    emu_args = argparse.Namespace(json=False, timeout=args.timeout, variant="debug", api=None, keep=False, turn=False)
                    stages += android_stage(emu_args, action)
            else:
                for action in ("jvm", "lint"):
                    emu_args = argparse.Namespace(json=False, timeout=args.timeout, variant="debug", api=None, keep=False, turn=False)
                    stages += android_stage(emu_args, action)
            if args.with_p2p:
                p2p_args = argparse.Namespace(json=False, timeout=args.timeout, variant="debug", api=None, keep=False, turn=False)
                stages += android_stage(p2p_args, "p2p")
            ok = all(s.get("ok") is not False for s in stages)
            report_path = lab_dir() / "lab-report.json"
            report_path.write_text(json.dumps({"ok": ok, "stages": stages, "generatedAt": int(time.time())}, ensure_ascii=False, indent=2), encoding="utf-8")
            emit({"ok": ok, "report": str(report_path), "stages": stages}, args.json)
            return 0 if ok else 1
        if args.command == "clean":
            result = clean_lab(yes=args.yes, dry_run=not args.yes); emit(result, args.json); return 0
    except SystemExit:
        raise
    except Exception as error:
        emit({"ok": False, "error": type(error).__name__, "message": str(error)}, json_output)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
