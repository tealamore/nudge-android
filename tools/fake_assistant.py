#!/usr/bin/env python3
"""A stand-in for the assistant, following the spec's contract, to try the app without the real one.

    python3 tools/fake_assistant.py --port 8420 --key any-key

On an emulator, set the app's address to http://10.0.2.2:8420. It asks one nudge, then
"What's blocking you?" after Not this, and prints every answer. It forgets everything when stopped.
"""
import argparse
import hmac
import json
import threading
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LARGEST_BODY = 256 * 1024


def now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def question(kind, text, options, **more):
    return {
        "id": str(uuid.uuid4()), "kind": kind, "status": "open", "session_id": None, "alert": "normal",
        "text": text, "options": [{"id": i, "label": label} for i, label in options], "tasks": [], "changes": [],
        "allow_text": False, "reasons": [], "created_at": now(), "expires_at": None, **more,
    }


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
        self.ask(nudge())

    def ask(self, new):
        self.questions[new["id"]] = new

    def due(self):
        loudness = {"silent": 0, "normal": 1, "ring": 2}
        waiting = [q for q in self.questions.values() if q["status"] == "open"]
        return max(reversed(waiting), key=lambda q: loudness[q["alert"]], default=None)

    def handle(self, method, path, body):
        parts = path.strip("/").split("/")
        if (method, path) == ("GET", "/v1/current"):
            return 200, {"session": None, "question": self.due()}
        if method == "GET" and len(parts) == 3 and parts[1] == "questions":
            found = self.questions.get(parts[2])
            return (200, found) if found else error(404, "unknown_question")
        if method == "POST" and len(parts) == 4 and parts[1] == "questions" and parts[3] == "answer":
            return self.answer(parts[2], body)
        return error(404, "no_such_path")

    def answer(self, question_id, body):
        asked = self.questions.get(question_id)
        if asked is None:
            return error(404, "unknown_question")
        if body["answer_id"] not in self.replies:
            status = "ignored"
            if asked["status"] == "open":
                status = "accepted"
                asked["status"] = "answered"
                self.answers.append(body["option"])
                print("answer:", asked["kind"], json.dumps(body), flush=True)
                if body["option"] == "not_this":
                    self.ask(blocked_by())
            self.replies[body["answer_id"]] = {"status": status, "session": None, "question": self.due()}
        return 200, self.replies[body["answer_id"]]


def error(status, code):
    return status, {"error": {"code": code, "message": code.replace("_", " ")}}


def handler(fake):
    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, body):
            data = b"" if body is None else json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def respond(self):
            if self.path == "/v1/health":
                return self.reply(200, {"ok": True})
            if not hmac.compare_digest(self.headers.get("Authorization", ""), f"Bearer {fake.key}"):
                return self.reply(*error(401, "bad_key"))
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
