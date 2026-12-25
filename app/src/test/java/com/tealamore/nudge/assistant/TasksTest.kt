package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Device
import com.tealamore.nudge.contract.NewTask
import com.tealamore.nudge.contract.NewTimer
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.QuietHours
import com.tealamore.nudge.contract.RestRequest
import com.tealamore.nudge.contract.SettingsRequest
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.data.JsonFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** Today's list, completing, undo and the push address, against a fake assistant over real HTTP. */
class TasksTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fake = FakeAssistant()
    private val http = AssistantClient.http()
    private var now = Instant.parse("2026-12-24T01:30:00Z")
    private var device: Device? = null
    private val keptHere = mutableListOf<NewTask>()
    private lateinit var assistant: Assistant

    private val gym = Task("1", "Gym", 60)
    private val study = Task(
        "2", "Research", 120, subtasks = listOf("study (30x2)", "read (30)"), pick = Pick("study", 30, "study (30x2)")
    )
    private val read = study.copy(pick = Pick("read", 30, "read (30)"))

    @Before
    fun start() {
        fake.tasks = listOf(gym, study, read)
        assistant = open()
        assistant.sync()
    }

    @After
    fun close() = fake.close()

    private fun open() = Assistant(
        saved = JsonFile(File(folder.root, "assistant.json"), AssistantState.serializer()) { AssistantState() },
        now = { now },
        device = { device },
        keepHere = { keptHere += it },
        client = { AssistantClient(http, fake.server.url("/"), fake.key) }
    )

    private val state get() = assistant.state.value

    @Test
    fun `completing one subtask names it exactly and leaves its sibling`() {
        assistant.complete("c1", study)
        assertEquals("gone at once", listOf(gym, read), state.list?.tasks)
        assistant.sync()
        val sent = fake.completed.getValue("c1")
        assertEquals("2", sent.taskGid)
        assertEquals("study (30x2)", sent.subtask)
        assertEquals(now, sent.completedAt)
        assertEquals(listOf(gym, read), state.list?.tasks)
    }

    @Test
    fun `a block of a task sends its minutes`() {
        assistant.complete("c1", Task("2", "Research", 120, pick = Pick("Research", 30, blockMinutes = 30)))
        assistant.sync()
        assertEquals(30, fake.completed.getValue("c1").blockMinutes)
    }

    @Test
    fun `undo within 30 seconds takes it back`() {
        assistant.complete("c1", gym)
        assistant.sync()
        assertEquals(Instant.parse("2026-12-24T01:30:30Z"), state.undo?.until)
        assistant.undo()
        assistant.sync()
        assertTrue(fake.completed.isEmpty())
        assertNull(state.undo)
    }

    @Test
    fun `the undo goes away when its time is up`() {
        assistant.complete("c1", gym)
        assistant.sync()
        assertNotNull(assistant.expireUndo())
        now += Duration.ofSeconds(30)
        assertNull(assistant.expireUndo())
        assertNull(state.undo)
    }

    @Test
    fun `an undo that comes too late says so`() {
        assistant.complete("c1", gym)
        assistant.sync()
        fake.undoStillPossible = false
        assistant.undo()
        assistant.sync()
        assertEquals("Gym", state.tooLate)
        assertTrue(state.unsent.isEmpty())
        assistant.complete("c2", study)
        assertNull("the next completion clears it", state.tooLate)
    }

    @Test
    fun `completed with the PC off, it keeps its own time and goes over once`() {
        fake.dropNext = 100
        assistant.complete("c1", gym)
        assertTrue(assistant.sync())
        val tapped = now
        now += Duration.ofHours(9)
        assistant = open()
        assertEquals(listOf(study, read), state.list?.tasks)
        assertNull("no hurry while it hasn't gone", state.undo?.until)
        assertNotNull(state.undo)
        fake.dropNext = 0
        assistant.sync()
        assertEquals(tapped, fake.completed.getValue("c1").completedAt)
    }

    @Test
    fun `undone before it could be sent, nothing stays completed, even after a lost reply`() {
        fake.loseNextReply = true
        assistant.complete("c1", gym)
        assertTrue(assistant.sync())
        assertEquals("the assistant did get it", setOf("c1"), fake.completed.keys)
        fake.dropNext = 0
        assistant.undo()
        assistant.sync()
        assertTrue(fake.completed.isEmpty())
        assertTrue(state.unsent.isEmpty())
    }

    // ---- Adding ----

    private val vacuum = NewTask("n1", "Vacuum", 15)
    private val plumber = NewTask("n2", "Call the plumber")

    @Test
    fun `something new is on the list once Asana has it`() {
        assistant.add(vacuum)
        assertEquals("in sight at once", listOf(vacuum), state.adding)
        assistant.sync()
        assertEquals(listOf(vacuum), fake.added.values.toList())
        assertEquals(listOf("Gym", "Research", "Research", "Vacuum"), state.list?.tasks?.map { it.name })
        assertTrue(state.adding.isEmpty() && state.unsent.isEmpty())
    }

    @Test
    fun `added with no signal, it survives a restart and goes over once, even after a lost reply`() {
        fake.dropNext = 100
        assistant.add(vacuum)
        assistant.add(plumber)
        assertTrue(assistant.sync())
        assistant = open()
        assertEquals(listOf(vacuum, plumber), state.adding)
        fake.dropNext = 0
        fake.loseNextReply = true
        assertTrue(assistant.sync())
        assertEquals("the assistant did get it", setOf("n1"), fake.added.keys)
        assertEquals(listOf(vacuum, plumber), state.adding)
        fake.dropNext = 0
        assertFalse(assistant.sync())
        assertEquals(listOf(vacuum, plumber), fake.added.values.toList())
        assertEquals(1, state.list?.tasks?.count { it.name == "Vacuum" })
        assertTrue(state.adding.isEmpty() && keptHere.isEmpty())
    }

    @Test
    fun `while Asana is down the assistant's list says what waits`() {
        fake.asanaDown = true
        assistant.add(vacuum)
        assistant.sync()
        assertTrue(state.unsent.isEmpty())
        assertEquals(listOf(vacuum), state.adding)
        fake.asanaBack()
        assistant.sync()
        assertTrue(state.adding.isEmpty() && state.list!!.tasks.any { it.name == "Vacuum" })
    }

    @Test
    fun `it stays in sight when the signal goes right after it was sent`() {
        fake.afterList = { fake.dropNext = 10 }
        assistant.add(vacuum)
        assertTrue(assistant.sync())
        assertEquals(setOf("n1"), fake.added.keys)
        assertEquals(listOf(vacuum), state.adding)
        fake.afterList = {}
        fake.dropNext = 0
        assistant.sync()
        assertTrue(state.adding.isEmpty())
    }

    @Test
    fun `an assistant from before this leaves it on the phone, and what comes after still goes`() {
        fake.canAdd = false
        assistant.add(vacuum)
        assistant.add(plumber)
        assistant.sync()
        assertEquals(listOf(vacuum, plumber), keptHere)
        assertEquals("Vacuum, Call the plumber", state.notAdded)
        assertTrue(state.adding.isEmpty() && state.unsent.isEmpty())
        assistant.complete("c1", gym)
        assistant.sync()
        assertEquals(setOf("c1"), fake.completed.keys)
        assertNull("the next thing you do clears it", state.notAdded)
    }

    @Test
    fun `something that Asana refuses stays on the phone`() {
        fake.asanaRefuses = true
        assistant.add(vacuum)
        assistant.sync()
        assistant.sync()
        assertEquals("once", listOf(vacuum), keptHere)
        assertEquals("Vacuum", state.notAdded)
    }

    @Test
    fun `refused after the assistant had it, it still comes to the phone, once`() {
        fake.asanaDown = true
        fake.asanaRefuses = true
        assistant.add(vacuum)
        assistant.add(plumber)
        assistant.sync()
        assertEquals(listOf(vacuum, plumber) to emptyList<NewTask>(), state.adding to keptHere)
        fake.asanaBack()
        assistant.sync()
        assertEquals(listOf(vacuum, plumber), keptHere)
        assertEquals("Vacuum, Call the plumber", state.notAdded)
        assertTrue(state.adding.isEmpty())
        assistant.removed()
        assertNull(state.notAdded)
        assistant.forget()
        assistant = open()
        assistant.sync()
        assertEquals("one you removed doesn't come back", listOf(vacuum, plumber), keptHere)
        assertNull(state.notAdded)
        fake.refused.clear()
        assistant.sync()
        assertTrue("nothing piles up", state.kept.isEmpty())
    }

    @Test
    fun `a refusal comes to the phone while a completion waits`() {
        fake.refused["n1"] = vacuum
        fake.afterList = { fake.afterList = {}; assistant.complete("c1", gym) }
        assistant.sync()
        assistant.sync()
        assertEquals(listOf(vacuum), keptHere)
    }

    @Test
    fun `disconnecting moves what still waits to the phone and leaves the rest`() {
        fake.dropNext = 100
        assistant.complete("c1", gym)
        assistant.add(vacuum)
        assistant.sync()
        assistant.disconnect()
        assertEquals(listOf(vacuum), keptHere)
        assertEquals(listOf("c1"), state.unsent.map { it.id })
        assertTrue(state.adding.isEmpty())
    }

    @Test
    fun `another address keeps what waits for it`() {
        fake.dropNext = 100
        assistant.add(vacuum)
        assistant.sync()
        assistant.forget()
        assertEquals(listOf(vacuum) to emptyList<NewTask>(), state.adding to keptHere)
    }

    @Test
    fun `a completion that waits doesn't hide what was added after it`() {
        fake.dropNext = 100
        assistant.complete("c1", gym)
        assistant.add(vacuum)
        assistant.sync()
        assertEquals(listOf("c1", "n1"), state.unsent.map { it.id })
        assertEquals(listOf(study, read) to listOf(vacuum), state.list?.tasks to state.adding)
    }

    @Test
    fun `answers and completions go in the order they were tapped`() {
        fake.ask("q1")
        assistant.sync()
        fake.dropNext = 100
        assistant.complete("c1", gym)
        assistant.answer("q1", Answer("a1", "snooze", answeredAt = now))
        assistant.complete("c2", read)
        assistant.sync()
        assertEquals(listOf("c1", "a1", "c2"), state.unsent.map { it.id })
        fake.dropNext = 0
        assistant.sync()
        assertEquals(listOf("c1", "c2"), fake.completed.keys.toList())
        assertEquals("q1", fake.answers.single().first)
    }

    @Test
    fun `something already completed in Asana has no undo`() {
        fake.tasks = emptyList()
        assistant.complete("c1", gym)
        assistant.sync()
        assertNull(state.undo)
        assertNull(state.tooLate)
    }

    @Test
    fun `Completed with the PC off still counts when the question is gone by then`() {
        fake.ask("q1", "in_progress", "completed", "stop", "running")
        fake.questions["q1"] = fake.questions.getValue("q1").copy(tasks = listOf(study))
        assistant.sync()
        fake.dropNext = 1000
        assistant.answer("q1", Answer("a1", "completed", answeredAt = now))
        assistant.sync()
        val tapped = now
        now += Duration.ofHours(2)
        fake.dropNext = 0
        fake.questions["q1"] = fake.questions.getValue("q1").copy(status = "replaced")
        assistant.sync()
        val done = fake.completed.values.single()
        assertEquals("a1", done.id)
        assertEquals("study (30x2)", done.subtask)
        assertEquals("when it was tapped", tapped, done.completedAt)
        assertEquals("the assistant's own time for Undo", Instant.parse(fake.undoUntil), state.undo?.until)
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `Completed on a deadline that came back as a new question still counts`() {
        fake.ask("d1", "deadline", "completed", "snooze", "dismiss")
        fake.questions["d1"] = fake.questions.getValue("d1").copy(tasks = listOf(gym))
        assistant.sync()
        fake.dropNext = 1000
        assistant.answer("d1", Answer("a1", "completed", answeredAt = now))
        assistant.sync()
        fake.dropNext = 0
        fake.questions["d1"] = fake.questions.getValue("d1").copy(status = "replaced")
        fake.ask("d2", "deadline", "completed", "snooze", "dismiss")
        assistant.sync()
        assertEquals("1", fake.completed.getValue("a1").taskGid)
        assertEquals("Gym", state.undo?.name)
    }

    @Test
    fun `Completed and then Undo, both with the PC off, leaves the task open`() {
        fake.ask("q1", "in_progress", "completed", "stop", "running")
        fake.questions["q1"] = fake.questions.getValue("q1").copy(tasks = listOf(study))
        assistant.sync()
        fake.dropNext = 1000
        assistant.answer("q1", Answer("a1", "completed", answeredAt = now))
        assistant.undo()
        assistant.sync()
        fake.dropNext = 0
        fake.questions.remove("q1")
        assistant.sync()
        assertTrue(fake.completed.isEmpty())
        assertTrue(state.unsent.isEmpty())
        assertNull(state.undo)
    }

    @Test
    fun `a part of a reply that can't be read is left out, and the rest still counts`() {
        val good = """{"id": "q1", "kind": "nudge", "text": "Study?", "options": [{"id": "doing"}, {"id": "snooze", "label": "Snooze"}]}"""
        fake.odd = "/v1/questions?status=open" to """{"questions": [{"id": 7, "kind": ["new"]}, $good]}"""
        assistant.sync()
        assertEquals(Link.OK, state.link)
        assertEquals(listOf("snooze"), state.questions.single { it.id == "q1" }.options.map { it.id })
        fake.odd = "/v1/current" to """{"session": {"id": "s", "ring_at": "soon"}, "question": 3}"""
        assistant.sync()
        assertEquals(Link.OK, state.link)
        assertNull(state.session)
    }

    @Test
    fun `a whole reply that can't be read doesn't hold up the others`() {
        val tasks = state.list
        for (path in listOf("/v1/questions?status=open", "/v1/tasks", "/v1/activity", "/v1/status")) {
            fake.odd = path to """{"tasks": 5, "day": []}"""
            device = Device("token $path", "1.0")
            assertFalse(path, assistant.sync())
            assertEquals(path, Link.OK, state.link)
            assertEquals("$path: the push address still goes over", "token $path", fake.devices.last().pushToken)
        }
        assertEquals(tasks, state.list)
        fake.odd = "/v1/current" to "<html>Sign in to this network</html>"
        assertTrue(assistant.sync())
        assertEquals(Link.UNREACHABLE, state.link)
    }

    @Test
    fun `a step that was renamed in the meantime isn't called done`() {
        assistant.complete("c1", study)
        val renamed = study.copy(pick = Pick("write", 30, "write (30x2)"))
        fake.tasks = listOf(gym, renamed, read)
        assistant.sync()
        assertEquals("study", state.notCompleted)
        assertTrue(state.notFound)
        assertNull(state.undo)
        assertTrue(fake.completed.isEmpty())
        assertEquals("the list has its new name", listOf(gym, renamed, read), state.list?.tasks)
        fake.broken = { fake.error(400, "bad_field") }
        assistant.complete("c2", gym)
        assistant.sync()
        assertFalse(state.notFound)
    }

    @Test
    fun `a completion the assistant turns down says so`() {
        assistant.complete("c1", gym)
        fake.broken = { fake.error(400, "bad_field") }
        assistant.sync()
        assertEquals("Gym", state.notCompleted)
        assertNull(state.undo)
        assertTrue(state.unsent.isEmpty())
        fake.broken = null
        assistant.complete("c2", study)
        assertNull(state.notCompleted)
    }

    @Test
    fun `quiet hours and rest are known while the assistant can't be reached`() {
        fun quietAt(time: String) = state.isQuiet(Instant.parse(time), ZoneId.of("America/New_York"))
        assertFalse("nothing is known", AssistantState().isQuiet(now))
        assistant.sync()
        fake.close()
        assistant.sync()
        assertFalse(quietAt("2026-12-24T03:29:00Z"))
        assertTrue("22:30 at home", quietAt("2026-12-24T03:30:00Z"))
        assertTrue(quietAt("2026-12-24T13:29:00Z"))
        assertFalse("08:30 at home", quietAt("2026-12-24T13:30:00Z"))
        assertTrue(AssistantState(restUntil = now + Duration.ofHours(1)).isQuiet(now))
        assertFalse(AssistantState(restUntil = now).isQuiet(now))
        assertFalse(AssistantState(quietHours = QuietHours("late", "")).isQuiet(now))
    }

    @Test
    fun `Completed on a question that's over and named no task isn't called done`() {
        fake.ask("d1", "deadline", "completed", "dismiss")
        assistant.sync()
        fake.questions["d1"] = fake.questions.getValue("d1").copy(status = "replaced")
        assistant.answer("d1", Answer("a1", "completed", answeredAt = now))
        assertNotNull(state.undo)
        assistant.sync()
        assertNull(state.undo)
        assertEquals("Question d1", state.notCompleted)
    }

    @Test
    fun `an answer the assistant can't use says so once, and the question stays`() {
        fake.ask("m1", "morning", "bump", "keep")
        assistant.sync()
        fake.refuseAnswers = 400
        assistant.answer("m1", Answer("a1", "bump", taskGids = listOf("1"), answeredAt = now))
        assistant.sync()
        assertTrue(state.notTaken)
        assertTrue("it isn't tried again", state.unsent.isEmpty())
        assertEquals("m1", state.questions.single().id)
        fake.refuseAnswers = null
        assistant.answer("m1", Answer("a2", "keep", answeredAt = now))
        assertFalse(state.notTaken)
        assistant.sync()
        assertFalse(state.notTaken)
    }

    @Test
    fun `an answer to a question the assistant no longer knows is just over`() {
        fake.ask("m1", "morning", "keep")
        assistant.sync()
        fake.refuseAnswers = 404
        assistant.answer("m1", Answer("a1", "keep", answeredAt = now))
        assistant.sync()
        assertFalse(state.notTaken)
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `Completed on a task that's been deleted says it wasn't recorded, and offers no Undo`() {
        assistant.complete("c1", gym)
        fake.broken = { fake.json("""{"status": "not_saved", "undo_until": null}""") }
        assistant.sync()
        assertEquals("Gym", state.notCompleted)
        assertNull(state.undo)

        fake.broken = null
        fake.ask("q1", "in_progress", "completed", "stop", "running")
        fake.questions["q1"] = fake.questions.getValue("q1").copy(tasks = listOf(study))
        assistant.sync()
        assistant.answer("q1", Answer("a1", "completed", answeredAt = now))
        fake.broken = { fake.json("""{"status": "not_saved", "session": null, "question": null}""") }
        assistant.sync()
        assertEquals("study", state.notCompleted)
        assertNull(state.undo)
    }

    @Test
    fun `a second tap on Complete changes nothing`() {
        assistant.complete("c1", gym)
        assistant.complete("c2", gym)
        assertEquals("c1", state.undo?.completionId)
        assistant.sync()
        assertEquals(setOf("c1"), fake.completed.keys.toSet())
    }

    @Test
    fun `completed, undone and completed again with the PC off ends completed`() {
        fake.dropNext = 1000
        assistant.complete("c1", gym)
        assistant.undo()
        assistant.complete("c2", gym)
        assistant.sync()
        fake.dropNext = 0
        assistant.sync()
        assertEquals(setOf("c2"), fake.completed.keys.toSet())
    }

    @Test
    fun `Completed on the assistant's own question can be undone by the answer's id`() {
        fake.ask("q1", "in_progress", "completed", "stop", "running")
        fake.questions["q1"] = fake.questions.getValue("q1").copy(tasks = listOf(study))
        assistant.sync()
        assistant.answer("q1", Answer("a1", "completed", answeredAt = now))
        assertEquals("a1", state.undo?.completionId)
        assertEquals("study", state.undo?.name)
        assistant.sync()
        assertEquals(now + Duration.ofSeconds(30), state.undo?.until)
        assistant.undo()
        assertEquals(listOf("undo-a1"), state.unsent.map { it.id })
    }

    @Test
    fun `the morning question moves tasks, undoes a change and comes back updated`() {
        fake.ask("m1", "morning", "move", "undo", "keep")
        assistant.sync()
        assistant.answer("m1", Answer("a1", "move", taskGids = listOf("1", "2"), answeredAt = now))
        fake.ask("m2", "morning", "move", "undo", "keep")
        assistant.sync()
        assertEquals(listOf("1", "2"), fake.answers.last().second.taskGids)
        assertEquals("m2", state.questions.firstOrNull()?.id)
        assistant.answer("m2", Answer("a2", "undo", changeIds = listOf("ch1"), answeredAt = now))
        assistant.sync()
        assertEquals(listOf("ch1"), fake.answers.last().second.changeIds)
    }

    @Test
    fun `the push address goes over once, and again when it or the connection changes`() {
        device = Device("token-1", "1.0")
        repeat(3) { assistant.sync() }
        assertEquals(listOf("token-1"), fake.devices.map { it.pushToken })
        device = Device("token-2", "1.0")
        assistant.sync()
        assistant.forget()
        assistant.sync()
        assertEquals(listOf("token-1", "token-2", "token-2"), fake.devices.map { it.pushToken })
        now += Duration.ofHours(23)
        assistant.sync()
        assertEquals("not yet", 3, fake.devices.size)
        now += Duration.ofHours(1)
        repeat(2) { assistant.sync() }
        assertEquals("once a day, in case Google turned it down", 4, fake.devices.size)
        assistant.sync(opened = true)
        assertEquals("just sent", 4, fake.devices.size)
        now += Duration.ofMinutes(11)
        assistant.sync()
        assertEquals(4, fake.devices.size)
        assistant.sync(opened = true)
        assertEquals("the assistant asks you to open the app once, and then it has to work", 5, fake.devices.size)
        assertTrue("not kept readable", "token-2" !in File(folder.root, "assistant.json").readText())
    }

    @Test
    fun `an older assistant without the task list still gets its questions answered`() {
        fake.hasTaskCalls = false
        device = Device("token-1", "1.0")
        assistant.forget()
        fake.ask("q1")
        assistant.sync()
        assertEquals("q1", state.questions.firstOrNull()?.id)
        assertEquals(Link.OK, state.link)
        assertNull(state.list)
    }

    // ---- Reminders ----

    private val open get() = state.questions.map { it.id }

    @Test
    fun `several questions wait at once, the loudest first and then the newest`() {
        fake.ask("laundry", "workflow", "dryer", "hang", "snooze")
        fake.ask("deadline", "deadline", "completed", "snooze", "dismiss")
        fake.ask("ring", "time_up", "doing")
        fake.questions["ring"] = fake.questions.getValue("ring").copy(alert = "ring")
        fake.ask("nudge")
        assistant.sync()
        assertEquals(listOf("ring", "nudge", "deadline", "laundry"), open)
    }

    @Test
    fun `answering one leaves the others and doesn't jump to one of them`() {
        fake.ask("laundry", "workflow", "dryer", "hang", "snooze")
        fake.ask("deadline", "deadline", "completed", "snooze", "dismiss")
        assistant.sync()
        assistant.answer("laundry", Answer("a1", "hang", answeredAt = now))
        assertEquals(listOf("deadline"), open)
        assistant.sync()
        assertEquals(listOf("deadline"), open)
        assertEquals("hang", fake.answers.single().second.option)
    }

    @Test
    fun `a repeat takes the place of the reminder before it`() {
        fake.ask("dry-1", "workflow", "out", "snooze")
        assistant.sync()
        fake.questions["dry-1"] = fake.questions.getValue("dry-1").copy(status = "replaced")
        fake.ask("dry-2", "workflow", "out", "snooze")
        assistant.sync()
        assertEquals(listOf("dry-2"), open)
    }

    @Test
    fun `a deadline's Completed has an undo with the task's name`() {
        fake.ask("d1", "deadline", "completed", "snooze", "dismiss")
        fake.questions["d1"] = fake.questions.getValue("d1").copy(tasks = listOf(gym))
        assistant.sync()
        assistant.answer("d1", Answer("a1", "completed", answeredAt = now))
        assertEquals(Undo("a1", "Gym"), state.undo)
    }

    @Test
    fun `an older assistant still shows its one current question`() {
        fake.hasReminders = false
        fake.ask("q1")
        fake.ask("q2")
        assistant.sync()
        assertEquals(listOf("q2"), open)
        assertEquals(Link.OK, state.link)
        assertNotNull("and its list", state.list)
    }

    @Test
    fun `the assistant hears which kinds this version can show`() {
        device = Device("token-1", "1.0")
        assistant.sync()
        assertTrue(fake.devices.single().kinds.containsAll(listOf("workflow", "deadline", "timer", "brief", "notice", "nudge")))
    }

    @Test
    fun `laundry and timers start once and show as running`() {
        val client = AssistantClient(http, fake.server.url("/"), fake.key)
        assertTrue(client.startLaundry().started)
        assertEquals("a second tap finds the same load", false, client.startLaundry().started)
        val timer = NewTimer("t1", 20, "Water the plants")
        assertEquals(client.startTimer(timer), client.startTimer(timer))
        assistant.sync()
        assertEquals(listOf("Washing"), state.activity.workflows.map { it.text })
        assertEquals(listOf("Water the plants"), state.activity.timers.map { it.label })
        client.cancelTimer("t1")
        val late = assertThrows(Rejected::class.java) { client.cancelTimer("t1") }
        assertEquals(AssistantClient.TOO_LATE, late.code)
    }

    @Test
    fun `the controls send exactly what the contract says`() {
        val client = AssistantClient(http, fake.server.url("/"), fake.key)
        assertNotNull(client.rest(RestRequest(minutes = 120)).restUntil)
        client.rest(RestRequest(tonight = true))
        assertNull(client.rest(RestRequest(minutes = 0)).restUntil)
        assertEquals("learned", client.change(SettingsRequest(nudgeEngine = "learned")).nudgeEngine)
        assertEquals("23:15", client.change(SettingsRequest(quietHours = QuietHours("23:15", "08:30"))).quietHours.start)
        assertEquals("ok", client.copyAsana().status)
        assertNull("nothing fits", client.free())
        assertEquals(
            listOf(
                "PUT /v1/rest" to """{"minutes":120}""",
                "PUT /v1/rest" to """{"tonight":true}""",
                "PUT /v1/rest" to """{"minutes":0}""",
                "PUT /v1/settings" to """{"nudge_engine":"learned"}""",
                "PUT /v1/settings" to """{"quiet_hours":{"start":"23:15","end":"08:30"}}""",
                "POST /v1/sync" to "{}",
                "POST /v1/free" to "{}"
            ),
            fake.controls
        )
    }

    @Test
    fun `reads the status from the spec, and the messages that are over`() {
        val client = AssistantClient(http, fake.server.url("/"), fake.key)
        val status = client.status()
        assertEquals(2, status.nudgesToday)
        assertEquals(QuietHours("22:30", "08:30"), status.quietHours)
        assertTrue(status.asana.on)
        fake.ask("q1")
        fake.questions["q1"] = fake.questions.getValue("q1").copy(status = "answered")
        assertEquals(listOf("q1"), client.recentQuestions().map { it.id })
    }

    @Test
    fun `what I'm free suggests is there at once, and only once`() {
        fake.ask("q1", "nudge", "doing", "another")
        val question = AssistantClient(http, fake.server.url("/"), fake.key).free()!!
        assistant.add(question)
        assistant.sync()
        assertEquals(listOf("q1"), open)
        assistant.answer("q1", Answer("a1", "another", answeredAt = now))
        fake.ask("q2", "nudge", "doing", "another")
        assistant.sync()
        assertEquals("the next suggestion follows", "q2", state.next)
    }

    @Test
    fun `a suggestion that comes while a sync has an older list stays`() {
        fake.afterList = {
            fake.afterList = {}
            fake.ask("q1", "nudge", "doing", "another")
            assistant.add(fake.questions.getValue("q1"))
        }
        assistant.sync()
        assertEquals(listOf("q1"), open)
        fake.questions.clear()
        assistant.sync()
        assertEquals("over by the next sync", emptyList<String>(), open)
    }

    @Test
    fun `it knows when the assistant last answered`() {
        val reached = now
        now += Duration.ofHours(1)
        fake.dropNext = 100
        assistant.sync()
        assertEquals(reached, state.reachedAt)
    }
}
