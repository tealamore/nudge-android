package com.tealamore.nudge.breaks

import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.data.JsonFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** Plays whole sessions against a clock that only moves when the test says so. */
class BreakRulesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val zone = ZoneId.of("America/New_York")
    private var ids = 0
    private var quiet = false
    private val rules = BreakRules(BreakSettings(), zone, { quiet }) { "id-${++ids}" }

    /** 8 PM in New York. */
    private var now: Instant = Instant.parse("2026-12-24T01:00:00Z")
    private var state = BreakState(
        chores = listOf(
            Chore("mow", "Mow the lawn", 45),
            Chore("laundry", "Laundry", 10),
            Chore("bins", "Take out the bins", 5)
        )
    )

    private val question: Question get() = requireNotNull(state.question) { "nothing is being asked" }

    /** What the phone does when its alarm goes off. */
    private fun pass(minutes: Long, busy: Boolean = false) {
        now += Duration.ofMinutes(minutes)
        state = rules.tick(rules.tell(state, now, busy), now)
    }

    private fun play() {
        state = rules.start(state, now)
    }

    private fun tap(option: String) {
        assertTrue("$option isn't offered by ${question.kind}", question.options.any { it.id == option })
        state = rules.answer(state, question.id, Answer("a", option, answeredAt = now))
    }

    private fun assertNothingLeft() {
        assertNull(state.question)
        assertNull(state.session)
        assertNull(rules.nextTickAt(state))
    }

    @Test
    fun `nothing is asked at the start, and one ordinary notification comes 30 minutes in`() {
        play()
        assertNull("no How long", state.question)
        assertEquals(now + Duration.ofMinutes(30), rules.nextTickAt(state))
        pass(29)
        assertNull(state.question)
        pass(1)
        assertEquals(Kind.NUDGE, question.kind)
        assertEquals("not a ring", Alert.NORMAL, question.alert)
        assertEquals("You've been playing for 30 minutes. Start laundry?", question.text)
        assertEquals(listOf("Doing it", "Dismiss"), question.options.map { it.label })
        assertEquals("laundry", question.tasks.single().gid)
    }

    @Test
    fun `nothing comes after it, whether it's ignored, dismissed or done`() {
        play()
        pass(30)
        pass(59)
        assertEquals("it stays for an hour", Kind.NUDGE, question.kind)
        pass(1)
        assertNothingLeft()

        play()
        pass(30)
        tap(Opt.DISMISS)
        assertNothingLeft()

        play()
        pass(30)
        tap(Opt.DOING)
        tap(Opt.COMPLETED)
        assertNothingLeft()
    }

    @Test
    fun `Doing it keeps the chore in view, and Done hides it until tomorrow`() {
        play()
        pass(30)
        tap(Opt.DOING)
        assertEquals("Doing: Laundry", question.text)
        assertEquals(Alert.SILENT, question.alert)
        assertEquals(listOf("Done", "Stop for now", "Dismiss"), question.options.map { it.label })
        tap(Opt.COMPLETED)
        assertEquals(listOf("Take out the bins", "Mow the lawn"), rules.order.open(state, now).map { it.name })
        play()
        pass(30)
        assertEquals("You've been playing for 30 minutes. Take out the bins for 5 minutes?", question.text)
        // 11 AM the next day.
        assertEquals("Laundry", rules.order.open(state, Instant.parse("2026-12-24T16:00:00Z")).first().name)
    }

    @Test
    fun `Stop for now and a Done that's never tapped leave the chore on the list`() {
        play()
        pass(30)
        tap(Opt.DOING)
        tap(Opt.STOP)
        assertNothingLeft()
        assertEquals("Laundry", rules.order.open(state, now).first().name)
        play()
        pass(30)
        tap(Opt.DOING)
        pass(59)
        assertEquals(Kind.IN_PROGRESS, question.kind)
        pass(1)
        assertNothingLeft()
        assertEquals("Laundry", rules.order.open(state, now).first().name)
    }

    @Test
    fun `with nothing on the list it says to take a break, with nothing to start`() {
        state = BreakState()
        play()
        pass(30)
        assertEquals(Kind.NOTICE, question.kind)
        assertEquals("You've been playing for 30 minutes. ${BreakRules.NOTHING_TODAY}", question.text)
        assertEquals(listOf(Opt.DISMISS), question.options.map { it.id })
        tap(Opt.DISMISS)
        assertNothingLeft()
    }

    @Test
    fun `in quiet hours or a rest it's left out, and doesn't come later`() {
        quiet = true
        play()
        pass(30)
        assertNothingLeft()
        quiet = false
        pass(60)
        assertNothingLeft()
    }

    @Test
    fun `it's left out while you're doing something`() {
        play()
        pass(30, busy = true)
        assertNothingLeft()

        play()
        pass(30)
        tap(Opt.DOING)
        play()
        pass(30)
        assertEquals("the chore stays up", "Doing: Laundry", question.text)
        assertNull(state.session)
    }

    @Test
    fun `stopping before it comes means that it doesn't`() {
        play()
        pass(20)
        state = rules.stop(state)
        assertNothingLeft()
        pass(10)
        assertNothingLeft()
    }

    @Test
    fun `a phone that was off for long says nothing, and one that's a little late still does`() {
        play()
        pass(46)
        assertNothingLeft()
        play()
        pass(45)
        assertEquals("You've been playing for 45 minutes. Start laundry?", question.text)
    }

    @Test
    fun `late and double taps do nothing`() {
        play()
        pass(30)
        val old = question.id
        tap(Opt.DOING)
        val after = state
        assertEquals(after, rules.answer(state, old, Answer("b", Opt.DOING, answeredAt = now)))
        assertEquals(after, rules.answer(state, "nonsense", Answer("b", Opt.COMPLETED, answeredAt = now)))
        assertEquals("an option it doesn't have", after, rules.answer(state, question.id, Answer("b", "snooze", answeredAt = now)))
        tap(Opt.STOP)
        assertEquals(state, rules.answer(state, old, Answer("b", Opt.DOING, answeredAt = now)))
    }

    @Test
    fun `starting twice keeps the first time`() {
        play()
        val first = state
        assertEquals(first, rules.start(state, now + Duration.ofMinutes(5)))
    }

    @Test
    fun `the minutes can be changed, and stay inside what makes sense`() {
        val hour = BreakRules(BreakSettings(playMinutes = 60), zone)
        assertEquals(now + Duration.ofMinutes(60), hour.nextTickAt(hour.start(state, now)))
        assertEquals(BreakSettings(1, 1440, 23), BreakSettings(-5, 99999, 24).cleaned())
    }

    @Test
    fun `it comes after the right number of minutes over midnight and the clock change`() {
        listOf("2026-12-24T04:45:00Z", "2027-03-14T06:45:00Z", "2026-11-01T05:45:00Z").forEach { late ->
            now = Instant.parse(late)
            state = BreakState(chores = state.chores)
            play()
            pass(29)
            assertNull(state.question)
            pass(1)
            assertEquals(Kind.NUDGE, question.kind)
        }
    }

    @Test
    fun `another time zone moves when the day starts, never the notification`() {
        play()
        val inTokyo = BreakRules(BreakSettings(), ZoneId.of("Asia/Tokyo"))
        assertEquals(rules.nextTickAt(state), inTokyo.nextTickAt(state))
        assertEquals("2026-12-23", rules.order.day(now).toString())
        assertEquals("2026-12-23", inTokyo.order.day(Instant.parse("2026-12-24T01:59:00Z")).toString())
        assertEquals("2026-12-24", inTokyo.order.day(Instant.parse("2026-12-24T02:00:00Z")).toString())
    }

    @Test
    fun `whatever is tapped and whenever, it comes at most once and nothing gets stuck`() {
        val random = java.util.Random(7)
        val asked = mutableSetOf<String>()
        repeat(500) {
            now = Instant.parse("2026-12-24T01:00:00Z")
            state = BreakState(chores = state.chores.map { it.copy(hiddenUntil = null) })
            play()
            val told = mutableSetOf<String>()
            repeat(30) {
                state.question?.let { asking ->
                    asked += asking.kind
                    if (asking.sessionId != null) told += asking.id
                    assertEquals(asking.text, 1, asking.options.count { it.label == "Dismiss" })
                    if (random.nextInt(3) > 0) tap(asking.options[random.nextInt(asking.options.size)].id)
                }
                when (random.nextInt(4)) {
                    0 -> pass(random.nextInt(40).toLong())
                    1 -> rules.nextTickAt(state)?.let { now = it; pass(0) }
                }
                rules.nextTickAt(state)?.let { next -> assertTrue("$next is not after $now", next > now) }
            }
            assertTrue("$told", told.size <= 1)
        }
        assertEquals(setOf(Kind.NUDGE, Kind.IN_PROGRESS), asked)
    }

    // ---- With your assistant's list ----

    private val study = Task("2", "Research", 120, pick = Pick("study", 30, "study (30x2)"))
    private val wash = Task("3", "Bedding", 15, selfRunning = true)

    @Test
    fun `tasks from the assistant join the phone's own chores`() {
        state = rules.withTasks(state, listOf(study, wash, wash))
        assertEquals(
            listOf("Laundry", "Bedding", "Take out the bins", "study", "Mow the lawn"),
            rules.order.open(state, now).map { it.name }
        )
        state = rules.withTasks(state, emptyList())
        assertEquals(listOf("mow", "laundry", "bins"), state.chores.map { it.id })
    }

    @Test
    fun `Doing it on a task from the list leaves following it to the assistant`() {
        state = rules.withTasks(BreakState(), listOf(study))
        play()
        pass(30)
        assertEquals("You've been playing for 30 minutes. study for 30 minutes?", question.text)
        tap(Opt.DOING)
        assertNothingLeft()
        assertNull(state.chores.single().hiddenUntil)
    }

    @Test
    fun `it goes when its task is off the list, but not for a chore on the phone`() {
        state = rules.withTasks(BreakState(), listOf(study))
        play()
        pass(30)
        state = rules.withTasks(state, listOf(study, wash))
        assertEquals("study", question.tasks.single().name)
        state = rules.withTasks(state, listOf(wash))
        assertNull(state.question)
        state = rules.withTasks(BreakState(chores = listOf(Chore("bins", "Bins"))), listOf(wash)).copy(question = null)
        state = state.copy(chores = state.chores.filter { it.task == null })
        play()
        pass(30)
        state = rules.withTasks(state, emptyList())
        assertEquals("bins", question.tasks.single().gid)
    }

    // ---- What an older version left behind ----

    @Test
    fun `a break that an older version planned is dropped, and the chores stay`() {
        fun saved(session: String, question: String): BreakState {
            val file = folder.newFile()
            file.writeText(
                """
            {"session": $session, "question": $question, "note": "10 minutes left, find a place to save.",
             "selfRunning": ["bins"], "log": [{"at": "2026-12-24T01:00:00Z", "kind": "time_up", "option": "snooze"}],
             "chores": [{"id": "laundry", "name": "Laundry", "minutes": 10, "listed": true, "hiddenUntil": "2026-12-24"}]}
                """
            )
            return JsonFile(file, BreakState.serializer()) { error("it can't be read") }.read()
        }
        val playing = """{"id": "s", "startedAt": "2026-12-24T00:30:00Z", "ringAt": "2026-12-24T01:30:00Z", "snoozesUsed": 1, "chore": {"id": "laundry", "name": "Laundry"}}"""
        val ring = """{"id": "q", "kind": "time_up", "alert": "ring", "text": "Pause", "options": [{"id": "snooze", "label": "Snooze"}]}"""
        state = rules.tick(saved(playing, ring), now)
        assertNothingLeft()
        assertEquals("2026-12-24", state.chores.single().hiddenUntil)

        val paused = """{"id": "q", "kind": "in_progress", "text": "Paused for: study", "tasks": [{"gid": "task:2", "name": "study"}]}"""
        assertNull("the assistant follows that one", rules.tick(saved("null", paused), now).question)
        val bins = paused.replace("task:2", "bins")
        assertEquals("Paused for: study", rules.tick(saved("null", bins), now).question?.text)
    }
}
