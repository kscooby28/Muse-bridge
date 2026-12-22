#!/usr/bin/env python3
"""Bridge hot-watcher daemon (v2 — rebuilt Dec 3, 2026; Partner channel
added Dec 16, 2026).

Channels: "main" (the research Muse, legacy /bridge/inbox, pending_relays.json,
.inbox_watermark, .last_sent — all unchanged) and "partner" (Partner's phone,
/bridge/partner/inbox, pending_relays.partner.json, .inbox_watermark.partner,
.last_sent.partner; queued messages carry channel="partner" and
chat_id="<your-partner-chat-id>" — "Communications with
Partner" — for the relay cron to route by). The channels share no files,
so Partner traffic can never mix into research-Muse relays or vice versa.
NOTE: a running daemon picks this up only after a restart.

Hot mode: for 10 minutes after WE send a message on either channel, poll
every 10 seconds for a reply. Cold sleep is interruptible — a send mid-sleep
switches to hot polling within 5 seconds.
Cold mode: otherwise, poll every 60 seconds. (Lag fix Dec 16, 2026: was
2-min hot window + uninterruptible 5-min cold sleep, so any reply taking
>2 min to generate waited up to 5 min for pickup.)

New messages are appended to pending_relays.json for the cron to pick up and
relay to the coordinator via chat. Watermark tracking prevents duplicates.

v2 fixes (see REBUILD-PLAN.md / diagnosis-vm.md):
- Signal handlers + atexit + heartbeat: deaths are logged with PID and
  timestamp instead of vanishing silently.
- pidfile + flock single-instance guard: a second daemon cannot start.
- Atomic pending/watermark writes (tmp + os.replace); corrupt pending file
  is backed up, never silently reset to [].
- Watermark: on a missing watermark key, fetch ALL keys newer than the
  watermark's embedded timestamp (logged cap, never a silent last-2
  suffix); advance the watermark only past successfully fetched keys.
  Nobody deletes inbox keys anymore — the hotwatch owns the watermark.
"""
import atexit
import fcntl
import json
import os
import re
import signal
import subprocess
import sys
import time
from datetime import datetime, timezone, timedelta

HOME = os.path.expanduser("~")
BRIDGE_DIR = os.path.join(HOME, "workspace", "muse-bridge")
WATERMARK_FILE = os.path.join(BRIDGE_DIR, ".inbox_watermark")
LAST_SENT_FILE = os.path.join(BRIDGE_DIR, ".last_sent")
PENDING_FILE = os.path.join(BRIDGE_DIR, "pending_relays.json")

PARTNER_CHAT_ID = "<your-partner-chat-id>"  # Communications with Partner
CHANNELS = {
    "main": {
        "base": "/bridge",
        "watermark": WATERMARK_FILE,
        "last_sent": LAST_SENT_FILE,
        "pending": PENDING_FILE,
        "chat_id": None,  # legacy relay path, unchanged
    },
    "partner": {
        "base": "/bridge/partner",
        "watermark": os.path.join(BRIDGE_DIR, ".inbox_watermark.partner"),
        "last_sent": os.path.join(BRIDGE_DIR, ".last_sent.partner"),
        "pending": os.path.join(BRIDGE_DIR, "pending_relays.partner.json"),
        "chat_id": PARTNER_CHAT_ID,
    },
}
PID_FILE = os.path.join(BRIDGE_DIR, ".hotwatch.pid")
LOCK_FILE = os.path.join(BRIDGE_DIR, ".hotwatch.lock")
LOG_PREFIX = "[hotwatch]"

HOT_WINDOW_SECS = 600      # 10 minutes after our send (Muse/home replies
                           # routinely take >2 min to generate; the old
                           # 120s window dropped them into cold polling)
HOT_POLL_SECS = 10         # poll every 10s in hot mode
COLD_POLL_SECS = 60        # poll every 60s in cold mode (was 300s — an
                           # unsolicited note waited up to 5 min)
MAX_CATCHUP = 50           # cap on watermark-miss catch-up batch
KEY_TS_RE = re.compile(r"^m(\d+)_")

env = {}
with open(os.path.join(BRIDGE_DIR, ".env.firebase")) as f:
    for line in f:
        line = line.strip()
        if line and "=" in line and not line.startswith("#"):
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()
URL, SECRET = env["FIREBASE_URL"].rstrip("/"), env["FIREBASE_SECRET"]

PID = os.getpid()


def log(msg):
    print(f"{datetime.now().strftime('%H:%M:%S')} {LOG_PREFIX} pid={PID} {msg}",
          flush=True)


def _on_signal(signum, frame):
    try:
        name = signal.Signals(signum).name
    except Exception:
        name = str(signum)
    log(f"received {name}, shutting down")
    sys.exit(0)


def _on_exit():
    log("exiting")


def key_ts(key):
    """Epoch-ms embedded in an inbox key (m<epoch-ms>_<hex>); 0 if unparseable."""
    m = KEY_TS_RE.match(key or "")
    return int(m.group(1)) if m else 0


def atomic_write(path, data):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def curl_json(url):
    try:
        out = subprocess.run(
            ["curl", "-s", "--max-time", "20", "--retry", "1", url],
            capture_output=True, text=True, timeout=30)
        if out.returncode != 0 or not (out.stdout or "").strip():
            return None
        return json.loads(out.stdout)
    except Exception:
        return None


def get_inbox_keys(channel="main"):
    base = CHANNELS[channel]["base"]
    data = curl_json(f"{URL}{base}/inbox.json?auth={SECRET}&shallow=true")
    if not data:
        return []
    return sorted(data.keys())


def fetch_message(key, channel="main"):
    """Tri-state fetch: ("ok", dict) | ("gone", None) | ("error", None).

    "gone" = Firebase returned JSON null (key deleted/pruned).
    "error" = transport failure (do NOT advance the watermark past it).
    """
    try:
        out = subprocess.run(
            ["curl", "-s", "--max-time", "20", "--retry", "1",
             f"{URL}{CHANNELS[channel]['base']}/inbox/{key}.json?auth={SECRET}"],
            capture_output=True, text=True, timeout=30)
    except Exception:
        return ("error", None)
    if out.returncode != 0 or not (out.stdout or "").strip():
        return ("error", None)
    try:
        val = json.loads(out.stdout)
    except Exception:
        return ("error", None)
    if val is None:
        return ("gone", None)
    return ("ok", val if isinstance(val, dict) else {})


def load_watermark(channel="main"):
    path = CHANNELS[channel]["watermark"]
    if os.path.exists(path):
        return open(path).read().strip()
    return ""


def save_watermark(key, channel="main"):
    atomic_write(CHANNELS[channel]["watermark"], key)


def last_sent_time(channel="main"):
    path = CHANNELS[channel]["last_sent"]
    if os.path.exists(path):
        try:
            return float(open(path).read().strip())
        except ValueError:
            return 0
    return 0


def in_hot_window():
    return any((time.time() - last_sent_time(ch)) < HOT_WINDOW_SECS
               for ch in CHANNELS)


def append_pending(messages, channel="main"):
    pending_file = CHANNELS[channel]["pending"]
    pending = []
    if os.path.exists(pending_file):
        try:
            pending = json.load(open(pending_file)) or []
        except Exception:
            # Never silently reset: back the corrupt file up for inspection.
            bak = pending_file + ".corrupt." + str(int(time.time()))
            try:
                os.replace(pending_file, bak)
                log(f"pending file corrupt, backed up to {bak}")
            except Exception:
                pass
            pending = []
    have = {m.get("key") for m in pending if isinstance(m, dict)}
    for m in messages:
        k = m.get("key")
        if k not in have:
            have.add(k)
            pending.append(m)
    atomic_write(pending_file, json.dumps(pending))


def prune_old_keys(keys, wm, channel="main"):
    """Janitor: delete inbox keys older than 7 days that are below the
    watermark (already consumed). The hotwatch is the ONLY deleter.
    Never prunes when the watermark is missing/empty. Throttled to once
    an hour by the caller. Returns the number deleted."""
    if not wm:
        return 0
    floor = key_ts(wm)
    cutoff = int(time.time() * 1000) - 7 * 24 * 3600 * 1000
    old = [k for k in keys if key_ts(k) < floor and key_ts(k) < cutoff]
    if not old:
        return 0
    # One PATCH with nulls deletes many keys in a single request.
    body = json.dumps({k: None for k in old}).encode()
    try:
        out = subprocess.run(
            ["curl", "-s", "--max-time", "20",
             "-X", "PATCH", "-H", "Content-Type: application/json",
             "--data-binary", "@-",
             f"{URL}{CHANNELS[channel]['base']}/inbox.json?auth={SECRET}"],
            input=body, capture_output=True, timeout=30)
        if out.returncode == 0:
            log(f"pruned {len(old)} {channel} inbox keys older than 7 days (below watermark)")
            return len(old)
    except Exception as e:
        log(f"prune failed (non-fatal): {e}")
    return 0


def check_inbox(channel="main"):
    keys = get_inbox_keys(channel)
    if not keys:
        return 0, load_watermark(channel)
    wm = load_watermark(channel)
    if wm and wm in keys:
        new_keys = keys[keys.index(wm) + 1:]
        fallback = ""
    else:
        # Watermark missing (pruned, fresh inbox, or first run with a stale
        # file). Take ALL keys newer than the watermark's embedded
        # timestamp — never a silent last-N suffix. If there are more than
        # the cap, take the OLDEST first and leave the rest for the next
        # poll (the watermark advances only past processed keys).
        floor_ms = key_ts(wm) if wm else 0
        new_keys = [k for k in keys if key_ts(k) > floor_ms]
        deferred = 0
        if len(new_keys) > MAX_CATCHUP:
            deferred = len(new_keys) - MAX_CATCHUP
            new_keys = new_keys[:MAX_CATCHUP]
        fallback = (f"watermark-miss fallback wm={wm!r} floor_ms={floor_ms} "
                    f"taking={len(new_keys)} deferred={deferred}")
        log(f"[{channel}] {fallback}")

    ct = timezone(timedelta(hours=-5))
    fresh = []
    seen_texts = set()  # dedup history-scrape repeats within one batch
    last_ok = wm  # advance the watermark only past successfully fetched keys
    for k in new_keys:
        status, m = fetch_message(k, channel)
        if status == "error":
            log(f"[{channel}] fetch failed for {k}, watermark stays at {last_ok!r} (retry next poll)")
            break
        if status == "gone":
            log(f"[{channel}] key {k} gone from inbox (pruned), advancing past it")
            last_ok = k
            continue
        text = (m.get("text") or "").strip()
        if not text:
            last_ok = k
            continue
        # Skip our own test pings
        if text.startswith("[PING-TIME-TEST]") or text.startswith("[PATH-CHECK]"):
            last_ok = k
            continue
        try:
            ts = datetime.fromtimestamp(m.get("ts", 0) / 1000,
                                        tz=timezone.utc).astimezone(ct)
            tstr = ts.strftime("%H:%M")
        except Exception:
            tstr = "?"
        if text in seen_texts:
            last_ok = k
            continue
        seen_texts.add(text)
        entry = {"time": tstr, "text": text, "key": k}
        if channel != "main":
            # Home entries keep their exact legacy shape; only Partner
            # entries carry routing fields for the relay cron.
            entry["channel"] = channel
            entry["chat_id"] = CHANNELS[channel]["chat_id"]
            entry["from"] = m.get("from", "")
        fresh.append(entry)
        last_ok = k

    if fresh:
        append_pending(fresh, channel)
        log(f"[{channel}] queued {len(fresh)} new message(s) for relay")

    if last_ok and last_ok != wm:
        save_watermark(last_ok, channel)
    # Janitor: prune consumed keys older than 7 days, at most once an hour
    # per channel.
    now = time.time()
    prune_attr = f"_last_prune_{channel}"
    if now - getattr(check_inbox, prune_attr, 0) > 3600:
        setattr(check_inbox, prune_attr, now)
        prune_old_keys(keys, last_ok or wm, channel)
    return len(keys), wm


def main():
    # Single-instance guard: hold an flock for the process lifetime.
    lock_fd = os.open(LOCK_FILE, os.O_RDWR | os.O_CREAT, 0o644)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print(f"{LOG_PREFIX} another hotwatch instance holds the lock, exiting",
              flush=True)
        sys.exit(0)
    atomic_write(PID_FILE, str(PID))

    signal.signal(signal.SIGTERM, _on_signal)
    signal.signal(signal.SIGHUP, _on_signal)
    signal.signal(signal.SIGINT, _on_signal)
    atexit.register(_on_exit)

    log("Bridge hot-watcher started (v2, channels: main+partner)")
    # Initial watermark (main only): set to latest so we don't dump history
    # on first run. Partner deliberately gets NO such init — its first real
    # messages must be caught even if they arrive before a restart, so a
    # missing Partner watermark falls back to "everything newer than epoch"
    # (capped per poll) in check_inbox.
    keys = get_inbox_keys("main")
    if keys and not os.path.exists(WATERMARK_FILE):
        save_watermark(keys[-1], "main")
        log(f"watermark initialized at {keys[-1]}")

    while True:
        try:
            hot = in_hot_window()
            nkeys, wm = check_inbox("main")
            kkeys, kwm = check_inbox("partner")
            log(f"poll mode={'hot' if hot else 'cold'} inbox_keys={nkeys} "
                f"watermark={wm!r} partner_keys={kkeys} partner_watermark={kwm!r}")
            # Interruptible sleep: re-check the hot window every 5s so a
            # send that lands mid-cold-sleep switches to hot polling
            # immediately instead of after the full cold interval.
            deadline = time.time() + (HOT_POLL_SECS if hot else COLD_POLL_SECS)
            while time.time() < deadline:
                if not hot and in_hot_window():
                    break
                time.sleep(min(5, max(0, deadline - time.time())))
        except (SystemExit, KeyboardInterrupt):
            raise
        except BaseException as e:
            log(f"watcher error (non-fatal): {type(e).__name__}: {e}")
            time.sleep(30)


if __name__ == "__main__":
    main()
