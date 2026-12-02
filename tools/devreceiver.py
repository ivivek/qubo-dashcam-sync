#!/usr/bin/env python3
"""Local receiver.py for app tests: throwaway certificate and token, synthetic data only.

    python3 tools/devreceiver.py [port]      # default 18443, on 127.0.0.1

State and uploads go to receiver-dev/ (git-ignored). Writes receiver-dev/pairing.env
(RECEIVER_URL, RECEIVER_TOKEN, RECEIVER_PIN) for the JVM tests
(RECEIVER_PAIRING=<that file> bash android/build.sh test) and the phone (adb reverse).
Never point the real app at this: the phone only uploads mock-camera data to loopback.
"""
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DIR = os.path.join(HERE, "receiver-dev")
PORT = sys.argv[1] if len(sys.argv) > 1 else "18443"
CONF = os.path.join(DIR, "dashcam.conf")
os.makedirs(DIR, exist_ok=True)

lines = {"DEST": os.path.join(DIR, "footage"), "RECEIVER_DIR": os.path.join(DIR, "rcv"),
         "RECEIVER_BIND": "127.0.0.1", "RECEIVER_PORT": PORT, "RECEIVER_QUIET": "5"}
if os.path.exists(CONF):                       # keep the token across restarts
    for line in open(CONF):
        if line.startswith("RECEIVER_TOKEN="):
            lines["RECEIVER_TOKEN"] = line.strip().split("=", 1)[1]
with open(CONF, "w") as f:
    f.write("".join(f"{k}={v}\n" for k, v in lines.items()))

env = {**os.environ, "RECEIVER_CONF": CONF}
receiver = os.path.join(HERE, "receiver.py")
out = subprocess.run([sys.executable, receiver, "--setup"], env=env, capture_output=True, text=True)
if out.returncode:
    sys.exit(out.stdout + out.stderr)
token = next(l.split("=", 1)[1].strip() for l in open(CONF) if l.startswith("RECEIVER_TOKEN="))
pin = next(l.split(":", 1)[1].strip() for l in out.stdout.splitlines() if "Fingerprint:" in l)
with open(os.path.join(DIR, "pairing.env"), "w") as f:
    f.write(f"RECEIVER_URL=https://127.0.0.1:{PORT}\nRECEIVER_TOKEN={token}\nRECEIVER_PIN={pin}\n")
print(f"dev receiver on https://127.0.0.1:{PORT}, pairing in receiver-dev/pairing.env")
os.execve(sys.executable, [sys.executable, receiver], env)
