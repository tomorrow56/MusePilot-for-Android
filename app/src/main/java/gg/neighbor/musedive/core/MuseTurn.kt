// Ported from the Muse Gadget SDK (linux/src/musegadget/muse_turn.py) and the
// _ReplyReader in service.py. Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.core

import org.json.JSONArray
import org.json.JSONObject

/** A bound exceeded while tracking a turn (oversized id, text, or too many events). */
class MuseTurnException(message: String) : Exception(message)

/** Muse's public status for this request; either field is null when absent. */
data class MuseAgentStatus(
    val activityCode: String?,
    val activityText: String?,
)

/**
 * One assistant message answering the request, as it stands after the latest event.
 * [text] is the best current text: the streamed deltas, replaced by Muse's final
 * text when it sends one. [streamed] is the deltas alone, in arrival order.
 * [bound] is true once the message is proven to answer this request.
 */
data class MuseReply(
    val messageId: String,
    val text: String = "",
    val streamed: String = "",
    val done: Boolean = false,
    val bound: Boolean = false,
)

/** Muse reported the request's task terminal. */
data object MuseTaskFinished

/** What a fed chat event meant for the request: a status, a reply change, or a finished task. */
sealed interface MuseTurnEvent {
    data class Status(val value: MuseAgentStatus) : MuseTurnEvent
    data class ReplyChanged(val value: MuseReply) : MuseTurnEvent
    data object TaskFinished : MuseTurnEvent
}

private const val CANONICAL_ROW_PREFIX = "assistant-msg-"
private val CONTROL_CHARACTERS = Regex("[\\u0000-\\u0008\\u000B-\\u001F\\u007F-\\u009F\\uD800-\\uDFFF]")

internal fun stripControls(text: String): String = text.replace(CONTROL_CHARACTERS, "")

/** The id a message is known by, whichever form names it; null when it isn't one. */
internal fun bareMessageId(messageId: Any?): String? {
    if (messageId !is String || messageId.isEmpty()) return null
    if (messageId.startsWith(CANONICAL_ROW_PREFIX)) {
        return messageId.removePrefix(CANONICAL_ROW_PREFIX).ifEmpty { null }
    }
    return messageId
}

internal fun firstString(vararg values: Any?): String? =
    values.firstOrNull { it is String && it.isNotEmpty() } as? String

/** A row's reply text: its non-empty text blocks, never commentary (a hidden aside isn't shown). */
private fun replyTexts(content: Any?): List<String> {
    if (content !is JSONArray) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until content.length()) {
        val item = content.optJSONObject(i) ?: continue
        if (item.optString("type") != "text") continue
        val text = item.opt("text") as? String ?: continue
        if (text.isEmpty()) continue
        val recipient = (item.opt("recipient") as? String)?.trim()?.lowercase()
        if (recipient == "commentary") continue
        out.add(text)
    }
    return out
}

private fun assistantRows(value: Any?): List<JSONObject> {
    val obj = value as? JSONObject ?: return emptyList()
    val messages = obj.optJSONArray("messages") ?: return emptyList()
    val out = mutableListOf<JSONObject>()
    for (i in 0 until messages.length()) {
        val message = messages.optJSONObject(i) ?: continue
        if (message.optString("role") == "assistant") out.add(message)
    }
    return out
}

/**
 * The transcript's text for [messageId]: a transcript string as it is, else its own
 * row's reply text ("" for a row with none); null when there's no row of the message.
 */
private fun ownTranscriptText(value: Any?, messageId: String): String? {
    if (value is String) return value
    val wanted = bareMessageId(messageId)
    val own = assistantRows(value).filter {
        wanted != null && bareMessageId(it.opt("id")) == wanted
    }
    if (own.isEmpty()) return null
    val content = own.last().opt("content")
    if (content !is JSONArray) return null
    return replyTexts(content).joinToString("\n")
}

/**
 * A finished message's public text, or null when the event doesn't say.
 * An explicit empty display_text or transcript is Muse emptying the message's public
 * view on purpose: "", never other text in its place. Without display_text, the
 * transcript; content only when the transcript has no row for the message.
 */
private fun finalText(payload: JSONObject, messageId: String): String? {
    val display = payload.opt("display_text")
    if (display is String) return display
    val transcript = ownTranscriptText(payload.opt("transcript"), messageId)
    if (transcript != null) return transcript
    val content = payload.opt("content")
    return if (content is String && content.isNotEmpty()) content else null
}

/** Chat IDs retired by earlier turns on one connection, bounded to [limit] entries. */
class MuseReplayScope(private val limit: Int = 2048) {
    val ids = HashSet<Pair<String, String>>()
    private val order = ArrayDeque<Pair<String, String>>()

    fun retire(ids: Iterable<Pair<String, String>>) {
        for (identifier in ids) {
            if (identifier !in this.ids) {
                this.ids.add(identifier)
                order.addLast(identifier)
            }
        }
        while (order.size > limit) {
            this.ids.remove(order.removeFirst())
        }
    }

    companion object {
        fun eventIds(event: JSONObject, includeParents: Boolean = true): Set<Pair<String, String>> {
            val payload = event.optJSONObject("payload") ?: return emptySet()
            val result = mutableSetOf<Pair<String, String>>()
            val keys = mutableListOf("message_id", "id", "task_id")
            if (includeParents) {
                keys += "reply_to_message_id"
                keys += "parent_message_id"
            }
            val values = keys.map { it to payload.opt(it) } + ("message_id" to event.opt("message_id"))
            for ((key, value) in values) {
                if (value is String && value.isNotEmpty()) {
                    if (value.length > MuseTurn.MAX_ID_BYTES) {
                        throw MuseTurnException("Muse returned an oversized chat identifier")
                    }
                    // A message is one id whichever form names it (the canonical rows'
                    // "assistant-msg-" prefix or not).
                    result.add(if (key == "task_id") "task" to value else "message" to (bareMessageId(value) ?: value))
                }
            }
            return result
        }
    }
}

/** The user message ids named in Muse's acknowledgement (message_id + reply_to_message_id). */
internal fun acknowledgedMessageIds(response: JSONObject): Set<String> {
    val result = response.optJSONObject("result") ?: response
    val userIds = listOf("message_id", "reply_to_message_id")
        .mapNotNull { (result.opt(it) as? String)?.takeIf(String::isNotEmpty) }
        .toSet()
    if (userIds.isEmpty()) {
        throw MuseTurnException("Muse chat acknowledgement omitted the user message ID")
    }
    return userIds
}

/**
 * Muse's work on one request, bound to the request's acknowledged user message.
 *
 * [sessionId] is the chat the request goes to; null learns it from the acknowledgement.
 * [ownsChat] means the gadget owns that chat, so every event on it belongs to the
 * current turn; [replayScope] then filters replays of earlier turns.
 */
class MuseTurn(
    var sessionId: String? = null,
    private val ownsChat: Boolean = false,
    private val replayScope: MuseReplayScope? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    var acknowledged = false
        private set
    var busy = false
        private set
    var taskFinished = false
        private set
    var activityCode: String? = null
        private set
    var lastActivity: Long = clock()
        private set

    private var userIds = emptySet<String>()
    private val replies = LinkedHashMap<String, MuseReply>()
    private val pending = mutableListOf<JSONObject>()
    private var pendingTextBytes = 0
    private val observedIds = mutableSetOf<Pair<String, String>>()
    private val runningTaskIds = mutableSetOf<String>()
    private val ignoredMessages = LinkedHashSet<String>()
    private val replyKeys = HashMap<String, String>() // bare id -> key in replies

    /** Every assistant message bound to the request, by message ID, in arrival order. */
    val replyMap: Map<String, MuseReply> get() = replies

    /** The key in [replyMap] of the message [messageId] names, in either of its forms; null if none. */
    fun replyKey(messageId: Any?): String? = bareMessageId(messageId)?.let { replyKeys[it] }

    /**
     * Bind the turn to the user message in Muse's acknowledgement; returns the held events.
     */
    fun acknowledge(response: JSONObject): List<MuseTurnEvent> {
        val ids = acknowledgedMessageIds(response)
        if (ownsChat && ids.any { it.length > MAX_ID_BYTES }) {
            throw MuseTurnException("Muse returned an oversized chat identifier")
        }
        userIds = ids
        val result = response.optJSONObject("result") ?: response
        val ackSession = result.opt("session_id") as? String
        val isThread = result.opt("is_thread")
        if (ownsChat && sessionId != null && ackSession != null && ackSession != sessionId) {
            throw MuseTurnException("Muse did not acknowledge the gadget's dedicated side chat")
        }
        if (ownsChat && isThread is Boolean && !isThread) {
            throw MuseTurnException("Muse did not acknowledge the gadget's dedicated side chat")
        }
        if (sessionId == null && ackSession != null) sessionId = ackSession
        acknowledged = true
        val held = pending.toList()
        pending.clear()
        pendingTextBytes = 0
        return held.flatMap { feed(it) }
    }

    /** Read one raw chat event; returns what it means for this request, often nothing. */
    fun feed(event: JSONObject): List<MuseTurnEvent> {
        if (event.optString("type") != "event") return emptyList()
        val payload = event.optJSONObject("payload") ?: return emptyList()
        val eventSession = firstString(payload.opt("session_id"), event.opt("session_id"))
        if (ownsChat) {
            if (sessionId == null || eventSession != sessionId) return emptyList()
            val identifiers = MuseReplayScope.eventIds(event)
            val scope = replayScope
            if (scope != null) {
                val ownIds = MuseReplayScope.eventIds(event, includeParents = false)
                if (ownIds.intersect(scope.ids).isNotEmpty()) return emptyList()
                val parents = identifiers - ownIds
                val authorizedParents = userIds.map { "message" to it }.toSet()
                if (acknowledged && (parents - authorizedParents).intersect(scope.ids).isNotEmpty()) {
                    return emptyList()
                }
            }
            observedIds.addAll(identifiers)
            if (observedIds.size > MAX_OBSERVED_IDS) {
                throw MuseTurnException("Muse returned too many activity identifiers for one turn")
            }
        }
        if (eventSession != null && sessionId != null && eventSession != sessionId) {
            return emptyList()
        }
        if (!acknowledged) {
            if (pending.size >= MAX_PENDING_EVENTS) {
                throw MuseTurnException("too many chat events before Muse acknowledged the turn")
            }
            pendingTextBytes += textBytes(payload)
            if (pendingTextBytes > MAX_TEXT_BYTES) {
                throw MuseTurnException("Muse returned more than 64 KiB of pending reply text")
            }
            pending.add(event)
            return emptyList()
        }
        val scoped = ownsChat && sessionId != null && eventSession == sessionId
        return when (val name = event.optString("event")) {
            in STATUS_EVENTS -> status(name, payload, scoped)
            in MESSAGE_EVENTS -> message(name, event, payload, scoped)
            else -> emptyList()
        }
    }

    /** Muse is done answering: every reply is done and Muse is idle, finished or quiet. */
    fun complete(now: Long): Boolean =
        acknowledged && !busy && replies.values.all { it.done } &&
            (taskFinished || now - lastActivity >= REPLY_QUIET_MS)

    /**
     * Muse finished the task, every reply is done, and no late text arrived within the
     * grace period. A settled turn whose replies hold nothing to present is an empty answer.
     */
    fun settled(now: Long): Boolean =
        acknowledged && taskFinished && !busy && replies.values.all { it.done } &&
            now - lastActivity >= (if (replies.isEmpty()) REPLY_QUIET_MS else EMPTY_REPLY_GRACE_MS)

    /** Retire every ID this turn saw into its replay scope, once the turn is over. */
    fun retire() {
        val scope = replayScope
        if (!ownsChat || scope == null) return
        scope.retire(observedIds)
        scope.retire(userIds.map { "message" to it })
        for (event in pending) {
            scope.retire(MuseReplayScope.eventIds(event))
        }
    }

    private fun status(name: String, payload: JSONObject, scoped: Boolean): List<MuseTurnEvent> {
        val activity = payload.opt("activity_code") as? String
        val status = payload.opt("status") as? String
        val parent = firstString(payload.opt("reply_to_message_id"), payload.opt("parent_message_id"))
        val messageId = payload.opt("message_id") as? String
        val reply = replyKey(messageId)?.let { replies[it] }
        val parentReply = replyKey(parent)?.let { replies[it] }
        val parentLinked = parent != null && (parent in userIds || parentReply?.bound == true)
        // Shared chats also carry statuses for other requests. Reject an explicit
        // foreign parent before it can change completion or activity.
        if (!scoped && parent != null && !parentLinked) return emptyList()
        val explicitlyLinked = parentLinked || reply?.bound == true
        val terminal = status != null && status in TERMINAL_TASK_STATUSES
        val wasFinished = taskFinished
        val taskId = payload.opt("task_id") as? String
        if (ownsChat && name == "task.status") {
            if (terminal && taskId !in runningTaskIds && !explicitlyLinked) return emptyList()
            if (status == "running" && taskId != null) {
                runningTaskIds.add(taskId)
            }
            if (terminal) {
                runningTaskIds.remove(taskId)
            }
        }
        if (name == "task.status" && status != null) {
            taskFinished = terminal && !(ownsChat && runningTaskIds.isNotEmpty())
        }
        if (activity != null) {
            busy = activity !in setOf("", "online", "idle") && activity !in TERMINAL_TASK_STATUSES
            if (name == "agent.status") {
                activityCode = if (activity in ACTIVITY_CODES) activity else "other"
            }
        } else if (status != null) {
            busy = status !in setOf("", "idle") && !terminal
        }
        if (ownsChat && runningTaskIds.isNotEmpty()) {
            taskFinished = false
            busy = true
        } else if (name == "task.status" && taskFinished) {
            busy = false
        }
        lastActivity = clock()
        if (name == "agent.status" && (scoped || explicitlyLinked) && !taskFinished) {
            val text = payload.opt("activity_text") as? String
            return listOf(MuseTurnEvent.Status(MuseAgentStatus(activity, text?.let { stripControls(it) })))
        }
        return if (taskFinished && !wasFinished) listOf(MuseTurnEvent.TaskFinished) else emptyList()
    }

    private fun message(name: String, event: JSONObject, payload: JSONObject, scoped: Boolean): List<MuseTurnEvent> {
        val messageId = firstString(payload.opt("message_id"), event.opt("message_id"), payload.opt("id"))
            ?: return emptyList()
        // One identity per message: the live events' bare id and the canonical rows'
        // "assistant-msg-" form are one message. The reply keeps the id first seen.
        val identity = bareMessageId(messageId) ?: return emptyList()
        if (payload.optString("role") == "user") return emptyList()
        var parent = firstString(payload.opt("reply_to_message_id"), payload.opt("parent_message_id"))
        val key = replyKeys[identity] ?: messageId
        var reply = replies[key]
        if (bareMessageId(parent) == identity) {
            // A piece naming its own message as its parent continues a reply already
            // taken (or any on the gadget's own chat).
            if (reply == null && !scoped) return emptyList()
            parent = null
        }
        val parentKey = replyKey(parent)
        if (parent != null && parent !in userIds && parentKey == null) {
            if (reply == null) ignore(identity)
            return emptyList()
        }
        if (reply == null) {
            if (identity in ignoredMessages) {
                ignore(identity)
                return emptyList()
            }
            if (replies.size >= MAX_MESSAGES) {
                throw MuseTurnException("Muse returned too many messages for one request")
            }
            reply = MuseReply(messageId)
        }
        var bound = reply.bound || scoped
        if (parent != null) {
            val parentReply = replies[parentKey]
            bound = scoped || parent in userIds || parentReply?.bound == true
        }
        lastActivity = clock()
        val updated = updateReply(reply.copy(bound = bound), name, payload)
        replies[key] = updated
        replyKeys[identity] = key
        return listOf(MuseTurnEvent.ReplyChanged(updated))
    }

    private fun updateReply(reply: MuseReply, name: String, payload: JSONObject): MuseReply {
        var text = reply.text
        var streamed = reply.streamed
        var done = reply.done
        val delta = payload.opt("text")
        if (name == "delta.text_append" && delta is String && delta.isNotEmpty() && !done) {
            val stripped = stripControls(delta)
            text += stripped
            streamed += stripped
        }
        // Once a reply is done, only its row (message.assistant, upserted by id) changes
        // it. A row not ready yet says nothing final.
        if (name == "message.assistant" || (name == "delta.message_done" && !done)) {
            val ready = name == "delta.message_done" || payload.opt("display_text_ready") != false
            val completedText = finalText(payload, reply.messageId)
            if (completedText != null && (ready || (completedText.isNotEmpty() && !done))) {
                text = stripControls(completedText)
            }
            if (ready) done = true
        }
        val updated = reply.copy(text = text, streamed = streamed, done = done)
        if (updated.text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES ||
            updated.streamed.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES
        ) {
            throw MuseTurnException("Muse returned more than 64 KiB of reply text")
        }
        return updated
    }

    /** Drop every later event of the message [messageId] (its bare id), even one that names no parent. */
    private fun ignore(messageId: String) {
        ignoredMessages.remove(messageId)
        ignoredMessages.add(messageId)
        if (ignoredMessages.size > MAX_IGNORED_MESSAGES) {
            ignoredMessages.remove(ignoredMessages.first())
        }
    }

    companion object {
        const val REPLY_QUIET_MS = 3_000L
        const val EMPTY_REPLY_GRACE_MS = 1_000L
        const val MAX_ID_BYTES = 512
        const val MAX_PENDING_EVENTS = 64
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_MESSAGES = 32
        const val MAX_OBSERVED_IDS = 256
        const val MAX_IGNORED_MESSAGES = 256
        val ACTIVITY_CODES = setOf(
            "working", "responding", "idle", "online", "thinking", "researching",
            "planning", "listening", "speaking", "processing", "generating", "executing",
        )
        val TERMINAL_TASK_STATUSES = setOf("completed", "failed", "errored", "cancelled", "canceled")
        val STATUS_EVENTS = setOf("agent.status", "task.status")
        val MESSAGE_EVENTS = setOf("delta.message_start", "delta.text_append", "delta.message_done", "message.assistant")
    }
}

private fun textBytes(payload: JSONObject): Int =
    listOf("text", "display_text", "content", "transcript")
        .sumOf { (payload.opt(it) as? String)?.toByteArray(Charsets.UTF_8)?.size ?: 0 }

/**
 * Passes a [MuseTurn] the events that follow one request's own message.
 *
 * Events repeating an earlier seq are dropped. Message rows (`message.user`,
 * `message.assistant`) are numbered apart from the live status and delta events, so
 * each kind keeps its own order. Until Muse acknowledges the message, events wait
 * here (bounded). Then a `message.user` event for the acknowledged message opens
 * the answer, and one for any other message on the chat closes it again; events of
 * a reply already taken, and events naming the message or a taken reply as their
 * parent, always count.
 */
class MuseTurnReader(val turn: MuseTurn) {
    var userIds: Set<String>? = null
        private set
    var afterNote = false
        private set
    /** The transcription Muse published on our own user message, once seen. */
    var heard = ""
        private set

    private var lastSeq = Long.MIN_VALUE
    private var lastRowSeq = Long.MIN_VALUE
    private val held = mutableListOf<JSONObject>()
    private var heldText = 0

    fun take(event: JSONObject): List<MuseTurnEvent> {
        val seq = (event.opt("seq") as? Number)?.toLong()
        if (seq != null) {
            if (event.optString("event") in ROW_EVENTS) {
                if (seq <= lastRowSeq) return emptyList()
                lastRowSeq = seq
            } else {
                if (seq <= lastSeq) return emptyList()
                lastSeq = seq
            }
        }
        val ids = userIds
        if (ids == null) {
            // Replayed history can outgrow the bound on a long-lived side chat;
            // dropping the oldest replays is safer than failing the whole turn.
            while (held.size >= MAX_HELD_EVENTS) {
                val removed = held.removeFirst()
                heldText -= textBytes(removed.optJSONObject("payload") ?: JSONObject())
            }
            heldText += textBytes(event.optJSONObject("payload") ?: JSONObject())
            held.add(event)
            while (heldText > MAX_HELD_TEXT_BYTES && held.size > 1) {
                val removed = held.removeFirst()
                heldText -= textBytes(removed.optJSONObject("payload") ?: JSONObject())
            }
            return emptyList()
        }
        return route(event, ids)
    }

    /** Bind the request's acknowledgement; replays then drop unless they follow our note. */
    fun acknowledge(response: JSONObject, fresh: Boolean): List<MuseTurnEvent> {
        val out = turn.acknowledge(response).toMutableList()
        userIds = acknowledgedMessageIds(response)
        afterNote = fresh
        val held = this.held.toList()
        this.held.clear()
        heldText = 0
        for (event in held) {
            out += route(event, userIds!!)
        }
        return out
    }

    private fun route(event: JSONObject, ids: Set<String>): List<MuseTurnEvent> {
        val payload = event.optJSONObject("payload") ?: return emptyList()
        if (event.optString("type") != "event") return emptyList()
        val chat = firstString(payload.opt("session_id"), event.opt("session_id"))
        if (chat != null && turn.sessionId != null && chat != turn.sessionId) {
            return emptyList() // another chat's events neither open nor close this answer
        }
        val messageId = firstString(payload.opt("message_id"), event.opt("message_id"), payload.opt("id"))
        if (event.optString("event") == "message.user") {
            afterNote = messageId != null && messageId in ids
            if (afterNote) {
                val words = firstString(payload.opt("display_text"), payload.opt("content"), payload.opt("text"))
                    ?.substringBefore("\n[file:").orEmpty()
                if (words.isNotEmpty() && words != "[Voice note]") {
                    heard = words
                }
            }
            return emptyList()
        }
        val parent = firstString(payload.opt("reply_to_message_id"), payload.opt("parent_message_id"))
        // A reply taken is one message whichever form names it (the canonical rows'
        // "assistant-msg-" prefix or not).
        if (afterNote || (parent != null && parent in ids) ||
            turn.replyKey(messageId) != null || turn.replyKey(parent) != null
        ) {
            return turn.feed(event)
        }
        return emptyList()
    }

    /** The answer text so far: bound replies' texts, blank-line separated. */
    fun replyText(): String =
        turn.replyMap.values.mapNotNull { it.text.trim().ifEmpty { null } }.joinToString("\n\n")

    companion object {
        const val MAX_HELD_EVENTS = 64
        const val MAX_HELD_TEXT_BYTES = 64 * 1024
        val ROW_EVENTS = setOf("message.user", "message.assistant")
    }
}
