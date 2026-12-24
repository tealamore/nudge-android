package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Current
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.data.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class Link { NOT_SET_UP, UNKNOWN, OK, UNREACHABLE, KEY_REFUSED }

/** What the app last heard from the assistant, and what it still has to tell it. */
@Serializable
data class AssistantState(
    val link: Link = Link.UNKNOWN,
    val session: Session? = null,
    val question: Question? = null,
    /** Oldest first. Sent in this order, so the assistant sees things happen as they did. */
    val unsent: List<Unsent> = emptyList(),
    /** An answer is on its way, so the next question may be about to arrive. */
    val sending: Boolean = false
)

/** Something you did that the assistant hasn't confirmed yet. [id] is the same on every try. */
@Serializable
sealed interface Unsent {
    val id: String
}

@Serializable
@SerialName("answer")
data class SavedAnswer(val questionId: String, val answer: Answer) : Unsent {
    override val id get() = answer.answerId
}

/**
 * Questions from the assistant and answers back to it. An answer is saved before it's sent, so it
 * survives no signal, a sleeping PC and a restart, and is sent once the assistant is back.
 */
class Assistant(
    private val saved: JsonFile<AssistantState>,
    /** Null until an address and a key are set. */
    private val client: () -> AssistantClient?,
    private val onChange: (before: AssistantState, after: AssistantState) -> Unit = { _, _ -> }
) {
    private val _state = MutableStateFlow(saved.read().copy(sending = false))
    val state: StateFlow<AssistantState> = _state.asStateFlow()

    /** Only one sync at a time, or two could send the same answers out of order. */
    private val syncing = Any()

    /** Saves the answer and takes the question off the screen. Call [sync] to send it. */
    fun answer(questionId: String, answer: Answer) = update { state ->
        val question = state.question
        // A second tap, or a tap on a question that has since changed.
        if (question?.id != questionId || question.options.none { it.id == answer.option }) state
        else state.copy(question = null, unsent = state.unsent + SavedAnswer(questionId, answer), sending = true)
    }

    /**
     * Sends what's saved, then asks what's current. Blocks. Returns whether to try again later.
     */
    fun sync(): Boolean = synchronized(syncing) {
        val client = client()
        if (client == null) {
            update { it.copy(link = Link.NOT_SET_UP, sending = false) }
            return false
        }
        try {
            sendAll(client)
            show(client.current())
            false
        } catch (e: Unreachable) {
            update { it.copy(link = Link.UNREACHABLE, sending = false) }
            true
        } catch (e: KeyRefused) {
            // The answers stay. They go once the key in Settings is right.
            update { it.copy(link = Link.KEY_REFUSED, sending = false) }
            false
        } catch (e: Rejected) {
            update { it.copy(link = Link.OK, sending = false) }
            false
        }
    }

    /**
     * The address or key changed. Unsent answers stay, because moving the assistant to a server
     * takes its questions along. What it last said may be old, so that goes.
     */
    fun forget() = update { AssistantState(unsent = it.unsent) }

    private fun sendAll(client: AssistantClient) {
        while (true) {
            val next = _state.value.unsent.firstOrNull() ?: return
            try {
                when (next) {
                    is SavedAnswer -> client.answer(next.questionId, next.answer)
                }
            } catch (e: Rejected) {
                // It will never be taken, and it must not block the ones after it.
            }
            update { state -> state.copy(unsent = state.unsent.filterNot { it.id == next.id }) }
        }
    }

    private fun show(current: Current) = update { state ->
        // Answered while this was on its way, so what it says is already old.
        val answered = state.unsent.filterIsInstance<SavedAnswer>().map { it.questionId }
        state.copy(
            link = Link.OK,
            session = current.session,
            question = current.question?.takeIf { it.id !in answered },
            sending = state.unsent.isNotEmpty()
        )
    }

    @Synchronized
    private fun update(change: (AssistantState) -> AssistantState) {
        val before = _state.value
        val after = change(before)
        saved.write(after)
        _state.value = after
        onChange(before, after)
    }
}
