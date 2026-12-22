# Muse Bridge — Firebase setup (do this once, in your browser)

The bridge app and the coordinator Muse talk to each other through a free Firebase
database — think of it as a shared mailbox on the internet. Nothing runs
on your phones besides the bridge app itself, and there's no VPN involved,
so your notifications are untouched.

You only do this once. Takes about 10 minutes.

## Step 1 — create the project

1. Go to **https://console.firebase.google.com** and sign in with your
   Google account.
2. Click **Add project** (or "Create a project").
3. Name it `muse-bridge` (the name doesn't matter, it's just a label).
4. When it asks about Google Analytics: **turn it off** — we don't need it.
5. Click **Create project**, wait for it to finish, then **Continue**.

## Step 2 — create the database

1. In the left-hand menu, click **Build**, then **Realtime Database**.
   (If you don't see "Build", look for "Realtime Database" directly.)
2. Click **Create Database**.
3. Pick a location — **United States** is fine.
4. When it asks about security rules, choose **Start in locked mode**.
   (We'll paste our own rules in the next step.)
5. Click **Enable**.

After it's created, you'll see the database page. Near the top there's a
URL that looks like:

```
https://your-project-default-rtdb.firebaseio.com
```

**Copy this URL** — you'll paste it into the bridge app later. (Yours will
look slightly different depending on the project name and region; that's
fine, just copy exactly what it shows.)

## Step 3 — set the security rules

1. On the Realtime Database page, click the **Rules** tab.
2. Delete everything in the editor and paste exactly this:

```json
{
  "rules": {
    "bridge": {
      ".read": "auth != null",
      ".write": "auth != null"
    }
  }
}
```

3. Click **Publish**.

What this means: only someone with the secret password (next step) can
read or write the bridge's messages. Nobody else on the internet can see
or touch them.

## Step 4 — get the database secret

1. Click the **gear icon** (⚙️) next to "Project Overview" in the top-left,
   then **Project settings**.
2. Click the **Service accounts** tab.
3. Scroll down to **Database secrets**. (If you don't see this section,
   make sure Step 2's database is actually created — it only appears
   after that.)
4. Click **Reveal** next to the secret and **copy** the long random string.

**Keep this secret private.** Anyone with your database URL *and* this
secret can read and send bridge messages. Don't post it anywhere or send
it to anyone except pasting it into the bridge app.

## Step 5 — put them in the bridge app

1. Open the **Muse Bridge** app on the other phone.
2. **Firebase database URL** → paste the URL from Step 2.
3. **Database secret** → paste the secret from Step 4.
4. Tap **Save**, then **Test connection** — you should see
   "Firebase reachable ✓".
5. Flip **Bridge enabled** ON.

Done. Tell the coordinator Muse you're set up and give the coordinator the same URL and secret
(he needs them to talk to the same mailbox) — then say "send a test".

## If something goes wrong

- **Test connection fails with HTTP 401**: the secret is wrong or got an
  extra space when pasting. Re-copy it from the console.
- **Test connection fails with HTTP 403/404**: the database URL is wrong —
  copy it exactly from the Realtime Database page (Step 2).
- **No "Database secrets" section**: the database wasn't created yet —
  go back and finish Step 2 first.
- Anything else: screenshot the bridge app's debug log (bottom of its
  main screen) and send it to the coordinator Muse.
