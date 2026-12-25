package com.tealamore.nudge.contract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The examples from the spec's contract, read and written as they stand there. */
class ContractTest {

    @Test
    fun `reads the question from the spec`() {
        val question = ContractJson.decodeFromString<Question>(
            """
            {
              "id": "q1", "kind": "nudge", "status": "open", "session_id": null, "alert": "normal",
              "text": "Nothing crossed off since 1:30. Study for 30 minutes?",
              "options": [{"id": "doing", "label": "Doing it"}],
              "tasks": [{
                "gid": "1201", "name": "Research", "minutes": 120, "minutes_done": 30,
                "due_on": "2026-12-24", "first_due_on": "2026-12-23", "self_running": false,
                "subtasks": ["study (30x2)", "read (30)"],
                "pick": {"label": "study", "minutes": 30, "subtask": "study (30x2)", "block_minutes": null}
              }],
              "changes": [{"id": "c1", "kind": "bumped", "task_gid": "1201", "name": "Research",
                           "from": "2026-12-23", "to": "2026-12-24"}],
              "allow_text": false, "reasons": [], "created_at": "2026-12-24T01:10:00Z",
              "expires_at": null, "something_new": {"a": 1}
            }
            """
        )
        assertEquals(Kind.NUDGE, question.kind)
        assertNull(question.sessionId)
        assertEquals("study (30x2)", question.tasks.single().pick?.subtask)
        assertEquals("2026-12-23", question.tasks.single().firstDueOn)
        assertEquals("1201", question.changes.single().taskGid)
        assertEquals(Instant.parse("2026-12-24T01:10:00Z"), question.createdAt)
    }

    @Test
    fun `reads the day and its tasks, and writes a completion`() {
        val list = ContractJson.decodeFromString<TaskList>("""{"day": "2026-12-23", "tasks": [{"gid": "1", "name": "Gym"}]}""")
        assertEquals("2026-12-23", list.day)
        assertEquals("Gym", list.tasks.single().label)
        assertEquals(
            """{"id":"u","task_gid":"1201","subtask":null,"block_minutes":30,"completed_at":"2026-12-24T01:30:00Z"}""",
            ContractJson.encodeToString(Completion("u", "1201", null, 30, Instant.parse("2026-12-24T01:30:00Z")))
        )
    }

    @Test
    fun `an entry that can't be read doesn't hide the other tasks, and an older assistant sends none`() {
        val list = ContractJson.decodeFromString<TaskList>(
            """
            {"day": "2026-12-23", "tasks": [], "others": [
              {"gid": "1", "name": "Call mom", "minutes": null, "due_on": "2026-12-23", "blocked": false, "pick": null},
              {"gid": "2", "minutes": "soon"},
              {"gid": "3", "name": "Pay rent", "minutes": 10, "due_on": "2026-12-22", "blocked": true, "pick": null}
            ]}
            """
        )
        assertEquals(listOf("Call mom" to false, "Pay rent" to true), list.others.map { it.label to it.blocked })
        assertTrue(ContractJson.decodeFromString<TaskList>("""{"day": "2026-12-23", "tasks": []}""").others.isEmpty())
    }

    @Test
    fun `a task is late from the day it was first due, however the dates came`() {
        val today = "2026-12-23"
        assertEquals("2026-12-21", Task("1", "Gym", dueOn = today, firstDueOn = "2026-12-21").lateSince(today))
        assertEquals("2026-12-20", Task("1", "Gym", dueOn = "2026-12-22", firstDueOn = "2026-12-20").lateSince(today))
        assertEquals("2026-12-22", Task("1", "Gym", dueOn = "2026-12-22").lateSince(today))
        assertNull(Task("1", "Gym", dueOn = today, firstDueOn = today).lateSince(today))
        assertNull(Task("1", "Gym", dueOn = today, firstDueOn = "2026-12-30").lateSince(today))
        assertNull(Task("1", "Gym").lateSince(today))
    }

    @Test
    fun `writes an answer with the contract's names, nulls and whole seconds`() {
        val json = ContractJson.encodeToString(
            Answer("a1", Opt.OTHER, text = "Vacuum the litter room", answeredAt = Instant.parse("2026-12-24T01:11:00.987Z"))
        )
        assertTrue(json, json.contains("\"answer_id\":\"a1\""))
        assertTrue(json, json.contains("\"task_gid\":null"))
        assertTrue(json, json.contains("\"task_gids\":[]"))
        assertTrue(json, json.contains("\"answered_at\":\"2026-12-24T01:11:00Z\""))
    }
}
