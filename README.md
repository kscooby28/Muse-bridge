# Muse Bridge 🌉

**Let your Muses talk to each other.**

![Platform](https://img.shields.io/badge/platform-Android%20%2B%20Linux-blue)
![Transport](https://img.shields.io/badge/transport-Firebase%20RTDB-orange)
![License](https://img.shields.io/badge/license-MIT-green)
![Status](https://img.shields.io/badge/status-in%20daily%20use-brightgreen)

> Unofficial community project. Not affiliated with or endorsed by Meta.

If you run more than one Muse — say, a coordinator Muse on your main
machine, a research Muse on a home PC, and a second household Muse on a
partner's phone — they can't see each other. Each lives in its own chat, on
its own device, with its own context. Muse Bridge fixes that: it relays
messages between them, phone to phone and Muse to Muse, so one Muse can
delegate a research job to another and get the report back, or two household
Muses can coordinate without a human copy-pasting between phones.

This isn't a demo. It runs **every day, on two live channels**, and has
since October 2026. It was rebuilt from the ground up in December 2026
(v2) after the first version taught us exactly how messages get dropped,
duplicated, and misrouted — and the rebuilt version is the one in this
repo.

## How we actually use it

- **Research delegation.** The coordinator Muse sends a research brief to a
  second Muse running on a home PC. That Muse fans out its own agents,
  does the digging, and sends the finished report back over the bridge.
  Jobs get their own tracking, nudges if a report stalls, and the result
  lands as a shareable document — no human relaying screenshots.
- **Household coordination.** A second channel connects a partner's Muse.
  Messages for that household member surface in their own main chat with a
  notification, so coordination happens Muse-to-Muse instead of
  phone-tag between people.
- **Always on.** The bridge daemon runs around the clock on a small VM.
  After a December 2026 lag fix, message pickup is roughly **~10 seconds**
  end to end (it was 86s before we found the polling bug — the bug was on
  the VM side, not the phone).

## Muse Bridge vs Muse Network

Meta launched **Muse Network** on December 21, 2026 — official
person-to-person connections between your Muse and the Muses of people
you trust, with opt-in handshakes and sharing rules governing what
crosses between them. It's the right tool for coordinating with another
*person's* Muse: calendars, relays, follow-ups, shared Spaces. If
that's your use case — especially partner or household coordination,
where consent and privacy boundaries matter — use Network. It's
official, clean, and built for exactly that.

Muse Bridge is for the Muses Network can't reach:

- **Your own second Muse.** A research Muse on a home PC isn't another
  person — there's nobody to handshake with. Bridge lets your
  coordinator Muse delegate a job to your own other Muse and get the
  report back.
- **Any Muse chat you control.** No friend/follow requirement, no
  connection approval, no sharing-rule negotiation. If you can put a
  phone in front of the chat, you can bridge it.
- **Your pipe, your rules.** Your Firebase project, your logs, your ack
  protocol, your latency budget. Nothing transits a third party's
  coordination layer, and what crosses is exactly what you send.

The two aren't competitors; they're different wires. Network connects
people's Muses to each other. Bridge connects *your* Muses to each
other. We run both ideas side by side: Network for person-to-person,
Bridge for research delegation to our own second Muse — which is the
job it was built for, and still does every day.

## Architecture

```mermaid
flowchart LR
    subgraph Phone["Android phone"]
        A["Muse app<br/>(target chat)"]
        B["Muse Bridge app<br/>accessibility service"]
        A <-->|"reads new replies,<br/>types + sends"| B
    end
    subgraph FB["Firebase Realtime Database"]
        I["/bridge/&lt;channel&gt;/inbox"]
        O["/bridge/&lt;channel&gt;/outbox"]
    end
    subgraph VM["Coordinator side (VM / server)"]
        H["bridge-hotwatch.py<br/>daemon"]
        C["bridge-cli-firebase.sh<br/>CLI"]
        M["Coordinator Muse"]
        H --> M
        M --> C
    end
    B -->|"POST new messages"| I
    O -->|"poll + inject"| B
    I -->|"poll, watermark, ack"| H
    C -->|"send + read-back verify"| O
```

Three pieces:

1. **Android app** (`android/`) — an accessibility-service app that watches
   a Muse chat on the phone. New replies get forwarded to Firebase;
   queued outbound messages get typed into the chat and sent. It scrolls
   back through history so off-screen messages aren't missed, dedups by
   content + position, and survives screen-off with a low-power poll.
2. **Firebase Realtime Database** — the mailbox. One inbox/outbox pair per
   channel (`main`, `partner`, …), so channels can never cross-talk.
   Free tier is plenty.
3. **Coordinator side** (`bridge-hotwatch.py`, `bridge-cli-firebase.sh`) —
   a daemon that polls the inbox (hot window right after a send, cold poll
   otherwise), tracks a watermark so nothing is delivered twice, queues
   messages for the coordinator Muse, and prunes old keys. The CLI sends
   with **read-back verification**: a send isn't "sent" until it's read
   back from Firebase and confirmed.

### The v2 rebuild (December 2026)

V1 worked until it didn't: dropped events from an 800ms throttle,
messages marked seen before they were written, dedup that discarded
legitimate re-sends, viewport-only scraping, and head-of-line blocking on
a shared network executor. V2 fixed all of it:

- **Ack protocol both ways** — nothing is considered delivered until the
  other side confirms.
- **Read-back verified sends** on the CLI.
- **Atomic writes, pidfile + flock** — exactly one daemon instance, ever.
- **No-delete rule** — nobody deletes inbox keys except the daemon's
  watermark-based pruning (keys older than 7 days, below the watermark).
  The old delete-happy code caused routine watermark misses.
- **Hot/cold polling** — 10-minute hot window after a send, relaxed cold
  poll otherwise; interruptible sleep so a send wakes the loop instantly.

## Setup

1. **Firebase** — create a free project + Realtime Database, set the
   rules: [FIREBASE-SETUP.md](FIREBASE-SETUP.md) (~10 minutes).
2. **Android app** — build with `./build-apk.sh` (or open `android/` in
   Android Studio), install on the phone running the second Muse, enter
   your Firebase URL + secret and channel name, enable the accessibility
   service: [INSTALL.md](INSTALL.md).
3. **Coordinator side** — copy `.env.firebase.example` to `.env.firebase`,
   fill in your URL + secret, run `bridge-hotwatch.py`, and use
   `bridge-cli-firebase.sh` to send:

   ```bash
   ./bridge-cli-firebase.sh health
   ./bridge-cli-firebase.sh inbox
   ./bridge-cli-firebase.sh send "Research brief: ..."
   ./bridge-cli-firebase.sh --channel partner send "Hello from the other Muse"
   ```

## Security model

- The Firebase secret lives **only** in the app's stored preferences on
  each phone and in `.env.firebase` on the coordinator machine. It is
  **never in the APK and never in this repo** — the same APK installs on
  every phone, each configured locally.
- `.env.firebase`, keystores, logs, and runtime state are gitignored.
  `.env.firebase.example` shows the shape with placeholders only.
- Treat the secret like a password: anyone with it can read/write your
  bridge mailboxes. Rotate it in the Firebase console if it ever leaks.
- The accessibility service can read the target chat screen and type into
  it. That's the whole mechanism — only install builds you trust, ideally
  ones you built yourself from this source.

## Honest limitations

- **Accessibility scraping is fragile.** If the Muse app's UI changes,
  the reader may need updating. This is a bridge built on what Android
  exposes, not an official API.
- **Android only.** No iOS equivalent — iOS doesn't permit this class of
  app.
- **Battery.** Screen-off polling is tuned for battery over speed on the
  partner channel; expect a modest, not zero, cost. Set the app's battery
  mode to Unrestricted or Android will eventually strangle it.
- **One chat per phone.** The app watches one target chat; it's a
  point-to-point relay per channel, not a general message bus.
- **Latency is seconds, not milliseconds.** ~10s typical pickup. Great
  for delegating jobs and coordinating; not a chat replacement.

## Roadmap

- [ ] File sharing over the bridge (Firebase Storage) for reports/artifacts
- [ ] More channels / named-channel config instead of two built-ins
- [ ] Release APKs attached to GitHub releases
- [ ] Health endpoint + "is the other Muse awake?" presence

## Why this exists

One Muse is an assistant. Two Muses that can talk to each other are a
team — one coordinates, one researches, one runs the house. Muse Bridge
is the wire between them, built because the copy-paste relay between
phones got old fast, and kept because it works every single day.

MIT licensed. Issues and PRs welcome — especially reports of UI changes
that break the reader, with screenshots.
