#!/usr/bin/env python3
"""Uses the installed app like a person would, on an emulator, and checks what Android really does.

    python3 tools/device_test.py app/build/outputs/apk/debug/app-debug.apk

Names of tests after it run only those.

It installs a fresh copy, taps through the real screens, then locks the phone, puts it into deep
sleep, restarts it and takes permissions away. It wipes the app's data and changes the lock screen
and time zone, so it refuses to run on a real phone.
"""
import calendar
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import fake_assistant  # noqa: E402

APP = "com.tealamore.nudge"
PIN = "1234"
SHOTS = "device-screenshots"
KEY = "device-test-key-4711"
PORT = 8420
# A newer build to update to, as NEWER_BUILD=8:app-newer.apk
NEWER = os.environ["NEWER_BUILD"].split(":") if "NEWER_BUILD" in os.environ else None


def adb(*args, check=True, timeout=120):
    done = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and done.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {done.stdout}{done.stderr}")
    return done.stdout


def sh(command, check=True):
    return adb("shell", command, check=check)


def middle(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    return f"{(left + right) // 2} {(top + bottom) // 2}"


def others_hang(found):
    """On a slow computer Android's own apps can hang after boot. That isn't what's tested here."""
    hangs = [n.get("text") for n in found if "isn't responding" in n.get("text", "")]
    if not hangs or any("Nudge" in text for text in hangs):
        return False
    print("   ", hangs[0], flush=True)
    for node in found:
        if node.get("text") == "Wait":
            sh(f"input tap {middle(node)}")
    return True


def nodes():
    """Everything on screen with text on it."""
    for _ in range(8):
        out = adb("exec-out", "uiautomator dump /dev/tty", check=False)
        start, end = out.find("<?xml"), out.rfind("</hierarchy>")
        if start >= 0 and end > 0:
            found = list(ET.fromstring(out[start:end + len("</hierarchy>")]).iter("node"))
            if not others_hang(found):
                return found
        time.sleep(1)
    print("    The screen can't be read:", out[-200:])
    return []


def texts():
    return [t for n in nodes() for t in (n.get("text"), n.get("content-desc")) if t]


def find(text, wait=20):
    until = time.time() + wait
    while time.time() < until:
        for node in nodes():
            if text in (node.get("text"), node.get("content-desc"), node.get("hint")):
                return node
        time.sleep(0.5)
    raise AssertionError(f'"{text}" is not on screen. On screen: {texts()}')


def find_starting(start, wait=20):
    until = time.time() + wait
    while time.time() < until:
        for text in texts():
            if text.startswith(start):
                return text
        time.sleep(0.5)
    raise AssertionError(f'Nothing on screen starts with "{start}": {texts()}')


def tap(text, wait=20):
    sh(f"input tap {middle(find(text, wait))}")
    time.sleep(1)


def type_into(node_text, value):
    # It may have to be scrolled to, and with the keyboard up there's hardly any room for that.
    width, height = map(int, re.findall(r"(\d+)x(\d+)", sh("wm size"))[-1])
    for _ in range(6):
        if any(node_text in (n.get("text"), n.get("content-desc"), n.get("hint")) for n in nodes()):
            break
        if "mInputShown=true" in sh("dumpsys input_method"):
            sh("input keyevent KEYCODE_BACK")   # only puts the keyboard away
            time.sleep(1)
        else:
            sh(f"input swipe {width // 2} {height * 6 // 10} {width // 2} {height * 4 // 10} 400")
    tap(node_text)
    sh("input keyevent KEYCODE_MOVE_END " + "KEYCODE_DEL " * 5)
    sh(f"input text '{value}'")
    time.sleep(0.5)


def picture(name):
    subprocess.run(["mkdir", "-p", SHOTS], check=True)
    with open(f"{SHOTS}/{name}.png", "wb") as file:
        file.write(subprocess.run(["adb", "exec-out", "screencap -p"], capture_output=True).stdout)


def open_app():
    sh(f"am start -W -n {APP}/.ui.MainActivity")
    time.sleep(1)


def connect():
    """Types the stand-in's address and key, unless they're still there from an earlier test."""
    open_app()
    tap("Settings")
    if "Key (saved, type a new one to replace it)" in texts():
        sh("input keyevent KEYCODE_BACK")
        time.sleep(1)
    else:
        type_into("Address", f"http://10.0.2.2:{PORT}")
        type_into("Key", KEY)
        tap("Save")
        time.sleep(1)
        # The chore typed in an earlier test keeps the keyboard's place, which scrolls the top out of sight.
        sh(f"am force-stop {APP}")
        open_app()


def become_root():
    """Lets adb act as the system. The connection drops for a moment, and sometimes on the first try."""
    for _ in range(5):
        adb("root", check=False)
        time.sleep(3)
        adb("wait-for-device")
        if sh("id -u", check=False).strip() == "0":
            return
    raise AssertionError("adb can't become root")


def stop_being_root():
    for _ in range(5):
        adb("unroot", check=False)
        time.sleep(3)
        adb("wait-for-device")
        if sh("id -u", check=False).strip() not in ("0", ""):
            return
    raise AssertionError("adb is still root, which would hide what other apps can't do")


def phone_time():
    return float(sh("date +%s.%N").strip()[:14])


def ring_alarm():
    """When the app's alarm clock is due, in milliseconds since 1970, or None."""
    dump = sh("dumpsys alarm")
    if f"{APP}.RING" not in dump:
        return None
    match = re.search(r"Next alarm clock information:.*?time:(\d{13})", dump, re.S)
    return int(match.group(1)) if match else None


def notifications():
    """The app's notifications that are up right now, as Android describes them."""
    # Right after a restart this can break off halfway, so an incomplete answer is asked for again.
    for _ in range(5):
        dump = sh("dumpsys notification --noredact", check=False)
        if "mArchive" in dump:
            break
        time.sleep(1)
    return [block for block in dump.split("mArchive")[0].split("NotificationRecord(")[1:] if f"pkg={APP}" in block]


def ringing():
    return any("category=alarm" in block and "INSISTENT" in block for block in notifications())


def alarm_sounds():
    """Whether Android is playing something as an alarm right now."""
    return any("USAGE_ALARM" in line and "state:started" in line for line in sh("dumpsys audio").splitlines())


def notification_showing(text):
    return any(text in block for block in notifications())


def on_top():
    dump = sh("dumpsys activity activities")
    match = re.search(r"(?:topResumedActivity|mTopResumedActivity|ResumedActivity)[=:].*", dump)
    return match.group(0) if match else ""


def awake():
    return "mWakefulness=Awake" in sh("dumpsys power")


def wait_until(check, seconds, what):
    until = time.time() + seconds
    while time.time() < until:
        if check():
            return time.time()
        time.sleep(0.5)
    raise AssertionError(f"Waited {seconds} seconds and it never happened: {what}")


def lock():
    sh("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    assert not awake(), "The screen should be off"


def locked():
    return bool(re.search(r"keyguardshowing=true", sh("dumpsys activity activities"), re.I)) or "Lock screen" in texts()


def deeply_asleep():
    said, state = sh("dumpsys deviceidle force-idle deep").strip(), sh("dumpsys deviceidle get deep").strip()
    print(f"    {said}. State: {state}")
    return state == "IDLE"


def unlock():
    for _ in range(6):
        sh("input keyevent KEYCODE_WAKEUP")
        sh("wm dismiss-keyguard", check=False)
        time.sleep(2)
        if not locked():
            return
        # Android asks for the PIN now.
        sh(f"input text {PIN}")
        sh("input keyevent KEYCODE_ENTER")
        time.sleep(2)
    raise AssertionError(f"The phone stays locked: {texts()}")


def processor_time():
    """Time in use and time in all, since the phone started."""
    times = [int(n) for n in sh("head -1 /proc/stat").split()[1:9]]
    return sum(times) - times[3] - times[4], sum(times)


def wait_for_boot():
    adb("wait-for-device", timeout=300)
    wait_until(lambda: sh("getprop sys.boot_completed", check=False).strip() == "1", 300, "the phone starts up")
    make_it_light()
    # Everything starts at once after boot, and on a small computer that can take minutes.
    started = time.time()
    busy = 1
    while time.time() - started < 240 and busy > 0.5:
        before = processor_time()
        time.sleep(10)
        used, total = (new - old for old, new in zip(before, processor_time()))
        busy = used / total
    print(f"    settled after {time.time() - started:.0f} seconds, processor {busy:.0%} busy")


def hide_sensitive(hide):
    """The phone's own setting for what its lock screen shows of a notification."""
    sh(f"settings put secure lock_screen_allow_private_notifications {0 if hide else 1}")


def make_it_light():
    """The same screen as a Pixel 7a with a quarter of the pixels to draw, and nothing in the way."""
    sh("wm size 540x1200")
    sh("wm density 210")
    sh("settings put global hide_error_dialogs 1")
    for scale in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        sh(f"settings put global {scale} 0")
    sh("settings put secure show_ime_with_hard_keyboard 0")
    hide_sensitive(True)


def play(plan="1 min", chore="Laundry, 10 min"):
    open_app()
    tap("I'm starting to play")
    tap(plan)
    started = phone_time()
    tap(chore)
    return started


# ---- The tests, in order. Each leaves nothing running. ----

def first_run():
    """A first start asks for notifications, then everything it needs is on."""
    open_app()
    picture("1-first-run")
    tap("Allow")
    find("No break planned")
    assert "Fix" not in texts(), f"Something is off that should be on: {texts()}"
    type_into("Chore", "Laundry")
    type_into("Min", "10")
    tap("Add")
    find("Laundry, 10 min")
    tap("Settings")
    type_into("60", "1")
    type_into("120", "5")
    picture("2-settings")
    tap("Save")
    picture("3-main")


def rings_on_a_locked_sleeping_phone():
    """The app isn't running, the phone is locked with a PIN and forced into deep sleep."""
    sh(f"locksettings set-pin {PIN}")
    # The harder case for privacy: this phone shows notifications in full while it's locked.
    hide_sensitive(False)
    started = play("5 min")
    sh("input keyevent KEYCODE_HOME")
    lock()
    # Only the app's process, as Android does when it needs the memory. The alarm has to start it.
    wait_until(lambda: not sh(f"am kill {APP}; pidof {APP}", check=False).strip(), 20, "the app isn't running")
    sh("dumpsys battery unplug")
    # Android stays out of deep sleep when an alarm clock is due within 30 minutes. This turns that
    # off. Android still wakes a few minutes before an alarm clock, which can't be turned off.
    sh("settings put global device_idle_constants min_time_to_alarm=1000")
    wait_until(deeply_asleep, 20, "the phone goes into deep sleep")
    wait_until(ringing, 330, "it rings after deep sleep")
    late = phone_time() - (started + 300)
    print(f"    rang about {late:.0f} seconds after it was due")
    assert -3 < late < 15, f"It rang {late:.0f} seconds off"
    wait_until(awake, 10, "the screen turns on")
    wait_until(lambda: "QuestionActivity" in on_top(), 10, "the ring screen opens over the lock screen")
    try:
        wait_until(alarm_sounds, 15, "the alarm sound plays")
    except AssertionError:
        print("    sound:", sh("settings get system alarm_alert").strip(), sh("dumpsys audio | grep -i 'usage=USAGE_' | tail -8"))
        raise
    picture("4-ringing-locked")
    seen = texts()
    assert any("Time for a break" in t for t in seen), seen
    assert not any("Laundry" in t for t in seen), f"The lock screen shows the chore: {seen}"
    tap("Doing it")
    wait_until(lambda: not ringing(), 5, "Doing it stops the ring")
    assert notification_showing("Time for a check-in")
    assert not notification_showing("Laundry"), f"A notification names the chore: {notifications()}"
    hide_sensitive(True)
    sh("dumpsys deviceidle unforce")
    sh("dumpsys battery reset")
    sh("settings delete global device_idle_constants")
    unlock()
    open_app()
    tap("Answer")
    tap("Stop for now")
    tap("I've stopped")
    find("I'm starting to play")


def snoozes_from_the_notification_while_in_use():
    """With the phone in use the ring is a notification, and its buttons work twice in a row."""
    open_app()
    tap("I'm starting to play")
    tap("1 min")
    type_into("Or type one", "Water plants")
    tap("Use what I typed")
    sh("input keyevent KEYCODE_HOME")
    wait_until(ringing, 90, "it rings while the phone is in use")
    sh("cmd statusbar expand-notifications")
    time.sleep(2)
    picture("5-ringing-in-use")
    tap("Snooze 15 min")
    wait_until(lambda: not ringing(), 5, "Snooze stops the ring")
    sh("cmd statusbar collapse")
    open_app()
    assert any("Next break at" in t and "Water plants" in t for t in texts()), texts()
    tap("I've stopped playing")


def keeps_the_alarm_through_a_time_zone_change():
    open_app()
    tap("I'm starting to play")
    tap("5 min")
    before = ring_alarm()
    assert before, "No alarm is set"
    was = sh("getprop persist.sys.timezone").strip() or "GMT"
    sh("cmd alarm set-timezone Asia/Tokyo")
    time.sleep(3)
    after = ring_alarm()
    zone = sh("getprop persist.sys.timezone").strip()
    sh(f"cmd alarm set-timezone {was}")
    print(f"    {was} {before} -> {zone} {after}")
    assert zone == "Asia/Tokyo" and after == before, "The alarm moved with the time zone"
    open_app()
    tap("Answer")
    tap("Laundry, 10 min")
    tap("I've stopped playing")


def rings_after_a_restart():
    """A restart wipes every alarm. The app sets its own again."""
    started = play()
    sh("input keyevent KEYCODE_HOME")
    adb("reboot")
    adb("wait-for-disconnect")
    wait_for_boot()
    unlock()
    wait_until(lambda: ring_alarm() or ringing(), 60, "the alarm is set again after a restart")
    late = phone_time() - (started + 60)
    print(f"    back {late:.0f} seconds after the ring was due")
    wait_until(ringing, 90, "it rings after a restart")
    picture("6-after-restart")
    open_app()
    tap("Answer")
    find("Pause for this, then come back: Laundry")
    tap("I've stopped playing")


def asks_what_the_assistant_asks():
    """Over real HTTP: connects, answers, loses the assistant, and catches up when it's back."""
    fake, stop = fake_assistant.serve(PORT, KEY)
    try:
        connect()
        find("Connected to your assistant. Pushes aren't set up in this build, so it can't nudge you, and its reminders wait here until you open the app.")
        find("Nothing crossed off since 6:30. Study for 30 minutes?")
        picture("7-assistant-question")
        assert notification_showing("Nothing crossed off since 6:30")
        tap("Answer")
        tap("Not this")
        find("What's blocking you?")
        assert fake.answers == ["not_this"], fake.answers
    finally:
        stop()
    tap("I'm hungry")
    open_app()
    find_starting("Can't reach your assistant right now. 1 thing you did is saved and goes once it's back.")
    picture("8-answer-saved")
    sh(f"am force-stop {APP}")

    # The same assistant, back on the same port with what it knew.
    server = fake_assistant.ThreadingHTTPServer(("127.0.0.1", PORT), fake_assistant.handler(fake))
    fake_assistant.threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        open_app()
        find("Connected to your assistant. Pushes aren't set up in this build, so it can't nudge you, and its reminders wait here until you open the app.")
        assert fake.answers == ["not_this", "hungry"], fake.answers
        # The way out of "What's blocking you?", back to the main screen with nothing left to answer.
        fake.ask(fake_assistant.blocked_by())
        sh("input keyevent KEYCODE_HOME")
        open_app()
        tap("Answer")
        find("What's blocking you?")
        picture("7b-can-be-dismissed")
        tap("Dismiss")
        wait_until(lambda: fake.answers[-1] == "dismiss", 10, "the assistant hears that it's dismissed")
        find("I'm starting to play")
        assert "What's blocking you?" not in texts() and not notification_showing("What's blocking you?"), texts()
    finally:
        server.shutdown()
        server.server_close()


def rings_for_the_assistants_plan_with_the_pc_off():
    """The assistant plans a break and goes away. The phone still rings, with the app not running."""
    fake, stop = fake_assistant.serve(PORT, KEY)
    try:
        fake.questions.clear()
        fake.plan_break(100)
        ring_id = fake.session["ring_question_id"]
        connect()
        find_starting("Next break at")
        assert "I'm starting to play" not in texts(), texts()
        picture("15-planned-by-the-assistant")
        assert ring_alarm() is not None, "No alarm is set for it"
    finally:
        stop()
    sh("input keyevent KEYCODE_HOME")
    wait_until(lambda: not sh(f"am kill {APP}; pidof {APP}", check=False).strip(), 20, "the app isn't running")
    wait_until(ringing, 130, "it rings without the assistant")
    print(f"    rang {phone_time() - calendar.timegm(time.strptime(fake.session['ring_at'], '%Y-%m-%dT%H:%M:%SZ')):.0f}"
          " seconds after it was due")
    assert notification_showing("Pause for Laundry, then come back.")
    open_app()
    tap("Answer")
    picture("16-ringing-without-the-assistant")
    assert "Not this" not in texts(), texts()
    # The assistant is back, and the game is over.
    fake.ask({**fake_assistant.question("time_up", "Pause for Laundry, then come back.", [("doing", "Doing it")]),
              "id": ring_id})
    tap("I've stopped")
    fake.session = None
    wait_until(lambda: not ringing(), 5, "I've stopped stops the ring")
    find("I'm starting to play")
    server = fake_assistant.ThreadingHTTPServer(("127.0.0.1", PORT), fake_assistant.handler(fake))
    fake_assistant.threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        open_app()
        wait_until(lambda: fake.answers == ["stopped"], 30, "the assistant hears it once it's back")
    finally:
        server.shutdown()
        server.server_close()


def completes_undoes_and_takes_a_push():
    """Today's list over real HTTP, then a push made the way Google Play services delivers one."""
    fake, stop = fake_assistant.serve(PORT, KEY)
    try:
        connect()
        find("Connected to your assistant. Pushes aren't set up in this build, so it can't nudge you, and its reminders wait here until you open the app.")
        find("late since Dec 21")
        picture("9-today")
        tap("Complete study")
        find("Completed: study")
        tap("Undo")
        wait_until(lambda: not fake.completions, 10, "the undo reaches the assistant")
        find("Complete study")
        tap("Complete Gym")
        wait_until(lambda: len(fake.completions) == 1, 10, "the completion reaches the assistant")
        body, _ = next(iter(fake.completions.values()))
        assert (body["task_gid"], body["subtask"]) == ("103", None), body
        find("blocked, late since Dec 20")
        tap("Complete Call mom")
        wait_until(lambda: "105" in [c["task_gid"] for c, _ in fake.completions.values()], 10, "a task with no estimate is completed too")
        type_into("New task for today", "Vacuum")
        type_into("Min", "15")
        tap("Add")
        wait_until(lambda: [t["name"] for t in fake.added.values()] == ["Vacuum"], 10, "a new task reaches the assistant")
        find("Vacuum, 15 min")
        find("Complete Vacuum")
        picture("9b-added")
        # What was typed keeps the keyboard's place, as in connect().
        sh(f"am force-stop {APP}")
        open_app()
        find("Complete Vacuum")

        sh("input keyevent KEYCODE_HOME")
        asked = fake_assistant.nudge()
        asked["text"] = "Asked by a push"
        fake.questions.clear()
        fake.ask(asked)
        assert not notification_showing("Asked by a push")
        # Only the system may do this, so the test has to be root. No other app can.
        become_root()
        print("   ", sh(f"am broadcast -a com.google.android.c2dm.intent.RECEIVE "
                        f"-n {APP}/com.google.firebase.iid.FirebaseInstanceIdReceiver "
                        f"--es google.message_id test-1 --es type question --es id {asked['id']}").strip()[-90:])
        wait_until(lambda: notification_showing("Asked by a push"), 30, "the push brings the question")
        # It mustn't wait in the app for the next test.
        fake.questions.clear()
        open_app()
        wait_until(lambda: "Asked by a push" not in texts(), 20, "a question that's gone leaves the screen")
    finally:
        stop()
        stop_being_root()


def starts_a_task_and_knows_whether_you_are_home():
    """Start and Done on the list, and then Google Play services itself saying that you're home, and later that you're out."""
    fake, stop = fake_assistant.serve(PORT, KEY)
    fake.questions.clear()
    try:
        connect()
        tap("Start study")
        wait_until(lambda: [s["subtask"] for s in fake.started] == ["study (30x2)"], 10, "the start reaches the assistant")
        find("Research, doing it now")
        wait_until(lambda: notification_showing("Doing: study"), 10, "a quiet note stays up")
        picture("9c-started")
        tap("Done with study")
        wait_until(lambda: fake.answers == ["completed"], 10, "Done reaches the assistant")

        for permission in ("ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION"):
            sh(f"pm grant {APP} android.permission.{permission}")
        # Google's Location Accuracy, which a phone's owner turns on in its settings. Without it nothing watches.
        become_root()
        sh("content insert --uri content://com.google.settings/partner --bind name:s:network_location_opt_in --bind value:s:1")
        stop_being_root()
        sh("cmd location set-location-enabled false")
        sh("cmd location set-location-enabled true")
        time.sleep(3)
        adb("emu", "geo", "fix", "-98.5795", "39.8283")   # a field in Kansas
        open_app()
        tap("Settings")
        tap("I'm home now")
        time.sleep(5)
        print("   ", sh("logcat -d -s Nudge | tail -3").strip(), sh("dumpsys location | grep -m5 -i provider", check=False).strip(), flush=True)
        find("Home is set, and you're there.", 60)
        picture("9d-home")
        wait_until(lambda: [h["at_home"] for h in fake.home][-1:] == [True], 10, "the assistant hears that you're home")
        sh("input keyevent KEYCODE_BACK")   # to the list
        sh("input keyevent KEYCODE_HOME")
        adb("emu", "geo", "fix", "-98.4795", "39.9283")   # 14 km from there
        left, noticed = time.time(), False
        while not noticed and time.time() - left < 180:
            time.sleep(5)
            noticed = fake.home[-1]["at_home"] is False
        if noticed:
            print(f"    Google's watch noticed after {time.time() - left:.0f} seconds", flush=True)
        else:   # an emulator lies still, and Google then looks less and less often
            print("    Google's watch said nothing for 3 minutes, so the app looks itself, as it does after an update", flush=True)
            open_app()   # an emulator finds its place only for an app that's in front
            become_root()
            sh(f"am broadcast -a android.intent.action.MY_PACKAGE_REPLACED -n {APP}/com.tealamore.nudge.phone.RestartReceiver")
            stop_being_root()
            wait_until(lambda: fake.home[-1]["at_home"] is False, 90, "the app sees that you left")
        assert all(set(h) == {"at_home", "since"} for h in fake.home), fake.home
        open_app()
        find("You're out, so what's done at home isn't suggested.")
        find("for when you're home")
        picture("9e-out")
        assert "39.8" not in adb("logcat", "-d", f"--pid={sh('pidof ' + APP).strip()}"), "The place is in the log"
    finally:
        stop()


def keeps_quiet_in_the_car_once_you_allow_it():
    """Android's own question, and Google Play services taking the watch. Nothing here can make an emulator ride."""
    open_app()
    tap("Settings")
    for _ in range(6):
        if "Keep quiet in the car" in texts():
            break
        sh("input swipe 500 1600 500 900 400")
    tap("Keep quiet in the car")
    allow = next(t for t in ("Allow", "ALLOW") if t in texts())
    picture("9f-ride-asks")
    tap(allow)
    find("Don't keep quiet in the car", 40)
    assert '"watched":true' in sh(f"run-as {APP} cat files/ride.json").replace(" ", "")
    picture("9g-ride-on")
    sh(f"pm revoke {APP} android.permission.ACTIVITY_RECOGNITION")
    time.sleep(1)
    open_app()
    find("Nudge can't tell whether you're in the car. Under Permissions, allow Physical activity.")
    sh(f"pm grant {APP} android.permission.ACTIVITY_RECOGNITION")


def shows_laundry_and_timers():
    """The washer finishes while the phone is locked, and a timer is set and cancelled."""
    fake, stop = fake_assistant.serve(PORT, KEY)
    fake.questions.clear()
    try:
        connect()
        fake.workflows.append(fake_assistant.load("6", "Waiting to be put away", 7200))
        sh("input keyevent KEYCODE_HOME")
        open_app()
        find_starting("Waiting to be put away, until")
        tap("Start laundry")   # the last load doesn't hold it up
        find_starting("Washing, until")
        tap("Update: Waiting to be put away")
        find("Is the laundry put away?")
        picture("9b-update-a-load")
        fake.workflows.pop(0)
        tap("Put away")
        wait_until(lambda: fake.answers[-1:] == ["put_away"], 10, "the assistant hears that it's put away")
        find("Start laundry")
        find_starting("Washing, until")
        assert not any(t.startswith("Waiting to be put away") for t in texts())
        fake.answers.clear()
        tap("Timer")
        type_into("What for", "Water")
        type_into("Minutes", "20")
        tap("Start")
        find_starting("Water, until")
        picture("10-running")
        tap("Cancel Water")
        wait_until(lambda: not fake.timers, 10, "the timer is cancelled")

        fake.ask(fake_assistant.question("workflow", "The washer is done", [
            ("dryer", "In the dryer"), ("hang", "Hung up to dry"), ("snooze", "Later")]))
        fake.ask(fake_assistant.question("deadline", "Library books are due at 5 PM", [
            ("completed", "Completed"), ("snooze", "In an hour"), ("dismiss", "Dismiss")],
            tasks=[fake_assistant.task("104", "Library books", 15)]))
        sh("input keyevent KEYCODE_HOME")
        open_app()
        wait_until(lambda: notification_showing("The washer is done"), 15, "the laundry step shows")
        assert notification_showing("Library books are due"), "Both should show at once"
        sh("cmd statusbar expand-notifications")
        time.sleep(2)
        picture("11-two-reminders")
        sh("cmd statusbar collapse")
        find("I'm starting to play")
        for count in (1, 2):
            tap("Answer")
            tap("Completed" if "Library books are due at 5 PM" in texts() else "Dismiss")
            wait_until(lambda: len(fake.answers) == count, 10, "the answer arrives")
            find("I'm starting to play")
        assert sorted(fake.answers) == ["completed", "dismiss"] and "Answer" not in texts(), (fake.answers, texts())
    finally:
        stop()


def updates_itself():
    """Takes a newer build from the assistant, once by itself and once with Android asking first."""
    if not NEWER:
        print("    skipped, because no newer build was given")
        return
    fake, stop = fake_assistant.serve(PORT, KEY)
    fake.questions.clear()
    version, data = int(NEWER[0]), open(NEWER[1], "rb").read()
    try:
        connect()
        tap("I'm starting to play")
        tap("No plan")
        tap("Laundry, 10 min")
        due = ring_alarm()
        assert due, "No alarm is set"

        def look():
            """Opens the app and leaves it again before the build has arrived, so nothing is in the way."""
            sh(f"am force-stop {APP}")
            sh(f"run-as {APP} rm -f files/update.json")
            fake.build = (version, data)
            fake.send_build.clear()
            open_app()
            sh("input keyevent KEYCODE_HOME")
            time.sleep(1)
            fake.send_build.set()

        was = installed_version()
        sh(f"appops set {APP} REQUEST_INSTALL_PACKAGES deny")
        look()
        wait_until(lambda: notification_showing("An update is ready"), 60, "Android has to be asked first")
        assert installed_version() == was
        sh(f"appops set {APP} REQUEST_INSTALL_PACKAGES allow")
        look()
        wait_until(lambda: installed_version() == version, 90, "it installs by itself")
        # The app saves whole seconds.
        wait_until(lambda: (ring_alarm() or 0) // 1000 == due // 1000, 30, "the alarm is set again after the update")
        print(f"    {was} became {version} by itself, and the alarm stayed at {due}")
        open_app()
        tap("I've stopped playing")
        assert "Laundry, 10 min" in texts(), "The chores should still be there"
    finally:
        stop()


def installed_version():
    return int(re.search(r"versionCode=(\d+)", sh(f"dumpsys package {APP}")).group(1))


def keeps_the_key_to_itself():
    files = sh(f"run-as {APP} sh -c 'cat files/* shared_prefs/* databases/* 2>/dev/null' | strings", check=False)
    assert "10.0.2.2" in files, "The app's files should have been readable for this check"
    assert KEY not in files, "The key is in the app's files"
    assert KEY not in adb("logcat", "-d"), "The key is in the phone's log"
    open_app()
    tap("Settings")
    assert KEY not in " ".join(texts()), "The key is shown in Settings"
    find("Key (saved, type a new one to replace it)")
    sh("input keyevent KEYCODE_BACK")
    backup = sh(f"dumpsys package {APP}")
    assert "ALLOW_BACKUP" not in backup, "Backups should be off"
    done = subprocess.run(["adb", "shell", f"am start -n {APP}/.ui.QuestionActivity"], capture_output=True, text=True)
    assert "not exported" in done.stdout + done.stderr, f"Another app could open a question: {done}"


def says_so_when_permissions_are_off():
    open_app()
    sh(f"cmd appops set {APP} USE_FULL_SCREEN_INTENT deny")
    sh("input keyevent KEYCODE_HOME")
    open_app()
    find("Full-screen alerts are off. Breaks still ring, but only as a notification.")
    play()
    sh("input keyevent KEYCODE_HOME")
    lock()
    wait_until(ringing, 90, "it still rings with full-screen alerts off")
    unlock()
    open_app()
    tap("Answer")
    tap("I've stopped playing")
    sh(f"cmd appops set {APP} USE_FULL_SCREEN_INTENT allow")

    sh(f"pm revoke {APP} android.permission.POST_NOTIFICATIONS", check=False)
    time.sleep(1)
    open_app()
    if "Don’t allow" in texts() or "Don't allow" in texts():
        tap("Don’t allow" if "Don’t allow" in texts() else "Don't allow")
    find("Notifications are off, so breaks can't ring.")
    picture("12-notifications-off")
    assert "FATAL EXCEPTION" not in adb("logcat", "-d", "-b", "crash"), "The app crashed"


TESTS = [
    first_run,
    rings_on_a_locked_sleeping_phone,
    snoozes_from_the_notification_while_in_use,
    keeps_the_alarm_through_a_time_zone_change,
    rings_after_a_restart,
    asks_what_the_assistant_asks,
    rings_for_the_assistants_plan_with_the_pc_off,
    completes_undoes_and_takes_a_push,
    starts_a_task_and_knows_whether_you_are_home,
    keeps_quiet_in_the_car_once_you_allow_it,
    shows_laundry_and_timers,
    updates_itself,
    keeps_the_key_to_itself,
    says_so_when_permissions_are_off,
]


def start_over():
    """After a failed test, a clean app again, so the next ones still say something."""
    sh("cmd statusbar collapse")
    sh("dumpsys deviceidle unforce", check=False)
    sh("dumpsys battery reset")
    sh("settings delete global device_idle_constants")
    hide_sensitive(True)
    unlock()
    sh(f"pm clear {APP}")
    sh(f"pm grant {APP} android.permission.POST_NOTIFICATIONS")
    open_app()
    type_into("Chore", "Laundry")
    type_into("Min", "10")
    tap("Add")
    tap("Settings")
    type_into("60", "1")
    type_into("120", "5")
    tap("Save")


def hung():
    """The times the app itself hung. Android's own message about it is switched off."""
    return [line for line in adb("logcat", "-d", "-b", "events", check=False).splitlines() if "am_anr" in line and APP in line]


def explain():
    """What the phone looked like when a test failed."""
    for name, look in {
        "on screen": texts, "on top": on_top, "locked": locked, "alarm": ring_alarm, "awake": awake,
        "notifications": lambda: [block[:400] for block in notifications()],
        "hung": hung, "crashes": lambda: adb("logcat", "-d", "-b", "crash", check=False)[-3000:],
        "update": lambda: sh(f"run-as {APP} cat files/update.json", check=False).strip(),
        "background work": lambda: sh("logcat -d | grep ' WM-' | grep -v Constraint | tail -40", check=False),
        "app log": lambda: sh(f"logcat -d --pid=$(pidof {APP}) | grep -v ' WM-' | tail -25", check=False),
    }.items():
        try:
            print(f"    {name}: {look()}")
        except Exception as problem:
            print(f"    {name}: {problem}")


def main():
    adb("wait-for-device")
    assert "1" in (sh("getprop ro.kernel.qemu").strip(), sh("getprop ro.boot.qemu").strip()), \
        "This wipes the app's data, so it only runs on an emulator."
    wait_for_boot()
    print("Android", sh("getprop ro.build.version.release").strip(), sh("wm size").strip(), sh("wm density").strip())
    adb("uninstall", APP, check=False)
    adb("install", sys.argv[1])
    adb("logcat", "-c", check=False)
    failed = []
    wanted = [test for test in TESTS if len(sys.argv) < 3 or test.__name__ in sys.argv[2:]]
    for test in wanted:
        print("RUN ", test.__name__, flush=True)
        try:
            test()
            print("PASS", test.__name__, flush=True)
        except Exception as problem:
            failed.append(test.__name__)
            print("FAIL", test.__name__, repr(problem), flush=True)
            picture(f"failed-{test.__name__}")
            explain()
            try:
                start_over()
            except Exception as again:
                print("    and starting over failed:", repr(again), flush=True)
    print("    Times the app hung:", hung() or "none")
    print(f"{len(wanted) - len(failed)} of {len(wanted)} passed. Failed: {failed or 'none'}")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
