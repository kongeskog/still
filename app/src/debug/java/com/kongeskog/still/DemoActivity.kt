package com.kongeskog.still

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.kongeskog.still.bridge.Spike
import com.kongeskog.still.ui.ActiveCallBar
import com.kongeskog.still.ui.ActiveGroupCallItem
import com.kongeskog.still.ui.ActiveVoiceNote
import com.kongeskog.still.ui.AttachmentMedia
import com.kongeskog.still.ui.CallAudioKindUi
import com.kongeskog.still.ui.CallAudioOption
import com.kongeskog.still.ui.CallAudioScreen
import com.kongeskog.still.ui.CallLinkDetailsScreen
import com.kongeskog.still.ui.CallLinkItem
import com.kongeskog.still.ui.CallLinkLobbyScreen
import com.kongeskog.still.ui.CallLinkLobbyUi
import com.kongeskog.still.ui.CallLinksScreen
import com.kongeskog.still.ui.CallLinksSearchScreen
import com.kongeskog.still.ui.CallTargetItem
import com.kongeskog.still.ui.CallsHomeScreen
import com.kongeskog.still.ui.HomeBottomBar
import com.kongeskog.still.ui.HomeTab
import com.kongeskog.still.ui.NewCallScreen
import com.kongeskog.still.ui.OpenCallLinkScreen
import com.kongeskog.still.ui.CallParticipantUi
import com.kongeskog.still.ui.CheckLine
import com.kongeskog.still.ui.LocalVoicePlayerBar
import com.kongeskog.still.ui.PendingApprovalUi
import com.kongeskog.still.ui.PhotoScreen
import com.kongeskog.still.ui.SpikeScreen
import com.kongeskog.still.ui.VoicePlaybackUi
import com.kongeskog.still.ui.VoicePlayerBar
import com.kongeskog.still.ui.VoiceProgress
import com.mudita.mmd.ThemeMMD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import com.kongeskog.still.ui.AttachmentItem
import com.kongeskog.still.ui.AttachmentType
import com.kongeskog.still.ui.BubbleItem
import com.kongeskog.still.ui.CallScreen
import com.kongeskog.still.ui.CallUi
import com.kongeskog.still.ui.NewGroupScreen
import com.kongeskog.still.ui.SafetyNumberScreen
import com.kongeskog.still.ui.SearchItem
import com.kongeskog.still.ui.SearchScreen
import com.kongeskog.still.ui.RecordingUi
import com.kongeskog.still.ui.ContactItem
import com.kongeskog.still.ui.ContactsScreen
import com.kongeskog.still.ui.ConversationListScreen
import com.kongeskog.still.ui.ConversationScreen
import com.kongeskog.still.ui.DetailsScreen
import com.kongeskog.still.ui.DetailsUi
import com.kongeskog.still.ui.MessageActionsUi
import com.kongeskog.still.ui.MessageScreen
import com.kongeskog.still.ui.SettingsActions
import com.kongeskog.still.ui.SettingsPage
import com.kongeskog.still.ui.SettingsScreen
import com.kongeskog.still.ui.SettingsUi
import com.kongeskog.still.ui.ThreadItem
import com.kongeskog.still.ui.TimerScreen

/**
 * Every screen with made-up data, so layout can be checked without an account:
 * `adb shell am start -n com.kongeskog.still.debug/com.kongeskog.still.DemoActivity --es screen chat`.
 */
class DemoActivity : ComponentActivity() {
    private val demoPlayer by lazy { VoicePlayer(this) }

    override fun onPause() {
        demoPlayer.pauseAndRelease()
        super.onPause()
    }

    override fun onDestroy() {
        demoPlayer.stop()
        super.onDestroy()
    }

    private fun ensureDemoPhoto(): File {
        val file = File(cacheDir, "demo-photo.png")
        if (file.isFile && file.length() > 0L) return file
        val bmp = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(android.graphics.Color.WHITE)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            style = Paint.Style.FILL
        }
        c.drawRect(12f, 12f, 468f, 348f, stroke)
        c.drawCircle(360f, 96f, 34f, stroke)
        val mountain = Path().apply {
            moveTo(24f, 300f)
            lineTo(156f, 148f)
            lineTo(252f, 248f)
            lineTo(318f, 176f)
            lineTo(456f, 300f)
            close()
        }
        c.drawPath(mountain, stroke)
        c.drawLine(24f, 300f, 456f, 300f, stroke)
        fill.textSize = 26f
        c.drawText("Trailhead · 9:15 AM", 36f, 336f, fill)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return file
    }

    private fun ensureDemoVoice(): File {
        val file = File(cacheDir, "demo-voice.wav")
        if (file.isFile && file.length() > 0L) return file
        val sampleRate = 16_000
        val seconds = 12
        val totalSamples = sampleRate * seconds
        val dataSize = totalSamples * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(dataSize)
        }.array()
        val pcm = ByteArray(dataSize)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            // Gentle chime pulses every 1s so playback speed changes are easy to verify.
            val env = if ((i % sampleRate) < sampleRate / 4) 0.08 else 0.01
            val freq = if ((i / sampleRate) % 2 == 0) 440.0 else 554.37
            val sample = (sin(2.0 * PI * freq * t) * Short.MAX_VALUE * env).toInt().toShort()
            buf.putShort(sample)
        }
        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcm)
        }
        return file
    }

    private fun ensureDemoFile(): File {
        val file = File(cacheDir, "route.pdf")
        if (file.isFile && file.length() > 0L) return file
        // Minimal valid single-page PDF so saved file opens cleanly in any viewer.
        val pdf = "%PDF-1.4\n1 0 obj<< /Type /Catalog /Pages 2 0 R >>endobj\n" +
            "2 0 obj<< /Type /Pages /Kids [3 0 R] /Count 1 >>endobj\n" +
            "3 0 obj<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 144] >>endobj\n" +
            "xref\n0 4\n0000000000 65535 f \n0000000009 00000 n \n0000000058 00000 n \n0000000115 00000 n \n" +
            "trailer<< /Size 4 /Root 1 0 R >>\nstartxref\n183\n%%EOF\n"
        file.writeText(pdf)
        return file
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AttachmentMedia.probeDurationMs = { path -> probeAudioDurationMs(path) { null } }
        val screen = intent.getStringExtra("screen") ?: "list"
        val people = listOf("Ada Lovelace", "Grace Hopper", "Katherine Johnson", "Margaret Hamilton").mapIndexed { i, n -> ContactItem(i.toLong(), n, "+1 555 010$i") }
        val settings = SettingsUi(number = "+1 555 0100", device = "Main device", connection = "Connected", version = "0.1.0", isMain = true, updateDue = false, librariesUpdated = "2026-11-21", readReceipts = true, typingIndicators = true, notifications = true, preview = 0, enterSends = false, largeText = false)
        val none = object : SettingsActions {
            override fun readReceipts(on: Boolean) = Unit
            override fun typingIndicators(on: Boolean) = Unit
            override fun notifications(on: Boolean) = Unit
            override fun preview(choice: Int) = Unit
            override fun ringtoneDefault() = Unit
            override fun ringtoneSilent() = Unit
            override fun ringtoneSystem(uri: String, title: String) = Unit
            override fun enterSends(on: Boolean) = Unit
            override fun largeText(on: Boolean) = Unit
            override fun checks() = Unit
            override fun transferHistory() = Unit
            override fun makeMain() = Unit
            override fun scanDevice() = Unit
            override fun removeDevice(id: Int) = Unit
            override fun refreshDevices() = Unit
        }
        val bubbles = listOf(
            BubbleItem(-1, false, null, "Today", "", system = true),
            BubbleItem(8, false, null, "Missed voice call", "", system = true),
            BubbleItem(1, false, "Ada Lovelace", "Are we still on for the walk tomorrow?", "9:12 AM"),
            BubbleItem(2, true, null, "Yes. Ten at the gate?", "9:14 AM ✓✓", reactions = "👍"),
            BubbleItem(3, false, "Grace Hopper", "I'll bring coffee", "9:20 AM", quote = "You: Yes. Ten at the gate?"),
            BubbleItem(5, true, null, "Perfect", "Edited · 9:31 AM ✓"),
            BubbleItem(6, false, "Ada Lovelace", "", "9:40 AM", attachments = listOf(AttachmentItem(1, AttachmentType.Voice, "x", "Voice note"))),
            BubbleItem(7, false, "Ada Lovelace", "The route", "9:41 AM", attachments = listOf(AttachmentItem(2, AttachmentType.File, null, "route.pdf"))),
        )
        setContent {
            ThemeMMD {
                when (screen) {
                    "list" -> ConversationListScreen(
                        listOf(
                            ThreadItem(1, "Ada Lovelace", "Are we still on for the walk tomorrow?", "9:12 AM", 2, pinned = true),
                            ThreadItem(2, "Book club", "Grace: I'll bring coffee", "8:40 AM", 0, pinned = true),
                            ThreadItem(3, "Note to Self", "Milk, eggs, stamps", "Thursday", 0),
                            ThreadItem(4, "Family", "", "", 0),
                        ),
                        status = null, onOpen = {}, onNew = {}, onSettings = {},
                        bottomBar = { HomeBottomBar(HomeTab.Messages) {} },
                    )
                    "calls-home" -> CallsHomeScreen(
                        links = listOf(
                            CallLinkItem("r1", "Sunday Standup", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = true, isAdmin = true),
                            CallLinkItem("r2", "", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = false, isAdmin = false),
                        ),
                        activeGroupCalls = listOf(ActiveGroupCallItem(2L, "Book club", 3)),
                        onSearch = {}, onSettings = {}, onNewCall = {}, onCreateLink = {}, onSelectLink = {},
                        bottomBar = { HomeBottomBar(HomeTab.Calls) {} },
                    )
                    "search-calls" -> CallLinksSearchScreen(
                        links = listOf(
                            CallLinkItem("r1", "Sunday Standup", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = true, isAdmin = true),
                            CallLinkItem("r2", "", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = false, isAdmin = false),
                        ),
                        onBack = {},
                        onSelectLink = {},
                    )
                    "new-call" -> NewCallScreen(
                        targets = listOf(
                            CallTargetItem(1, isGroup = false, name = "Ada Lovelace", detail = "+1 555 0101"),
                            CallTargetItem(2, isGroup = true, name = "Book club", detail = "Group"),
                            CallTargetItem(3, isGroup = false, name = "Grace Hopper", detail = "+1 555 0102"),
                        ),
                        inCall = false,
                        onBack = {},
                        onCall = {},
                    )
                    "chat", "chat-reply", "chat-rec" -> ConversationScreen(
                        "Book club", "Signal · 1 wk", bubbles, showSenders = true, largeText = false, enterSends = false,
                        replyingTo = "Grace Hopper: I'll bring coffee".takeIf { screen == "chat-reply" }, onCancelReply = {},
                        onBack = {}, onDetails = {}, onMessage = {}, onRetry = {}, onTyping = {},
                        recording = RecordingUi("0:07").takeIf { screen == "chat-rec" },
                        onSend = { _ -> },
                    )
                    "chat-voice" -> {
                        var playback by remember {
                            mutableStateOf(
                                VoicePlaybackUi(
                                    playingId = 102L,
                                    active = ActiveVoiceNote(102L, 1L, "Ada Lovelace", "demo-2"),
                                    speed = 1.5f,
                                    progress = mapOf(
                                        101L to VoiceProgress(positionMs = 42_000, durationMs = 135_000),
                                        102L to VoiceProgress(positionMs = 68_000, durationMs = 200_000),
                                        103L to VoiceProgress(positionMs = 0, durationMs = 48_000),
                                    ),
                                ),
                            )
                        }
                        val voiceBubbles = remember {
                            listOf(
                                BubbleItem(-1, false, null, "Today", "", system = true),
                                BubbleItem(
                                    11, false, null, "", "9:38 AM",
                                    attachments = listOf(AttachmentItem(101L, AttachmentType.Voice, "demo-1", "Voice note")),
                                ),
                                BubbleItem(
                                    12, true, null, "", "9:40 AM ✓✓",
                                    attachments = listOf(AttachmentItem(102L, AttachmentType.Voice, "demo-2", "Voice note")),
                                ),
                                BubbleItem(
                                    13, false, null, "", "9:42 AM",
                                    attachments = listOf(AttachmentItem(103L, AttachmentType.Voice, "demo-3", "Voice note")),
                                ),
                            )
                        }
                        val cycleSpeed = {
                            val next = when {
                                playback.speed >= 1.9f -> 0.5f
                                playback.speed >= 1.4f -> 2f
                                playback.speed <= 0.6f -> 1f
                                else -> 1.5f
                            }
                            playback = playback.copy(speed = next)
                        }
                        val active = playback.active
                        val voiceBar: (@Composable () -> Unit)? = if (active != null) {
                            {
                                val prog = playback.progress[active.attachmentId]
                                VoicePlayerBar(
                                    title = active.title,
                                    positionMs = prog?.positionMs ?: 0,
                                    durationMs = prog?.durationMs ?: 0,
                                    playing = playback.playingId == active.attachmentId,
                                    speed = playback.speed,
                                    onTogglePlay = {
                                        playback = if (playback.playingId == active.attachmentId) {
                                            playback.copy(playingId = null)
                                        } else {
                                            playback.copy(playingId = active.attachmentId)
                                        }
                                    },
                                    onSpeed = cycleSpeed,
                                    onDismiss = { playback = playback.copy(playingId = null, active = null) },
                                    onOpen = {},
                                )
                            }
                        } else null
                        CompositionLocalProvider(LocalVoicePlayerBar provides voiceBar) {
                            ConversationScreen(
                                "Ada Lovelace", "Signal", voiceBubbles, showSenders = false, largeText = false, enterSends = false,
                                replyingTo = null, onCancelReply = {},
                                onBack = {}, onDetails = {}, onMessage = {}, onRetry = {}, onTyping = {},
                                voicePlayback = playback,
                                onVoiceSpeed = cycleSpeed,
                                onVoiceSeek = { id, posMs, durMs ->
                                    val dur = durMs.takeIf { it > 0 } ?: playback.progress[id]?.durationMs ?: 120_000
                                    playback = playback.copy(progress = playback.progress + (id to VoiceProgress(posMs, dur)))
                                },
                                onAttachment = { id ->
                                    playback = if (playback.playingId == id) {
                                        playback.copy(playingId = null)
                                    } else {
                                        val prog = playback.progress[id] ?: VoiceProgress(0, 95_000)
                                        playback.copy(
                                            playingId = id,
                                            active = ActiveVoiceNote(id, 1L, "Ada Lovelace", "demo"),
                                            progress = playback.progress + (id to prog),
                                        )
                                    }
                                },
                                onCall = {},
                                onSend = { _ -> },
                            )
                        }
                    }
                    "list-voice" -> {
                        var playback by remember {
                            mutableStateOf(
                                VoicePlaybackUi(
                                    playingId = 102L,
                                    active = ActiveVoiceNote(102L, 1L, "Ada Lovelace", "demo-2"),
                                    speed = 1.5f,
                                    progress = mapOf(102L to VoiceProgress(positionMs = 68_000, durationMs = 200_000)),
                                ),
                            )
                        }
                        val active = playback.active
                        val voiceBar: (@Composable () -> Unit)? = if (active != null) {
                            {
                                val prog = playback.progress[active.attachmentId]
                                VoicePlayerBar(
                                    title = active.title,
                                    positionMs = prog?.positionMs ?: 0,
                                    durationMs = prog?.durationMs ?: 0,
                                    playing = playback.playingId == active.attachmentId,
                                    speed = playback.speed,
                                    onTogglePlay = {
                                        playback = playback.copy(playingId = if (playback.playingId == active.attachmentId) null else active.attachmentId)
                                    },
                                    onSpeed = {
                                        val next = when {
                                            playback.speed >= 1.9f -> 0.5f
                                            playback.speed >= 1.4f -> 2f
                                            playback.speed <= 0.6f -> 1f
                                            else -> 1.5f
                                        }
                                        playback = playback.copy(speed = next)
                                    },
                                    onDismiss = { playback = playback.copy(playingId = null, active = null) },
                                    onOpen = {},
                                )
                            }
                        } else null
                        CompositionLocalProvider(LocalVoicePlayerBar provides voiceBar) {
                            ConversationListScreen(
                                listOf(
                                    ThreadItem(1, "Ada Lovelace", "Voice note", "9:40 AM", 0),
                                    ThreadItem(2, "Book club", "Grace: I'll bring coffee", "8:40 AM", 2),
                                    ThreadItem(3, "Note to Self", "Milk, eggs, stamps", "Thursday", 0),
                                    ThreadItem(4, "Family", "See you Sunday!", "Wednesday", 0),
                                ),
                                status = null, onOpen = {}, onNew = {}, onSettings = {},
                            )
                        }
                    }
                    "chat-voice-live" -> {
                        val photoFile = remember { ensureDemoPhoto() }
                        val voiceFile = remember { ensureDemoVoice() }
                        val pdfFile = remember { ensureDemoFile() }
                        val scope = rememberCoroutineScope()
                        var inList by remember { mutableStateOf(false) }
                        var openPhoto by remember { mutableStateOf(false) }
                        var openMsgId by remember { mutableStateOf<Long?>(null) }
                        var reactions by remember { mutableStateOf<Map<Long, String>>(emptyMap()) }
                        var saving by remember { mutableStateOf(false) }
                        var saved by remember { mutableStateOf(false) }
                        var saveStatus by remember { mutableStateOf<String?>(null) }
                        val liveBubbles = remember(photoFile.path, voiceFile.path, pdfFile.path, reactions) {
                            listOf(
                                BubbleItem(-1, false, null, "Today", "", system = true),
                                BubbleItem(
                                    20, false, null, "", "9:36 AM",
                                    reactions = reactions[20L],
                                    attachments = listOf(AttachmentItem(200L, AttachmentType.Photo, photoFile.path, "Photo")),
                                ),
                                BubbleItem(
                                    21, false, null, "", "9:40 AM",
                                    reactions = reactions[21L],
                                    attachments = listOf(AttachmentItem(201L, AttachmentType.Voice, voiceFile.path, "Voice note")),
                                ),
                                BubbleItem(
                                    22, true, null, "", "9:41 AM ✓✓",
                                    reactions = reactions[22L],
                                    attachments = listOf(AttachmentItem(202L, AttachmentType.Voice, voiceFile.path, "Voice note")),
                                ),
                                BubbleItem(
                                    23, false, null, "The route", "9:42 AM",
                                    reactions = reactions[23L],
                                    attachments = listOf(AttachmentItem(203L, AttachmentType.File, pdfFile.path, "route.pdf")),
                                ),
                            )
                        }
                        val vp = demoPlayer.state.value
                        val active = vp.active
                        val voiceBar: (@Composable () -> Unit)? = if (active != null) {
                            {
                                val prog = vp.progress[active.attachmentId]
                                VoicePlayerBar(
                                    title = active.title,
                                    positionMs = prog?.positionMs ?: 0,
                                    durationMs = prog?.durationMs ?: AttachmentMedia.cachedDurationMs(active.path) ?: 0,
                                    playing = vp.playingId == active.attachmentId,
                                    speed = vp.speed,
                                    onTogglePlay = { demoPlayer.toggleActive(lifecycleScope) { null } },
                                    onSpeed = demoPlayer::cycleSpeed,
                                    onDismiss = demoPlayer::dismissBar,
                                    onOpen = { inList = false; openMsgId = null; openPhoto = false },
                                )
                            }
                        } else null
                        CompositionLocalProvider(LocalVoicePlayerBar provides voiceBar) {
                            val msgId = openMsgId
                            if (openPhoto) {
                                PhotoScreen(
                                    path = photoFile.path,
                                    onBack = { openPhoto = false },
                                    saveStatus = saveStatus,
                                    saved = saved,
                                    onSave = {
                                        if (saving || saved) return@PhotoScreen
                                        saving = true
                                        saveStatus = getString(R.string.app_saving)
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                saveImageToGallery(this@DemoActivity, photoFile.path, "image/png", "trailhead.png", { null })
                                            }
                                            saving = false
                                            saved = ok
                                            saveStatus = getString(if (ok) R.string.app_photo_saved else R.string.app_photo_save_failed)
                                        }
                                    },
                                )
                            } else if (msgId != null) {
                                val (body, saveLabel) = when (msgId) {
                                    20L -> "Photo" to getString(com.kongeskog.still.ui.R.string.save_photo)
                                    23L -> "The route" to getString(com.kongeskog.still.ui.R.string.save_file)
                                    else -> "Voice note" to getString(com.kongeskog.still.ui.R.string.save_voice_note)
                                }
                                MessageScreen(
                                    MessageActionsUi(
                                        body = body,
                                        sent = "26 Dec, 9:40 AM",
                                        status = if (msgId == 22L) "Read" else null,
                                        own = msgId == 22L,
                                        canEdit = false,
                                        canCopy = msgId == 23L,
                                        saveLabel = saveLabel,
                                        saveStatus = saveStatus,
                                        saved = saved,
                                    ),
                                    onBack = { openMsgId = null },
                                    onReact = { emoji -> reactions = reactions + (msgId to emoji); openMsgId = null },
                                    onReply = { openMsgId = null },
                                    onEdit = {},
                                    onCopy = { openMsgId = null },
                                    onDeleteForMe = { openMsgId = null },
                                    onDeleteForEveryone = { openMsgId = null },
                                    onSaveAttachment = {
                                        if (saving || saved) return@MessageScreen
                                        saving = true
                                        saveStatus = getString(R.string.app_saving)
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                when (msgId) {
                                                    20L -> saveImageToGallery(this@DemoActivity, photoFile.path, "image/png", "trailhead.png", { null })
                                                    23L -> saveAttachmentToDownloads(
                                                        this@DemoActivity, pdfFile.path, "application/pdf", "route.pdf",
                                                        voiceNote = false, readBytes = { null },
                                                    )
                                                    else -> saveAttachmentToDownloads(
                                                        this@DemoActivity, voiceFile.path, "audio/wav", "Voice",
                                                        voiceNote = true, readBytes = { null },
                                                    )
                                                }
                                            }
                                            saving = false
                                            saved = ok
                                            saveStatus = when {
                                                ok && msgId == 20L -> getString(R.string.app_photo_saved)
                                                ok -> getString(R.string.app_file_saved)
                                                msgId == 20L -> getString(R.string.app_photo_save_failed)
                                                msgId == 23L -> getString(R.string.app_file_save_failed)
                                                else -> getString(R.string.app_voice_save_failed)
                                            }
                                        }
                                    },
                                )
                            } else if (inList) {
                                ConversationListScreen(
                                    listOf(
                                        ThreadItem(1, "Ada Lovelace", "The route", "9:42 AM", 0),
                                        ThreadItem(2, "Book club", "Grace: I'll bring coffee", "8:40 AM", 2),
                                        ThreadItem(3, "Note to Self", "Milk, eggs, stamps", "Thursday", 0),
                                    ),
                                    status = null, onOpen = { inList = false }, onNew = {}, onSettings = {},
                                )
                            } else {
                                ConversationScreen(
                                    "Ada Lovelace", "Signal", liveBubbles, showSenders = false, largeText = false, enterSends = false,
                                    replyingTo = null, onCancelReply = {},
                                    onBack = { inList = true }, onDetails = {},
                                    onMessage = { id ->
                                        saving = false
                                        saved = false
                                        saveStatus = null
                                        openMsgId = id
                                    },
                                    onRetry = {}, onTyping = {},
                                    voicePlayback = vp,
                                    onVoiceSpeed = demoPlayer::cycleSpeed,
                                    onVoiceSeek = demoPlayer::seek,
                                    onAttachment = { id ->
                                        when (id) {
                                            200L -> {
                                                saving = false
                                                saved = false
                                                saveStatus = null
                                                openPhoto = true
                                            }
                                            203L -> launchFileViewer(this@DemoActivity, pdfFile, "application/pdf", ephemeral = false)
                                            else -> demoPlayer.toggle(lifecycleScope, id, 1L, "Ada Lovelace", voiceFile.path) { null }
                                        }
                                    },
                                    onCall = {},
                                    onSend = { _ -> },
                                )
                            }
                        }
                    }
                    "message-photo" -> {
                        val photoFile = remember { ensureDemoPhoto() }
                        val scope = rememberCoroutineScope()
                        var saving by remember { mutableStateOf(false) }
                        var saved by remember { mutableStateOf(false) }
                        var saveStatus by remember { mutableStateOf<String?>(null) }
                        MessageScreen(
                            MessageActionsUi(
                                body = "Photo",
                                sent = "26 Dec, 9:36 AM",
                                status = null,
                                own = false,
                                canEdit = false,
                                canCopy = false,
                                saveLabel = getString(com.kongeskog.still.ui.R.string.save_photo),
                                saveStatus = saveStatus,
                                saved = saved,
                            ),
                            onBack = {}, onReact = {}, onReply = {}, onEdit = {}, onCopy = {},
                            onDeleteForMe = {}, onDeleteForEveryone = {},
                            onSaveAttachment = {
                                if (saving || saved) return@MessageScreen
                                saving = true
                                saveStatus = getString(R.string.app_saving)
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        saveImageToGallery(this@DemoActivity, photoFile.path, "image/png", "trailhead.png", { null })
                                    }
                                    saving = false
                                    saved = ok
                                    saveStatus = getString(if (ok) R.string.app_photo_saved else R.string.app_photo_save_failed)
                                }
                            },
                        )
                    }
                    "message-file" -> {
                        val demoFile = remember { ensureDemoFile() }
                        val scope = rememberCoroutineScope()
                        var saving by remember { mutableStateOf(false) }
                        var saved by remember { mutableStateOf(false) }
                        var saveStatus by remember { mutableStateOf<String?>(null) }
                        MessageScreen(
                            MessageActionsUi(
                                body = "The route",
                                sent = "26 Dec, 9:41 AM",
                                status = null,
                                own = false,
                                canEdit = false,
                                canCopy = true,
                                saveLabel = getString(com.kongeskog.still.ui.R.string.save_file),
                                saveStatus = saveStatus,
                                saved = saved,
                            ),
                            onBack = {}, onReact = {}, onReply = {}, onEdit = {}, onCopy = {},
                            onDeleteForMe = {}, onDeleteForEveryone = {},
                            onSaveAttachment = {
                                if (saving || saved) return@MessageScreen
                                saving = true
                                saveStatus = getString(R.string.app_saving)
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        saveAttachmentToDownloads(
                                            this@DemoActivity,
                                            demoFile.path,
                                            "application/pdf",
                                            "route.pdf",
                                            voiceNote = false,
                                            readBytes = { null },
                                        )
                                    }
                                    saving = false
                                    saved = ok
                                    saveStatus = getString(if (ok) R.string.app_file_saved else R.string.app_file_save_failed)
                                }
                            },
                        )
                    }
                    "photo" -> {
                        val photoFile = remember { ensureDemoPhoto() }
                        val scope = rememberCoroutineScope()
                        var saving by remember { mutableStateOf(false) }
                        var saved by remember { mutableStateOf(false) }
                        var saveStatus by remember { mutableStateOf<String?>(null) }
                        PhotoScreen(
                            path = photoFile.path,
                            onBack = {},
                            saveStatus = saveStatus,
                            saved = saved,
                            onSave = {
                                if (saving || saved) return@PhotoScreen
                                saving = true
                                saveStatus = getString(R.string.app_saving)
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        saveImageToGallery(this@DemoActivity, photoFile.path, "image/png", "trailhead.png", { null })
                                    }
                                    saving = false
                                    saved = ok
                                    saveStatus = getString(if (ok) R.string.app_photo_saved else R.string.app_photo_save_failed)
                                }
                            },
                        )
                    }
                    "conversation" -> ConversationScreen(
                        "Ada Lovelace", "Signal · 1 wk",
                        listOf(
                            BubbleItem(-1, false, null, "Today", "", system = true),
                            BubbleItem(1, false, null, "Are we still on for the walk tomorrow?", "9:12 AM"),
                            BubbleItem(2, true, null, "Yes. Ten at the gate?", "9:14 AM ✓✓", reactions = "👍"),
                            BubbleItem(3, false, null, "I'll bring coffee", "9:20 AM", quote = "You: Yes. Ten at the gate?"),
                            BubbleItem(4, true, null, "Perfect", "Edited · 9:31 AM ✓"),
                        ),
                        showSenders = false, largeText = false, enterSends = false, replyingTo = null, onCancelReply = {},
                        onBack = {}, onDetails = {}, onMessage = {}, onRetry = {}, onTyping = {}, onCall = {}, onSend = { _ -> },
                    )
                    "message" -> MessageScreen(MessageActionsUi("Yes. Ten at the gate?", "21 Nov, 9:14 AM", "Read", own = true, canEdit = true), {}, {}, {}, {}, {}, {}, {})
                    "details" -> DetailsScreen(DetailsUi(title = "Book club", label = "Group · 4 members", isGroup = true, timer = "1 wk", canEdit = true, muted = false, pinned = true, canLeave = true, members = people), {}, {}, {}, {}, {}, {})
                    "timer" -> TimerScreen(604800, { if (it == 0) "Off" else "$it s" }, {}, {})
                    "contacts" -> ContactsScreen(people, {}, onNewGroup = {}) {}
                    "newgroup" -> NewGroupScreen(people, false, {}) { _, _ -> }
                    "chat-group-call" -> ConversationScreen(
                        "Book club", "Signal · 1 wk",
                        bubbles + BubbleItem(
                            9, false, "Grace Hopper",
                            "Join our Sunday call: https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt",
                            "9:45 AM",
                            callLinkUrl = "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt",
                        ),
                        showSenders = true, largeText = false, enterSends = false,
                        replyingTo = null, onCancelReply = {},
                        onBack = {}, onDetails = {}, onMessage = {}, onRetry = {}, onTyping = {},
                        onCall = {}, activeGroupCallCount = 3, onJoinGroupCall = {}, onOpenCallLink = {},
                        onSend = { _ -> },
                    )
                    "call-group" -> CallScreen(
                        CallUi(
                            name = "Book club",
                            status = "4:12",
                            incoming = false,
                            muted = false,
                            audioKind = CallAudioKindUi.Speaker,
                            subtitle = "Group voice call",
                            isMultiParty = true,
                            participants = listOf(
                                CallParticipantUi("1", 1L, "Ada Lovelace", muted = false),
                                CallParticipantUi("2", 2L, "Grace Hopper", muted = true),
                                CallParticipantUi("3", 3L, "Katherine Johnson", muted = false),
                            ),
                        ),
                        onAnswer = {}, onEnd = {}, onMute = {}, onAudio = {}, onMinimize = {},
                    )
                    "call-link-host" -> CallScreen(
                        CallUi(
                            name = "Sunday Standup",
                            status = "1:08",
                            incoming = false,
                            muted = false,
                            audioKind = CallAudioKindUi.Earpiece,
                            subtitle = "Signal call link",
                            isMultiParty = true,
                            isHost = true,
                            participants = listOf(
                                CallParticipantUi("1", 1L, "Ada Lovelace", muted = false),
                            ),
                            pendingApprovals = listOf(
                                PendingApprovalUi("2", "Grace Hopper"),
                                PendingApprovalUi("3", "Alan Turing"),
                            ),
                        ),
                        onAnswer = {}, onEnd = {}, onMute = {}, onAudio = {}, onMinimize = {},
                        onApproveUser = {}, onDenyUser = {}, onRemoveParticipant = {},
                    )
                    "call-link-waiting" -> CallScreen(
                        CallUi(
                            name = "Sunday Standup",
                            status = "Waiting for approval…",
                            incoming = false,
                            muted = false,
                            audioKind = CallAudioKindUi.Earpiece,
                            subtitle = "Signal call link",
                            isMultiParty = true,
                            waitingForApproval = true,
                        ),
                        onAnswer = {}, onEnd = {}, onMute = {}, onAudio = {}, onMinimize = {},
                    )
                    "call-link-lobby" -> CallLinkLobbyScreen(
                        state = CallLinkLobbyUi.Ready(
                            name = "Sunday Standup",
                            requireApproval = true,
                            activeCount = 2,
                            url = "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt",
                        ),
                        inCall = false,
                        onBack = {}, onJoin = {}, onRetry = {},
                    )
                    "open-call-link" -> OpenCallLinkScreen(
                        error = null,
                        onBack = {},
                        onOpen = {},
                    )
                    "call-links" -> CallLinksScreen(
                        links = listOf(
                            CallLinkItem("r1", "Sunday Standup", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = true, isAdmin = true),
                            CallLinkItem("r2", "", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = false, isAdmin = false),
                        ),
                        onBack = {}, onCreate = {}, onOpenLink = {}, onSelect = {},
                    )
                    "call-link-details" -> CallLinkDetailsScreen(
                        link = CallLinkItem("r1", "Sunday Standup", "https://signal.link/call/#key=crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt", requireApproval = true, isAdmin = true),
                        inCall = false, busy = false, copied = false, error = null,
                        onBack = {}, onJoin = {}, onCopy = {}, onSendToChat = {},
                        onRename = {}, onRequireApprovalChange = {}, onDelete = {},
                    )
                    "call" -> CallScreen(
                        CallUi("Ada Lovelace", "2:41", incoming = false, muted = false, audioKind = CallAudioKindUi.Speaker),
                        onAnswer = {}, onEnd = {}, onMute = {}, onAudio = {}, onMinimize = {},
                    )
                    "call-bt" -> CallScreen(
                        CallUi("Ada Lovelace", "2:41", incoming = false, muted = false, audioKind = CallAudioKindUi.Bluetooth, audioLabel = "AirPods Pro", hasMultipleAudio = true),
                        onAnswer = {}, onEnd = {}, onMute = {}, onAudio = {}, onMinimize = {},
                    )
                    "call-audio" -> CallAudioScreen(
                        options = listOf(
                            CallAudioOption(1, CallAudioKindUi.Earpiece, "Phone"),
                            CallAudioOption(2, CallAudioKindUi.Speaker, "Speaker"),
                            CallAudioOption(3, CallAudioKindUi.Bluetooth, "AirPods Pro"),
                        ),
                        selectedId = 3,
                        onSelect = {},
                        onBack = {},
                    )
                    "chat-call" -> CompositionLocalProvider(
                        LocalVoicePlayerBar provides { ActiveCallBar("Ada Lovelace", "2:41", onReturn = {}) },
                    ) {
                        ConversationScreen(
                            "Book club", "Signal · 1 wk", bubbles, showSenders = true, largeText = false, enterSends = false,
                            replyingTo = null, onCancelReply = {},
                            onBack = {}, onDetails = {}, onMessage = {}, onRetry = {}, onTyping = {},
                            onSend = { _ -> },
                        )
                    }
                    "call-in" -> CallScreen(
                        CallUi("Ada Lovelace", "Incoming call…", incoming = true, muted = false),
                        onAnswer = {}, onEnd = {}, onMute = {}, onAudio = {},
                    )
                    "safety" -> SafetyNumberScreen("Ada Lovelace", "123456789012345678901234567890123456789012345678901234567890".chunked(5).mapIndexed { i, _ -> "%05d".format((i * 7919 + 10007) % 100000) }.joinToString(""), {})
                    "search" -> SearchScreen(
                        threads = listOf(
                            ThreadItem(1, "Ada Lovelace", "Are we still on for the walk tomorrow?", "9:12 AM", 2),
                            ThreadItem(2, "Book club", "Grace: I'll bring coffee", "8:40 AM", 0),
                            ThreadItem(3, "Note to Self", "Milk, eggs, stamps", "Thursday", 0),
                        ),
                        results = listOf(SearchItem(1, 1, "Ada Lovelace", "Are we still on for the walk tomorrow?", "9:12 AM"), SearchItem(2, 2, "Book club", "Walk first, then coffee", "Thursday")),
                        onBack = {}, onQuery = {}, onOpen = {},
                    )
                    "checks" -> {
                        val lines = remember { mutableStateListOf<CheckLine>() }
                        var running by remember { mutableStateOf(true) }
                        LaunchedEffect(Unit) {
                            withContext(Dispatchers.IO) {
                                Spike.run(applicationContext) { step ->
                                    runOnUiThread { lines += CheckLine(step.name, step.ok, step.detail) }
                                }
                            }
                            running = false
                        }
                        SpikeScreen(lines, running, onBack = {}, onRun = {})
                    }
                    else -> SettingsScreen(SettingsPage.entries.firstOrNull { it.name.equals(screen, true) } ?: SettingsPage.Main, settings, none, {}, {})
                }
            }
        }
    }
}
