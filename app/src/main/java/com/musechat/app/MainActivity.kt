package com.musechat.app

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home: identity card + room list. Rooms are invite-only; creating a room
 * makes this device its admin (can mint participant tokens for humans and
 * agents), joining needs a room ID + participant token from the admin.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var roomListView: LinearLayout
    private lateinit var emptyState: View
    private var rooms = mutableListOf<RoomEntry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableEdgeToEdge(
            findViewById(R.id.root),
            findViewById(R.id.scrollView),
            findViewById(R.id.bottomBar),
        )
        roomListView = findViewById(R.id.roomList)
        emptyState = findViewById(R.id.emptyState)
        findViewById<MaterialButton>(R.id.addButton).setOnClickListener {
            showRoomSheet(createMode = true)
        }
        findViewById<View>(R.id.themeToggle).setOnClickListener {
            ThemeStore.toggle(this)
        }
        findViewById<View>(R.id.identityCard).setOnClickListener {
            showIdentitySheet()
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        rooms = RoomStore.loadAll(this)
            .sortedByDescending { it.lastOpenedAt }
            .toMutableList()

        val night = ThemeStore.isNight(this)
        findViewById<ImageView>(R.id.themeIcon)
            .setImageResource(if (night) R.drawable.ic_sun else R.drawable.ic_moon)
        findViewById<TextView>(R.id.themeLabel).text = if (night) "Light" else "Dark"

        val name = Identity.name(this)
        val avatar = findViewById<TextView>(R.id.identityAvatar)
        avatar.text = name.firstOrNull()?.uppercase() ?: "?"
        avatar.backgroundTintList = ColorStateList.valueOf(Identity.color(this))
        findViewById<TextView>(R.id.identityName).text = name
        findViewById<TextView>(R.id.identityMeta).text =
            "tap buat ganti nama / warna"

        roomListView.removeAllViews()
        for (room in rooms) roomListView.addView(buildRoomCard(room))
        emptyState.visibility = if (rooms.isEmpty()) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.countLabel).text = "${rooms.size} room"

        val dots = findViewById<LinearLayout>(R.id.roomDots)
        dots.removeAllViews()
        for (i in rooms.indices) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                    if (i > 0) marginStart = dp(5)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(rooms[i].color())
                }
            }
            dots.addView(dot)
        }
    }

    private fun buildRoomCard(room: RoomEntry): View {
        val card = LayoutInflater.from(this)
            .inflate(R.layout.item_room, roomListView, false)
        val avatar = card.findViewById<TextView>(R.id.avatar)
        avatar.text = room.initial()
        avatar.backgroundTintList = ColorStateList.valueOf(room.color())
        card.findViewById<TextView>(R.id.name).text = room.name
        card.findViewById<TextView>(R.id.meta).text =
            "room ${room.roomId}" + if (room.adminToken.isNotEmpty()) " · admin" else ""
        card.findViewById<View>(R.id.statusDot).backgroundTintList =
            ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    if (room.lastOpenedAt > 0) R.color.green else R.color.muted,
                ),
            )
        card.findViewById<TextView>(R.id.lastMessage).text =
            room.lastMessage.ifEmpty {
                if (room.lastOpenedAt > 0) {
                    "Terakhir dibuka ${relativeTime(room.lastOpenedAt)}"
                } else {
                    "Belum pernah dibuka"
                }
            }
        card.setOnClickListener { openRoom(room) }
        card.findViewById<ImageButton>(R.id.menuButton).setOnClickListener {
            showRoomMenu(room)
        }
        return card
    }

    private fun openRoom(room: RoomEntry) {
        RoomStore.upsert(
            this,
            room.copy(lastOpenedAt = System.currentTimeMillis()),
        )
        startActivity(
            Intent(this, ChatActivity::class.java)
                .putExtra(ChatActivity.EXTRA_ROOM_ID, room.roomId)
                .putExtra(ChatActivity.EXTRA_RELAY, room.relay),
        )
    }

    private fun showRoomMenu(room: RoomEntry) {
        val items = mutableListOf("Buka room")
        if (room.adminToken.isNotEmpty()) items += "Undang peserta (bikin token)"
        items += "Hapus dari daftar"
        AlertDialog.Builder(this)
            .setTitle(room.name)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "Buka room" -> openRoom(room)
                    "Undang peserta (bikin token)" -> showInviteSheet(room)
                    "Hapus dari daftar" -> {
                        RoomStore.remove(this, room)
                        refresh()
                        toast("Room dihapus dari daftar (token tetap berlaku)")
                    }
                }
            }
            .show()
    }

    private fun showInviteSheet(room: RoomEntry) {
        showFormSheet(
            title = "Undang peserta",
            desc = "Bikin token peserta buat manusia atau agent. " +
                "Token cuma muncul sekali, kasih ke pesertanya lewat jalur aman.",
            label1 = "NAMA PESERTA",
            hint1 = "mis. Mochy",
            label2 = "JENIS (human / agent)",
            hint2 = "agent",
            button = "Bikin token",
            alt = null,
        ) { name, kind, dialog ->
            val k = if (kind.trim().lowercase() == "agent") "agent" else "human"
            RelayClient.mintInvite(
                room.relay, room.roomId, room.adminToken,
                name.trim(), k, colorForName(name.trim()),
                onOk = { invite ->
                    runOnUiThread {
                        dialog.dismiss()
                        val token = invite.optString("token")
                        AlertDialog.Builder(this)
                            .setTitle("Token buat ${name.trim()}")
                            .setMessage(
                                "Room ID: ${room.roomId}\n" +
                                    "Relay: ${room.relay}\n\n" +
                                    "Token:\n$token\n\n" +
                                    "Token ini cuma ditampilin sekali.",
                            )
                            .setPositiveButton("Salin token") { _, _ ->
                                copyToClipboard("muse-chat token", token)
                                toast("Token kesalin")
                            }
                            .setNegativeButton("Tutup", null)
                            .show()
                    }
                },
                onErr = { msg -> runOnUiThread { toast("Gagal: $msg") } },
            )
        }
    }

    private fun showRoomSheet(createMode: Boolean) {
        if (createMode) {
            showFormSheet(
                title = "Bikin room baru",
                desc = "Room baru di relay, kamu jadi admin-nya. " +
                    "Habis itu undang manusia/agent pakai token peserta.",
                label1 = "NAMA ROOM",
                hint1 = "mis. Memi × Dudul × Mochy",
                label2 = null,
                hint2 = null,
                button = "Bikin room",
                alt = "Sudah punya token? Gabung room →",
                onAlt = { showRoomSheet(createMode = false) },
            ) { roomName, _, dialog ->
                RelayClient.createRoom(
                    DEFAULT_RELAY,
                    roomName.trim(),
                    Identity.name(this),
                    Identity.color(this),
                    onOk = { entry ->
                        runOnUiThread {
                            RoomStore.upsert(this, entry)
                            dialog.dismiss()
                            refresh()
                            openRoom(entry)
                        }
                    },
                    onErr = { msg -> runOnUiThread { toast("Gagal: $msg") } },
                )
            }
        } else {
            showFormSheet(
                title = "Gabung room",
                desc = "Masukin room ID + token peserta dari admin room-nya.",
                label1 = "ROOM ID",
                hint1 = "mis. edfdcee61a",
                label2 = "TOKEN PESERTA",
                hint2 = "token dari admin",
                button = "Gabung",
                alt = "Belum punya room? Bikin baru →",
                onAlt = { showRoomSheet(createMode = true) },
            ) { roomId, token, dialog ->
                val rid = roomId.trim()
                val tok = token.trim()
                RelayClient.fetchRoom(
                    DEFAULT_RELAY, rid, tok,
                    onOk = { roomName ->
                        runOnUiThread {
                            val entry = RoomEntry(
                                roomId = rid,
                                name = roomName,
                                relay = DEFAULT_RELAY,
                                token = tok,
                            )
                            RoomStore.upsert(this, entry)
                            dialog.dismiss()
                            refresh()
                            openRoom(entry)
                        }
                    },
                    onErr = { msg -> runOnUiThread { toast("Gagal gabung: $msg") } },
                )
            }
        }
    }

    private fun showIdentitySheet() {
        val colors = PALETTE.toList()
        var picked = Identity.color(this)
        showFormSheet(
            title = "Identitas kamu",
            desc = "Nama + warna avatar yang kelihatan di room. " +
                "Tap tombol warna buat ganti warna.",
            label1 = "NAMA",
            hint1 = "nama kamu",
            label2 = null,
            hint2 = null,
            button = "Simpan",
            alt = "Ganti warna avatar",
            initial1 = Identity.name(this),
            onAlt = {
                val idx = colors.indexOf(picked)
                picked = colors[(idx + 1) % colors.size]
                toast("Warna avatar diganti")
            },
        ) { name, _, dialog ->
            if (name.isBlank()) {
                toast("Nama ga boleh kosong")
                return@showFormSheet
            }
            Identity.save(this, name, picked)
            dialog.dismiss()
            refresh()
        }
    }

    private fun showFormSheet(
        title: String,
        desc: String,
        label1: String,
        hint1: String,
        label2: String?,
        hint2: String?,
        button: String,
        alt: String?,
        initial1: String = "",
        onAlt: (() -> Unit)? = null,
        onSubmit: (String, String, BottomSheetDialog) -> Unit,
    ) {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_form, null)
        view.findViewById<TextView>(R.id.sheetTitle).text = title
        view.findViewById<TextView>(R.id.sheetDesc).text = desc
        view.findViewById<TextView>(R.id.label1).text = label1
        val input1 = view.findViewById<EditText>(R.id.input1)
        input1.hint = hint1
        input1.setText(initial1)
        val label2View = view.findViewById<TextView>(R.id.label2)
        val input2 = view.findViewById<EditText>(R.id.input2)
        if (label2 == null) {
            label2View.visibility = View.GONE
            input2.visibility = View.GONE
        } else {
            label2View.text = label2
            input2.hint = hint2
        }
        val submit = view.findViewById<MaterialButton>(R.id.sheetButton)
        submit.text = button
        submit.setOnClickListener {
            onSubmit(
                input1.text.toString(),
                input2.text.toString(),
                dialog,
            )
        }
        val altView = view.findViewById<TextView>(R.id.sheetAlt)
        if (alt == null) {
            altView.visibility = View.GONE
        } else {
            altView.text = alt
            altView.setOnClickListener { onAlt?.invoke() }
        }
        dialog.setContentView(view)
        dialog.show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText(label, text),
        )
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun relativeTime(ts: Long): String {
        val diffMin = (System.currentTimeMillis() - ts) / 60_000
        return when {
            diffMin < 1 -> "baru aja"
            diffMin < 60 -> "$diffMin mnt lalu"
            diffMin < 60 * 24 -> "${diffMin / 60} jam lalu"
            else -> SimpleDateFormat("d MMM", Locale("id", "ID")).format(Date(ts))
        }
    }
}
