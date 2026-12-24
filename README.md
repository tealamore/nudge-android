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

Each time a pull request is merged, GitHub builds the app and signs it with your key. Every new version then installs over the last one and keeps your chores and settings.

### Once: make your key

1. On your PC, start Docker Desktop, open PowerShell in a folder outside this repository, and run this. It asks you to make up a password.

   ```powershell
   docker run --rm -it -v "${PWD}:/key" -w /key eclipse-temurin:21 keytool -genkeypair -keystore nudge.p12 -storetype PKCS12 -alias nudge -keyalg RSA -keysize 4096 -validity 36500 -dname CN=Nudge
   ```

2. Copy the key as text:

   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("$PWD/nudge.p12")) | Set-Clipboard
   ```

3. On GitHub, open this repository's **Settings > Secrets and variables > Actions**. Add a secret named `SIGNING_KEY` and paste the text. Add another named `SIGNING_PASSWORD` with your password. If something was merged before this, open **Actions**, choose the newest run and **Re-run all jobs**.
4. Clear the copied key from Windows' clipboard history: press **Win + V** and choose **Clear all**.
5. Keep `nudge.p12` and its password somewhere safe, like your password manager. If you lose them, the next version can't install over the one you have.

Anyone who can push a branch to this repository could add a workflow that reads the key. Today that's only you and Claude, so think of this before you give someone else access.

### Each version

1. Merge the pull request and give GitHub a few minutes to build it.
2. On your phone, open this repository's **Releases** page, signed in to GitHub, and download **nudge.apk** from the newest one. **Pre-release** means that it hasn't been through the nightly test on an emulator yet.
3. Open it. The first time, Android asks whether your browser may install apps.
4. When the app opens, allow notifications.

The **Run** button in Android Studio signs with a different key, so use it on an emulator and not on your phone. If you already did, remove that copy first. Its chores go with it.

While the phone is locked, nothing names a chore unless you allow it in the app's settings. If your phone shows notifications in full on its lock screen, the app's say only "Time for a break" or "Time for a check-in", also while you use the phone. Hide sensitive notifications in the phone's own lock screen settings, and they show the whole question once it's unlocked.

## Connect it to your assistant

The app works by itself. Once it's connected, it also asks what your assistant asks, and sends your answers back.

1. On the PC that runs the assistant, install [Tailscale](https://tailscale.com/download) and sign in. Do the same on the phone.
2. In Tailscale's admin page, open **DNS** and choose **Enable HTTPS**. Your PC's Tailscale name then appears in a public list, so rename the PC there first if its name says anything private.
3. On the PC, run `tailscale serve --bg 8420`. It prints an address that starts with `https://`.
4. In the app, open **Settings**, type that address and the app's key, and tap **Save**. The main screen says when it's connected.

If the assistant moves to a server, only the address changes. With no way to reach it, the app saves your answers and sends them in order once it's back.

Your chores for the day then come from the assistant. **Complete** marks one as done, with **Undo** for 30 seconds before Asana hears about it.

The reminders come through the app too: moving laundry along, deadlines, timers, the morning list and plain messages. Each is a notification of its own, with its own buttons. **Start laundry** and **Set a timer** are on the main screen, and what's running shows there with the time it's due. A task opens in Asana when you tap it.

**I'm free** asks for something that fits right now. **Your assistant** at the top opens its own switches: rest, quiet hours, what decides on a nudge, its status, and the last 50 messages. Pull the main screen down to copy Asana again.

### Updates

The app looks for a new version once a day and when you open it, and installs it from your assistant. It waits while a break is ringing or due within 15 minutes, and while you're using the app. Android may ask you to allow Nudge as a source of apps the first time, and shows a silent notification when it needs a tap. **Pause updates**, under **Your assistant**, holds everything where it is.

### Pushes

Without this step everything works, but questions only show when you open the app.

1. At [console.firebase.google.com](https://console.firebase.google.com), create a project. You don't need Google Analytics.
2. Add an Android app to it with the package name `com.tealamore.nudge`.
3. Download `google-services.json` and open it in Notepad. On GitHub, open this repository's **Settings > Secrets and variables > Actions**, add a secret named `FIREBASE_FILE`, and paste the whole file.
4. Under **Actions**, open the newest run on `main` and choose **Re-run all jobs**. Then install the new version from **Releases**.

The assistant needs its own Firebase file to send pushes. A push only says that there's something new. What it is comes straight from the assistant, so Google never sees it.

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
