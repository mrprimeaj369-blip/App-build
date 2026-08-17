# EY Control Service (companion Android app)

Replaces every `adb shell ...` call your Termux-based `ey_jarvis.py`
was making, with a proper one-time Accessibility permission. No ADB,
no wireless debugging pairing, no cables, ever again.

It exposes a tiny HTTP API on `127.0.0.1:8737` (loopback only — not
reachable from Wi-Fi or any other device) that mirrors the shape of
your old `adb shell uiautomator dump` / `adb shell input tap` calls:

| Endpoint          | Method | Replaces                                   |
|--------------------|--------|---------------------------------------------|
| `/health`          | GET    | (new) quick reachability check              |
| `/screen`           | GET    | `adb shell dumpsys window \| grep mCurrentFocus` |
| `/dump`             | GET    | `adb shell uiautomator dump` + `cat window_dump.xml` |
| `/tap`              | POST   | `adb shell input tap {x} {y}`               |
| `/type`             | POST   | `adb shell input text "..."`                |
| `/screenshot`       | GET    | `adb shell screencap` (Android 11+ only)    |

---

## 1. Build the APK (you do this yourself, once)

**Requirements:** Android Studio (Koala/2024.1 or newer works fine),
or plain `gradle`/`./gradlew` if you prefer the command line. No
special SDKs beyond the standard Android SDK (API 34) it will prompt
you to install.

### Option A — Android Studio (easiest)
1. Open Android Studio → **Open** → select this project folder
   (`ey-control-service/`, the one containing `settings.gradle`).
2. Let Gradle sync (first sync downloads the Android Gradle Plugin —
   needs internet once).
3. Plug in your phone (or use it standalone later — this build step
   itself doesn't need the phone connected), or just build an APK:
   **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Android Studio will show a "locate" link to the built file:
   `app/build/outputs/apk/debug/app-debug.apk`.

### Option B — Command line (needs a PC with the Android SDK)
```bash
cd ey-control-service
./gradlew assembleDebug
# (if gradlew isn't executable: chmod +x gradlew)
```
Output APK lands at:
```
app/build/outputs/apk/debug/app-debug.apk
```

### Option C — GitHub Actions (no PC / no Android Studio needed at all)
This project includes `.github/workflows/build.yml`, which builds the
APK in GitHub's cloud and hands you a download link — useful if you
only have the phone.

1. Create a new **public or private** GitHub repo (any name).
2. Upload this whole `ey-control-service/` folder to it (GitHub's web
   "Add file → Upload files" works fine, or `git push` from a PC).
3. Go to the repo's **Actions** tab. The "Build EY Control Service
   APK" workflow runs automatically on push — or click **Run
   workflow** to trigger it manually.
4. Wait for the green checkmark (~2-3 minutes).
5. Open that run, scroll to **Artifacts**, and download
   `ey-control-service-debug-apk` — it's a zip containing
   `app-debug.apk`.
6. Unzip it (a file manager app can usually do this) and continue
   from Step 2 below (installing it on the phone).

There is no signing step needed for your own device — a debug build
installs fine via `adb install` or by copying the APK to the phone
and opening it (you'll need to allow "install unknown apps" for
whichever app you use to open it, one time).

---

## 2. Install it on your phone

Pick whichever is easiest for you:

- **Via cable, once:** `adb install app-debug.apk` — this is the
  *only* place ADB is still used, purely to sideload the APK. After
  this the app never needs ADB again.
- **Without a cable:** copy `app-debug.apk` to the phone (email it to
  yourself, Google Drive, Termux `termux-setup-storage` + copy, etc.),
  open it with a file manager, tap install. Android will warn about
  "unknown sources" the first time — allow it for that one app.

---

## 3. Turn on the ONE permission (the only manual step, ever)

This is the one-time toggle described in the task — after this,
nothing else is required, forever, until you uninstall the app.

1. Open the **EY Control Service** app you just installed.
2. It shows one screen with a single button: **"Open Accessibility
   Settings."** Tap it.
3. Android opens **Settings → Accessibility**. Scroll to find
   **EY Control Service** in the list of installed apps (it's usually
   near the bottom, sometimes under "Downloaded apps" or "Installed
   apps," depending on your Android version).
4. Tap it, then tap the toggle to turn it **ON**. Android will show a
   confirmation dialog explaining what accessibility services can do
   — tap **Allow** / **OK**.
5. Go back to the EY Control Service app. It should now say:
   **"Status: RUNNING — Local control server listening on
   127.0.0.1:8737."**

That's it. You never have to repeat this, pair anything, or touch
Developer Options / USB debugging again for this to keep working. The
service restarts itself automatically whenever the phone reboots or
the app updates, as long as the toggle stays on.

---

## 4. Wire it into Termux / `ey_jarvis.py`

See the two files delivered alongside this project:
- `ey_accessibility_bridge.py` — the Python module.
- `install_accessibility_bridge.py` — the one-shot, marker-guarded
  insertion script that wires it into `ey_jarvis.py` without you
  hand-editing that file.

Full Termux commands are in the message this project was delivered
with.

---

## Notes on what was intentionally left out

- **No screenshot on Android <11**: `AccessibilityService.takeScreenshot()`
  is an API 30+ API. On older Android, `/screenshot` returns HTTP 501
  and the Python bridge will simply fall back to the original
  ADB-based `shell_out` for that one call (if ADB happens to be
  available) or otherwise report the feature unsupported — everything
  else (`dump`, `tap`, `type`, `screen`) works from Android 8 (API 26)
  up.
- **No network permissions requested at all** — the manifest only
  asks for `FOREGROUND_SERVICE` (to stay alive) and
  `POST_NOTIFICATIONS` (Android 13+ requires this to show the small
  "running" indicator accessibility services must display). The
  HTTP server binds explicitly to the loopback address `127.0.0.1`
  in code — not just by omitting an `INTERNET` permission, but
  structurally: `ServerSocket(port, backlog, InetAddress.getByName("127.0.0.1"))`.
  Do not change that line to bind to `0.0.0.0` or add `INTERNET`
  permission unless you specifically want to expose this over the
  network (not recommended — it has no auth).
