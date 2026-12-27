package com.tealamore.nudge.breaks

import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Task
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** Plays whole sessions against a clock that only moves when the test says so. */
class BreakRulesTest {

    private val zone = ZoneId.of("America/New_York")
    private var ids = 0
    private val rules = BreakRules(BreakSettings(), zone) { "id-${++ids}" }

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

    private fun pass(minutes: Long) {
        now += Duration.ofMinutes(minutes)
        state = rules.tick(state, now)
    }

    private fun tap(option: String, gid: String? = null, text: String? = null) {
        assertTrue("$option isn't offered by ${question.kind}", question.options.any { it.id == option })
        state = rules.answer(state, question.id, Answer("a", option, taskGid = gid, text = text, answeredAt = now))
    }

    @Test
    fun `a task you start yourself is the break, and playing goes on after it`() {
        val vacuum = Task("7", "House", 45, pick = Pick("vacuum", 15, "vacuum (15)"))
        state = rules.withTasks(state, listOf(vacuum))
        playFor()
        state = rules.pauseFor(state, vacuum, now)
        assertAsking(Kind.IN_PROGRESS)
        assertEquals("Paused for: vacuum", question.text)
        assertNull("nothing rings meanwhile", state.session?.ringAt)
        pass(30)
        assertAsking(Kind.IN_PROGRESS)
        tap(Opt.COMPLETED)
        assertAsking(Kind.HOW_LONG)
    }

    @Test
    fun `one you start yourself during a break takes its place`() {
        playFor()
        pass(60)
        val gone = Task("8", "Call mom")   // it has left the list since it was drawn
        state = rules.pauseFor(state, gone, now)
        assertEquals("Paused for: Call mom", question.text)
        assertEquals("task:8", question.tasks.single().gid)
        tap(Opt.STOP)
        assertAsking(Kind.HOW_LONG)
    }

    private fun playFor(option: String = "60") {
        state = rules.start(state, now)
        tap(option)
    }

    private fun assertAsking(kind: String) = assertEquals(kind, state.question?.kind)
    private fun assertRinging(chore: String) {
        assertAsking(Kind.TIME_UP)
        assertEquals(Alert.RING, question.alert)
        assertEquals(chore, question.tasks.single().name)
    }

    @Test
    fun `one hour of play warns at 50 minutes and rings at 60`() {
        playFor("60")
        pass(49)
        assertNull(state.note)
        pass(1)
        assertEquals("10 minutes left, find a place to save.", state.note)
        pass(9)
        assertAsking(Kind.PICK_CHORE)
        pass(1)
        assertRinging("Laundry")
        assertNull(state.note)
    }

    @Test
    fun `the short list starts with the chore that runs by itself, then the shortest`() {
        playFor()
        assertEquals(listOf("Laundry", "Take out the bins", "Mow the lawn"), question.tasks.map { it.name })
    }

    @Test
    fun `a picked chore is the one that rings`() {
        playFor()
        tap(Opt.TASK, gid = "mow")
        pass(60)
        assertRinging("Mow the lawn")
    }

    @Test
    fun `a typed chore rings and gets Done, since it isn't on the list`() {
        playFor()
        tap(Opt.TASK, text = "  Call the vet ")
        pass(60)
        assertRinging("Call the vet")
        tap(Opt.DOING)
        assertEquals(listOf(Opt.DONE, Opt.STOP, Opt.DISMISS), question.options.map { it.id })
    }

    @Test
    fun `an empty typed chore is not an answer`() {
        playFor()
        val before = state
        tap(Opt.TASK, text = "  ")
        assertEquals(before, state)
    }

    @Test
    fun `no plan rings at 90 minutes with no heads-up`() {
        playFor(Opt.NO_PLAN)
        pass(89)
        assertNull(state.note)
        pass(1)
        assertRinging("Laundry")
    }

    @Test
    fun `ignoring How long rings at 90 minutes too`() {
        state = rules.start(state, now)
        pass(90)
        assertRinging("Laundry")
    }

    @Test
    fun `a plan no longer than the heads-up skips the heads-up`() {
        val short = BreakRules(BreakSettings(shortPlayMinutes = 10), zone) { "id-${++ids}" }
        state = short.start(state, now)
        state = short.answer(state, question.id, Answer("a", "10", answeredAt = now))
        assertNull(state.session?.headsUpAt)
    }

    @Test
    fun `snoozes are 15 minutes, then 5, then gone`() {
        playFor()
        pass(60)
        assertEquals("Snooze 15 min", question.options.first { it.id == Opt.SNOOZE }.label)
        tap(Opt.SNOOZE)
        pass(14)
        assertNull(state.question)
        pass(1)
        assertEquals("Snooze 5 min", question.options.first { it.id == Opt.SNOOZE }.label)
        tap(Opt.SNOOZE)
        pass(5)
        assertRinging("Laundry")
        assertFalse(question.options.any { it.id == Opt.SNOOZE })
    }

    @Test
    fun `an ignored ring stops after 5 minutes and counts as a snooze`() {
        playFor()
        pass(60)
        pass(5)
        assertNull(state.question)
        assertEquals(1, state.session?.snoozesUsed)
        pass(15)
        assertRinging("Laundry")
    }

    @Test
    fun `once snoozes run out an ignored ring comes back every 15 minutes, and stops after 3 in a row`() {
        playFor()
        pass(60)
        tap(Opt.SNOOZE)
        pass(15)
        tap(Opt.SNOOZE)
        pass(5)
        repeat(2) {
            assertRinging("Laundry")
            pass(5)
            assertNull(state.question)
            pass(14)
            assertNull(state.question)
            pass(1)
        }
        assertRinging("Laundry")
        pass(5)
        assertNull(state.session)
        assertEquals("Nobody answered, so it stopped ringing. When you're ready: Laundry", state.note)
        pass(600)
        assertNull(state.question)
    }

    @Test
    fun `an answer starts the count of ignored rings again`() {
        playFor()
        pass(60)
        pass(5)
        pass(15)
        assertRinging("Laundry")
        assertEquals(1, state.session?.unanswered)
        tap(Opt.SNOOZE)
        assertEquals(0, state.session?.unanswered)
    }

    @Test
    fun `in quiet hours or a rest one ignored ring is enough`() {
        val quiet = BreakRules(BreakSettings(), zone, isQuiet = { it >= Instant.parse("2026-12-24T03:30:00Z") }) { "id-${++ids}" }
        fun ignoreARing(start: String) {
            state = quiet.start(state.copy(session = null, question = null), Instant.parse(start))
            state = quiet.tick(state, state.session!!.ringAt!!)
            assertRinging("Laundry")
            state = quiet.tick(state, question.expiresAt!!)
        }
        ignoreARing("2026-12-24T01:00:00Z")
        assertNotNull("still early, so it comes back", state.session)
        ignoreARing("2026-12-24T03:00:00Z")
        assertNull(state.session)
    }

    @Test
    fun `doing it, completing it and playing on starts the next round`() {
        playFor()
        pass(60)
        tap(Opt.DOING)
        assertEquals("Paused for: Laundry", question.text)
        assertEquals(Alert.SILENT, question.alert)
        assertNull(rules.nextTickAt(state)?.takeIf { it < now + Duration.ofMinutes(60) })
        tap(Opt.COMPLETED)
        assertAsking(Kind.HOW_LONG)
        assertEquals(Alert.NORMAL, question.alert)
        tap("120")
        assertEquals(listOf("Take out the bins", "Mow the lawn"), question.tasks.map { it.name })
        pass(120)
        assertRinging("Take out the bins")
        assertEquals("Snooze 15 min", question.options.first { it.id == Opt.SNOOZE }.label)
    }

    @Test
    fun `not answering How long after a chore ends the session`() {
        playFor()
        pass(60)
        tap(Opt.DOING)
        tap(Opt.COMPLETED)
        pass(10)
        assertNull(state.session)
        assertNull(state.question)
        assertNull(rules.nextTickAt(state))
    }

    @Test
    fun `shower first, then it asks when to do laundry`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        assertAsking(Kind.BLOCKED_BY)
        tap(Opt.SHOWER)
        assertEquals("Shower first. Then: Laundry", question.text)
        assertEquals(listOf(Opt.DONE, Opt.STOP, Opt.DISMISS), question.options.map { it.id })
        tap(Opt.DONE)
        assertAsking(Kind.AFTER_BLOCKER)
        assertEquals(listOf(Opt.NOW, "60", "120", Opt.DISMISS), question.options.map { it.id })
        tap(Opt.NOW)
        assertEquals("Paused for: Laundry", question.text)
    }

    @Test
    fun `laundry in two hours rings again in two hours`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.SHOWER)
        tap(Opt.DONE)
        tap("120")
        pass(119)
        assertNull(state.question)
        pass(1)
        assertRinging("Laundry")
    }

    @Test
    fun `hungry keeps quiet for 30 minutes, then the chore is back`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.HUNGRY)
        assertTrue(state.note!!.startsWith("Go eat. Laundry comes back at 9:30"))
        pass(29)
        assertNull(state.question)
        pass(1)
        assertRinging("Laundry")
    }

    @Test
    fun `tired offers one tiny task and nothing else rings`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.TIRED)
        assertAsking(Kind.TINY_TASK)
        assertEquals("Take out the bins", question.tasks.single().name)
        tap(Opt.DISMISS)
        assertNull(state.question)
        assertNull(rules.nextTickAt(state))
    }

    @Test
    fun `a tiny task can be done and then it's quiet`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.TIRED)
        tap(Opt.DOING)
        assertEquals("Paused for: Take out the bins", question.text)
        tap(Opt.COMPLETED)
        assertNull(state.question)
        assertFalse(rules.order.open(state, now).any { it.id == "bins" })
    }

    @Test
    fun `tired with no tiny task just says resting is fine`() {
        state = state.copy(chores = listOf(Chore("mow", "Mow the lawn", 45)))
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.TIRED)
        assertNull(state.question)
        assertTrue(state.note!!.startsWith("Resting is fine"))
        assertNull(rules.nextTickAt(state))
    }

    @Test
    fun `a chore named under Other comes first now and ranks higher next time`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.OTHER, gid = "mow")
        assertEquals("Mow the lawn first. Then: Laundry", question.text)
        tap(Opt.STOP)
        state = rules.stop(state)
        pass(60 * 24)
        assertEquals(
            listOf("Laundry", "Mow the lawn", "Take out the bins"),
            rules.order.open(state, now).map { it.name }
        )
    }

    @Test
    fun `other can be typed, and naming a listed chore finds it`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.OTHER, text = "mow the LAWN")
        assertEquals("mow", question.tasks.single().gid)
        assertTrue(question.options.any { it.id == Opt.COMPLETED })
    }

    @Test
    fun `not today drops the chore until 11 AM and checks in after 90 minutes`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.NOT_TODAY)
        pass(90)
        assertRinging("Take out the bins")
        val nextDay = Instant.parse("2026-12-24T16:00:00Z")
        assertFalse(rules.order.open(state, nextDay - Duration.ofMinutes(1)).any { it.id == "laundry" })
        assertTrue(rules.order.open(state, nextDay).any { it.id == "laundry" })
    }

    @Test
    fun `ignoring What's blocking you for a minute is Not today`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        pass(1)
        assertNull(state.question)
        assertEquals(LoggedAnswer.IGNORED, state.log.last().option)
        pass(90)
        assertRinging("Take out the bins")
    }

    @Test
    fun `it asks what's blocking you once per break, even after two snoozes`() {
        playFor()
        pass(60)
        tap(Opt.SNOOZE)
        pass(15)
        tap(Opt.SNOOZE)
        pass(5)
        tap(Opt.NOT_THIS)
        tap(Opt.HUNGRY)
        pass(30)
        tap(Opt.NOT_THIS)
        assertNull(state.question)
        pass(90)
        assertRinging("Laundry")
        tap(Opt.NOT_THIS)
        assertAsking(Kind.BLOCKED_BY)
    }

    @Test
    fun `it's running is remembered and leaves the chore alone for an hour`() {
        playFor()
        tap(Opt.TASK, gid = "mow")
        pass(60)
        tap(Opt.DOING)
        tap(Opt.RUNNING)
        assertTrue(rules.order.runsByItself(state, "mow the lawn"))
        assertFalse(rules.order.open(state, now).any { it.id == "mow" })
        assertTrue(rules.order.open(state, now + Duration.ofMinutes(61)).any { it.id == "mow" })
    }

    @Test
    fun `I've stopped ends it and leaves the chore as a silent line`() {
        playFor()
        pass(60)
        tap(Opt.STOPPED)
        assertNull(state.session)
        assertEquals("When you're ready: Laundry", state.note)
        assertNull(rules.nextTickAt(state))
    }

    @Test
    fun `Done never tapped clears after an hour and is logged as ignored`() {
        playFor()
        pass(60)
        tap(Opt.DOING)
        pass(60)
        assertNull(state.question)
        assertNull(state.session)
        assertEquals(LoggedAnswer(now, Kind.IN_PROGRESS, LoggedAnswer.IGNORED, "Laundry"), state.log.last())
    }

    @Test
    fun `with no chores it asks you to type one and still rings`() {
        state = BreakState()
        playFor()
        assertEquals("What should the break be for?", question.text)
        assertTrue(question.allowText)
        pass(60)
        assertAsking(Kind.TIME_UP)
        assertEquals("Pause for one chore, then come back.", question.text)
        tap(Opt.DOING)
        assertEquals("Paused for: one chore", question.text)
    }

    @Test
    fun `a phone that was off past the ring doesn't ring late`() {
        playFor()
        pass(60 * 5)
        assertNull(state.question)
        assertNull(state.session)
        assertEquals("When you're ready: Laundry", state.note)
    }

    @Test
    fun `a phone that comes back 4 minutes late still rings`() {
        playFor()
        pass(64)
        assertRinging("Laundry")
    }

    @Test
    fun `late and double taps do nothing`() {
        playFor()
        pass(60)
        val old = question.id
        tap(Opt.SNOOZE)
        val after = state
        assertEquals(after, rules.answer(state, old, Answer("b", Opt.DOING, answeredAt = now)))
        assertEquals(after, rules.answer(state, "nonsense", Answer("b", Opt.DOING, answeredAt = now)))
    }

    @Test
    fun `starting twice keeps the first plan`() {
        playFor()
        val planned = state
        assertEquals(planned, rules.start(state, now + Duration.ofMinutes(5)))
    }

    @Test
    fun `the next wake-up is the heads-up, then the ring`() {
        playFor()
        assertEquals(now + Duration.ofMinutes(50), rules.nextTickAt(state))
        pass(50)
        assertEquals(now + Duration.ofMinutes(10), rules.nextTickAt(state))
        pass(10)
        assertEquals(now + Duration.ofMinutes(5), rules.nextTickAt(state))
        assertNotNull(state.session)
    }

    @Test
    fun `every answer is logged with the chore and the time`() {
        playFor()
        pass(60)
        tap(Opt.NOT_THIS)
        assertEquals(LoggedAnswer(now, Kind.TIME_UP, Opt.NOT_THIS, "Laundry"), state.log.last())
        tap(Opt.OTHER, text = "Vacuum")
        assertEquals(LoggedAnswer(now, Kind.BLOCKED_BY, Opt.OTHER, "Laundry", "Vacuum"), state.log.last())
    }

    @Test
    fun `a plan over midnight and over the clock change rings after the right number of minutes`() {
        listOf("2026-12-24T04:30:00Z", "2027-03-14T06:30:00Z", "2026-11-01T05:30:00Z").forEach { late ->
            now = Instant.parse(late)
            state = BreakState(chores = state.chores)
            playFor("120")
            pass(119)
            assertAsking(Kind.PICK_CHORE)
            pass(1)
            assertRinging("Laundry")
        }
    }

    @Test
    fun `flying to another time zone moves when the day starts, never the ring`() {
        playFor("60")
        val inTokyo = BreakRules(BreakSettings(), ZoneId.of("Asia/Tokyo")) { "id-${++ids}" }
        assertEquals(rules.nextTickAt(state), inTokyo.nextTickAt(state))
        assertEquals("2026-12-23", rules.order.day(now).toString())
        assertEquals("2026-12-23", inTokyo.order.day(Instant.parse("2026-12-24T01:59:00Z")).toString())
        assertEquals("2026-12-24", inTokyo.order.day(Instant.parse("2026-12-24T02:00:00Z")).toString())
    }

    @Test
    fun `whatever is tapped and whenever, it never gets stuck or rings in the past`() {
        val random = java.util.Random(7)
        val asked = mutableSetOf<String>()
        repeat(1500) {
            now = Instant.parse("2026-12-24T01:00:00Z")
            state = rules.start(BreakState(chores = state.chores.map { it.copy(hiddenUntil = null) }), now)
            repeat(60) {
                val options = state.question?.options.orEmpty()
                // Whatever is asked, now or in a version to come, there's a way out of it.
                state.question?.let { asked += it.kind; assertEquals(it.text, 1, options.count { o -> o.label == "Dismiss" }) }
                if (options.isNotEmpty() && random.nextInt(3) > 0) {
                    val option = options[random.nextInt(options.size)].id
                    val text = if (random.nextBoolean()) "Vacuum" else null
                    state = rules.answer(state, question.id, Answer("a", option, text = text, answeredAt = now))
                }
                // Often right away or just when it's due: a ring and "What's blocking you?" are over in minutes.
                when (random.nextInt(4)) {
                    0 -> pass(random.nextInt(100).toLong())
                    1 -> rules.nextTickAt(state)?.let { now = it; pass(0) }
                }
                rules.nextTickAt(state)?.let { next -> assertTrue("$next is not after $now", next > now) }
                if (state.session != null) assertNotNull("a session with nothing left to happen", rules.nextTickAt(state))
            }
        }
        assertEquals(
            setOf(Kind.HOW_LONG, Kind.PICK_CHORE, Kind.TIME_UP, Kind.BLOCKED_BY, Kind.AFTER_BLOCKER, Kind.TINY_TASK, Kind.IN_PROGRESS),
            asked
        )
    }

    /** Taps to each question of a break, and back to the game when it's dismissed. */
    @Test
    fun `dismissing a break's question keeps the chore for the next one`() {
        val ways = mapOf(
            Kind.TIME_UP to listOf(),
            Kind.IN_PROGRESS to listOf(Opt.DOING),
            Kind.BLOCKED_BY to listOf(Opt.NOT_THIS),
            Kind.AFTER_BLOCKER to listOf(Opt.NOT_THIS, Opt.SHOWER, Opt.DONE)
        ).toList() + (Kind.IN_PROGRESS to listOf(Opt.NOT_THIS, Opt.SHOWER))
        for ((kind, taps) in ways) {
            playFor()
            pass(60)
            taps.forEach { tap(it) }
            assertAsking(kind)
            val chores = state.chores
            tap(Opt.DISMISS)
            assertNull("nothing is asked in its place", state.question)
            assertNull(state.note)
            assertEquals("nothing is done or turned down", chores, state.chores)
            pass(89)
            assertNull(kind, state.question)
            pass(1)
            assertRinging("Laundry")
            assertTrue("it can ask what's blocking you again", question.options.any { it.id == Opt.SNOOZE })
            tap(Opt.NOT_THIS)
            assertAsking(Kind.BLOCKED_BY)
            state = BreakState(chores = state.chores)
        }
    }

    @Test
    fun `dismissing how long means you aren't playing after all`() {
        state = rules.start(state, now)
        tap(Opt.DISMISS)
        assertNull(state.session)
        assertNull(state.question)
        assertNull(rules.nextTickAt(state))
    }

    @Test
    fun `dismissing which chore keeps the first one and the time`() {
        playFor()
        tap(Opt.DISMISS)
        assertNull(state.question)
        pass(60)
        assertRinging("Laundry")
    }

    @Test
    fun `tasks from the assistant join the phone's own chores and keep Not today`() {
        val study = Task("2", "Research", 120, pick = Pick("study", 30, "study (30x2)"))
        val wash = Task("3", "Bedding", 15, selfRunning = true)
        state = rules.withTasks(state, listOf(study, wash))
        assertEquals(
            listOf("Laundry", "Bedding", "Take out the bins", "study", "Mow the lawn"),
            rules.order.open(state, now).map { it.name }
        )
        playFor()
        tap(Opt.TASK, gid = state.chores.first { it.name == "study" }.id)
        pass(60)
        tap(Opt.NOT_THIS)
        tap(Opt.NOT_TODAY)
        state = rules.withTasks(state, listOf(study, wash))
        assertFalse(rules.order.open(state, now).any { it.name == "study" })
        state = rules.withTasks(state, emptyList())
        assertEquals(listOf("mow", "laundry", "bins"), state.chores.map { it.id })
    }

    @Test
    fun `completing a task leaves it to the assistant's next list`() {
        val study = Task("2", "Research", 120, pick = Pick("study", 30, "study (30x2)"))
        state = rules.withTasks(BreakState(), listOf(study))
        playFor()
        pass(60)
        tap(Opt.DOING)
        tap(Opt.COMPLETED)
        assertNull(state.chores.single().hiddenUntil)
    }
}
