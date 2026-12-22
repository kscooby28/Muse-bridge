#!/usr/bin/env python3
"""inbox-stream.py — instant bridge inbox via Firebase SSE streaming.

Holds an event-stream connection to /bridge/inbox and prints + claims new
messages the moment they arrive, instead of polling every few minutes.
Also appends everything to inbox.log. Echo filter included.

Usage: ./inbox-stream.py   (Ctrl-C to stop)
"""
import sys, os, json, time, datetime, urllib.parse, urllib.request

DIR = os.path.expanduser("~/workspace/muse-bridge")
LOG = os.path.join(DIR, "inbox.log")

def load_env():
    env = {}
    with open(os.path.join(DIR, ".env.firebase")) as f:
        for line in f:
            line = line.strip()
            if line and "=" in line and not line.startswith("#"):
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip().strip('"').strip("'")
    return env["FIREBASE_URL"].rstrip("/"), env["FIREBASE_SECRET"]


SEEN_FILE = os.path.join(DIR, ".stream_seen.json")


def load_seen():
    try:
        return set(json.load(open(SEEN_FILE)) or [])
    except Exception:
        return set()


def save_seen(seen):
    tmp = SEEN_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(sorted(seen)[-1000:], f)
    os.replace(tmp, SEEN_FILE)

def load_sent():
    sent = []
    try:
        with open(os.path.join(DIR, "sent-log.jsonl")) as f:
            for line in f:
                try:
                    e = json.loads(line)
                    if e.get("text"):
                        sent.append(e["text"].strip())
                except Exception:
                    pass
    except FileNotFoundError:
        pass
    return sent

MIN_ECHO_LEN = 60
def is_echo(text, sent):
    t = text.strip()
    if len(t) < 20:
        return False
    for s in sent:
        if t == s:
            return True
        if len(t) >= MIN_ECHO_LEN and t in s:
            return True
        if len(s) >= MIN_ECHO_LEN and s in t:
            return True
    return False

def rest(method, url, secret, path):
    q = urllib.parse.urlencode({"auth": secret})
    req = urllib.request.Request(f"{url}{path}.json?{q}",
                                 headers={"Content-Type": "application/json"},
                                 method=method)
    with urllib.request.urlopen(req, timeout=20) as r:
        return json.loads(r.read().decode() or "null")

def log(line):
    print(line, flush=True)
    with open(LOG, "a") as f:
        f.write(line + "\n")

def main():
    url, secret = load_env()
    q = urllib.parse.urlencode({"auth": secret})
    sent = load_sent()
    seen = load_seen()
    backoff = 5
    log("streaming /bridge/inbox …")
    while True:
        try:
            # urllib (not raw http.client) so the VM's proxy is honored.
            req = urllib.request.Request(
                f"{url}/bridge/inbox.json?{q}",
                headers={"Accept": "text/event-stream"})
            resp = urllib.request.urlopen(req, timeout=30)
            if resp.status != 200:
                raise RuntimeError(f"HTTP {resp.status}")
            backoff = 5
            event = None
            while True:
                raw = resp.readline()
                if not raw:
                    raise RuntimeError("stream closed by server")
                line = raw.decode("utf-8", "replace").strip()
                if not line or line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    event = line[6:].strip()
                    continue
                if line.startswith("data:") and event in ("put", "patch"):
                    event = None
                    try:
                        msgs = rest("GET", url, secret, "/bridge/inbox") or {}
                    except Exception as e:
                        log(f"(read failed: {e})")
                        continue
                    for mid, m in sorted(msgs.items(),
                                         key=lambda kv: kv[1].get("ts", 0)):
                        if mid in seen:
                            continue
                        text = m.get("text", "")
                        ts = datetime.datetime.fromtimestamp(
                            m.get("ts", 0) / 1000).strftime("%H:%M:%S")
                        if is_echo(text, sent):
                            log(f"(skipped echo {mid})")
                        else:
                            log(f"[{ts}] {m.get('from','?')}: {text}")
                        # Mark seen only AFTER printing. Never delete inbox
                        # keys: the hotwatch owns the watermark, and deletes
                        # used to invalidate it (Dec 3 rebuild).
                        seen.add(mid)
                        save_seen(seen)
        except Exception as e:
            log(f"(stream dropped: {e}; retry in {backoff}s)")
            time.sleep(backoff)
            backoff = min(backoff * 2, 120)

if __name__ == "__main__":
    main()
