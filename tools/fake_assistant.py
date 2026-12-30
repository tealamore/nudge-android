#!/usr/bin/env python3
"""A stand-in for the assistant, following the spec's contract, to try the app without the real one.

    python3 tools/fake_assistant.py --port 8420 --key any-key

On an emulator, set the app's address to http://10.0.2.2:8420. It asks one nudge, then
"What's blocking you?" after Not this, has a short list of tasks, and prints everything it gets. It forgets everything when stopped.
"""
import argparse
import hmac
import hashlib
import json
import threading
import uuid
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LARGEST_BODY = 256 * 1024


UNDO_SECONDS = 30


def now(plus=0):
    return (datetime.now(timezone.utc) + timedelta(seconds=plus)).strftime("%Y-%m-%dT%H:%M:%SZ")


def task(gid, name, minutes, first_due="2026-12-23", pick=None, blocked=False):
    return {
        "gid": gid, "name": name, "minutes": minutes, "minutes_done": 0, "due_on": "2026-12-23",
        "first_due_on": first_due, "url": f"https://app.asana.com/0/0/{gid}", "self_running": name == "Laundry", "subtasks": [],
        "pick": pick or {"label": name, "minutes": minutes, "subtask": None, "block_minutes": None}, "blocked": blocked,
        "can_start": not blocked, "at_home": name == "Laundry",
    }


def question(kind, text, options, **more):
    """Like the assistant, it adds a way out to every question."""
    if "Dismiss" not in dict(options).values():
        options = [*options, ("dismiss", "Dismiss")]
    return {
        "id": str(uuid.uuid4()), "kind": kind, "status": "open", "session_id": None, "alert": "normal",
        "text": text, "options": [{"id": i, "label": label} for i, label in options], "tasks": [], "changes": [],
        "allow_text": False, "reasons": [], "created_at": now(), "expires_at": None, **more,
    }


def load(id, text, seconds):
    """A load of laundry that goes by itself for this long."""
    return {"id": id, "kind": "laundry", "text": text, "due_at": now(plus=seconds), "waits_for_you": False,
            "question_id": None, "can_ask": True}


def nudge():
    return question(
        "nudge", "Nothing crossed off since 6:30. Study for 30 minutes?",
        [("doing", "Doing it"), ("snooze", "Snooze"), ("not_this", "Not this")],
        reasons=["Nothing crossed off for 2 hours"],
    )


def blocked_by():
    return question(
        "blocked_by", "What's blocking you?",
        [("shower", "I want to shower"), ("hungry", "I'm hungry"), ("tired", "I'm tired"),
         ("other", "Another chore first"), ("not_today", "Not today"), ("out", "I'm out")],
        allow_text=True,
    )


class FakeAssistant:
    """Everything it knows, and what each call does to it."""

    def __init__(self, key):
        self.key = key
        self.lock = threading.Lock()
        self.questions = {}
        self.replies = {}
        self.answers = []
        self.devices = []
        self.completions = {}
        self.workflows = []
        self.timers = {}
        # A newer build of the app, as (version, bytes). It's sent once `send_build` is set.
        self.build = None
        self.send_build = threading.Event()
        self.tasks = [
            task("101", "Laundry", 10),
            task("102", "Research", 120, pick={
                "label": "study", "minutes": 30, "subtask": "study (30x2)", "block_minutes": None}),
            task("103", "Gym", 60, first_due="2026-12-21"),
        ]
        # Only there to be completed: one with no estimate, and a blocked one.
        self.others = [
            {**task("105", "Call mom", None), "pick": None},
            {**task("106", "Hang the shelf", 45, first_due="2026-12-20", blocked=True), "pick": None},
        ]
        self.added = {}
        self.started = []
        self.home = []
        self.rides = []
        self.session = None
        self.ask(nudge())

    def plan_break(self, seconds):
        """You're playing on the PC, and the break is due this many seconds from now."""
        self.session = {
            "id": str(uuid.uuid4()), "kind": "game", "started_at": now(), "state": "playing", "heads_up_at": None,
            "ring_at": now(plus=seconds), "ring_question_id": str(uuid.uuid4()),
            "chore": {"gid": "101", "name": "Laundry"}, "snoozes_left": 2,
        }

    def ask(self, new):
        self.questions[new["id"]] = new

    def due(self):
        loudness = {"silent": 0, "normal": 1, "ring": 2}
        waiting = [q for q in self.questions.values() if q["status"] == "open"]
        return max(reversed(waiting), key=lambda q: loudness[q["alert"]], default=None)

    def handle(self, method, path, body):
        parts = path.strip("/").split("/")
        if (method, path) == ("GET", "/v1/current"):
            return 200, {"session": self.session, "question": self.due()}
        if method == "GET" and len(parts) == 3 and parts[1] == "questions":
            found = self.questions.get(parts[2])
            return (200, found) if found else error(404, "not_found")
        if method == "POST" and len(parts) == 4 and parts[1] == "questions" and parts[3] == "answer":
            return self.answer(parts[2], body)
        if (method, path) == ("GET", "/v1/questions?status=open"):
            return 200, {"questions": [q for q in reversed(self.questions.values()) if q["status"] == "open"]}
        if (method, path) == ("GET", "/v1/activity"):
            return 200, {"workflows": self.workflows, "timers": list(self.timers.values())}
        if (method, path) == ("POST", "/v1/workflows"):
            washing = [w for w in self.workflows if w["text"] == "Washing"]
            if not washing:
                self.workflows.append(load(str(7 + len(self.workflows)), "Washing", 2400))
            return 200, {"started": not washing, "workflow": (washing or self.workflows)[-1]}
        if method == "POST" and len(parts) == 4 and parts[1] == "workflows" and parts[3] == "ask":
            if parts[2] not in [w["id"] for w in self.workflows]:
                return error(404, "not_found")
            early = question("workflow", "Is the laundry put away?", [("put_away", "Put away")])
            self.ask(early)
            return 200, {"question": early}
        if (method, path) == ("POST", "/v1/timers"):
            timer = {"id": body["id"], "label": body["label"], "due_at": now(plus=body["minutes"] * 60), "waits_for_you": False}
            return 200, {"timer": self.timers.setdefault(body["id"], timer)}
        if method == "DELETE" and len(parts) == 3 and parts[1] == "timers":
            return (204, None) if self.timers.pop(parts[2], None) else error(409, "too_late")
        if (method, path) == ("GET", "/v1/status"):
            return 200, {"rest_until": None, "quiet_hours": {"start": "22:30", "end": "08:30"}, "quiet_now": False,
                         "nudges_today": 0, "nudge_cap": 6, "nudge_engine": "rules",
                         "asana": {"on": True, "last_sync": now(), "failures": 0}, "weather_updated_at": None,
                         "updates": "on", "pushes": "on", "at_home": None, "versions": [
                             {"part": "assistant", "device": None, "version": 1, "seen_at": None}]}
        if method == "GET" and path.startswith("/v1/updates/app?have="):
            if not self.build or self.build[0] <= int(path.split("=")[1]):
                return 200, {"version": None}
            version, data = self.build
            return 200, {"version": version, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}
        if (method, path) == ("GET", "/v1/tasks"):
            done = {(c["task_gid"], c["subtask"]) for c, _ in self.completions.values()}
            open_tasks = [t for t in self.tasks if (t["gid"], t["pick"]["subtask"]) not in done]
            others = [t for t in self.others if (t["gid"], None) not in done]
            return 200, {"day": "2026-12-23", "tasks": open_tasks, "others": others, "adding": [], "refused": []}
        if (method, path) == ("POST", "/v1/tasks"):
            if body["id"] not in self.added:
                self.added[body["id"]] = body
                new = task(str(200 + len(self.added)), body["name"], body["minutes"])
                if body["minutes"]:
                    self.tasks.append(new)
                else:
                    self.others.append({**new, "pick": None})
                print("added:", json.dumps(body), flush=True)
            return 200, {"status": "added"}
        if (method, path) == ("POST", "/v1/starts"):
            return self.start(body)
        if (method, path) == ("PUT", "/v1/home"):
            self.home.append(body)
            print("home:", json.dumps(body), flush=True)
            return 204, None
        if (method, path) == ("PUT", "/v1/ride"):
            self.rides.append(body)
            print("ride:", json.dumps(body), flush=True)
            return 204, None
        if (method, path) == ("PUT", "/v1/device"):
            self.devices.append(body["push_token"])
            return 204, None
        if (method, path) == ("POST", "/v1/completions"):
            _, until = self.completions.setdefault(body["id"], (body, now(plus=UNDO_SECONDS)))
            print("completed:", json.dumps(body), flush=True)
            return 200, {"status": "completed", "undo_until": until}
        if method == "DELETE" and len(parts) == 3 and parts[1] == "completions":
            if parts[2] not in self.completions:
                return error(404, "not_found")
            if self.completions[parts[2]][1] < now():
                return error(409, "too_late")
            del self.completions[parts[2]]
            print("undone:", parts[2], flush=True)
            return 200, {"status": "undone"}
        return error(404, "no_such_path")

    def start(self, body):
        if body["id"] not in self.questions:
            part = (body["task_gid"], body["subtask"])
            found = [t for t in self.tasks + self.others if (t["gid"], (t["pick"] or {}).get("subtask")) == part]
            if not found:
                return error(409, "not_started")
            for asked in self.questions.values():
                if asked["status"] == "open" and asked["kind"] in ("nudge", "blocked_by", "in_progress"):
                    asked["status"] = "replaced"
            self.started.append(body)
            print("started:", json.dumps(body), flush=True)
            name = (found[0]["pick"] or {"label": found[0]["name"]})["label"]
            self.ask(question("in_progress", f"Doing: {name}", [
                ("completed", "Done"), ("stop", "Stop for now"), ("running", "It's running")],
                id=body["id"], alert="silent", tasks=found))
        return 200, {"question": self.questions[body["id"]]}

    def answer(self, question_id, body):
        asked = self.questions.get(question_id)
        if asked is None:
            return error(404, "not_found")
        if body["answer_id"] not in self.replies:
            status = "ignored"
            if asked["status"] == "open":
                status = "accepted"
                asked["status"] = "answered"
                self.answers.append(body["option"])
                print("answer:", asked["kind"], json.dumps(body), flush=True)
                if body["option"] == "not_this":
                    self.ask(blocked_by())
            self.replies[body["answer_id"]] = {"status": status, "session": self.session, "question": self.due()}
        return 200, self.replies[body["answer_id"]]


def error(status, code):
    return status, {"error": {"code": code, "message": code.replace("_", " ")}}


def handler(fake):
    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, body):
            data = b"" if body is None else body if isinstance(body, bytes) else json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json" if data is not body else "application/octet-stream")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def respond(self):
            if self.path == "/v1/health":
                return self.reply(200, {"ok": True})
            if not hmac.compare_digest(self.headers.get("Authorization", ""), f"Bearer {fake.key}"):
                return self.reply(*error(401, "bad_key"))
            if fake.build and self.path == f"/v1/updates/app/{fake.build[0]}/file":
                fake.send_build.wait(9)
                return self.reply(200, fake.build[1])
            size = int(self.headers.get("Content-Length") or 0)
            if size > LARGEST_BODY:
                return self.reply(*error(400, "too_large"))
            try:
                body = json.loads(self.rfile.read(size)) if size else None
                with fake.lock:
                    answer = fake.handle(self.command, self.path, body)
            except (ValueError, KeyError, TypeError):
                answer = error(400, "bad_field")
            self.reply(*answer)

        do_GET = do_POST = do_PUT = do_DELETE = respond

        def log_message(self, *args):
            pass

    return Handler


def serve(port, key):
    """Starts it in the background. Returns the fake and a way to stop it."""
    fake = FakeAssistant(key)
    server = ThreadingHTTPServer(("127.0.0.1", port), handler(fake))
    threading.Thread(target=server.serve_forever, daemon=True).start()

    def stop():
        server.shutdown()
        server.server_close()

    return fake, stop


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, default=8420)
    parser.add_argument("--key", required=True)
    options = parser.parse_args()
    serve(options.port, options.key)
    print(f"Listening on 127.0.0.1:{options.port}. Ctrl+C stops it.")
    threading.Event().wait()
