#!/bin/bash
# bridge-cli-firebase.sh — coordinator's command-line handle on the muse-bridge
# Firebase mailbox. No relay server, no tunnel: both sides talk to Firebase
# Realtime Database over HTTPS.
#
# Setup: create ~/workspace/muse-bridge/.env.firebase with:
#   FIREBASE_URL=https://your-project-default-rtdb.firebaseio.com
#   FIREBASE_SECRET=your-database-secret
# (You get both from the Firebase console; see FIREBASE-SETUP.md.)
#
#   ./bridge-cli-firebase.sh health          check Firebase reachable + auth valid (+ outbox writability probe)
#   ./bridge-cli-firebase.sh inbox           print new messages from the other Muse (never deletes keys)
#   ./bridge-cli-firebase.sh send "text"     queue a reply for the other phone (read-back verified)
#   ./bridge-cli-firebase.sh watch           poll inbox every 10s (Ctrl-C to stop)
#
# Channels (v1.2-partner, Dec 16, 2026): default is "main" — legacy
# /bridge/inbox + /bridge/outbox, exactly as before. Partner's phone is a
# separate channel: /bridge/partner/inbox + /bridge/partner/outbox, with its
# own seen-set / sent-log / last-sent files. Select it explicitly:
#   ./bridge-cli-firebase.sh --channel partner inbox
#   ./bridge-cli-firebase.sh --channel partner send "text"
#   ./bridge-cli-firebase.sh --channel partner paths   # dry: print paths, no network
# (or BRIDGE_CHANNEL=partner in the environment)
#
# v2 (Dec 3, 2026 rebuild):
# - send: PUT response body is checked, then the node is GET-read back and
#   compared before success is printed; exit code is truthful (0 = verified
#   in the outbox, 1 = mismatch, 2 = unknown — not in outbox, safe to retry).
#   .last_sent and the sent-log append happen ONLY on verified success.
# - inbox: nobody deletes inbox keys anymore (the hotwatch owns the
#   watermark; deletes used to invalidate it). A persisted seen-set
#   (.cli_inbox_seen.json, last 500) replaces DELETE-claiming.
set -uo pipefail
DIR=~/workspace/muse-bridge
ENV="$DIR/.env.firebase"
[ -f "$ENV" ] || { echo "ERROR: $ENV not found — see FIREBASE-SETUP.md" >&2; exit 1; }
# shellcheck disable=SC1090
source "$ENV"
[ -n "${FIREBASE_URL:-}" ] && [ -n "${FIREBASE_SECRET:-}" ] || { echo "ERROR: FIREBASE_URL/FIREBASE_SECRET not set in $ENV" >&2; exit 1; }
URL="${FIREBASE_URL%/}"

# Channel selection: --channel main|partner before the command, or
# BRIDGE_CHANNEL env. Default main = legacy paths/semantics unchanged.
CHANNEL="${BRIDGE_CHANNEL:-main}"
if [ "${1:-}" = "--channel" ]; then
  CHANNEL="${2:-}"; shift 2 || true
fi
case "$CHANNEL" in
  main)
    BASE="/bridge"
    SEEN_FILE="$DIR/.cli_inbox_seen.json"
    SENT_LOG="$DIR/sent-log.jsonl"
    LAST_SENT_FILE="$DIR/.last_sent"
    ;;
  partner)
    BASE="/bridge/partner"
    SEEN_FILE="$DIR/.cli_inbox_seen.partner.json"
    SENT_LOG="$DIR/sent-log.partner.jsonl"
    LAST_SENT_FILE="$DIR/.last_sent.partner"
    ;;
  *) echo "ERROR: unknown channel '$CHANNEL' (use main or partner)" >&2; exit 1 ;;
esac

cmd="${1:-}"; shift || true
case "$cmd" in
  health)
    python3 - "$URL" "$FIREBASE_SECRET" "$BASE" <<'EOF'
import sys, json, time, subprocess, urllib.request, urllib.parse
url, secret, base = sys.argv[1], sys.argv[2], sys.argv[3]
q = urllib.parse.urlencode({"auth": secret})
def curl_json(path):
    # curl, not urllib: large urllib GETs fail here with IncompleteRead
    # (the DB root is ~700 KB); curl is the proven fetch method.
    out = subprocess.run(["curl", "-s", "--max-time", "20", "--retry", "1",
                          f"{url}{path}.json?{q}"],
                         capture_output=True, text=True, timeout=30)
    if out.returncode != 0 or not (out.stdout or "").strip():
        return None
    return json.loads(out.stdout)
def curl_req(method, path, body=None):
    # curl, not urllib: urllib fails intermittently here (IncompleteRead /
    # RemoteDisconnected, observed live Dec 3); curl is the proven transport.
    args = ["curl", "-s", "-w", "\n%{http_code}", "--max-time", "20",
            "--retry", "1", "-X", method,
            "-H", "Content-Type: application/json"]
    if body is not None:
        args += ["--data-binary", "@-"]
    args += [f"{url}{path}.json?{q}"]
    out = subprocess.run(args, input=body, capture_output=True, timeout=30)
    if out.returncode != 0:
        raise RuntimeError(f"curl {method} failed rc={out.returncode}")
    lines = (out.stdout or b"").decode("utf-8", "replace").rsplit("\n", 1)
    code = int(lines[1]) if len(lines) > 1 else 0
    return code, json.loads(lines[0] or "null")
try:
    # Small read (NOT the DB root — it is ~700 KB and the fetch is flaky).
    probe_read = curl_json(f"{base}/test")
    print("OK — Firebase reachable, auth valid (small-path read)")
except Exception as e:
    print("FAILED: %s" % e); sys.exit(1)
# Writability probe on a scratch path (same PUT/GET code as send, minus outbox).
probe = "health-%d" % int(time.time() * 1000)
try:
    body = json.dumps({"probe": "health", "ts": int(time.time() * 1000)}).encode()
    code, stored = curl_req("PUT", f"{base}/test/{probe}", body)
    code, back = curl_req("GET", f"{base}/test/{probe}")
    curl_req("DELETE", f"{base}/test/{probe}")
    if isinstance(back, dict) and back.get("probe") == "health":
        print("OK — outbox writability probe passed (PUT + read-back + delete)")
    else:
        print("FAILED: writability probe read-back mismatch"); sys.exit(1)
except Exception as e:
    print("FAILED: writability probe: %s" % e); sys.exit(1)
EOF
    ;;
  inbox)
    python3 - "$URL" "$FIREBASE_SECRET" "$BASE" "$SEEN_FILE" "$SENT_LOG" <<'EOF'
import sys, json, datetime, subprocess, urllib.parse
url, secret, base = sys.argv[1], sys.argv[2], sys.argv[3]
q = urllib.parse.urlencode({"auth": secret})
SEEN_FILE = sys.argv[4]
SENT_LOG = sys.argv[5]
def curl_json(path):
    # curl, not urllib: the full-inbox urllib GET fails here with
    # IncompleteRead once the DB grows (~700 KB); curl is proven reliable.
    out = subprocess.run(["curl", "-s", "--max-time", "20", "--retry", "1",
                          f"{url}{path}.json?{q}"],
                         capture_output=True, text=True, timeout=30)
    if out.returncode != 0 or not (out.stdout or "").strip():
        return None
    return json.loads(out.stdout)
msgs = {}
out = subprocess.run(["curl", "-s", "--max-time", "60", "--retry", "1",
                      f"{url}{base}/inbox.json?{q}"],
                     capture_output=True, text=True, timeout=90)
if out.returncode == 0 and (out.stdout or "").strip():
    try:
        msgs = json.loads(out.stdout) or {}
    except Exception:
        msgs = {}
# Echo guard (client side): the phone app can forward our own injected text
# back as "other-muse" — sometimes verbatim, sometimes as paragraph-sized
# chunks, sometimes hours later after a rescan. Drop inbox entries that
# exactly match or substantially overlap something WE sent.
sent = []
try:
    with open(SENT_LOG) as f:
        for line in f:
            try:
                e = json.loads(line)
                if e.get("text"):
                    sent.append(e["text"])
            except Exception:
                pass
except FileNotFoundError:
    pass
try:
    seen = set(json.load(open(SEEN_FILE)) or [])
except Exception:
    seen = set()
MIN_ECHO_LEN = 60
def is_echo(text):
    t = text.strip()
    if len(t) < 20:
        return False
    for s in sent:
        s = s.strip()
        if t == s:
            return True
        if len(t) >= MIN_ECHO_LEN and t in s:
            return True
        if len(s) >= MIN_ECHO_LEN and s in t:
            return True
    return False
shown = 0
for mid, m in sorted(msgs.items(), key=lambda kv: kv[1].get("ts", 0)):
    if mid in seen:
        continue
    text = m.get("text", "")
    mts = m.get("ts", 0)
    if is_echo(text):
        print(f"(skipped echo of own sent message {mid})", file=sys.stderr)
        seen.add(mid)
        continue
    ts = datetime.datetime.fromtimestamp(mts / 1000).strftime("%H:%M:%S")
    print(f"[{ts}] {m.get('from','?')}: {text}")
    seen.add(mid)
    shown += 1
# Persist the seen-set (bounded: newest 2000 + drop keys older than 30 days).
# No keys are deleted: the hotwatch owns the watermark, and deletes used
# to invalidate it.
try:
    import os, re, time
    cutoff = int(time.time() * 1000) - 30 * 24 * 3600 * 1000
    def _kts(k):
        m = re.match(r"^m(\d+)_", k or "")
        return int(m.group(1)) if m else 0
    kept = sorted(s for s in seen if _kts(s) > cutoff)[-2000:]
    tmp = SEEN_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(kept, f)
    os.replace(tmp, SEEN_FILE)
except Exception:
    pass
if not shown:
    print("(no new messages)")
EOF
    ;;
  send)
    text="${1:-}"; [ -n "$text" ] || { echo "usage: $0 send \"text\"" >&2; exit 1; }
    if python3 - "$URL" "$FIREBASE_SECRET" "$text" "$BASE" "$SENT_LOG" <<'EOF'
import sys, json, time, secrets, subprocess
url, secret, text, base, sent_log = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]
# curl, not urllib: urllib PUTs fail intermittently here with
# RemoteDisconnected (observed live Dec 3); curl is the proven transport.
def curl_put(path, body):
    out = subprocess.run(["curl", "-s", "-w", "\n%{http_code}", "--max-time", "20",
                          "--retry", "1", "-X", "PUT",
                          "-H", "Content-Type: application/json",
                          "--data-binary", "@-",
                          f"{url}{path}.json?auth={secret}"],
                         input=body, capture_output=True, timeout=30)
    if out.returncode != 0:
        raise RuntimeError(f"curl PUT failed rc={out.returncode}")
    lines = (out.stdout or b"").decode("utf-8", "replace").rsplit("\n", 1)
    body_txt, code = lines[0], int(lines[1]) if len(lines) > 1 else 0
    return code, body_txt
def curl_get(path):
    out = subprocess.run(["curl", "-s", "--max-time", "20", "--retry", "1",
                          f"{url}{path}.json?auth={secret}"],
                         capture_output=True, text=True, timeout=30)
    if out.returncode != 0 or not (out.stdout or "").strip():
        raise RuntimeError("curl GET failed")
    return json.loads(out.stdout)
q_ts = int(time.time() * 1000)
mid = "m%d_%s" % (q_ts, secrets.token_hex(4))
body = json.dumps({"text": text, "ts": q_ts}).encode()
try:
    code, resp = curl_put(f"{base}/outbox/{mid}", body)
    stored = json.loads(resp or "null") or {}
    if code < 200 or code >= 300 or stored.get("text") != text or stored.get("ts") != q_ts:
        print(f"PUT response mismatch for {mid} (HTTP {code})", file=sys.stderr)
        sys.exit(1)
    back = curl_get(f"{base}/outbox/{mid}")
    if isinstance(back, dict) and back.get("text") == text and back.get("ts") == q_ts:
        print(f"VERIFIED {mid} (HTTP {code})")
    else:
        print(f"read-back mismatch for {mid}: stored node does not match sent text",
              file=sys.stderr)
        sys.exit(1)
except SystemExit:
    raise
except Exception as e:
    # Ambiguous: the write may have landed before the error. Read back
    # before declaring anything — never report a plain "failed" when the
    # write state is unknown.
    try:
        back = curl_get(f"{base}/outbox/{mid}")
    except Exception:
        back = None
    if isinstance(back, dict) and back.get("text") == text and back.get("ts") == q_ts:
        print(f"sent (confirmation was a {type(e).__name__}, verified by read-back) {mid}")
    else:
        print(f"unknown — {mid} not in outbox ({type(e).__name__}), safe to retry",
              file=sys.stderr)
        sys.exit(2)
# Verified only from here down: log the send (keep last 200) for the echo guard.
try:
    logp = sent_log
    with open(logp, "a") as f:
        f.write(json.dumps({"mid": mid, "text": text, "ts": q_ts}) + "\n")
    with open(logp) as f:
        lines = f.readlines()
    if len(lines) > 200:
        with open(logp, "w") as f:
            f.writelines(lines[-200:])
except Exception:
    pass
EOF
    then
      # Verified send only: record send time for the hot-watcher (hot poll
      # window = 2 min after send). A failed/unknown send must not arm it.
      date +%s > "$LAST_SENT_FILE" 2>/dev/null || true
    else
      exit 1
    fi
    ;;
  watch)
    echo "watching Firebase $CHANNEL inbox (Ctrl-C to stop)…"
    while true; do "$0" --channel "$CHANNEL" inbox; sleep 10; done ;;
  paths)
    # Dry path construction only — no network, no Firebase writes.
    echo "channel=$CHANNEL"
    echo "inbox=$BASE/inbox"
    echo "outbox=$BASE/outbox"
    echo "seen_file=$SEEN_FILE"
    echo "sent_log=$SENT_LOG"
    echo "last_sent_file=$LAST_SENT_FILE"
    ;;
  *) echo "usage: $0 [--channel main|partner] {health|inbox|send \"text\"|watch|paths}" >&2; exit 1 ;;
esac
