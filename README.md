# Nudge

Gets you to pause a game for one chore, and asks what's in the way when you can't. An Android app for one person, built for a Pixel 7a. It works on Android 13 and later.

## What it does

1. Tap **I'm starting to play** and pick how long, then which chore.
2. Ten minutes before time is up, a silent note says to find a place to save.
3. When time is up it rings like an alarm, even with the phone locked and asleep: **Doing it**, **Snooze** (15 minutes, then 5), **Not this**, or **I've stopped playing**.
   After 3 rings in a row with no answer it stops, or after 1 in quiet hours or while you rest.
4. **Not this** asks what's blocking you:
   - **I want to shower** or **Another chore first**: do that, then it asks when to do the first chore.
   - **I'm hungry**: quiet for 30 minutes.
   - **I'm tired**: nothing else rings this session.
   - **Not today**: the chore comes back tomorrow, and it checks in after 90 minutes.

A chore that runs by itself, like laundry, is suggested first. Every number is in **Settings**, along with an example of each question.

## Install it on your phone

Everything here is yours to do, because it uses your key, your accounts and your phone. Steps 1 to 5 are on the PC and only needed once.

1. **Make your key.** Start Docker Desktop, open PowerShell in an empty folder and run this. It asks you to make up a password.

   ```powershell
   docker run --rm -it -v "${PWD}:/key" -w /key eclipse-temurin:21 keytool -genkeypair -keystore nudge.p12 -storetype PKCS12 -alias nudge -keyalg RSA -keysize 4096 -validity 36500 -dname CN=Nudge
   ```

2. **Copy it as text:**

   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("$PWD/nudge.p12")) | Set-Clipboard
   ```

3. **Give it to GitHub,** in a place that only `main` can use. In this repository, open **Settings > Environments** and make one named `signing`, or open it if it's there. Under **Deployment branches and tags**, choose **Selected branches and tags** and add the branch `main`. Then add two **environment secrets**: `SIGNING_KEY`, where you paste, and `SIGNING_PASSWORD` with the password. Don't put them under **Secrets and variables**, because every branch can read what's there.
4. **Put it away.** Keep `nudge.p12` and its password in your password manager. Without them, a new version can't install over the old one. Then press **Win + V** and choose **Clear all**.
5. **Build it.** Open **Actions > Build and test**, choose **Run workflow**, and run it on `main`.
6. **On your phone,** open this repository's **Releases** page and download **nudge.apk** from the newest one.
7. **Open the file** and allow your browser to install apps when Android asks. Google may offer to scan it first, because it isn't from the Play Store.
8. **Open Nudge** and allow notifications. If it shows anything in red at the top, tap **Fix** beside it.

It works by itself now: add a chore, which stays on this phone, tap **I'm starting to play**, and it rings.

Every merge makes a new release, and it installs over the last one. **Pre-release** means that it hasn't been through the nightly test on an emulator yet. The **Run** button in Android Studio signs with another key, so don't use it on your phone. If you did, remove that copy first. Its chores go with it.

Whatever is merged into `main` is signed with your key and installed like your own code. So before you merge something from a person you don't know, read all of it, and think of this too before you let someone else push here.

While the phone is locked, nothing names a chore unless you allow it in the app's settings. If your phone shows notifications in full on its lock screen, the app's say only "Time for a break" or "Time for a check-in", also while you use the phone. Hide sensitive notifications in the phone's own lock screen settings, and they show the whole question once it's unlocked.

## Connect it to your assistant

The app works by itself. Once it's connected, it also asks what your assistant asks, and sends your answers back.

Yours to do, with the assistant already running on the PC:

1. **Tailscale on both.** Install [Tailscale](https://tailscale.com/download) on the PC and the phone, and sign in with the same account.
2. **Name the PC.** In Tailscale's admin page, open **Machines** and give the PC a plain name like `home`. The next step puts that name on a public list.
3. **Turn on https.** Open **DNS** there and choose **Enable HTTPS**.
4. **Share the port.** On the PC, run `tailscale serve --bg 8420`. It prints an address that starts with `https://`.
5. **Let the assistant answer to it.** In the assistant's `.env`, set `API_HOSTS` to that address without `https://` or a slash, like `home.example.ts.net`. In its folder, run `docker compose up -d`, or `python -m updater restart` if its updater is installed.
6. **Make the app's key.** In the same folder, run this. It shows the key once.

   ```powershell
   docker compose exec assistant python -m assistant.keys new app phone
   ```

7. **On the phone,** open **Settings** in Nudge, type the address and the key, and tap **Save**. The main screen says when it's connected, or what's still in the way. To avoid typing the key, save it in your password manager and paste it.

If the assistant moves to a server, only the address changes. With no way to reach it, the app saves your answers and what you add, and sends them in order once it's back. A break it planned for a game still rings, because the phone has an alarm of its own for that.

Your chores for the day then come from the assistant. **Start** says that you're doing one, so nothing else nudges you meanwhile, and it turns into **Done**. If you take much longer than planned, your assistant asks whether you're still on it. The **✓** beside it is for one you've done already. Either way there's an **Undo** for 30 seconds before Asana hears about it. Blocked tasks can only be completed. They and ones with no time estimate are on the list too, but a break never asks for one.

What you add in the app goes to Asana too, due on the day it gets there. Until then it says "not in Asana yet". With no minutes, it's on your list but a break never asks for it. To change or delete it, tap it and do that in Asana. Chores you added before connecting stay under **Only on this phone**, and come back the next day as before. If your assistant can't add something, because it's an older version or Asana refuses, the app says so and keeps it there. If you take the address out, what still waits moves there too.

The reminders come through the app too: moving laundry along, deadlines, timers, the morning list and plain messages. Each is a notification of its own, with its own buttons. **Start laundry** and **Set a timer** are on the main screen, and what's running shows there with the time it's due. **Update** beside a load says what you did with it, without waiting for its reminder. A new load can start as soon as the washer is free, also while the last one is in the dryer or waits to be put away. A task opens in Asana when you tap it.

**I'm free** asks for something that fits right now. **Your assistant** at the top opens its own switches: rest, quiet hours, what decides on a nudge, its status, and the last 50 messages. Pull the main screen down to copy Asana again.

**Dismiss** is on every question. It closes it without an answer: nothing counts as done, moved or turned down, and nothing else is asked in its place. The task stays on your list. Laundry stays where it was, and your assistant reminds you once more 2 hours later. In a game, the next break is 90 minutes away. Dismiss the app's own "How long will you play?", without the assistant, and nothing rings for that game.

### Home

Under **Settings > Home**, tap **I'm home now** while you're there. From then on, what's done at home isn't suggested while you're out, and is marked "for when you're home" on your list. Your assistant's README says which tasks those are, and how to mark one.

Android asks for your location twice: first the precise one, while you use the app, and then **Allow all the time**, because leaving and coming back happen while the app is closed. Google Play services does the watching for all your apps together, so this hardly uses any battery. It usually notices within a few minutes. With location off, or if the phone can't tell for another reason, everything is suggested as usual.

A timer or laundry that you started at home doesn't go off while you're out. It does once you're back.

While it thinks you're out, the app says so at the top, with **I'm home** for when that's wrong. It also looks again every few hours, and when you open the app.

Your assistant hears "home" or "out", since when, and nothing more. **Forget where home is** ends it.

### In the car

Under **Settings > In the car**, tap **Keep quiet in the car** and allow your physical activity when Android asks. From then on, nothing in this app makes a sound while you're in a moving car, not even a ring, and your assistant sends nothing until you've stopped. What came up meanwhile then shows all at once: one of them with a sound, the rest quietly, and no alarm.

Google Play services works it out from the phone's motion sensors, for all your apps together. It can take a minute or more to notice that you got in or out. It can't tell driving from riding along, so a bus or a train counts too. The app says so at the top, with **I'm not driving** for when you want to hear from it anyway.

If Android misses that you got out, it's over when you start walking, after 10 minutes at home if you've set that, when you take back the permission, and after 4 hours in any case. Walking around inside a bus or a train counts as getting out too, and sounds may then stay on for the rest of that ride.

Your assistant hears that you're riding or not, since when, and nothing more. An older assistant can't wait, but the phone keeps quiet all the same.

### Updates

The app looks for a new version once a day and when you open it, and installs it from your assistant. It waits while a break is ringing or due within 15 minutes, and while you're using the app. Android may ask you to allow Nudge as a source of apps the first time, and shows a silent notification when it needs a tap. **Pause updates**, under **Your assistant**, holds everything where it is.

### Pushes

Your list, **Start** and **Done**, laundry, timers and **I'm free** work without this. For the assistant to ask or remind you by itself, it has to be able to wake your phone. Until then it doesn't nudge you, ask how long you'll play or watch, or send the morning list, and its reminders wait in the app until you open it. The app's own break timer still rings.

These are yours too, because the project belongs to your Google account:

1. At [console.firebase.google.com](https://console.firebase.google.com), create a project. You don't need Google Analytics.
2. Add an Android app to it with the package name `com.tealamore.nudge`.
3. Download `google-services.json` and open it in Notepad. On GitHub, open this repository's **Settings > Secrets and variables > Actions**, add a secret named `FIREBASE_FILE`, and paste the whole file.
4. Under **Actions > Build and test**, choose **Run workflow**, and run it on `main`. Then install the new version from **Releases**.
5. The assistant needs a Firebase key of its own to send pushes. "Your phone" in its README says how.

A push only says that there's something new. What it is comes straight from the assistant, so Google never sees it.

## How it's built

| Folder | What's in it |
| :--- | :--- |
| `contract` | The shapes of questions and answers, from the spec's contract. |
| `breaks` | The break timer's rules. No clock and no Android, so whole sessions can be tested in a moment. |
| `assistant` | The calls to the assistant, and what still has to be sent to it. No Android. |
| `data` | Settings, and saving things as files. |
| `phone` | Alarms, notifications and what happens after a restart. |
| `ui` | The four screens: main, question, settings and the assistant's switches. |

The ring uses `setAlarmClock()`, the way a clock app does. The sound comes from the notification itself, so it keeps ringing even if Android stops the app.

A push isn't trusted with anything: whatever it says, the app asks the assistant what's current. So a late push can't bring back an old question.

**Limits:** after a restart, Android starts the app only once the phone has been unlocked, so a break can't ring before that. A ring more than 5 minutes late, because the phone was off, is dropped.

## Security

- The app only talks to the address in Settings, and only over https. It doesn't follow redirects, so the key can't be sent elsewhere.
- The key is encrypted with one that can't leave the phone (Android Keystore). It's never shown again, logged or put in a screenshot.
- Where home is stays on the phone, encrypted the same way. It's never shown, logged or sent, and neither is where you are. Without **I'm home now**, the app doesn't ask for your location at all.
- Whether you're in a car comes from Android's physical activity permission. The app doesn't ask for it until you tap **Keep quiet in the car**, and keeps only the last ride.
- Nothing is backed up or copied to a new phone.
- An update only installs if it's exactly the build that the assistant offered, it's newer, and it's signed with your key. Android checks the key itself.
- Other apps can only open the main screen. They can't answer a question or set off an alarm.
- Libraries and build actions are pinned to exact versions, and each build looks up known security holes in the libraries.

## Tests

```bash
./gradlew testDebugUnitTest lintDebug
```

Those are the rules, the screens and the alarms, run without a phone. GitHub runs them for each pull request and each merge.

They use a stand-in for the assistant, and check it against replies recorded from the real one. When the assistant's replies change, record them again with `tools/record_replies.py`.

Once a night, if anything changed on main, GitHub also installs the app on an emulator and uses it like a person would. If that fails, the commit gets a red X and its release says so. To start it yourself, on any branch, open **Actions > Emulator, nightly** and choose **Run workflow**. To do the same with an emulator of your own:

```bash
python3 tools/device_test.py app/build/outputs/apk/debug/app-debug.apk
```

It erases the app's data, so it refuses to run on a real phone.

To try the app with a stand-in for the assistant, run `python3 tools/fake_assistant.py --key any-key`. In a debug build on an emulator, its address is `http://10.0.2.2:8420`.
