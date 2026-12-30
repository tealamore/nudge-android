#!/usr/bin/env python3
"""Checks that tools/fake_assistant.py answers in the same shape as the real assistant.

The real replies were recorded with tools/record_replies.py. The app's own tests do the same for
the stand-in they use (RepliesTest).
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import fake_assistant  # noqa: E402

RECORDED = os.path.join(HERE, "..", "app", "src", "test", "resources", "assistant_replies.json")


def kind(value):
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true or false"
    return "a number" if isinstance(value, (int, float)) else "text" if isinstance(value, str) else "a list or an object"


def nulls(value):
    """The names of the fields that hold null."""
    if isinstance(value, list):
        return set().union(*map(nulls, value))
    if isinstance(value, dict):
        return {name for name, v in value.items() if v is None}.union(*map(nulls, value.values()))
    return set()


def differences(where, fake, real, can_be_null):
    if isinstance(fake, dict):
        objects = [r for r in real if isinstance(r, dict)]
        fields = [set(o) for o in objects]
        if set(fake) not in fields:
            yield f"{where}: {sorted(fake)} instead of {' or '.join(sorted({str(sorted(f)) for f in fields}))}"
        for name in set(fake) & set().union(*fields):
            yield from differences(f"{where} {name}", fake[name], [o[name] for o in objects if name in o], can_be_null)
    elif isinstance(fake, list):
        if not any(isinstance(r, list) for r in real):
            yield f"{where}: never a list"
        entries = [e for r in real if isinstance(r, list) for e in r]
        # A list that was always empty in the recording says nothing about what's in it.
        for entry in fake if entries else []:
            yield from differences(where, entry, entries, can_be_null)
    elif kind(fake) not in map(kind, real) and not (fake is None and where.rsplit(" ", 1)[-1] in can_be_null):
        yield f"{where}: never {kind(fake)}, but {sorted(set(map(kind, real)))}"


def calls(fake):
    """Every call it answers, as (what it's called in the recording, status, reply)."""
    question = next(iter(fake.questions))
    done = {"id": "c1", "task_gid": "103", "subtask": None, "block_minutes": None, "completed_at": "2026-12-24T01:00:00Z"}
    answer = {"answer_id": "a1", "option": "not_this"}
    fake.plan_break(3600)
    timer = {"id": "t1", "minutes": 20, "label": "Water"}
    for name, path, body in [
        ("GET /v1/current", None, None),
        ("GET /v1/questions/{id}", f"/v1/questions/{question}", None),
        ("GET /v1/questions/{id}", "/v1/questions/none", None),
        ("GET /v1/questions?status=open", None, None),
        ("POST /v1/questions/{id}/answer", f"/v1/questions/{question}/answer", answer),
        ("POST /v1/tasks", None, {"id": "n1", "name": "Vacuum", "minutes": 15}),
        ("POST /v1/tasks", None, {"id": "n2", "name": "Call the plumber", "minutes": None}),
        ("GET /v1/tasks", None, None),
        ("PUT /v1/device", None, {"push_token": "token"}),
        ("PUT /v1/home", None, {"at_home": True, "since": "2026-12-24T01:00:00Z"}),
        ("PUT /v1/ride", None, {"riding": True, "since": "2026-12-24T01:00:00Z"}),
        ("POST /v1/starts", None, {"id": "s1", "task_gid": "102", "subtask": "study (30x2)", "block_minutes": None}),
        ("POST /v1/starts", None, {"id": "s2", "task_gid": "404", "subtask": None, "block_minutes": None}),
        ("POST /v1/completions", None, done),
        ("DELETE /v1/completions/{id}", "/v1/completions/c1", None),
        ("POST /v1/workflows", None, {"kind": "laundry"}),
        ("POST /v1/timers", None, timer),
        ("GET /v1/activity", None, None),
        ("DELETE /v1/timers/{id}", "/v1/timers/t1", None),
        ("DELETE /v1/timers/{id}", "/v1/timers/t1", None),
        ("GET /v1/status", None, None),
        ("GET /v1/updates/app", "/v1/updates/app?have=41", None),
    ]:
        method, usual = name.split(" ")
        status, reply = fake.handle(method, path or usual, body)
        yield name, status, reply


def main():
    with open(RECORDED) as file:
        recorded = json.load(file)["replies"]
    can_be_null = set().union(*(nulls(r["reply"]) for r in recorded))
    found = []
    for name, status, reply in calls(fake_assistant.FakeAssistant("key")):
        real = [r["reply"] for r in recorded if (r["call"], r["status"]) == (name, status)]
        if not real:
            found.append(f"{name}: the real assistant never answered {status}")
        found += differences(name, reply, real, can_be_null)
    print("\n".join(sorted(set(found))) or "The stand-in answers like the real assistant.")
    sys.exit(1 if found else 0)


if __name__ == "__main__":
    main()
