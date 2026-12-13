package com.musechat.app

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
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
    private var mentionPopup: PopupWindow? = null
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
        input.hint = "Tulis pesan… (@ buat tag)"
        setupMentionAutocomplete()
        connect()
    }

    override fun onDestroy() {
        destroyed = true
        mentionPopup?.dismiss()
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
            mentionPopup?.dismiss()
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

    // -- @tag autocomplete + highlight --
    // "@Nama" wakes only that participant's agent; untagged wakes
    // everyone. The relay treats tags as plain text; bridges filter.

    private val mentionQueryRegex = Regex("""(?:^|\s)@([A-Za-z0-9_-]*)$""")
    private val mentionRegex = Regex("""(?<![A-Za-z0-9_.-])@([A-Za-z0-9_-]+)""")

    private fun setupMentionAutocomplete() {
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int,
            ) = Unit

            override fun afterTextChanged(s: Editable?) {
                updateMentionPopup()
            }
        })
    }

    private data class MentionCandidate(
        val insert: String,
        val label: String,
        val sub: String,
        val color: Int,
    )

    private fun updateMentionPopup() {
        if (destroyed || input.width == 0) return
        val cursor = input.selectionStart.coerceIn(0, input.text.length)
        val before = input.text.substring(0, cursor)
        val match = mentionQueryRegex.find(before)
        if (match == null) {
            mentionPopup?.dismiss()
            return
        }
        val query = match.groupValues[1].lowercase()
        val candidates = mutableListOf<MentionCandidate>()
        for (p in participants) {
            if (p.id == you?.id) continue
            if (query.isEmpty() || p.name.lowercase().contains(query)) {
                val kind = if (p.kind == "agent") "agent" else "manusia"
                val presence = if (online.contains(p.id)) "online" else "offline"
                candidates += MentionCandidate(
                    insert = p.name,
                    label = "@${p.name}",
                    sub = "$kind · $presence",
                    color = p.color,
                )
            }
        }
        if ("all".startsWith(query) || "semua".startsWith(query)) {
            candidates += MentionCandidate(
                insert = "all",
                label = "@all",
                sub = "semua peserta",
                color = ContextCompat.getColor(this, R.color.accent),
            )
        }
        if (candidates.isEmpty()) {
            mentionPopup?.dismiss()
            return
        }
        val atIndex = before.lastIndexOf('@')
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(ContextCompat.getColor(this@ChatActivity, R.color.surface))
                setStroke(
                    dp(1),
                    ContextCompat.getColor(this@ChatActivity, R.color.line),
                )
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        for (candidate in candidates) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    input.text.replace(
                        atIndex, cursor, "@${candidate.insert} ",
                    )
                    input.setSelection(
                        atIndex + candidate.insert.length + 2,
                    )
                    mentionPopup?.dismiss()
                }
            }
            val avatar = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                    .apply { marginEnd = dp(10) }
                background = ContextCompat.getDrawable(
                    this@ChatActivity, R.drawable.avatar_md,
                )
                backgroundTintList = ColorStateList.valueOf(candidate.color)
                gravity = Gravity.CENTER
                text = candidate.insert.firstOrNull()?.uppercase() ?: "?"
                setTextColor(
                    ContextCompat.getColor(this@ChatActivity, R.color.white),
                )
                textSize = 14f
                ResourcesCompat.getFont(this@ChatActivity, R.font.fraunces)
                    ?.let { typeface = it }
            }
            row.addView(avatar)
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            texts.addView(TextView(this).apply {
                text = candidate.label
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(this@ChatActivity, R.color.ink),
                )
            })
            texts.addView(TextView(this).apply {
                text = candidate.sub
                textSize = 11f
                setTextColor(
                    ContextCompat.getColor(this@ChatActivity, R.color.muted),
                )
            })
            row.addView(texts)
            list.addView(row)
        }
        val width = input.width
        list.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val yOff = -(list.measuredHeight + dp(8))
        val popup = mentionPopup
        if (popup != null && popup.isShowing) {
            popup.contentView = list
            popup.update(input, 0, yOff, width, list.measuredHeight)
        } else {
            mentionPopup = PopupWindow(
                list,
                width,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                false,
            ).apply {
                elevation = dp(8).toFloat()
                isOutsideTouchable = true
                showAsDropDown(input, 0, yOff)
            }
        }
    }

    private fun highlighted(text: String, mine: Boolean): CharSequence {
        val known = participants.map { it.name.lowercase() }.toSet() +
            setOf("all", "semua", "everyone")
        val spannable = SpannableString(text)
        val color = ContextCompat.getColor(
            this,
            if (mine) R.color.mention_on_mine else R.color.mention,
        )
        for (match in mentionRegex.findAll(text)) {
            if (match.groupValues[1].lowercase() !in known) continue
            spannable.setSpan(
                ForegroundColorSpan(color),
                match.range.first, match.range.last + 1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            spannable.setSpan(
                StyleSpan(Typeface.BOLD),
                match.range.first, match.range.last + 1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return spannable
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
            text = highlighted(message.text, mine)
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
