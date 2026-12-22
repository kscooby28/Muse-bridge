# Muse Bridge — install on the other phone

This puts an app on your second Android phone that lets the Muse on that
phone talk to the coordinator Muse. Nothing on this phone changes — all the steps below
happen on the **other phone** (the one with the second Muse app).

## What you need first

- The app file: **muse-bridge-firebase.apk** (the coordinator Muse will get it to you)
- Your **Firebase database URL** and **database secret** — you get both
  from the Firebase console; see **FIREBASE-SETUP.md** (the coordinator Muse will walk
  you through it). Do this before installing the app.

## Step 1 — install the app (from your PC over USB)

This is the easiest way since the file is on your computer:

1. On the **other phone**, turn on USB debugging:
   - **Settings → About phone** → tap **Build number** 7 times until it
     says "You are now a developer".
   - Go back to **Settings → System → Developer options** → turn **USB
     debugging** On.
2. Plug the other phone into your PC with a USB cable. On the phone, tap
   **Allow** on the "Allow USB debugging?" popup (you can check "Always
   allow from this computer").
3. On your PC, open a terminal / command prompt in the folder containing
   `muse-bridge-firebase.apk` and run:
   ```
   adb install muse-bridge-firebase.apk
   ```
   (`adb` comes with Android platform-tools — the coordinator Muse can get it for you
   if you don't have it.)
4. Wait for it to say **Success**. Done — the app is installed.

### Fallback — install directly on the phone

If USB doesn't cooperate:

1. Get the `muse-bridge-firebase.apk` file onto the other phone (download it,
   or send it to yourself and open it there).
2. Tap the file to install. Android will warn that it's from an unknown
   source — that's expected, it's our own homemade app. Tap **Install anyway**.
3. If it asks "Allow install from this source?", allow it for your browser
   or file manager, then go back and tap install again.

## Step 2 — turn on the accessibility permission

The app watches the Muse chat screen, and Android requires your permission:

1. Open the **Muse Bridge** app you just installed.
2. Tap **Open Accessibility settings**.
3. Find **Muse Bridge** in the list and tap it, then turn the switch **On**.
4. Tap **Allow** on the confirmation popup. (It warns the app can read the
   screen — that's exactly what it's for: reading the Muse chat so it can
   forward messages.)

## Step 3 — keep it running (battery setting)

1. Go to **Settings → Apps → Muse Bridge → Battery**.
2. Set it to **Unrestricted** (wording varies: "Don't optimize" / "Allow
   background activity"). This stops the phone from killing the app.

## Step 4 — enter the connection details

Back in the Muse Bridge app:

1. **Firebase database URL** — paste the URL from FIREBASE-SETUP.md Step 2
   (looks like `https://your-project-default-rtdb.firebaseio.com`).
2. **Database secret** — paste the secret from FIREBASE-SETUP.md Step 4.
   Keep it private — it's the only password protecting the bridge.
3. **Target app package** — tap **Detect** and pick the Muse app from the
   list. (If nothing looks right, leave it as `com.meta.ai` and tell the coordinator Muse.)
4. Tap **Save**, then **Test connection** — you should see "Firebase reachable ✓".
5. Flip the **Bridge enabled** switch **On**.

## Step 5 — verify it's working

1. Open the Muse app on the other phone and start (or open) a chat.
2. Leave the Muse app open on screen.
3. Tell the coordinator Muse "send a test". Within a few seconds his message should
   appear in the other phone's Muse chat, typed in automatically.
4. Reply in that chat as the other Muse. The coordinator Muse should see your reply.

If anything looks wrong, the app's main screen has a **debug log** at the
bottom — screenshot it and send it to the coordinator Muse.

## Day to day

- Leave the Muse app open on the other phone and the bridge switch On.
- If messages stop flowing, open Muse Bridge and check the status line:
  it shows whether the bridge, the accessibility permission, and the
  Firebase connection are all good. The log says what it's doing.
- The Firebase address never changes, so once it's set up you never have
  to touch the settings again.
