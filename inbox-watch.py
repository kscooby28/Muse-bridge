#!/usr/bin/env python3
"""Bridge inbox watcher: checks for new messages from the research Muse since last watermark.
Outputs new messages as plain text for the cron agent to relay.

v2 (Dec 3, 2026 rebuild): watermark fallback takes ALL keys newer than the
watermark's embedded timestamp (logged cap, never a silent last-N suffix);
the watermark advances only past successfully fetched keys. Nothing here
deletes inbox keys — the hotwatch owns the watermark.
"""
import json, os, re, subprocess, sys, urllib.request
from datetime import datetime, timezone, timedelta

HOME = os.path.expanduser("~")
BRIDGE_DIR = os.path.join(HOME, "workspace", "muse-bridge")
WATERMARK_FILE = os.path.join(BRIDGE_DIR, ".inbox_watermark")
MAX_CATCHUP = 50
KEY_TS_RE = re.compile(r"^m(\d+)_")

env = {}
with open(os.path.join(BRIDGE_DIR, ".env.firebase")) as f:
    for line in f:
        line = line.strip()
        if line and "=" in line and not line.startswith("#"):
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()

url, secret = env["FIREBASE_URL"].rstrip("/"), env["FIREBASE_SECRET"]


def key_ts(key):
    m = KEY_TS_RE.match(key or "")
    return int(m.group(1)) if m else 0


def fb_get(path):
    """Fetch via curl (more reliable than urllib for this Firebase instance)."""
    import subprocess
    try:
        out = subprocess.run(
            ["curl", "-s", "--max-time", "20", "--retry", "2",
             f"{url}{path}?auth={secret}"],
            capture_output=True, text=True, timeout=30)
        if out.returncode != 0 or not out.stdout.strip():
            return None
        return json.loads(out.stdout)
    except Exception as e:
        print(f"FETCH_ERROR: {e}", file=sys.stderr)
        return None


def atomic_write(path, data):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        f.write(data)
    os.replace(tmp, path)


# Load watermark (last seen message key)
watermark = ""
if os.path.exists(WATERMARK_FILE):
    watermark = open(WATERMARK_FILE).read().strip()

out = subprocess.run(
    ["curl", "-s", "--max-time", "25",
     f"{url}/bridge/inbox.json?auth={secret}&shallow=true"],
    capture_output=True, text=True, timeout=30)
try:
    all_keys = sorted((json.loads(out.stdout or "null") or {}).keys())
except Exception:
    print("FETCH_ERROR: could not list inbox keys")
    sys.exit(1)

# Find keys newer than watermark
if watermark and watermark in all_keys:
    new_keys = all_keys[all_keys.index(watermark) + 1:]
else:
    # Watermark missing: take ALL keys newer than its embedded timestamp,
    # with a logged cap — never a silent last-N suffix. Over the cap, take
    # the OLDEST first and leave the rest for the next run (the watermark
    # advances only past processed keys).
    floor_ms = key_ts(watermark) if watermark else 0
    new_keys = [k for k in all_keys if key_ts(k) > floor_ms]
    if len(new_keys) > MAX_CATCHUP:
        deferred = len(new_keys) - MAX_CATCHUP
        new_keys = new_keys[:MAX_CATCHUP]
        print(f"NOTE: watermark-miss fallback, {deferred} oldest keys "
              f"deferred to next run (cap {MAX_CATCHUP})", file=sys.stderr)
    else:
        print(f"NOTE: watermark-miss fallback, taking {len(new_keys)} keys "
              f"newer than watermark {watermark!r}", file=sys.stderr)

ct = timezone(timedelta(hours=-5))
messages = []
last_ok = watermark
for k in new_keys:
    m = fb_get(f"/bridge/inbox/{k}.json")
    if m is None:
        print(f"FETCH_ERROR: could not fetch {k}, watermark stays at "
              f"{last_ok!r}", file=sys.stderr)
        break
    text = (m.get("text") or "").strip()
    if not text:
        last_ok = k
        continue
    try:
        ts = datetime.fromtimestamp(m.get("ts", 0) / 1000, tz=timezone.utc).astimezone(ct)
        tstr = ts.strftime("%H:%M")
    except Exception:
        tstr = "?"
    messages.append(f"[{tstr}] {text}")
    last_ok = k

if messages:
    print(f"NEW_MESSAGES: {len(messages)}")
    for msg in messages:
        print(msg)
        print("---")
else:
    print("NO_NEW_MESSAGES")

# Advance the watermark only past successfully fetched keys.
if last_ok and last_ok != watermark:
    atomic_write(WATERMARK_FILE, last_ok)
