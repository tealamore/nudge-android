# Nudge

Gets you to pause a game for one chore, and asks what's in the way when you can't. An Android app for one person, built for a Pixel 7a. It works on Android 13 and later.

## What it does

1. Tap **I'm starting to play** and pick how long, then which chore.
2. Ten minutes before time is up, a silent note says to find a place to save.
3. When time is up it rings like an alarm, even with the phone locked and asleep: **Doing it**, **Snooze** (15 minutes, then 5), **Not this**, or **I've stopped playing**.
4. **Not this** asks what's blocking you:
   - **I want to shower** or **Another chore first**: do that, then it asks when to do the first chore.
   - **I'm hungry**: quiet for 30 minutes.
   - **I'm tired**: nothing else rings this session.
   - **Not today**: the chore comes back tomorrow, and it checks in after 90 minutes.

A chore that runs by itself, like laundry, is suggested first. Every number is in **Settings**, along with an example of each question.

## Try it on your phone

You need [Android Studio](https://developer.android.com/studio) and a USB cable.

1. In Android Studio, choose **File > New > Project from Version Control** and paste this repository's address. Pick the branch you want at the bottom right.
2. On the phone, open **Settings > About phone** and tap **Build number** seven times. Then turn on **Settings > System > Developer options > USB debugging**.
3. Plug the phone in and allow the computer on its screen.
4. Press the green **Run** button.
5. When the app opens, allow notifications. Then turn **USB debugging** off again.

This is a test copy, signed with a key that Android Studio made on your PC. A signed version can't install over it, so you'd remove this one first, and its chores with it.

While the phone is locked, nothing names a chore unless you allow it in the app's settings. If your phone shows notifications in full on its lock screen, the app's say only "Time for a break" or "Time for a check-in", also while you use the phone. Hide sensitive notifications in the phone's own lock screen settings, and they show the whole question once it's unlocked.

## How it's built

| Folder | What's in it |
| :--- | :--- |
| `contract` | The shapes of questions and answers, from the spec's contract. |
| `breaks` | The break timer's rules. No clock and no Android, so whole sessions can be tested in a moment. |
| `data` | Settings, and saving things as files. |
| `phone` | Alarms, notifications and what happens after a restart. |
| `ui` | The three screens: main, question and settings. |

The ring uses `setAlarmClock()`, the way a clock app does. The sound comes from the notification itself, so it keeps ringing even if Android stops the app.

**Limits:** after a restart, Android starts the app only once the phone has been unlocked, so a break can't ring before that. A ring more than 5 minutes late, because the phone was off, is dropped.

## Security

- Nothing is backed up or copied to a new phone.
- Other apps can only open the main screen. They can't answer a question or set off an alarm.
- Libraries and build actions are pinned to exact versions, and each build looks up known security holes in the libraries.

## Tests

```bash
./gradlew testDebugUnitTest lintDebug
```

Those are the rules, the screens and the alarms, run without a phone. GitHub also installs the app on an emulator and uses it like a person would. To do the same with an emulator of your own:

```bash
python3 tools/device_test.py app/build/outputs/apk/debug/app-debug.apk
```

It erases the app's data, so it refuses to run on a real phone.
