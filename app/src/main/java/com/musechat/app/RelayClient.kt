package com.musechat.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class Participant(
    val id: String,
    val name: String,
    val kind: String, // "human" | "agent"
    val color: Int,
)

/** Quoted message of a swipe-reply. Wake rule mirrors @tags: a reply
 * wakes only the quoted author (plus anyone @tagged). */
data class ReplyTo(
    val id: Long,
    val authorId: String,
    val authorName: String,
    val snippet: String,
)

/** Attached .md document of a document message (v1.5). */
data class DocMeta(
    val docId: String,
    val name: String,
    val size: Long,
)

data class ChatMessage(
    val id: Long,
    val authorId: String,
    val authorName: String,
    val kind: String,
    val color: Int,
    val text: String,
    val ts: Long,
    val replyTo: ReplyTo? = null,
    val doc: DocMeta? = null,
)

fun parseParticipant(o: JSONObject): Participant = Participant(
    id = o.optString("id"),
    name = o.optString("name", "?"),
    kind = o.optString("kind", "human"),
    color = o.optInt("color", colorForName(o.optString("name", "?"))),
)

fun parseReplyTo(o: JSONObject?): ReplyTo? {
    if (o == null) return null
    val id = o.optLong("id")
    if (id <= 0L) return null
    return ReplyTo(
        id = id,
        authorId = o.optString("authorId"),
        authorName = o.optString("authorName", "?"),
        snippet = o.optString("snippet"),
    )
}

fun parseDoc(o: JSONObject?): DocMeta? {
    if (o == null) return null
    val docId = o.optString("docId")
    if (docId.isEmpty()) return null
    return DocMeta(
        docId = docId,
        name = o.optString("name", "dokumen.md"),
        size = o.optLong("size"),
    )
}

fun parseMessage(o: JSONObject): ChatMessage = ChatMessage(
    id = o.optLong("id"),
    authorId = o.optString("authorId"),
    authorName = o.optString("authorName", "?"),
    kind = o.optString("kind", "human"),
    color = o.optInt("color", colorForName(o.optString("authorName", "?"))),
    text = o.optString("text"),
    ts = o.optLong("ts"),
    replyTo = parseReplyTo(o.optJSONObject("replyTo")),
    doc = parseDoc(o.optJSONObject("doc")),
)

/** HTTP + WebSocket client for the muse-chat relay. Callbacks on OkHttp threads. */
object RelayClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun post(
        url: String,
        body: JSONObject,
        token: String?,
        onOk: (JSONObject) -> Unit,
        onErr: (String) -> Unit,
    ) {
        val builder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonType))
        if (!token.isNullOrEmpty()) builder.header("Authorization", "Bearer $token")
        http.newCall(builder.build()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                onErr(e.message ?: "network error")
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val msg = try {
                        JSONObject(text).optString("error", "HTTP ${response.code}")
                    } catch (_: Exception) {
                        "HTTP ${response.code}"
                    }
                    onErr(msg)
                    return
                }
                try {
                    onOk(JSONObject(text))
                } catch (e: Exception) {
                    onErr(e.message ?: "bad response")
                }
            }
        })
    }

    private fun get(
        url: String,
        token: String?,
        onOk: (JSONObject) -> Unit,
        onErr: (String) -> Unit,
    ) {
        val builder = Request.Builder().url(url).get()
        if (!token.isNullOrEmpty()) builder.header("Authorization", "Bearer $token")
        http.newCall(builder.build()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                onErr(e.message ?: "network error")
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val msg = try {
                        JSONObject(text).optString("error", "HTTP ${response.code}")
                    } catch (_: Exception) {
                        "HTTP ${response.code}"
                    }
                    onErr(msg)
                    return
                }
                try {
                    onOk(JSONObject(text))
                } catch (e: Exception) {
                    onErr(e.message ?: "bad response")
                }
            }
        })
    }

    /** Create a room, then mint this device's participant token. */
    fun createRoom(
        relay: String,
        roomName: String,
        identityName: String,
        identityColor: Int,
        onOk: (RoomEntry) -> Unit,
        onErr: (String) -> Unit,
    ) {
        post(
            "$relay/rooms",
            JSONObject().put("name", roomName),
            null,
            onOk = { created ->
                val roomId = created.getString("roomId")
                val adminToken = created.getString("adminToken")
                mintInvite(
                    relay, roomId, adminToken, identityName, "human", identityColor,
                    onOk = { invite ->
                        onOk(
                            RoomEntry(
                                roomId = roomId,
                                name = roomName,
                                relay = relay,
                                token = invite.getString("token"),
                                adminToken = adminToken,
                            ),
                        )
                    },
                    onErr = onErr,
                )
            },
            onErr = onErr,
        )
    }

    fun mintInvite(
        relay: String,
        roomId: String,
        adminToken: String,
        name: String,
        kind: String,
        color: Int,
        onOk: (JSONObject) -> Unit,
        onErr: (String) -> Unit,
    ) {
        post(
            "$relay/rooms/$roomId/invites",
            JSONObject().put("name", name).put("kind", kind).put("color", color),
            adminToken,
            onOk,
            onErr,
        )
    }

    /** Validate a join token and fetch the room's real name. */
    fun fetchRoom(
        relay: String,
        roomId: String,
        token: String,
        onOk: (roomName: String) -> Unit,
        onErr: (String) -> Unit,
    ) {
        get(
            "$relay/rooms/$roomId",
            token,
            onOk = { info ->
                onOk(info.optJSONObject("room")?.optString("name", "Room") ?: "Room")
            },
            onErr = onErr,
        )
    }

    /** Upload a .md document (max 2 MB) as a document message.
     * Caption text + replyTo follow the same tag/reply wake rule
     * as plain messages. The message itself arrives over the
     * room WebSocket broadcast like any other. */
    fun uploadDocument(
        room: RoomEntry,
        name: String,
        content: String,
        caption: String,
        replyTo: ReplyTo?,
        onOk: () -> Unit,
        onErr: (String) -> Unit,
    ) {
        val body = JSONObject()
            .put("name", name)
            .put("content", content)
        if (caption.isNotEmpty()) body.put("text", caption)
        if (replyTo != null) {
            body.put("replyTo", JSONObject().put("id", replyTo.id))
        }
        post(
            "${room.relay}/rooms/${room.roomId}/documents",
            body,
            room.token,
            onOk = { onOk() },
            onErr = onErr,
        )
    }

    fun downloadDocument(
        room: RoomEntry,
        docId: String,
        onOk: (name: String, content: String) -> Unit,
        onErr: (String) -> Unit,
    ) {
        get(
            "${room.relay}/rooms/${room.roomId}/documents/$docId",
            room.token,
            onOk = { doc ->
                onOk(doc.optString("name", "dokumen.md"), doc.optString("content"))
            },
            onErr = onErr,
        )
    }

    interface RoomListener {
        fun onHello(
            you: Participant,
            participants: List<Participant>,
            online: Set<String>,
            history: List<ChatMessage>,
        )
        fun onMessage(message: ChatMessage)
        fun onPresence(online: Set<String>)
        fun onParticipants(participants: List<Participant>)
        fun onClosed(reason: String)
    }

    class RoomSocket internal constructor(private val ws: WebSocket) {
        fun send(text: String, replyTo: ReplyTo? = null): Boolean {
            val payload = JSONObject().put("type", "message").put("text", text)
            if (replyTo != null) {
                payload.put(
                    "replyTo",
                    JSONObject()
                        .put("id", replyTo.id)
                        .put("authorId", replyTo.authorId)
                        .put("authorName", replyTo.authorName)
                        .put("snippet", replyTo.snippet),
                )
            }
            return ws.send(payload.toString())
        }

        fun close() {
            ws.close(1000, "bye")
        }
    }

    fun connect(room: RoomEntry, listener: RoomListener): RoomSocket {
        val wsUrl = room.relay.replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") +
            "/rooms/${room.roomId}/ws?token=${room.token}"
        val request = Request.Builder().url(wsUrl).build()
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val payload = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                when (payload.optString("type")) {
                    "hello" -> {
                        val participants = mutableListOf<Participant>()
                        val parr = payload.optJSONArray("participants")
                        if (parr != null) {
                            for (i in 0 until parr.length()) {
                                participants += parseParticipant(parr.getJSONObject(i))
                            }
                        }
                        val online = mutableSetOf<String>()
                        val oarr = payload.optJSONArray("online")
                        if (oarr != null) {
                            for (i in 0 until oarr.length()) online += oarr.optString(i)
                        }
                        val history = mutableListOf<ChatMessage>()
                        val harr = payload.optJSONArray("history")
                        if (harr != null) {
                            for (i in 0 until harr.length()) {
                                history += parseMessage(harr.getJSONObject(i))
                            }
                        }
                        val you = payload.optJSONObject("you")?.let { parseParticipant(it) }
                            ?: Participant("", "?", "human", 0)
                        listener.onHello(you, participants, online, history)
                    }
                    "message" -> payload.optJSONObject("message")?.let {
                        listener.onMessage(parseMessage(it))
                    }
                    "presence" -> {
                        val online = mutableSetOf<String>()
                        val oarr = payload.optJSONArray("online")
                        if (oarr != null) {
                            for (i in 0 until oarr.length()) online += oarr.optString(i)
                        }
                        listener.onPresence(online)
                    }
                    "participants" -> {
                        val participants = mutableListOf<Participant>()
                        val parr = payload.optJSONArray("participants")
                        if (parr != null) {
                            for (i in 0 until parr.length()) {
                                participants += parseParticipant(parr.getJSONObject(i))
                            }
                        }
                        listener.onParticipants(participants)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(reason.ifEmpty { "closed" })
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                listener.onClosed(t.message ?: "connection failed")
            }
        })
        return RoomSocket(ws)
    }
}
