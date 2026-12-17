# WP14 part B — capturing your Google Play Games data (one time, on the Mac)

The spike needs to see, with your account, how the Play Games profile fetches your games and
achievements. **You do this once in a browser on the Mac.** Nothing here touches the phone, and
nothing writes to your account. Pick route A (cookies, lower risk) first; B (master token) is the
fallback if A can't reach the achievements.

> **HAR files contain secrets.** A `.har` is a full recording of your signed-in requests — cookies,
> tokens, everything. Keep every HAR inside `data/` (it is gitignored), never commit or paste one,
> and delete it when the spike is done. The tools below never read a secret from the command line or
> environment and never print one; they read only from the Mac Keychain or a hidden prompt.

---

## Route A — browser cookies (try this first)

1. In Chrome on the Mac, sign in to your Google account and open
   **https://play.google.com/games/profile** . Confirm you can see your games, play times and
   achievements.
2. Open **DevTools → Network** (⌥⌘I, then the Network tab). Tick **Preserve log**. Clear it.
3. Reload the page, then click into **one game** so its achievements load. Click around the
   achievements so the per-game list is fetched.
4. In the Network tab, right-click any row → **Save all as HAR with content**. Save it as
   `data/gpg-profile.har` in this repo.
5. Let the spike summarise it (offline, no network, no secrets written):

   ```sh
   node tools/gpg-spike.ts har data/gpg-profile.har
   ```

   It prints the `batchexecute` RPC ids and the `googleapis.com` GETs the page made, biggest
   responses first, and writes `data/gpg-spike/requests.json` (ids and payload shapes only — no
   cookies, no tokens). Tell me (the coordinator) which rows look like the **games list**, **last
   played / play time** and **per-game achievements** (the biggest JSON blobs usually), or just
   hand back the printed summary.
6. Put your signed-in cookies into the Keychain so the spike can replay those reads:
   - In DevTools, open the **Network** tab, click the `/games/profile` document request, and under
     **Headers → Request Headers** copy the whole **`cookie:`** value.
   - Store it (hidden prompt; paste, then Enter — it is not echoed and not stored anywhere but the
     Keychain):

     ```sh
     node tools/gpg-spike.ts store cookies
     ```
7. I'll then replay just the chosen reads:

   ```sh
   node tools/gpg-spike.ts web --rpc <id1>,<id2>        # ids from step 5
   ```

   Raw answers land in `data/gpg-spike/run-<time>/`. If this returns your games **and** achievements,
   route A is enough and we're done capturing.

**What to know about route A:** these cookies are a signed-in Google web session. They rotate and
expire (days to a few weeks), and Google may challenge them when the same cookies are used from the
SHIELD's IP. So route A may need re-capturing periodically — acceptable for a spike, noted as a risk
for the live source.

---

## Route B — Android "master token" (only if A lacks achievements)

This is how GHunt reads a profile: a long-lived Android sign-in token, exchanged per-request for a
token scoped to Google's own Play Games app. **Read the risk note in `docs/PLAN.md` first** — a
master token is equivalent to broad access to the whole Google account, so we'd only pick it
deliberately, and it lives only in the Keychain.

1. Get a **one-time `oauth_token`** (starts with `oauth2_4/`). The simplest way is Google's
   "embedded setup" sign-in page in the browser; mxrch's `ghunt_companion` extension automates
   grabbing it, or you can sign in at
   `https://accounts.google.com/EmbeddedSetup` and read the `oauth_token` cookie. It is single-use
   and expires in minutes.
2. Exchange it for a master token (sent once to `android.googleapis.com/auth`; the master token goes
   straight into the Keychain, nothing is printed):

   ```sh
   node tools/gpg-spike.ts master        # hidden prompt for the oauth2_4/... value
   ```
3. Run the read-only profile pull:

   ```sh
   node tools/gpg-spike.ts api                 # players/me + applications/played (all pages)
   node tools/gpg-spike.ts api --achievements  # the above, plus the per-player achievements list
   ```

   Raw answers (games with last-played and play counts, per-game achievement counts, and the
   unlocked achievements with names, descriptions, unlock times and icon URLs) land in
   `data/gpg-spike/run-<time>/`.

If the master token is ever rejected the tool stops with one error and does not retry.

---

## Google Takeout (request this in parallel — it covers the history before the phone app)

At **https://takeout.google.com** , Deselect all, then tick:
- **Google Play Games Services** — the player data: games, achievements and (if present) timestamps.
- **Google Play Store** — installs, library, order history, and Play activity.
- **My Activity** (if offered a product filter, include **Google Play Games** and **Google Play
  Store**) — dated "Played…" / "Installed…" / "Visited…" entries.

Choose a one-time export, `.zip`, and the largest size. When it arrives, unzip it into its own empty
folder under `data/` and tell me the folder — I'll record exactly what it holds (especially whether
achievements carry unlock times, and whether there's any play time / last-played per game).
