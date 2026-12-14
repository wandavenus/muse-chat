package com.musechat.app

import android.content.res.ColorStateList
import android.net.Uri
import android.provider.OpenableColumns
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
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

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
    private lateinit var replyPreview: View
    private lateinit var replyPreviewAuthor: TextView
    private lateinit var replyPreviewSnippet: TextView
    private var replyTarget: ReplyTo? = null

    private var socket: RelayClient.RoomSocket? = null
    private var you: Participant? = null
    private var participants: List<Participant> = emptyList()
    private var online: Set<String> = emptySet()
    private val shownIds = mutableSetOf<Long>()
    private var destroyed = false
    private var mentionPopup: PopupWindow? = null

    // SAF picker for .md documents; extension re-validated after
    // picking because .md MIME types are inconsistent across
    // file managers.
    private val pickDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) sendDocument(uri) }
    private var reconnectDelayMs = 1_000L
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        enableEdgeToEdge(
            findViewById(R.id.root),
            findViewById(R.id.topBar),
            findViewById(R.id.bottomBar),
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
        replyPreview = findViewById(R.id.replyPreview)
        replyPreviewAuthor = findViewById(R.id.replyPreviewAuthor)
        replyPreviewSnippet = findViewById(R.id.replyPreviewSnippet)
        findViewById<View>(R.id.replyCancel).setOnClickListener {
            clearReply()
        }

        val avatar = findViewById<TextView>(R.id.roomAvatar)
        avatar.text = room.initial()
        avatar.backgroundTintList = ColorStateList.valueOf(room.color())
        findViewById<TextView>(R.id.roomName).text = room.name

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.roomPill).setOnClickListener { showParticipants() }
        findViewById<View>(R.id.menuButton).setOnClickListener { showParticipants() }
        findViewById<MaterialButton>(R.id.sendButton).setOnClickListener { send() }
        findViewById<View>(R.id.attachButton).setOnClickListener {
            pickDocument.launch(
                arrayOf(
                    "text/markdown", "text/x-markdown", "text/plain",
                    "application/octet-stream",
                ),
            )
        }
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
        val ok = socket?.send(text, replyTarget) ?: false
        if (ok) {
            mentionPopup?.dismiss()
            input.text.clear()
            clearReply()
        } else {
            toast("Belum tersambung, coba lagi bentar")
        }
    }

    // -- Documents (.md) --
    // Attach button picks a file via SAF; the current input text
    // rides along as caption (tags in it wake per the usual rule),
    // and an active swipe-reply quotes as usual.

    private fun sendDocument(uri: Uri) {
        var name = "dokumen.md"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (!name.lowercase().let { it.endsWith(".md") || it.endsWith(".markdown") }) {
            toast("Cuma dokumen .md / .markdown ya")
            return
        }
        if (size > 2L * 1024 * 1024) {
            toast("Dokumen kegedean, maks 2 MB")
            return
        }
        val caption = input.text.toString().trim()
        val reply = replyTarget
        toast("Mengirim $name…")
        Thread {
            val bytes = try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                when {
                    bytes == null -> toast("File ga kebaca")
                    bytes.size > 2 * 1024 * 1024 ->
                        toast("Dokumen kegedean, maks 2 MB")
                    bytes.isEmpty() -> toast("Dokumennya kosong")
                    else -> RelayClient.uploadDocument(
                        room, name, String(bytes, Charsets.UTF_8),
                        caption, reply,
                        onOk = {
                            runOnUiThread {
                                mentionPopup?.dismiss()
                                if (input.text.toString().trim() == caption) {
                                    input.text.clear()
                                }
                                clearReply()
                            }
                        },
                        onErr = { msg ->
                            runOnUiThread { toast("Gagal kirim dokumen: $msg") }
                        },
                    )
                }
            }
        }.start()
    }

    private fun openDocument(doc: DocMeta) {
        toast("Membuka ${doc.name}…")
        RelayClient.downloadDocument(
            room, doc.docId,
            onOk = { name, content ->
                runOnUiThread { showDocument(name, content) }
            },
            onErr = { msg ->
                runOnUiThread { toast("Gagal buka dokumen: $msg") }
            },
        )
    }

    private fun showDocument(name: String, content: String) {
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = Markdown.render(
                content,
                ContextCompat.getColor(this@ChatActivity, R.color.chip),
                ContextCompat.getColor(this@ChatActivity, R.color.muted),
            )
            textSize = 15f
            setLineSpacing(0f, 1.25f)
            setTextColor(
                ContextCompat.getColor(this@ChatActivity, R.color.ink),
            )
            setTextIsSelectable(true)
            setPadding(dp(20), dp(16), dp(20), dp(20))
            ResourcesCompat.getFont(this@ChatActivity, R.font.libre_franklin)
                ?.let { typeface = it }
        }
        scroll.addView(body)
        AlertDialog.Builder(this)
            .setTitle(name)
            .setView(scroll)
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(Locale("id", "ID"), "%.1f MB", bytes / 1048576.0)
    }

    // -- Swipe-reply --
    // Swiping a bubble right quotes it above the input. Wake rule
    // mirrors @tags: a reply wakes only the quoted author (plus
    // anyone @tagged in the text); plain messages wake everyone.

    private fun setReply(message: ChatMessage) {
        replyTarget = ReplyTo(
            id = message.id,
            authorId = message.authorId,
            authorName = message.authorName,
            snippet = message.text.take(200),
        )
        replyPreviewAuthor.text = "Balas ${message.authorName}"
        replyPreviewSnippet.text = message.text.replace('\n', ' ')
        replyPreview.visibility = View.VISIBLE
        input.requestFocus()
    }

    private fun clearReply() {
        replyTarget = null
        replyPreview.visibility = View.GONE
    }

    private fun attachSwipeReply(
        row: View,
        bubble: View,
        replyIcon: View,
        message: ChatMessage,
    ) {
        // v1.2 bug: the row was not clickable and the listener
        // returned false on ACTION_DOWN, so the row never became
        // the touch target and the parent ScrollView took the whole
        // gesture stream; ACTION_MOVE never reached this listener.
        // Fix: make the row clickable + long-clickable so its
        // onTouchEvent consumes ACTION_DOWN (listener still sees
        // every event first). Vertical drags are then intercepted
        // by the ScrollView as usual (ACTION_CANCEL here), while a
        // horizontal-dominant drag claims the stream via
        // requestDisallowInterceptTouchEvent. Long-press is the
        // fallback when a swipe fights MIUI edge gestures.
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val trigger = dp(56)
        val maxDrag = dp(80).toFloat()
        var downX = 0f
        var downY = 0f
        var dragging = false
        var buzzed = false
        row.isClickable = true
        row.isLongClickable = true
        row.setOnLongClickListener {
            if (dragging) {
                false
            } else {
                row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                setReply(message)
                true
            }
        }
        row.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    buzzed = false
                    // Let onTouchEvent consume it (clickable row):
                    // that is what makes the row the touch target
                    // and starts the long-press timer.
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && dx > slop && dx > abs(dy)) {
                        dragging = true
                        row.cancelLongPress()
                        row.isPressed = false
                        row.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        val shift = dx.coerceIn(0f, maxDrag)
                        bubble.translationX = shift
                        replyIcon.alpha =
                            (shift / trigger).coerceIn(0f, 1f)
                        if (dx >= trigger && !buzzed) {
                            buzzed = true
                            row.performHapticFeedback(
                                HapticFeedbackConstants.CLOCK_TICK,
                            )
                        }
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    val dx = event.rawX - downX
                    dragging = false
                    if (wasDragging) {
                        bubble.animate().translationX(0f)
                            .setDuration(160).start()
                        replyIcon.animate().alpha(0f)
                            .setDuration(160).start()
                        if (event.actionMasked == MotionEvent.ACTION_UP &&
                            dx >= trigger
                        ) {
                            setReply(message)
                        }
                    }
                    wasDragging
                }
                else -> false
            }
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
        message.replyTo?.let { quoted ->
            val quote = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = ContextCompat.getDrawable(
                    this@ChatActivity,
                    if (mine) R.drawable.quote_bg_mine
                    else R.drawable.quote_bg,
                )
                setPadding(dp(8), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
            }
            quote.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(3), dp(32))
                    .apply { marginEnd = dp(8) }
                setBackgroundColor(
                    ContextCompat.getColor(
                        this@ChatActivity,
                        if (mine) R.color.mention_on_mine else R.color.mention,
                    ),
                )
            })
            val quoteTexts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            quoteTexts.addView(TextView(this).apply {
                text = quoted.authorName
                textSize = 11f
                maxWidth = maxBubbleWidth - dp(40)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity,
                        if (mine) R.color.mention_on_mine else R.color.mention,
                    ),
                )
            })
            quoteTexts.addView(TextView(this).apply {
                text = quoted.snippet.replace('\n', ' ')
                textSize = 12f
                setLineSpacing(0f, 1.15f)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = maxBubbleWidth - dp(40)
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity,
                        if (mine) R.color.bubble_mine_muted else R.color.muted,
                    ),
                )
                alpha = 0.85f
            })
            quote.addView(quoteTexts)
            bubble.addView(quote)
        }
        val doc = message.doc
        if (doc != null) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(
                    this@ChatActivity,
                    if (mine) R.drawable.quote_bg_mine
                    else R.drawable.quote_bg,
                )
                setPadding(dp(10), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { openDocument(doc) }
            }
            card.addView(TextView(this).apply {
                text = "\uD83D\uDCC4"
                textSize = 22f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(10) }
            })
            val docTexts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            docTexts.addView(TextView(this).apply {
                text = doc.name
                textSize = 14f
                maxWidth = maxBubbleWidth - dp(70)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity,
                        if (mine) R.color.bubble_mine_ink else R.color.ink,
                    ),
                )
            })
            docTexts.addView(TextView(this).apply {
                text = "${formatSize(doc.size)} · ketuk buat baca"
                textSize = 11f
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity,
                        if (mine) R.color.bubble_mine_muted else R.color.muted,
                    ),
                )
            })
            card.addView(docTexts)
            bubble.addView(card)
        }
        // Caption; skip the relay fallback text ("📄 name") that
        // old clients see when there is no caption.
        val caption = if (doc != null &&
            message.text == "\uD83D\uDCC4 ${doc.name}"
        ) "" else message.text
        if (caption.isNotEmpty()) {
            val body = TextView(this).apply {
                text = highlighted(caption, mine)
                textSize = 15f
                setLineSpacing(0f, 1.2f)
                maxWidth = maxBubbleWidth
                if (doc != null) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }
                }
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity,
                        if (mine) R.color.bubble_mine_ink else R.color.ink,
                    ),
                )
                ResourcesCompat.getFont(this@ChatActivity, R.font.libre_franklin)
                    ?.let { typeface = it }
            }
            bubble.addView(body)
        }
        val time = TextView(this).apply {
            text = SimpleDateFormat("HH:mm", Locale("id", "ID"))
                .format(Date(message.ts))
            textSize = 10f
            gravity = Gravity.END
            setTextColor(
                ContextCompat.getColor(
                    this@ChatActivity,
                    if (mine) R.color.bubble_mine_muted else R.color.muted,
                ),
            )
            alpha = 0.75f
        }
        bubble.addView(time)
        // Reply arrow revealed as the bubble slides right. The
        // negative end margin makes it take no layout space; it
        // sits under the bubble's left edge until the swipe
        // uncovers it.
        val replyIcon = TextView(this).apply {
            text = "↩︎"
            textSize = 18f
            gravity = Gravity.CENTER
            alpha = 0f
            setTextColor(
                ContextCompat.getColor(this@ChatActivity, R.color.muted),
            )
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                .apply {
                    marginEnd = -dp(30)
                    gravity = Gravity.CENTER_VERTICAL
                }
        }
        row.addView(replyIcon)
        row.addView(bubble)
        attachSwipeReply(row, bubble, replyIcon, message)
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
