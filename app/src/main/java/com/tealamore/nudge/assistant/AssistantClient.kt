package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Activity
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.AnswerReply
import com.tealamore.nudge.contract.Completion
import com.tealamore.nudge.contract.CompletionReply
import com.tealamore.nudge.contract.ContractJson
import com.tealamore.nudge.contract.CopyReply
import com.tealamore.nudge.contract.Current
import com.tealamore.nudge.contract.Device
import com.tealamore.nudge.contract.ErrorReply
import com.tealamore.nudge.contract.FreeReply
import com.tealamore.nudge.contract.HouseStatus
import com.tealamore.nudge.contract.HouseTimer
import com.tealamore.nudge.contract.LoadReply
import com.tealamore.nudge.contract.NewStart
import com.tealamore.nudge.contract.NewTask
import com.tealamore.nudge.contract.NewTaskReply
import com.tealamore.nudge.contract.NewTimer
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.QuestionList
import com.tealamore.nudge.contract.RestReply
import com.tealamore.nudge.contract.RestRequest
import com.tealamore.nudge.contract.Riding
import com.tealamore.nudge.contract.SettingsRequest
import com.tealamore.nudge.contract.StartReply
import com.tealamore.nudge.contract.StartWorkflow
import com.tealamore.nudge.contract.TaskList
import com.tealamore.nudge.contract.TimerReply
import com.tealamore.nudge.contract.Update
import com.tealamore.nudge.contract.Whereabouts
import com.tealamore.nudge.contract.WorkflowReply
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration

/** The assistant didn't answer as itself: no network, it's off, or something else is there. Try later. */
open class Unreachable(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Something answered, but not in a way this version understands. */
class Unreadable(message: String, cause: Throwable? = null) : Unreachable(message, cause)

/** The key is wrong (401) or isn't the app's (403). Trying again won't help until it's changed. */
class KeyRefused(val why: Link = Link.KEY_REFUSED) : Exception("The assistant refused the key")

/** What was downloaded isn't the build that was offered. */
class WrongBuild : Exception("The build isn't what was offered")

/** The assistant understood and said no. Never sent again. */
class Rejected(val status: Int, val code: String) : Exception("$status $code")

/**
 * The app's calls to the assistant, as "App to assistant" in the contract lists them. Every call
 * blocks, so make them off the main thread. Nothing here writes to the log.
 */
class AssistantClient(http: OkHttpClient, private val address: HttpUrl, private val key: String) {

    // A redirect could take the key somewhere else, so none is followed.
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    /** For a whole build, which takes longer than an answer. */
    private val patient by lazy { this.http.newBuilder().callTimeout(Duration.ofMinutes(10)).build() }

    fun current(): Current = call(Current.serializer(), "current")

    fun question(id: String): Question = call(Question.serializer(), "questions/${segment(id)}")

    fun answer(questionId: String, answer: Answer): AnswerReply = call(
        AnswerReply.serializer(),
        "questions/${segment(questionId)}/answer",
        "POST",
        body(Answer.serializer(), answer)
    )

    fun tasks(): TaskList = call(TaskList.serializer(), "tasks")

    /** Throws [Rejected] when it can't go to Asana. An assistant from before this call answers that too. */
    fun add(task: NewTask): NewTaskReply =
        call(NewTaskReply.serializer(), "tasks", "POST", body(NewTask.serializer(), task))

    /** The same id never starts anything twice. Throws [Rejected] when it's off the list by now. */
    fun start(start: NewStart): StartReply = call(StartReply.serializer(), "starts", "POST", body(NewStart.serializer(), start))

    fun home(whereabouts: Whereabouts) = send("home", "PUT", body(Whereabouts.serializer(), whereabouts)) { }

    fun ride(riding: Riding) = send("ride", "PUT", body(Riding.serializer(), riding)) { }

    fun complete(completion: Completion): CompletionReply = call(
        CompletionReply.serializer(),
        "completions",
        "POST",
        body(Completion.serializer(), completion)
    )

    /** Throws [Rejected] with [TOO_LATE] once Asana has been told. */
    fun undo(completionId: String) = send("completions/${segment(completionId)}", "DELETE", null) { }

    fun register(device: Device) =
        send("device", "PUT", body(Device.serializer(), device)) { }

    /** Everything waiting for an answer, newest first. */
    fun openQuestions(): List<Question> = call(QuestionList.serializer(), "questions?status=open").questions

    fun activity(): Activity = call(Activity.serializer(), "activity")

    fun startLaundry(): WorkflowReply =
        call(WorkflowReply.serializer(), "workflows", "POST", body(StartWorkflow.serializer(), StartWorkflow("laundry")))

    /** What there is to say about a load now. Throws [Rejected] when it's put away already. */
    fun askAboutLoad(id: String): Question =
        call(LoadReply.serializer(), "workflows/${segment(id)}/ask", "POST", NOTHING).question

    /** The same id never starts a second timer. */
    fun startTimer(timer: NewTimer): HouseTimer =
        call(TimerReply.serializer(), "timers", "POST", body(NewTimer.serializer(), timer)).timer

    /** Throws [Rejected] with [TOO_LATE] when it already went off. */
    fun cancelTimer(id: String) = send("timers/${segment(id)}", "DELETE", null) { }

    /** The last 50, whatever became of them, newest first. */
    fun recentQuestions(): List<Question> = call(QuestionList.serializer(), "questions?status=recent").questions

    fun free(): Question? = call(FreeReply.serializer(), "free", "POST", NOTHING).question

    fun rest(request: RestRequest): RestReply = call(
        RestReply.serializer(), "rest", "PUT",
        fields { if (request.tonight) put("tonight", true) else put("minutes", request.minutes ?: 0) }
    )

    fun status(): HouseStatus = call(HouseStatus.serializer(), "status")

    fun change(request: SettingsRequest): HouseStatus = call(
        HouseStatus.serializer(), "settings", "PUT",
        fields {
            request.quietHours?.let { hours ->
                putJsonObject("quiet_hours") {
                    put("start", hours.start)
                    put("end", hours.end)
                }
            }
            request.nudgeEngine?.let { put("nudge_engine", it) }
            request.updates?.let { put("updates", it) }
        }
    )

    fun copyAsana(): CopyReply = call(CopyReply.serializer(), "sync", "POST", NOTHING)

    /** Whether there's a build of this app newer than [have]. */
    fun update(have: Int): Update = call(Update.serializer(), "updates/app?have=$have")

    /**
     * Saves a build as [to]. Nothing is there under that name until all of it has arrived and is
     * exactly what was offered, or it throws [WrongBuild].
     */
    fun download(offer: Offer, to: File) {
        val unfinished = File(to.path + ".part")
        try {
            send("updates/app/${offer.version}/file", "GET", null, patient) { save(it, offer, unfinished) }
            Files.move(unfinished.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            unfinished.delete()
        }
    }

    private fun save(response: Response, offer: Offer, to: File) {
        val from = response.body?.byteStream() ?: throw WrongBuild()
        var size = 0L
        to.outputStream().use { file ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = from.read(buffer)
                if (read < 0) break
                size += read
                // Never more than was offered, whatever keeps coming.
                if (size > offer.size) throw WrongBuild()
                file.write(buffer, 0, read)
            }
        }
        if (!offer.isIn(to)) throw WrongBuild()
    }

    /** For calls where leaving a field out means something else than sending null. */
    private fun fields(fill: JsonObjectBuilder.() -> Unit) = buildJsonObject(fill).toString().toRequestBody(JSON)

    private fun <T> body(type: KSerializer<T>, value: T) = ContractJson.encodeToString(type, value).toRequestBody(JSON)

    private fun <T> call(reply: KSerializer<T>, path: String, method: String = "GET", body: RequestBody? = null): T =
        send(path, method, body) { response ->
            try {
                ContractJson.decodeFromString(reply, read(response))
            } catch (e: IllegalArgumentException) {
                throw Unreadable("That isn't what the assistant answers", e)
            }
        }

    private fun <T> send(
        path: String,
        method: String,
        body: RequestBody?,
        http: OkHttpClient = this.http,
        onSuccess: (Response) -> T
    ): T {
        val request = Request.Builder()
            .url(requireNotNull(address.resolve("v1/$path")))
            .header("Authorization", "Bearer $key")
            .method(method, body)
            .build()
        try {
            http.newCall(request).execute().use { response ->
                if (response.isSuccessful) return onSuccess(response)
                throw problem(response)
            }
        } catch (e: IOException) {
            throw Unreachable("No answer from the assistant", e)
        }
    }

    private fun problem(response: Response): Exception {
        // 408 and 429 ask to wait, so what was sent isn't refused.
        if (response.code !in 400..499 || response.code == 408 || response.code == 429) {
            return Unreachable("The assistant answered ${response.code}")
        }
        // Only the assistant's own errors count as a no. Another server's 404 must not drop an answer.
        val error = try {
            ContractJson.decodeFromString(ErrorReply.serializer(), read(response)).error
        } catch (e: IllegalArgumentException) {
            return Unreachable("Something else answered ${response.code}", e)
        }
        return when {
            error.code == "bad_host" -> KeyRefused(Link.ADDRESS_REFUSED)
            error.code == "wrong_part" -> KeyRefused(Link.KEY_OF_ANOTHER)
            response.code == 401 || response.code == 403 -> KeyRefused()
            else -> Rejected(response.code, error.code)
        }
    }

    private fun read(response: Response): String {
        val source = response.body?.source() ?: return ""
        if (source.request(LARGEST_REPLY + 1)) throw Unreachable("The reply is too large")
        return source.readUtf8()
    }

    private fun segment(id: String) =
        HttpUrl.Builder().scheme("https").host("x").addPathSegment(id).build().encodedPathSegments.single()

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val NOTHING = "{}".toRequestBody(JSON)
        const val TOO_LATE = "too_late"
        private const val LARGEST_REPLY = 1024L * 1024

        fun http(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(5))
            .callTimeout(Duration.ofSeconds(10))
            .build()
    }
}
