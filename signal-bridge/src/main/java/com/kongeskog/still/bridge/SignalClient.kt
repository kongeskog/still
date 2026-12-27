package com.kongeskog.still.bridge

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import com.kongeskog.still.bridge.rust.FfiAttachmentKind
import com.kongeskog.still.bridge.rust.FfiCallLinkRow
import com.kongeskog.still.bridge.rust.FfiChatMessage
import com.kongeskog.still.bridge.rust.FfiEventCallback
import com.kongeskog.still.bridge.rust.FfiIncomingCall
import com.kongeskog.still.bridge.rust.FfiLinkDeviceOutcome
import com.kongeskog.still.bridge.rust.FfiLinkState
import com.kongeskog.still.bridge.rust.FfiMessageNotification
import com.kongeskog.still.bridge.rust.FfiSettings
import com.kongeskog.still.bridge.rust.FfiLabels
import com.kongeskog.still.bridge.rust.FfiThreadSummary
import com.kongeskog.still.bridge.rust.StillCore
import com.kongeskog.still.bridge.rust.librariesUpdated as rustLibrariesUpdated
import org.signal.ringrtc.CallLinkRootKey
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

sealed interface LinkState {
    data object Connecting : LinkState
    /** Show [url] as a QR code for the official app to scan. It is replaced when it expires. */
    data class ShowCode(val url: String) : LinkState
    data object Registering : LinkState
    data object Linked : LinkState
    data class Failed(val reason: String) : LinkState
}

/** Inspected capabilities of a scanned `sgnl://linkdevice` QR code. */
data class LinkCodeInfo(val valid: Boolean, val supportsHistoryTransfer: Boolean)

/** Outcome of adding another device; the UI turns this into localized text. */
sealed interface LinkDeviceResult {
    data object Linked : LinkDeviceResult
    data class LinkedWithoutHistory(val reason: String) : LinkDeviceResult
    data object BadCode : LinkDeviceResult
    data object LimitReached : LinkDeviceResult
    data object NotPrimary : LinkDeviceResult
    data object NotConnected : LinkDeviceResult
    data class Failed(val reason: String) : LinkDeviceResult
}

data class ThreadSummary(
    val id: Long, val title: String, val snippet: String, val time: Long,
    val unread: Int, val isGroup: Boolean, val isSelf: Boolean,
    /** Seconds after which messages here disappear; 0 when off. */
    val expireTimer: Int,
    /** For a group: whether this account may change its name and timer. */
    val canEdit: Boolean = false,
    val muted: Boolean = false,
    val pinned: Boolean = false,
    val blocked: Boolean = false,
    val archived: Boolean = false,
)

/** A message found by [SignalClient.search]. */
data class SearchHit(val messageId: Long, val threadId: Long, val title: String, val body: String, val time: Long)

data class Contact(val id: Long, val name: String, val number: String?)

data class Settings(
    val readReceipts: Boolean = true,
    val typingIndicators: Boolean = true,
    val notifications: Boolean = true,
    /** What a notification shows. */
    val preview: Preview = Preview.NameAndMessage,
    val enterSends: Boolean = false,
    val largeText: Boolean = false,
)

enum class Preview { NameAndMessage, NameOnly, Nothing }

/** A person in a group, for its details screen. */
data class Member(val id: Long, val name: String)

enum class MessageStatus { Sending, Sent, Delivered, Read, Failed }

data class ChatMessage(
    val id: Long, val outgoing: Boolean, val sender: String?, val body: String,
    val sentAt: Long, val status: MessageStatus,
    val edited: Boolean = false,
    /** "Author: text" of the message this one replies to. */
    val quote: String? = null,
    /** The emoji people reacted with, space separated. */
    val reactions: String? = null,
    val attachments: List<ChatAttachment> = emptyList(),
    /** A line of news in the timeline (a missed call, a group change), not something anyone wrote. */
    val isEvent: Boolean = false,
)

enum class AttachmentKind { Photo, Voice, File }

/** A file on a message. [path] is null until it has been downloaded. */
data class ChatAttachment(val id: Long, val kind: AttachmentKind, val path: String?, val name: String, val size: Long, val contentType: String)

/** What the app may know about the signed-in account. */
data class AccountInfo(val number: String?, val deviceId: Int)

/** One other device on the account, as the Linked devices screen lists it. */
data class LinkedDevice(val id: Int, val name: String, val lastSeen: Long)

/**
 * The only door into the Signal layer for the rest of the app. Backed entirely by Still's
 * Rust core (`libstill_ffi.so` over BoltFFI) with post-quantum-safe encrypted SQLite,
 * encrypted local attachment storage, and `ZeroAlloc` heap scrubbing.
 */
class SignalClient private constructor(private val context: Context) {
    private val errorHandler = CoroutineExceptionHandler { _, t ->
        Log.w("StillClient", "Async operation failed: ${t.javaClass.simpleName}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + errorHandler)
    private val power = Power(context)
    private val dbVersion = MutableStateFlow(0L)
    private val settingsMutex = Mutex()
    private val linkMutex = Mutex()

    private val _account = MutableStateFlow<AccountInfo?>(null)
    /** Null until [load] has run, and while no account is linked. */
    val account: StateFlow<AccountInfo?> = _account

    private val _connection = MutableStateFlow("Not connected")
    /** A short, user-facing description of the connection to Signal. */
    val connection: StateFlow<String> = _connection

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings

    private val _call = MutableStateFlow(CallState())
    /** The voice call in progress or ringing; [CallPhase.Idle] when there is none. */
    val call: StateFlow<CallState> = _call

    private val _groupCallPeeks = MutableStateFlow<Map<Long, GroupCallPeek>>(emptyMap())
    /** Active group call participant counts keyed by thread ID. */
    val groupCallPeeks: StateFlow<Map<Long, GroupCallPeek>> = _groupCallPeeks

    private val _history = MutableStateFlow<String?>(null)
    /** What the import of earlier messages is doing, or null when it is not running. */
    val history: StateFlow<String?> = _history

    private val _linkTransferStatus = MutableStateFlow<String?>(null)
    /** Live status while linking a secondary device and exporting history from this primary. */
    val linkTransferStatus: StateFlow<String?> = _linkTransferStatus

    private val _typing = MutableStateFlow<Set<Long>>(emptySet())
    /** Conversations in which someone is typing right now. */
    val typing: StateFlow<Set<Long>> = _typing
    private val typingJobs = HashMap<Long, Job>()

    private val _linkState = MutableStateFlow<LinkState?>(null)
    /** Progress of the current or last linking attempt; null when none has been started. */
    val linkState: StateFlow<LinkState?> = _linkState

    @Volatile private var calls: Calls? = null
    private var callsIdentity: Pair<String, Int>? = null
    @Volatile private var coreInstance: StillCore? = null

    /**
     * The conversation on screen, or [LIST_VISIBLE] for the list, or null when Still is not
     * visible. A message for what the user is already looking at raises no notification.
     */
    @Volatile var visibleThread: Long? = null

    private val eventCallback = object : FfiEventCallback {
        override fun onConnectionState(label: String) {
            _connection.value = label
        }

        override fun onDataChanged() {
            dbVersion.update { it + 1 }
        }

        override fun onNewMessage(notification: FfiMessageNotification) {
            onTyping(notification.threadId, false)
            val visible = visibleThread
            if (visible == notification.threadId || visible == LIST_VISIBLE) {
                Log.i("StillNotify", "New message shown on screen; no notification")
                return
            }
            when (Preview.entries[notification.previewMode.coerceIn(0, Preview.entries.lastIndex)]) {
                Preview.NameAndMessage -> Notifier.message(
                    context, notification.threadId, notification.title, notification.sender,
                    notification.isGroup, notification.body, notification.timeMs,
                )
                Preview.NameOnly -> Notifier.message(
                    context, notification.threadId, notification.title, notification.sender,
                    notification.isGroup, context.getString(R.string.new_message), notification.timeMs,
                )
                Preview.Nothing -> Notifier.message(
                    context, notification.threadId, "Still", "Still",
                    false, context.getString(R.string.new_message), notification.timeMs,
                )
            }
        }

        override fun onReadElsewhere(threadId: Long) {
            Notifier.cancel(context, threadId)
        }

        override fun onTyping(threadId: Long, started: Boolean) {
            synchronized(typingJobs) {
                typingJobs.remove(threadId)?.cancel()
                if (started) {
                    _typing.update { it + threadId }
                    typingJobs[threadId] = scope.launch {
                        delay(15_000)
                        _typing.update { it - threadId }
                        synchronized(typingJobs) {
                            if (typingJobs[threadId] === coroutineContext[Job]) typingJobs.remove(threadId)
                        }
                    }
                } else {
                    _typing.update { it - threadId }
                }
            }
        }

        override fun onHistoryStatus(status: String?) {
            _history.value = status
        }

        override fun onLinkTransferStatus(status: String?) {
            _linkTransferStatus.value = status
        }

        override fun onLinkState(state: FfiLinkState) {
            val mapped = when (state) {
                FfiLinkState.Connecting -> LinkState.Connecting
                is FfiLinkState.ShowCode -> {
                    // Preserved for `tools/show-link-code.sh` (ephemeral public-key QR URL, no PII).
                    Log.i("StillLink", "Link code: ${state.url}")
                    LinkState.ShowCode(state.url)
                }
                FfiLinkState.Registering -> LinkState.Registering
                FfiLinkState.Linked -> LinkState.Linked
                is FfiLinkState.Failed -> LinkState.Failed(state.reason)
            }
            if (mapped == LinkState.Linked) {
                scope.launch {
                    try {
                        _history.value = null
                        load(forceReloadCalls = true)
                        _account.value?.let { Log.i("StillLink", "Linked as device ${it.deviceId}") }
                        _linkState.value = mapped
                    } catch (e: Exception) {
                        Log.w("StillLink", "Post-link load failed: ${e.javaClass.simpleName}")
                        _linkState.value = LinkState.Failed("Linked, but could not open account")
                    }
                }
            } else {
                _linkState.value = mapped
            }
        }

        override fun onIncomingCall(call: FfiIncomingCall) {
            calls?.received(call)
        }

        override fun onGroupCallUpdate(threadId: Long, eraId: String?) {
            calls?.peekGroupCall(threadId)
        }

        override fun onLog(level: Int, tag: String, message: String) {
            Log.println(level.coerceIn(Log.VERBOSE, Log.ERROR), tag, message)
        }
    }

    private fun core(): StillCore {
        coreInstance?.let { return it }
        return synchronized(this) {
            coreInstance ?: run {
                val dbFile = context.getDatabasePath("still-pq.db")
                dbFile.parentFile?.mkdirs()
                val legacyDb = context.getDatabasePath("still.db")
                val attachmentsDir = File(context.filesDir, "attachments").apply { mkdirs() }
                DbKeyStore.withKey(context) { key ->
                    StillCore(
                        dbPath = dbFile.absolutePath,
                        legacyPlaintextPath = legacyDb.absolutePath,
                        attachmentsDir = attachmentsDir.absolutePath,
                        dbKey = key,
                        power = power,
                        events = eventCallback,
                    )
                }.also {
                    it.setLabels(labels())
                    coreInstance = it
                }
            }
        }
    }

    /** The core's text in the phone's language; `{}` is where it puts a value. */
    private fun labels() = FfiLabels(
        unnamedGroup = context.getString(R.string.label_unnamed_group),
        noteToSelf = context.getString(R.string.label_note_to_self),
        unknownContact = context.getString(R.string.label_unknown_contact),
        unknown = context.getString(R.string.label_unknown),
        you = context.getString(R.string.label_you),
        mentionYou = context.getString(R.string.label_mention_you),
        mentionSomeone = context.getString(R.string.label_mention_someone),
        photo = context.getString(R.string.label_photo),
        voiceNote = context.getString(R.string.label_voice_note),
        file = context.getString(R.string.label_file),
        attachment = context.getString(R.string.label_attachment),
        sticker = context.getString(R.string.label_sticker),
        contact = context.getString(R.string.label_contact),
        payment = context.getString(R.string.label_payment),
        badge = context.getString(R.string.label_badge),
        viewOnce = context.getString(R.string.label_view_once),
        viewOnceUnsupported = context.getString(R.string.label_view_once_unsupported),
        poll = context.getString(R.string.label_poll),
        pollUnsupported = context.getString(R.string.label_poll_unsupported),
        pollQuestion = context.getString(R.string.label_poll_question, "{}"),
        voiceCall = context.getString(R.string.label_voice_call),
        videoCall = context.getString(R.string.label_video_call),
        groupUpdated = context.getString(R.string.label_group_updated),
        groupCallStarted = context.getString(R.string.label_group_call_started),
        leftGroup = context.getString(R.string.label_left_group),
        timerOff = context.getString(R.string.label_timer_off),
        timerSet = context.getString(R.string.label_timer_set, "{}"),
        weeks = context.getString(R.string.label_weeks, "{}"),
        days = context.getString(R.string.label_days, "{}"),
        hours = context.getString(R.string.label_hours, "{}"),
        minutes = context.getString(R.string.label_minutes, "{}"),
        seconds = context.getString(R.string.label_seconds, "{}"),
        historyWaiting = context.getString(R.string.label_history_waiting),
        historyDownloading = context.getString(R.string.label_history_downloading),
        historyReading = context.getString(R.string.label_history_reading),
        historyProgress = context.getString(R.string.label_history_progress, "{}"),
    )

    private var labelLocales = context.resources.configuration.locales

    init {
        context.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                if (newConfig.locales == labelLocales) return
                labelLocales = newConfig.locales
                coreInstance?.setLabels(labels())
                dbVersion.update { it + 1 }
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    /** [connection] in the phone's language; the core reports its states in English. */
    fun connectionText(state: String): String = when (state) {
        "Connected" -> context.getString(R.string.connected)
        "Connecting…" -> context.getString(R.string.connecting)
        "Not connected" -> context.getString(R.string.not_connected)
        "Signed out by Signal. Link again." -> context.getString(R.string.signed_out)
        "Signal no longer accepts this version. Still needs updating." ->
            context.getString(R.string.signal_version_unsupported)
        else -> state
    }

    /** Reads the stored account and, if linked, starts receiving. Returns true if linked. */
    suspend fun load(forceReloadCalls: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val c = core()
        val info = c.accountInfo()
        _account.value = info?.let { AccountInfo(it.number, it.deviceId) }
        _settings.value = c.settings().toKotlin()
        if (info != null) {
            val idKey = info.aci to info.deviceId
            var oldCalls: Calls? = null
            synchronized(this@SignalClient) {
                if (calls == null || callsIdentity != idKey || forceReloadCalls) {
                    oldCalls = calls
                    calls = Calls(
                        context = context,
                        core = c,
                        selfAci = info.aci,
                        selfDeviceId = info.deviceId,
                        onState = { _call.value = it },
                        onGroupPeek = { peek -> _groupCallPeeks.update { it + (peek.threadId to peek) } },
                    )
                    callsIdentity = idKey
                }
            }
            oldCalls?.close()
            c.startReceiving()
            dbVersion.update { it + 1 }
            true
        } else {
            false
        }
    }

    /** Nudges the Rust core to drop stale sockets and reconnect immediately after a network change. */
    fun notifyNetworkChanged() {
        val c = coreInstance ?: return
        scope.launch(Dispatchers.IO) { runCatching { c.notifyNetworkChanged() } }
    }

    /** Stops the active Rust core, calling engine, and live UI state before re-initializing. */
    fun shutdown() {
        var oldCalls: Calls?
        var oldCore: StillCore?
        synchronized(this) {
            oldCalls = calls
            calls = null
            callsIdentity = null
            oldCore = coreInstance
            coreInstance = null
        }
        synchronized(typingJobs) {
            typingJobs.values.forEach { it.cancel() }
            typingJobs.clear()
        }
        _typing.value = emptySet()
        _history.value = null
        _connection.value = "Not connected"
        _call.value = CallState()
        _groupCallPeeks.value = emptyMap()
        _linkState.value = null
        _account.value = null
        runCatching { oldCalls?.close() }
        runCatching { oldCore?.shutdown() }
        runCatching { oldCore?.close() }
    }

    /** Saves the settings. */
    fun update(change: (Settings) -> Settings) {
        scope.launch(Dispatchers.IO) {
            settingsMutex.withLock {
                val c = core()
                val next = change(c.settings().toKotlin())
                c.updateSettings(next.toFfi())
                _settings.value = next
            }
        }
    }

    /**
     * Makes Still the account's main device; the Signal app is signed out by the server.
     * Returns null on success, after which the process must be restarted, or a reason.
     */
    suspend fun becomeMainDevice(): String? = withContext(Dispatchers.IO) {
        try {
            core().becomeMainDevice()
        } catch (e: Exception) {
            Log.w("StillRegister", "Registration failed: ${e.javaClass.simpleName}")
            "Something went wrong. Nothing was changed."
        }
    }

    /** Inspects a scanned `sgnl://linkdevice` QR code before confirming. */
    fun inspectLinkCode(code: String): LinkCodeInfo = try {
        val info = core().inspectLinkCode(code)
        LinkCodeInfo(info.valid, info.supportsHistoryTransfer)
    } catch (_: Exception) {
        LinkCodeInfo(valid = false, supportsHistoryTransfer = false)
    }

    /** Cancels an in-flight primary-side device link / history transfer. */
    fun cancelLinkDevice() {
        runCatching { core().cancelLinkOtherDevice() }
    }

    /**
     * Adds the device named by a scanned `sgnl://linkdevice` code, from this phone as the
     * account's main device, optionally exporting and uploading message history.
     */
    suspend fun linkDevice(code: String, transferHistory: Boolean = false): LinkDeviceResult = withContext(Dispatchers.IO) {
        try {
            when (val outcome = core().linkOtherDevice(code, transferHistory)) {
                FfiLinkDeviceOutcome.Linked -> LinkDeviceResult.Linked
                is FfiLinkDeviceOutcome.LinkedWithoutHistory -> LinkDeviceResult.LinkedWithoutHistory(outcome.reason)
                FfiLinkDeviceOutcome.BadCode -> LinkDeviceResult.BadCode
                FfiLinkDeviceOutcome.LimitReached -> LinkDeviceResult.LimitReached
                FfiLinkDeviceOutcome.NotPrimary -> LinkDeviceResult.NotPrimary
                FfiLinkDeviceOutcome.NotConnected -> LinkDeviceResult.NotConnected
                is FfiLinkDeviceOutcome.Failed -> LinkDeviceResult.Failed(outcome.reason)
            }
        } catch (e: Exception) {
            Log.w("StillLink", "Linking another device failed: ${e.javaClass.simpleName}")
            LinkDeviceResult.Failed("")
        } finally {
            _linkTransferStatus.value = null
        }
    }

    /** The other devices on the account, or null when they could not be read. */
    suspend fun linkedDevices(): List<LinkedDevice>? = withContext(Dispatchers.IO) {
        runCatching {
            core().linkedDevices()?.map { LinkedDevice(it.id, it.name, it.lastSeen) }
        }.getOrNull()
    }

    /** Removes one of them. False when the server refused or could not be asked. */
    suspend fun removeLinkedDevice(deviceId: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching { core().removeLinkedDevice(deviceId) }.getOrDefault(false)
    }

    /** True when this phone is the account's main device and may add or remove others. */
    val isMainDevice: Boolean get() = _account.value?.deviceId == 1

    /** True once this build is old enough that Signal may soon stop accepting it. */
    val updateDue: Boolean
        get() = ChronoUnit.DAYS.between(LocalDate.parse(librariesUpdated), LocalDate.now()) >= UPDATE_DUE_AFTER_DAYS

    /** The date this build's Signal libraries were brought up to date. */
    val librariesUpdated: String by lazy { rustLibrariesUpdated() }

    // --- Voice Calls (1:1, Group, and Call Links) ---

    fun startCall(threadId: Long) { calls?.start(threadId) }
    fun startGroupCall(threadId: Long, ringIfEmpty: Boolean = true) {
        ConnectionService.start(context)
        calls?.startGroupCall(threadId, ringIfEmpty)
    }
    fun joinGroupCall(threadId: Long) {
        ConnectionService.start(context)
        calls?.startGroupCall(threadId, ringIfEmpty = false)
    }
    fun peekGroupCall(threadId: Long) { calls?.peekGroupCall(threadId) }
    fun acceptCall() {
        ConnectionService.start(context)
        calls?.accept()
    }
    fun endCall() { calls?.hangUp() }
    fun setCallMuted(muted: Boolean) { calls?.setMuted(muted) }
    fun setCallSpeaker(on: Boolean) { calls?.setSpeaker(on) }
    fun setCallAudioRoute(deviceId: Int) { calls?.setAudioRoute(deviceId) }
    fun approveCallLinkUser(aci: String) { calls?.approveCallLinkUser(aci) }
    fun denyCallLinkUser(aci: String) { calls?.denyCallLinkUser(aci) }
    fun removeCallLinkClient(demuxId: Long) { calls?.removeCallLinkClient(demuxId) }

    // --- Signal Call Links ---

    /** Active (non-revoked) Signal Call Links stored locally or synced from Storage Service. */
    fun callLinks(): Flow<List<CallLinkSummary>> =
        dbVersion.map { core().listCallLinks().mapNotNull { it.toKotlin() } }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Call links query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    /** One call link by its Base64 room ID. */
    fun callLink(roomId: String): Flow<CallLinkSummary?> =
        dbVersion.map { core().getCallLink(roomId)?.toKotlin() }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Call link query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    fun refreshCallLinksFromStorage() {
        scope.launch(Dispatchers.IO) { runCatching { core().refreshStorageNow() } }
    }

    suspend fun readCallLink(url: String): CallLinkReadResult = withContext(Dispatchers.IO) {
        calls?.readCallLinkBlocking(url) ?: CallLinkReadResult.Failed(-1)
    }

    private val callLinkRefreshedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    suspend fun refreshCallLink(roomId: String): CallLinkReadResult = withContext(Dispatchers.IO) {
        val stored = runCatching { core().getCallLink(roomId) }.getOrNull() ?: return@withContext CallLinkReadResult.Invalid
        val rootKey = runCatching { CallLinkRootKey(stored.rootKey) }.getOrNull() ?: return@withContext CallLinkReadResult.Invalid
        callLinkRefreshedAt[roomId] = System.currentTimeMillis()
        calls?.readCallLinkByRootKeyBlocking(rootKey, peek = true) ?: CallLinkReadResult.Failed(-1)
    }

    /**
     * Best-effort background SFU check for active call links (throttled per link to once per 60s).
     * Populates titles/approval restrictions on newly synced links and automatically prunes any
     * link that was revoked on another device.
     */
    suspend fun refreshActiveCallLinks(roomIds: List<String>) = withContext(Dispatchers.IO) {
        val c = calls ?: return@withContext
        val now = System.currentTimeMillis()
        for (roomId in roomIds) {
            val prev = callLinkRefreshedAt[roomId] ?: 0L
            if (now - prev < 60_000L) continue
            val stored = runCatching { core().getCallLink(roomId) }.getOrNull() ?: continue
            val rootKey = runCatching { CallLinkRootKey(stored.rootKey) }.getOrNull() ?: continue
            callLinkRefreshedAt[roomId] = System.currentTimeMillis()
            runCatching { c.readCallLinkByRootKeyBlocking(rootKey, peek = false) }
        }
    }

    suspend fun createCallLink(name: String, requireApproval: Boolean): CallLinkCreateResult = withContext(Dispatchers.IO) {
        calls?.createCallLinkBlocking(name, requireApproval) ?: CallLinkCreateResult.Failed(-1)
    }

    suspend fun updateCallLinkName(roomId: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val stored = runCatching { core().getCallLink(roomId) }.getOrNull() ?: return@withContext false
        val admin = stored.adminPasskey?.takeIf { it.isNotEmpty() } ?: return@withContext false
        calls?.updateCallLinkNameBlocking(roomId, stored.rootKey, admin, name) ?: false
    }

    suspend fun updateCallLinkRestrictions(roomId: String, requireApproval: Boolean): Boolean = withContext(Dispatchers.IO) {
        val stored = runCatching { core().getCallLink(roomId) }.getOrNull() ?: return@withContext false
        val admin = stored.adminPasskey?.takeIf { it.isNotEmpty() } ?: return@withContext false
        calls?.updateCallLinkRestrictionsBlocking(roomId, stored.rootKey, admin, requireApproval) ?: false
    }

    suspend fun deleteCallLink(roomId: String): CallLinkDeleteResult = withContext(Dispatchers.IO) {
        val stored = runCatching { core().getCallLink(roomId) }.getOrNull() ?: return@withContext CallLinkDeleteResult.Failed(-1)
        val admin = stored.adminPasskey?.takeIf { it.isNotEmpty() } ?: return@withContext CallLinkDeleteResult.Failed(403)
        calls?.deleteCallLinkBlocking(roomId, stored.rootKey, admin) ?: CallLinkDeleteResult.Failed(-1)
    }

    fun joinCallLink(rootKeyBytes: ByteArray, adminPasskey: ByteArray?, name: String) {
        ConnectionService.start(context)
        calls?.joinCallLink(rootKeyBytes, adminPasskey, name)
    }

    // --- Reactive Queries ---

    /** Conversations, newest first. */
    fun threads(archived: Boolean = false): Flow<List<ThreadSummary>> =
        dbVersion.map { core().threads(archived).map { it.toKotlin() } }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Threads query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    /** How many conversations are archived. */
    fun archivedCount(): Flow<Int> =
        dbVersion.map { core().archivedCount() }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Archived count failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    fun setArchived(threadId: Long, archived: Boolean) {
        scope.launch(Dispatchers.IO) { core().setArchived(threadId, archived) }
    }

    /** Creates a group with the given contacts and returns its conversation, or null if Signal refused. */
    suspend fun createGroup(name: String, contactIds: List<Long>): Long? = withContext(Dispatchers.IO) {
        core().createGroup(name, contactIds.toLongArray())
    }

    /** One conversation, including an empty one that is not in the list yet. */
    fun thread(id: Long): Flow<ThreadSummary?> =
        dbVersion.map { core().thread(id)?.toKotlin() }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Thread query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    /** Everyone Still has a name for, by name. */
    fun contacts(): Flow<List<Contact>> =
        dbVersion.map { core().contacts().map { Contact(it.id, it.name, it.number) } }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Contacts query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    /** The conversation with a contact, created empty if there is none. */
    suspend fun threadWith(contactId: Long): Long = withContext(Dispatchers.IO) {
        core().threadWith(contactId)
    }

    /** Names of a group's members, for its header. */
    suspend fun members(threadId: Long): List<String> = withContext(Dispatchers.IO) {
        core().groupMembers(threadId).map { it.name }
    }

    /** Members of a group, by name. Empty for a conversation with one person. */
    suspend fun groupMembers(threadId: Long): List<Member> = withContext(Dispatchers.IO) {
        core().groupMembers(threadId).map { Member(it.id, it.name) }
    }

    /** The newest [limit] messages of a conversation, oldest first. */
    fun messages(threadId: Long, limit: Int = 60): Flow<List<ChatMessage>> =
        dbVersion.map { core().messages(threadId, limit).map { it.toKotlin() } }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Messages query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    /** One message by id, regardless of scroll window depth. */
    fun message(id: Long): Flow<ChatMessage?> =
        dbVersion.map { core().message(id)?.toKotlin() }
            .distinctUntilChanged()
            .catch { Log.w("StillClient", "Message query failed: ${it.javaClass.simpleName}") }
            .flowOn(Dispatchers.IO)

    // --- Attachments ---

    /** Decrypts an encrypted `.stla` attachment directly into RAM (or reads legacy plaintext). */
    fun readAttachmentBytes(path: String): ByteArray? = try {
        core().readAttachmentBytes(path)
    } catch (e: Exception) {
        Log.w("StillMedia", "Could not read attachment: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Streams an encrypted attachment to an ephemeral file under `cacheDir/open/` so an
     * external viewer app can read it via `FileProvider`. Cleared on app resume/startup.
     */
    fun materializeAttachmentTemp(path: String, fileName: String): File? {
        val dir = File(context.cacheDir, "open").apply { mkdirs() }
        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "file.bin" }
        val dest = File(dir, "${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}-$safeName")
        return try {
            core().decryptAttachmentToFile(path, dest.absolutePath)
            dest
        } catch (e: Exception) {
            dest.delete()
            Log.w("StillMedia", "Could not open attachment: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Downloads an attachment that did not come down on its own. */
    fun download(attachmentId: Long) {
        scope.launch(Dispatchers.IO) { core().downloadAttachment(attachmentId) }
    }

    /**
     * Encrypts [path] into Still's attachment vault, deletes the plaintext source file, and
     * queues the attachment for delivery.
     */
    suspend fun sendFile(threadId: Long, path: String, contentType: String, name: String?, voiceNote: Boolean) = withContext(Dispatchers.IO) {
        core().sendFile(threadId, path, contentType, name, voiceNote)
    }

    /** Vaults and sends a staged file on the app-lifetime scope so navigating away does not cancel it. */
    fun enqueueFile(threadId: Long, path: String, contentType: String, name: String?, voiceNote: Boolean) {
        scope.launch(Dispatchers.IO) {
            try {
                core().sendFile(threadId, path, contentType, name, voiceNote)
            } catch (t: Throwable) {
                runCatching { File(path).delete() }
                throw t
            }
        }
    }

    // --- Messaging & Conversation Actions ---

    suspend fun markRead(threadId: Long) = withContext(Dispatchers.IO) {
        core().markRead(threadId)
        Notifier.cancel(context, threadId)
    }

    /** Shows a conversation as unread until it is read, as Signal's "Mark unread" does; other devices learn of it. */
    fun markUnread(threadId: Long) {
        scope.launch(Dispatchers.IO) { core().markUnread(threadId) }
    }

    fun react(messageId: Long, emoji: String) {
        scope.launch(Dispatchers.IO) { core().react(messageId, emoji) }
    }

    fun deleteForEveryone(messageId: Long) {
        scope.launch(Dispatchers.IO) { core().deleteForEveryone(messageId) }
    }

    fun edit(messageId: Long, text: String) {
        scope.launch(Dispatchers.IO) { core().editMessage(messageId, text) }
    }

    fun setMuted(threadId: Long, muted: Boolean) {
        scope.launch(Dispatchers.IO) { core().setMuted(threadId, muted) }
    }

    fun clearConversation(threadId: Long) {
        scope.launch(Dispatchers.IO) { core().clearConversation(threadId) }
    }

    fun deleteForMe(messageId: Long) {
        scope.launch(Dispatchers.IO) { core().deleteForMe(messageId) }
    }

    fun setTimer(threadId: Long, seconds: Int) {
        scope.launch(Dispatchers.IO) { core().setTimer(threadId, seconds) }
    }

    fun renameGroup(threadId: Long, name: String) {
        scope.launch(Dispatchers.IO) { core().renameGroup(threadId, name) }
    }

    fun removeMember(threadId: Long, memberId: Long) {
        scope.launch(Dispatchers.IO) { core().removeGroupMember(threadId, memberId) }
    }

    fun addMember(threadId: Long, contactId: Long) {
        scope.launch(Dispatchers.IO) { core().addGroupMember(threadId, contactId) }
    }

    fun leaveGroup(threadId: Long) {
        scope.launch(Dispatchers.IO) { core().leaveGroup(threadId) }
    }

    fun setPinned(threadId: Long, pinned: Boolean) {
        scope.launch(Dispatchers.IO) { core().setPinned(threadId, pinned) }
    }

    fun setBlocked(threadId: Long, blocked: Boolean) {
        scope.launch(Dispatchers.IO) { core().setBlocked(threadId, blocked) }
    }

    /** Sixty-digit safety number shared with the peer in a 1:1 thread, or null if no key yet. */
    suspend fun safetyNumber(threadId: Long): String? = withContext(Dispatchers.IO) {
        try { core().safetyNumber(threadId) } catch (_: Exception) { null }
    }

    /** Messages containing [query], newest first. */
    suspend fun search(query: String): List<SearchHit> = withContext(Dispatchers.IO) {
        core().search(query).map { SearchHit(it.messageId, it.threadId, it.title, it.body, it.time) }
    }

    fun typing(threadId: Long, started: Boolean) {
        scope.launch(Dispatchers.IO) { core().typing(threadId, started) }
    }

    suspend fun send(threadId: Long, text: String, replyTo: Long? = null) = withContext(Dispatchers.IO) {
        core().sendText(threadId, text, replyTo)
    }

    /** Queues a text message on the app-lifetime scope so navigating away does not abort delivery. */
    fun enqueueText(threadId: Long, text: String, replyTo: Long? = null) {
        scope.launch(Dispatchers.IO) { core().sendText(threadId, text, replyTo) }
    }

    fun retry(messageId: Long, threadId: Long) {
        scope.launch(Dispatchers.IO) { core().retryMessage(messageId, threadId) }
    }

    // --- Secondary Device Linking ---

    private fun defaultDeviceName() =
        if (context.packageName != "com.kongeskog.still") "Still (Rust)" else "Still"

    fun startLinking(deviceName: String = defaultDeviceName()) {
        scope.launch(Dispatchers.IO) {
            linkMutex.withLock { core().startLinking(deviceName) }
        }
    }

    /** Cancels any previous linking attempt, clears stale link state, and starts a fresh QR flow. */
    fun restartLinking(deviceName: String = defaultDeviceName()) {
        _linkState.value = LinkState.Connecting
        scope.launch(Dispatchers.IO) {
            linkMutex.withLock {
                core().cancelLinking()
                _linkState.value = LinkState.Connecting
                core().startLinking(deviceName)
            }
        }
    }

    fun cancelLinking() {
        scope.launch(Dispatchers.IO) {
            linkMutex.withLock {
                core().cancelLinking()
                _linkState.value = null
            }
        }
    }

    /** Clears the terminal link state after the UI has handled a completed re-link. */
    fun clearLinkState() {
        _linkState.value = null
    }

    private fun FfiChatMessage.toKotlin() = ChatMessage(
        id = id,
        outgoing = outgoing,
        sender = sender,
        body = body,
        sentAt = sentAt,
        status = MessageStatus.entries[status.coerceIn(0, MessageStatus.entries.lastIndex)],
        edited = edited,
        quote = quote,
        reactions = reactions,
        attachments = attachments.map { a ->
            ChatAttachment(
                id = a.id,
                kind = when (a.kind) {
                    FfiAttachmentKind.PHOTO -> AttachmentKind.Photo
                    FfiAttachmentKind.VOICE -> AttachmentKind.Voice
                    FfiAttachmentKind.FILE -> AttachmentKind.File
                },
                path = a.path,
                name = a.name,
                size = a.size,
                contentType = a.contentType,
            )
        },
        isEvent = isEvent,
    )

    private fun FfiCallLinkRow.toKotlin(): CallLinkSummary? {
        val url = runCatching { CallLinks.formatUrl(rootKey) }.getOrNull() ?: return null
        return CallLinkSummary(
            roomId = roomId,
            url = url,
            rootKeyBytes = rootKey,
            adminPasskey = adminPasskey,
            name = name,
            requireApproval = requireApproval,
            revoked = revoked,
            createdAt = createdAt,
        )
    }

    private fun FfiThreadSummary.toKotlin() = ThreadSummary(
        id = id, title = title, snippet = snippet, time = time, unread = unread,
        isGroup = isGroup, isSelf = isSelf, expireTimer = expireTimer, canEdit = canEdit,
        muted = muted, pinned = pinned, blocked = blocked, archived = archived,
    )

    private fun FfiSettings.toKotlin() = Settings(
        readReceipts = readReceipts,
        typingIndicators = typingIndicators,
        notifications = notifications,
        preview = Preview.entries[preview.coerceIn(0, Preview.entries.lastIndex)],
        enterSends = enterSends,
        largeText = largeText,
    )

    private fun Settings.toFfi() = FfiSettings(
        readReceipts = readReceipts,
        typingIndicators = typingIndicators,
        notifications = notifications,
        preview = preview.ordinal,
        enterSends = enterSends,
        largeText = largeText,
    )

    companion object {
        const val LIST_VISIBLE = -1L
        private const val UPDATE_DUE_AFTER_DAYS = 60
        /** Intent extra naming the conversation a notification should open. */
        const val EXTRA_THREAD = Notifier.EXTRA_THREAD
        /** Intent extra asking MainActivity to bring the active call screen to the front. */
        const val EXTRA_SHOW_CALL = Notifier.EXTRA_SHOW_CALL
        /** Intent extra asking MainActivity to answer an incoming call immediately (from notification). */
        const val EXTRA_ANSWER_CALL = Notifier.EXTRA_ANSWER_CALL

        @Volatile private var instance: SignalClient? = null

        fun get(context: Context): SignalClient =
            instance ?: synchronized(this) {
                instance ?: SignalClient(context.applicationContext).also { instance = it }
            }
    }
}
