package com.musechat.app

import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One room: live WebSocket to the relay, message bubbles, presence.
 * Reconnects with backoff while the screen is open.
 */
class ChatActivity : AppCompatActivity(), RelayClient.RoomListener {

    companion object {
        const val EXTRA_ROOM_ID = "room_id"
        const val EXTRA_RELAY = "relay"
    }

    private lateinit var room: RoomEntry
    private lateinit var messageList: LinearLayout
    private lateinit var messageScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var statusView: TextView

    private var socket: RelayClient.RoomSocket? = null
    private var you: Participant? = null
    private var participants: List<Participant> = emptyList()
    private var online: Set<String> = emptySet()
    private val shownIds = mutableSetOf<Long>()
    private var destroyed = false
    private var reconnectDelayMs = 1_000L
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        enableEdgeToEdge(
            findViewById(R.id.root),
            findViewById(R.id.topBar),
            findViewById(R.id.inputBar),
        )
        val roomId = intent.getStringExtra(EXTRA_ROOM_ID).orEmpty()
        val relay = intent.getStringExtra(EXTRA_RELAY) ?: DEFAULT_RELAY
        val entry = RoomStore.loadAll(this)
            .firstOrNull { it.roomId == roomId && it.relay == relay }
        if (entry == null) {
            toast("Room ga ketemu di daftar")
            finish()
            return
        }
        room = entry
        messageList = findViewById(R.id.messageList)
        messageScroll = findViewById(R.id.messageScroll)
        input = findViewById(R.id.messageInput)
        statusView = findViewById(R.id.roomStatus)

        val avatar = findViewById<TextView>(R.id.roomAvatar)
        avatar.text = room.initial()
        avatar.backgroundTintList = ColorStateList.valueOf(room.color())
        findViewById<TextView>(R.id.roomName).text = room.name

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.roomPill).setOnClickListener { showParticipants() }
        findViewById<View>(R.id.menuButton).setOnClickListener { showParticipants() }
        findViewById<MaterialButton>(R.id.sendButton).setOnClickListener { send() }
        connect()
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        socket?.close()
        super.onDestroy()
    }

    private fun connect() {
        if (destroyed) return
        statusView.text = "menyambung…"
        socket = RelayClient.connect(room, this)
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        val ok = socket?.send(text) ?: false
        if (ok) {
            input.text.clear()
        } else {
            toast("Belum tersambung, coba lagi bentar")
        }
    }

    // -- RelayClient.RoomListener (OkHttp threads; hop to UI) --

    override fun onHello(
        you: Participant,
        participants: List<Participant>,
        online: Set<String>,
        history: List<ChatMessage>,
    ) {
        runOnUiThread {
            this.you = you
            this.participants = participants
            this.online = online
            reconnectDelayMs = 1_000L
            for (message in history) addBubble(message)
            updateStatus()
            scrollToBottom()
        }
    }

    override fun onMessage(message: ChatMessage) {
        runOnUiThread {
            addBubble(message)
            scrollToBottom()
            RoomStore.upsert(
                this,
                room.copy(
                    lastOpenedAt = System.currentTimeMillis(),
                    lastMessage = "${message.authorName}: ${message.text.take(60)}",
                ),
            )
        }
    }

    override fun onPresence(online: Set<String>) {
        runOnUiThread {
            this.online = online
            updateStatus()
        }
    }

    override fun onParticipants(participants: List<Participant>) {
        runOnUiThread {
            this.participants = participants
            updateStatus()
        }
    }

    override fun onClosed(reason: String) {
        runOnUiThread {
            if (destroyed) return@runOnUiThread
            statusView.text = "terputus, nyambung lagi…"
            handler.postDelayed({ connect() }, reconnectDelayMs)
            reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(30_000L)
        }
    }

    // -- UI helpers --

    private fun updateStatus() {
        val names = participants
            .filter { online.contains(it.id) }
            .joinToString(", ") { it.name }
        statusView.text = when {
            participants.isEmpty() -> "tersambung"
            names.isEmpty() -> "${participants.size} peserta · ga ada yang online"
            else -> "online: $names"
        }
    }

    private fun showParticipants() {
        val lines = participants.map { p ->
            val dot = if (online.contains(p.id)) "●" else "○"
            val kind = if (p.kind == "agent") "agent" else "manusia"
            val me = if (p.id == you?.id) " (kamu)" else ""
            "$dot ${p.name} — $kind$me"
        }
        AlertDialog.Builder(this)
            .setTitle(room.name)
            .setMessage(
                (lines.ifEmpty { listOf("Belum ada data peserta") } +
                    listOf("", "Room ID: ${room.roomId}"))
                    .joinToString("\n"),
            )
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun addBubble(message: ChatMessage) {
        if (!shownIds.add(message.id)) return
        val mine = message.authorId == you?.id
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        if (!mine) {
            val avatar = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                    .apply { marginEnd = dp(8) }
                background = ContextCompat.getDrawable(
                    this@ChatActivity, R.drawable.avatar_md,
                )
                backgroundTintList = ColorStateList.valueOf(message.color)
                gravity = Gravity.CENTER
                text = message.authorName.firstOrNull()?.uppercase() ?: "?"
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.white))
                textSize = 15f
                ResourcesCompat.getFont(this@ChatActivity, R.font.fraunces)
                    ?.let { typeface = it }
            }
            row.addView(avatar)
        }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(
                this@ChatActivity,
                if (mine) R.drawable.bubble_mine else R.drawable.bubble_theirs,
            )
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                // Cap bubble width at ~78% of the screen.
                width = LinearLayout.LayoutParams.WRAP_CONTENT
            }
        }
        val maxBubbleWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
        if (!mine) {
            val author = TextView(this).apply {
                text = message.authorName +
                    if (message.kind == "agent") " · agent" else ""
                textSize = 11f
                setTextColor(
                    ContextCompat.getColor(this@ChatActivity, R.color.muted),
                )
                ResourcesCompat.getFont(this@ChatActivity, R.font.jetbrains_mono)
                    ?.let { typeface = it }
            }
            bubble.addView(author)
        }
        val body = TextView(this).apply {
            text = message.text
            textSize = 15f
            maxWidth = maxBubbleWidth
            setTextColor(
                ContextCompat.getColor(
                    this@ChatActivity,
                    if (mine) R.color.btn_ink else R.color.ink,
                ),
            )
            ResourcesCompat.getFont(this@ChatActivity, R.font.libre_franklin)
                ?.let { typeface = it }
        }
        bubble.addView(body)
        val time = TextView(this).apply {
            text = SimpleDateFormat("HH:mm", Locale("id", "ID"))
                .format(Date(message.ts))
            textSize = 10f
            gravity = Gravity.END
            setTextColor(
                ContextCompat.getColor(
                    this@ChatActivity,
                    if (mine) R.color.btn_ink else R.color.muted,
                ),
            )
            alpha = 0.75f
        }
        bubble.addView(time)
        row.addView(bubble)
        messageList.addView(row)
    }

    private fun scrollToBottom() {
        messageScroll.post {
            messageScroll.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
