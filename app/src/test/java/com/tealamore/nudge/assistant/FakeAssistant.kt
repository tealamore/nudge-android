package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Activity
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.AnswerReply
import com.tealamore.nudge.contract.Completion
import com.tealamore.nudge.contract.ContractJson
import com.tealamore.nudge.contract.Current
import com.tealamore.nudge.contract.Device
import com.tealamore.nudge.contract.HouseTimer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.NewStart
import com.tealamore.nudge.contract.LoadReply
import com.tealamore.nudge.contract.NewTask
import com.tealamore.nudge.contract.NewTimer
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.QuestionList
import com.tealamore.nudge.contract.Riding
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.StartReply
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.TaskList
import com.tealamore.nudge.contract.TimerReply
import com.tealamore.nudge.contract.Update
import com.tealamore.nudge.contract.Workflow
import com.tealamore.nudge.contract.WorkflowReply
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.security.MessageDigest
import java.time.Instant

/**
 * A stand-in for the assistant over real HTTP, written from the spec's contract and not from the
 * app's code: keys, errors, questions that close once answered, and one reply per answer id.
 */
class FakeAssistant : AutoCloseable {

    val server = MockWebServer()
    val key = "test-key"

    var session: Session? = null
    val questions = linkedMapOf<String, Question>()
    val answers = mutableListOf<Pair<String, Answer>>()

    var tasks = listOf<Task>()
    var others = listOf<Task>()
    var day = "2026-12-23"
    val devices = mutableListOf<Device>()

    /** What Asana would have been told, by completion id. An undo in time takes it out again. */
    val completed = linkedMapOf<String, Completion>()
    var undoStillPossible = true

    /** An assistant from before laundry and timers moved to the app. */
    var hasReminders = true
    val workflows = mutableListOf<Workflow>()
    val timers = linkedMapOf<String, HouseTimer>()

    /** The bodies of the calls that change something in the house, as they came. */
    val controls = mutableListOf<Pair<String, String>>()
    var status = """
        {"rest_until": null, "quiet_hours": {"start": "22:30", "end": "08:30"}, "quiet_now": false,
         "nudges_today": 2, "nudge_cap": 6, "nudge_engine": "shadow",
         "asana": {"on": true, "last_sync": "2026-12-24T01:00:00Z", "failures": 0}, "weather_updated_at": null,
         "updates": "on", "pushes": "on", "at_home": null, "versions": [
            {"part": "assistant", "device": null, "version": 40, "seen_at": null},
            {"part": "app", "device": "main", "version": 41, "seen_at": "2026-12-24T00:50:00Z"},
            {"part": "watcher", "device": "laptop", "version": 38, "seen_at": "2026-12-24T00:55:00Z"},
            {"part": "watcher", "device": "main", "version": 0, "seen_at": "2026-12-24T00:56:00Z"}]}
    """

    /** The build it hands out, and what it says about it. */
    var build: Pair<ByteArray, Update>? = null

    /** An assistant from before the task list existed. */
    var hasTaskCalls = true

    /** What you started by yourself, by the id the phone gave it. */
    val started = linkedMapOf<String, NewStart>()

    /** What it was told about whether you're home, exactly as it came. */
    val home = mutableListOf<String>()

    /** What it was told about you being in a car. */
    val rides = mutableListOf<Riding>()
    var knowsRides = true

    /** An assistant from before you could start a task. */
    var knowsHomeAndStarts = true

    /** What Asana was asked to add, by the id the phone gave it. */
    val added = linkedMapOf<String, NewTask>()

    /** What it has, but Asana doesn't yet. */
    val adding = linkedMapOf<String, NewTask>()
    var asanaDown = false
    var asanaRefuses = false

    /** What it had taken, and Asana refused later. */
    val refused = linkedMapOf<String, NewTask>()

    /** An assistant from before the app could add tasks. */
    var canAdd = true

    /** What the assistant does with an answer, like asking what follows from it. */
    @Volatile
    var onAnswer: () -> Unit = {}

    /** Questions it has, but whose time hasn't come by its own clock. */
    val notDue = mutableSetOf<String>()

    /** Happens once it has made its list of open questions, and before the app has that. */
    @Volatile
    var afterList: () -> Unit = {}

    /** Cuts the connection for this many requests. */
    @Volatile
    var dropNext = 0

    /** Takes in the next request but loses the reply and the connection, like a phone going into a tunnel. */
    @Volatile
    var loseNextReply = false

    /** Answers everything with this instead. */
    @Volatile
    var broken: (() -> MockResponse)? = null

    /** Turns down every answer with this status, and keeps the question open. */
    @Volatile
    var refuseAnswers: Int? = null

    /** Answers this one path with this instead. */
    @Volatile
    var odd: Pair<String, String>? = null

    var undoUntil = "2026-12-24T01:30:30Z"

    private val replies = mutableMapOf<String, String>()

    /** What each completion took off the list, for its undo. */
    private val takenOff = mutableMapOf<String, List<Task>>()
    private val takenOffOthers = mutableMapOf<String, List<Task>>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@FakeAssistant) { handle(request) }
        }
        server.start()
    }

    /** Hands out [bytes] as [version], told honestly unless [told] says otherwise. */
    fun offer(version: Int, bytes: ByteArray, told: (Update) -> Update = { it }) {
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        build = bytes to told(Update(version, sha256, bytes.size.toLong()))
    }

    fun ask(id: String, kind: String = "nudge", vararg options: String = arrayOf("doing", "snooze", "not_this"), alert: String = "normal") {
        questions[id] = Question(id, kind, alert = alert, text = "Question $id", options = options.map { Option(it, it) },
            createdAt = Instant.parse("2026-12-24T01:00:00Z"))
    }

    private fun handle(request: RecordedRequest): MockResponse {
        if (dropNext > 0) {
            dropNext--
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        broken?.let { return it() }
        odd?.let { (path, body) -> if (request.path == path) return json(body) }
        if (request.getHeader("Authorization") != "Bearer $key") return error(401, "bad_key")
        val path = request.path!!.trim('/').split('/')
        return when {
            request.path == "/v1/current" -> json(ContractJson.encodeToString(Current.serializer(), Current(session, due())))
            path.size == 3 && path[1] == "questions" && request.method == "GET" ->
                questions[path[2]]?.let { json(ContractJson.encodeToString(Question.serializer(), it)) }
                    ?: error(404, "not_found")
            path.size == 4 && path[1] == "questions" && path[3] == "answer" ->
                refuseAnswers?.let { error(it, "bad_field") } ?: answer(path[2], request)
            !hasTaskCalls -> error(404, "no_such_path")
            request.path == "/v1/questions?status=open" && hasReminders -> json(
                ContractJson.encodeToString(
                    QuestionList.serializer(), QuestionList(questions.values.reversed().filter { it.status == "open" && it.id !in notDue })
                )
            ).also { afterList() }
            request.path == "/v1/questions?status=recent" -> json(
                ContractJson.encodeToString(QuestionList.serializer(), QuestionList(questions.values.reversed().take(50)))
            )
            request.path == "/v1/status" -> json(status)
            request.path!!.startsWith("/v1/updates/app?have=") ->
                build?.second.takeIf { "paused" !in status }?.let { json(ContractJson.encodeToString(Update.serializer(), it)) }
                    ?: json("""{"version": null}""")
            build != null && request.path == "/v1/updates/app/${build!!.second.version}/file" -> {
                val response = MockResponse().setBody(Buffer().write(build!!.first))
                if (loseNextReply) {
                    loseNextReply = false
                    response.setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else response
            }
            request.path in listOf("/v1/free", "/v1/rest", "/v1/settings", "/v1/sync") -> control(request)
            request.path == "/v1/activity" && hasReminders ->
                json(ContractJson.encodeToString(Activity.serializer(), Activity(workflows, timers.values.toList())))
            request.path == "/v1/workflows" && hasReminders -> startLaundry()
            path.size == 4 && path[1] == "workflows" && path[3] == "ask" -> askAbout(path[2])
            request.path == "/v1/timers" && hasReminders -> {
                val asked = ContractJson.decodeFromString(NewTimer.serializer(), request.body.readUtf8())
                val timer = timers.getOrPut(asked.id) {
                    HouseTimer(asked.id, asked.label, Instant.parse("2026-12-24T01:30:00Z").plusSeconds(asked.minutes * 60L))
                }
                json(ContractJson.encodeToString(TimerReply.serializer(), TimerReply(timer)))
            }
            path.size == 3 && path[1] == "timers" && hasReminders ->
                if (timers.remove(path[2]) == null) error(409, "too_late") else MockResponse().setResponseCode(204)
            request.path == "/v1/starts" && knowsHomeAndStarts -> start(request)
            request.path == "/v1/home" && knowsHomeAndStarts -> {
                home += request.body.readUtf8()
                MockResponse().setResponseCode(204)
            }
            request.path == "/v1/ride" && knowsRides -> {
                rides += ContractJson.decodeFromString(Riding.serializer(), request.body.readUtf8())
                MockResponse().setResponseCode(204)
            }
            request.path == "/v1/tasks" && request.method == "POST" -> if (canAdd) add(request) else error(405, "wrong_method")
            request.path == "/v1/tasks" ->
                json(ContractJson.encodeToString(TaskList.serializer(), TaskList(day, tasks, others, adding.values.toList(), refused.values.toList())))
            request.path == "/v1/device" && request.method == "PUT" -> {
                devices += ContractJson.decodeFromString(Device.serializer(), request.body.readUtf8())
                MockResponse().setResponseCode(204)
            }
            request.path == "/v1/completions" && request.method == "POST" -> complete(request)
            path.size == 3 && path[1] == "completions" && request.method == "DELETE" -> when {
                path[2] !in completed -> error(404, "not_found")
                !undoStillPossible -> error(409, "too_late")
                else -> {
                    completed.remove(path[2])
                    tasks = tasks + takenOff.remove(path[2]).orEmpty()
                    others = others + takenOffOthers.remove(path[2]).orEmpty()
                    json("""{"status": "undone"}""")
                }
            }
            else -> error(404, "no_such_path")
        }
    }

    private fun control(request: RecordedRequest): MockResponse {
        val body = request.body.readUtf8()
        controls += "${request.method} ${request.path}" to body
        return when (request.path) {
            "/v1/free" -> {
                val question = due()?.let { ContractJson.encodeToString(Question.serializer(), it) }
                json("""{"question": $question}""")
            }
            "/v1/rest" -> json(if (":0}" in body) """{"rest_until": null}""" else """{"rest_until": "2099-01-01T03:00:00Z"}""")
            "/v1/settings" -> {
                if ("learned" in body) status = status.replace("shadow", "learned")
                if ("paused" in body) status = status.replace(""""updates": "on"""", """"updates": "paused"""")
                if ("23:15" in body) status = status.replace("22:30", "23:15")
                json(status)
            }
            else -> json("""{"status": "ok", "last_sync": "2026-12-24T01:00:00Z"}""")
        }
    }

    private fun startLaundry(): MockResponse {
        val inTheWasher = workflows.firstOrNull { it.text.startsWith("Wash") }
        val load = inTheWasher ?: Workflow("${7 + workflows.size}", "laundry", "Washing", Instant.parse("2026-12-24T01:40:00Z"), canAsk = true)
            .also { workflows += it }
        return json(ContractJson.encodeToString(WorkflowReply.serializer(), WorkflowReply(inTheWasher == null, load)))
    }

    /** One question for each load, however often you ask. */
    private fun askAbout(load: String): MockResponse {
        if (workflows.none { it.id == load }) return error(404, "not_found")
        val id = "load-$load"
        if (id !in questions) ask(id, "workflow", "put_away", "Dismiss")
        return json(ContractJson.encodeToString(LoadReply.serializer(), LoadReply(questions.getValue(id))))
    }

    private fun add(request: RecordedRequest): MockResponse {
        val task = ContractJson.decodeFromString(NewTask.serializer(), request.body.readUtf8())
        if (asanaRefuses && !asanaDown) {
            refused[task.id] = task
            return error(409, "not_added")
        }
        if (task.id !in added && task.id !in adding) {
            if (asanaDown) adding[task.id] = task else putInAsana(task)
        }
        if (loseNextReply) {
            loseNextReply = false
            dropNext = 10
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        return json("""{"status": "${if (task.id in added) "added" else "saved"}"}""")
    }

    /** Asana is back, and the assistant tells it what it kept. */
    @Synchronized
    fun asanaBack() {
        asanaDown = false
        if (asanaRefuses) refused += adding else adding.values.forEach(::putInAsana)
        adding.clear()
    }

    private fun putInAsana(new: NewTask) {
        added[new.id] = new
        val gid = "${900 + added.size}"
        val task = Task(
            gid, new.name, new.minutes, dueOn = day, firstDueOn = day,
            pick = new.minutes?.let { Pick(new.name, it) }, url = "https://app.asana.com/0/0/$gid"
        )
        if (task.pick == null) others = others + task else tasks = tasks + task
    }

    /** Whatever else it asks about a chore makes way, and a game is paused for it. */
    private fun start(request: RecordedRequest): MockResponse {
        val start = ContractJson.decodeFromString(NewStart.serializer(), request.body.readUtf8())
        val again = questions[start.id]
        if (again == null) {
            val task = (tasks + others).firstOrNull {
                it.gid == start.taskGid && it.pick?.subtask == start.subtask && it.pick?.blockMinutes == start.blockMinutes
            } ?: return error(409, "not_started")
            started[start.id] = start
            questions.replaceAll { _, q -> if (q.status == "open" && q.kind != "deadline") q.copy(status = "replaced") else q }
            session = session?.copy(state = SessionState.PAUSED, ringAt = null)
            questions[start.id] = Question(
                start.id, Kind.IN_PROGRESS, alert = "silent", sessionId = session?.id, text = "Doing: ${task.name}",
                options = listOf(Option("completed", "Done"), Option("stop", "Stop for now"), Option("running", "It's running")),
                tasks = listOf(task), createdAt = start.startedAt
            )
        }
        if (loseNextReply) {
            loseNextReply = false
            dropNext = 10
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        return json(ContractJson.encodeToString(StartReply.serializer(), StartReply(questions.getValue(start.id))))
    }

    private fun complete(request: RecordedRequest): MockResponse {
        val completion = ContractJson.decodeFromString(Completion.serializer(), request.body.readUtf8())
        val again = completion.id in completed
        if (!again && (tasks + others).none { it.gid == completion.taskGid }) {
            return json("""{"status": "already_completed", "undo_until": null}""")
        }
        if (!again && completion.subtask != null && tasks.none { it.gid == completion.taskGid && it.pick?.subtask == completion.subtask }) {
            return json("""{"status": "not_found", "undo_until": null}""")
        }
        completed[completion.id] = completion
        if (!again) {
            val (off, left) = tasks.partition { it.gid == completion.taskGid && it.pick?.subtask == completion.subtask }
            tasks = left
            takenOff[completion.id] = off
            if (completion.subtask == null) {
                val (done, open) = others.partition { it.gid == completion.taskGid }
                others = open
                takenOffOthers[completion.id] = done
            }
        }
        if (loseNextReply) {
            loseNextReply = false
            dropNext = 10
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        return json("""{"status": "completed", "undo_until": "$undoUntil"}""")
    }

    private fun answer(id: String, request: RecordedRequest): MockResponse {
        val answer = ContractJson.decodeFromString(Answer.serializer(), request.body.readUtf8())
        val question = questions[id] ?: return error(404, "not_found")
        val reply = replies.getOrPut(answer.answerId) {
            val open = question.status == "open"
            if (open) {
                questions[id] = question.copy(status = "answered")
                if (answer.option == "completed") tasks = tasks.filterNot { it.gid == question.tasks.firstOrNull()?.gid }
                answers += id to answer
                onAnswer()
            }
            ContractJson.encodeToString(
                AnswerReply.serializer(), AnswerReply(if (open) "accepted" else "ignored", session, due())
            )
        }
        if (loseNextReply) {
            loseNextReply = false
            dropNext = 10
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        return json(reply)
    }

    /** The loudest one, then the newest. */
    private fun due(): Question? = questions.values.reversed().filter { it.status == "open" }
        .maxByOrNull { listOf("silent", "normal", "ring").indexOf(it.alert) }

    fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    fun error(status: Int, code: String) = json("""{"error": {"code": "$code", "message": "No"}}""", status)

    override fun close() = server.shutdown()
}
