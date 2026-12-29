package com.kongeskog.still.bridge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.kongeskog.still.bridge.rust.FfiCallHangupKind
import com.kongeskog.still.bridge.rust.FfiCallLinkRow
import com.kongeskog.still.bridge.rust.FfiHttpHeader
import com.kongeskog.still.bridge.rust.FfiIncomingCall
import com.kongeskog.still.bridge.rust.StillCore
import org.signal.ringrtc.AudioConfig
import org.signal.ringrtc.CallId
import org.signal.ringrtc.CallLinkRootKey
import org.signal.ringrtc.CallLinkState
import org.signal.ringrtc.CallManager
import org.signal.ringrtc.CallSummary
import org.signal.ringrtc.CameraControl
import org.signal.ringrtc.GroupCall
import org.signal.ringrtc.HttpHeader
import org.signal.ringrtc.NetworkRoute
import org.signal.ringrtc.PeekInfo
import org.signal.ringrtc.Remote
import org.signal.ringrtc.VideoConfig
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.VideoSink
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class CallKind { Direct, Group, CallLink }

enum class CallPhase { Idle, Incoming, Calling, Ringing, Connecting, WaitingApproval, Active }

enum class CallAudioKind { Earpiece, Speaker, Bluetooth, Wired }

/** One audio output endpoint available during a voice call. */
data class CallAudioRoute(
    val id: Int,
    val kind: CallAudioKind,
    /** Hardware/device name when known (e.g. Bluetooth headphones); empty for built-in routes. */
    val name: String = "",
)

/** One remote participant connected in a group or call-link voice call. */
data class CallParticipant(
    val aci: String,
    val demuxId: Long,
    val name: String,
    val audioMuted: Boolean,
)

/** One person waiting for host approval to enter a call-link voice call. */
data class PendingApproval(
    val aci: String,
    val name: String,
)

/** Result of peeking an active group call for a thread. */
data class GroupCallPeek(
    val threadId: Long,
    val activeCount: Int,
    val eraId: String?,
)

/** Saved or synced Signal Call Link metadata for the Call Links list/details UI. */
data class CallLinkSummary(
    val roomId: String,
    val url: String,
    val rootKeyBytes: ByteArray,
    val adminPasskey: ByteArray?,
    val name: String,
    val requireApproval: Boolean,
    val revoked: Boolean,
    val createdAt: Long,
) {
    val isAdmin: Boolean get() = adminPasskey != null && adminPasskey.isNotEmpty()
}

/** Result of reading a call link from Signal's calling server before joining or inspecting it. */
sealed interface CallLinkReadResult {
    data class Ready(
        val roomId: String,
        val url: String,
        val rootKeyBytes: ByteArray,
        val adminPasskey: ByteArray?,
        val name: String,
        val requireApproval: Boolean,
        val activeCount: Int,
    ) : CallLinkReadResult
    data object Revoked : CallLinkReadResult
    data object Invalid : CallLinkReadResult
    data class Failed(val status: Int) : CallLinkReadResult
}

/** Result of creating a new Signal Call Link. */
sealed interface CallLinkCreateResult {
    data class Created(val link: CallLinkSummary) : CallLinkCreateResult
    data class Failed(val status: Int) : CallLinkCreateResult
}

/** Result of deleting/revoking a Signal Call Link. */
sealed interface CallLinkDeleteResult {
    data object Deleted : CallLinkDeleteResult
    data object InUse : CallLinkDeleteResult
    data class Failed(val status: Int) : CallLinkDeleteResult
}

/** The one call Still can be in (1:1, Group, or Call Link). [connectedAt] is set once audio is live. */
data class CallState(
    val phase: CallPhase = CallPhase.Idle,
    val kind: CallKind = CallKind.Direct,
    val threadId: Long = 0,
    val roomId: String? = null,
    val name: String = "",
    val connectedAt: Long? = null,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val audioRoute: CallAudioRoute = CallAudioRoute(ID_EARPIECE_FALLBACK, CallAudioKind.Earpiece),
    val audioRoutes: List<CallAudioRoute> = emptyList(),
    val participants: List<CallParticipant> = emptyList(),
    val pendingApprovals: List<PendingApproval> = emptyList(),
    val isHost: Boolean = false,
)

private const val ID_EARPIECE_FALLBACK = -1
private const val ID_SPEAKER_FALLBACK = -2
private const val GROUP_RING_MAX_MEMBERS = 16
private const val SFU_CALL_TIMEOUT_SECS = 25L
internal const val INCOMING_SETUP_GRACE_MS = 30_000L

/**
 * Returns true when internal call handles are left populated while the UI phase is [CallPhase.Idle].
 * Multi-party handles are never valid while idle; a 1:1 [peer] is only valid during the brief
 * incoming-call setup window between `onStartCall` and `LOCAL_RINGING`.
 */
internal fun isStaleIdleCallState(
    phase: CallPhase,
    hasPeer: Boolean,
    hasMultiParty: Boolean,
    idlePeerAgeMs: Long?,
    incomingSetupGraceMs: Long = INCOMING_SETUP_GRACE_MS,
): Boolean {
    if (phase != CallPhase.Idle) return false
    if (hasMultiParty) return true
    if (!hasPeer) return false
    return idlePeerAgeMs == null || idlePeerAgeMs >= incomingSetupGraceMs
}

/**
 * Audio-only 1:1, Group, and Call Link voice calls on Signal's calling engine, RingRTC.
 *
 * RingRTC handles WebRTC audio on Android while all Signal signaling encryption, TURN server
 * discovery, pinned SFU HTTPS proxying, ZK group/call-link proofs, and identity-key lookup run
 * inside Rust [StillCore]. Outgoing video is permanently muted and zero remote video streams
 * are ever requested.
 */
internal class Calls(
    private val context: Context,
    private val core: StillCore,
    private val selfAci: String,
    private val selfDeviceId: Int,
    private val onState: (CallState) -> Unit,
    private val onGroupPeek: (GroupCallPeek) -> Unit = {},
) : CallManager.Observer, GroupCall.Observer {

    private class Peer(val aci: String, val threadId: Long, val name: String, var callId: CallId) : Remote {
        override fun recipientEquals(other: Remote): Boolean = other is Peer && other.aci == aci
    }

    private data class IncomingGroupRing(
        val groupId: ByteArray,
        val ringId: Long,
        val threadId: Long,
        val name: String,
    )

    // RingRTC is not thread-safe; everything that touches it runs on this single thread.
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "still-call").apply { isDaemon = true } }
    // Ordered signaling sender so ICE candidates / hangup / opaque media keys keep order.
    private val signalingExecutor = Executors.newSingleThreadExecutor { Thread(it, "still-call-sig").apply { isDaemon = true } }
    // Dedicated IO worker for TURN, membership proofs, call-link ZK auth, and name lookups.
    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "still-call-io").apply { isDaemon = true } }
    // Delayed scheduler for post-leave SFU re-peek after teardown.
    private val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "still-call-sched").apply { isDaemon = true } }
    // Bounded parallel pool for RingRTC's SFU HTTPS proxy so peek/read/join never serialize.
    private val httpCounter = AtomicInteger(1)
    private val httpExecutor = Executors.newFixedThreadPool(4) {
        Thread(it, "still-call-http-${httpCounter.getAndIncrement()}").apply { isDaemon = true }
    }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val callWakeLock = power
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "still:call")
        .apply { setReferenceCounted(false) }
    private val proximityWakeLock: PowerManager.WakeLock? =
        if (power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "still:proximity")
                .apply { setReferenceCounted(false) }
        } else {
            null
        }
    private val audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setOnAudioFocusChangeListener { }
        .build()

    private var audioMonitoring = false
    private var lastRouteSetAt = 0L

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            executor.execute { onAudioTopologyChanged(devicesAdded = true) }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            executor.execute { onAudioTopologyChanged(devicesAdded = false) }
        }
    }

    private val communicationDeviceListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (state.phase !in ACTIVE_AUDIO_PHASES) return@OnCommunicationDeviceChangedListener
        if (device == null) return@OnCommunicationDeviceChangedListener
        // Ignore transient callbacks while Bluetooth SCO finishes negotiating our explicit selection.
        if (SystemClock.elapsedRealtime() - lastRouteSetAt < 2000L && device.id != state.audioRoute.id) return@OnCommunicationDeviceChangedListener
        val routes = queryAudioRoutes()
        val matched = routes.firstOrNull { it.id == device.id } ?: classifyAudioDevice(device) ?: return@OnCommunicationDeviceChangedListener
        if (matched != state.audioRoute || routes != state.audioRoutes) {
            update { it.copy(audioRoute = matched, audioRoutes = routes, speaker = matched.kind == CallAudioKind.Speaker) }
        }
    }

    private val manager: CallManager? = try {
        CallManager.initialize(context, EngineLog, emptyMap())
        CallManager.createCallManager(this)?.also { it.setSelfUuid(UUID.fromString(selfAci)) }
    } catch (t: Throwable) {
        Log.w(TAG, "Calling engine unavailable: ${t.javaClass.simpleName}")
        null
    }
    private val egl: EglBase? by lazy { try { EglBase.create() } catch (_: Throwable) { null } }
    private var peer: Peer? = null
    private var idlePeerSetAt: Long = 0L
    private var activeGroupCall: GroupCall? = null
    private var activeGroupThreadId: Long = 0L
    private var activeGroupIdBytes: ByteArray? = null
    private var shouldRingGroup: Boolean = false
    private var announcedGroupJoin: Boolean = false
    private var groupJoinRequested: Boolean = false
    private var lastGroupEraId: String? = null
    private var pendingGroupRing: IncomingGroupRing? = null
    private var activeCallLinkRoomId: String? = null
    private var activeCallLinkIsHost: Boolean = false
    private val groupPeekCache = HashMap<Long, GroupCallPeek>()
    private val displayNameCache = HashMap<String, String>()
    private val recentApprovalActions = HashMap<String, Long>()
    private var state = CallState()
    private var ringtone: CallRingtones.Handle? = null
    private var ringback: ToneGenerator? = null

    private fun isMultiPartyBusy(): Boolean =
        activeGroupCall != null || pendingGroupRing != null || activeCallLinkRoomId != null || activeGroupThreadId != 0L

    private fun isBusy(): Boolean = peer != null || isMultiPartyBusy() || state.phase != CallPhase.Idle

    private fun busySummary(): String =
        "phase=${state.phase} peer=${peer != null} group=${activeGroupCall != null} ring=${pendingGroupRing != null} link=${activeCallLinkRoomId != null} groupTid=${activeGroupThreadId != 0L}"

    /** Recovers from any leaked internal call handle left behind while the call phase is Idle. */
    private fun reapStaleIdleState(reason: String) {
        val ageMs = if (peer != null && idlePeerSetAt > 0L) {
            (SystemClock.elapsedRealtime() - idlePeerSetAt).coerceAtLeast(0L)
        } else {
            null
        }
        if (!isStaleIdleCallState(state.phase, peer != null, isMultiPartyBusy(), ageMs)) return
        Log.w(TAG, "Recovering stale idle call state before $reason (${busySummary()} ageMs=$ageMs)")
        peer?.let { stale -> runCatching { manager?.drop(stale.callId) } }
        ended()
    }

    private fun update(change: (CallState) -> CallState) {
        state = change(state)
        if (state.phase != CallPhase.Idle) {
            idlePeerSetAt = 0L
        }
        updateProximityWakeLock(state.phase, state.audioRoute)
        onState(state)
    }

    /** Turns the screen off near the user's cheek when audio is routed to the earpiece. */
    private fun updateProximityWakeLock(phase: CallPhase, route: CallAudioRoute) {
        val lock = proximityWakeLock ?: return
        val shouldHold = phase in ACTIVE_AUDIO_PHASES && route.kind == CallAudioKind.Earpiece
        if (shouldHold) {
            if (!lock.isHeld) {
                try {
                    lock.acquire(2 * 3600_000L)
                } catch (t: Throwable) {
                    Log.w(TAG, "Proximity wake lock acquire failed: ${t.javaClass.simpleName}")
                }
            }
        } else if (lock.isHeld) {
            try {
                lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            } catch (t: Throwable) {
                Log.w(TAG, "Proximity wake lock release failed: ${t.javaClass.simpleName}")
            }
        }
    }

    private fun run(what: String, block: (CallManager) -> Unit) = executor.execute {
        try {
            manager?.let(block)
        } catch (t: Throwable) {
            Log.w(TAG, "$what failed: ${t.javaClass.simpleName}")
        }
    }

    private fun peerFor(aci: String, callId: Long): Peer? {
        val info = core.callPeerForAci(aci) ?: return null
        if (info.blocked) return null
        return Peer(info.aci, info.threadId, info.name, CallId(callId))
    }

    /** Signalling decoded by Rust `still-core` from an incoming Signal `CallMessage`. */
    fun received(call: FfiIncomingCall) = run("Call signalling") { engine ->
        reapStaleIdleState("received")
        val aci = call.senderAci
        val senderDevice = call.senderDeviceId
        val peerMatch = peer?.aci == aci
        Log.i(
            TAG,
            "Incoming call sig: offer=${call.offer != null} answer=${call.answer != null} ice=${call.iceUpdates.size} hangup=${call.hangup?.kind} busy=${call.busyCallId != null} opaque=${call.opaque != null} dev=$senderDevice peerMatch=$peerMatch",
        )
        call.opaque?.let { opaqueBytes ->
            val senderUuid = runCatching { UUID.fromString(aci) }.getOrNull()
            if (senderUuid != null) {
                try {
                    engine.receivedCallMessage(senderUuid, senderDevice, selfDeviceId, opaqueBytes, call.ageSeconds)
                } catch (t: Throwable) {
                    Log.w(TAG, "Receiving opaque call message failed: ${t.javaClass.simpleName}")
                }
            }
        }
        if (isMultiPartyBusy()) {
            // Never let 1:1 signaling disturb an active group call, call link, or incoming group ring.
            call.offer?.let { offer ->
                if (peerFor(aci, offer.callId) != null) {
                    signalingExecutor.execute {
                        runCatching { core.sendCallBusy(aci, offer.callId, null) }
                    }
                }
            }
            return@run
        }
        call.offer?.let { offer ->
            val remote = peerFor(aci, offer.callId) ?: run {
                Log.w(TAG, "Dropping offer: peer lookup failed or blocked")
                return@let
            }
            val keys = core.callIdentityKeys(aci) ?: run {
                Log.w(TAG, "Dropping offer: identity keys missing")
                return@let
            }
            val type = if (offer.video) CallManager.CallMediaType.VIDEO_CALL else CallManager.CallMediaType.AUDIO_CALL
            // Do not set `peer` here: if RingRTC drops an expired/glare/duplicate offer without
            // emitting `onStartCall`/`onCallEnded`, setting `peer` early would wedge `isBusy()`
            // while `state.phase` stays `Idle`. `onStartCall` sets `peer` once RingRTC accepts it.
            try {
                engine.receivedOffer(
                    remote.callId, remote, senderDevice, offer.opaque, call.ageSeconds, type,
                    selfDeviceId, keys.remotePublicKey32, keys.localPublicKey32,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Receiving call offer failed: ${t.javaClass.simpleName}")
                return@let
            }
        }
        val current = peer?.takeIf { it.aci == aci }
        call.answer?.let { answer ->
            val remote = current ?: run {
                Log.w(TAG, "Dropping answer: no matching active peer")
                return@let
            }
            val keys = core.callIdentityKeys(aci) ?: run {
                Log.w(TAG, "Dropping answer: identity keys missing")
                return@let
            }
            engine.receivedAnswer(
                CallId(answer.callId), remote, senderDevice, answer.opaque,
                keys.remotePublicKey32, keys.localPublicKey32,
            )
        }
        if (call.iceUpdates.isNotEmpty()) {
            val id = call.iceUpdates.first().callId
            val remote = current ?: peerFor(aci, id)
            if (remote != null) {
                engine.receivedIceCandidates(CallId(id), remote, senderDevice, call.iceUpdates.map { it.opaque })
            }
        }
        call.hangup?.let { hangup ->
            val remote = current ?: peerFor(aci, hangup.callId) ?: return@let
            val type = when (hangup.kind) {
                FfiCallHangupKind.ACCEPTED -> CallManager.HangupType.ACCEPTED
                FfiCallHangupKind.DECLINED -> CallManager.HangupType.DECLINED
                FfiCallHangupKind.BUSY -> CallManager.HangupType.BUSY
                FfiCallHangupKind.NEED_PERMISSION -> CallManager.HangupType.NEED_PERMISSION
                FfiCallHangupKind.NORMAL -> CallManager.HangupType.NORMAL
            }
            engine.receivedHangup(CallId(hangup.callId), remote, senderDevice, type, hangup.deviceId)
        }
        call.busyCallId?.let { busyId ->
            current?.let { engine.receivedBusy(CallId(busyId), it, senderDevice) }
        }
    }

    /** Starts a 1:1 voice call to the person a conversation is with. */
    fun start(threadId: Long) = executor.execute {
        val engine = manager ?: run {
            Log.w(TAG, "startCall ignored: engine unavailable")
            return@execute
        }
        reapStaleIdleState("startCall")
        if (isBusy()) {
            Log.w(TAG, "startCall ignored: busy (${busySummary()})")
            return@execute
        }
        val info = try {
            core.callPeerForThread(threadId)
        } catch (t: Throwable) {
            Log.w(TAG, "startCall failed: peer lookup error (${t.javaClass.simpleName})")
            null
        } ?: run {
            Log.w(TAG, "startCall ignored: peer lookup returned null")
            return@execute
        }
        if (info.aci == selfAci || info.blocked) {
            Log.w(TAG, "startCall ignored: self=${info.aci == selfAci} blocked=${info.blocked}")
            return@execute
        }
        val remote = Peer(info.aci, threadId, info.name, CallId(SecureRandom().nextLong()))
        peer = remote
        idlePeerSetAt = 0L
        startAudioMonitoring()
        val routes = queryAudioRoutes()
        val initialRoute = preferredRoute(routes)
        configureCallAudio(initialRoute)
        update {
            CallState(
                phase = CallPhase.Calling,
                kind = CallKind.Direct,
                threadId = threadId,
                name = remote.name,
                speaker = initialRoute.kind == CallAudioKind.Speaker,
                audioRoute = initialRoute,
                audioRoutes = routes,
            )
        }
        try {
            engine.call(remote, CallManager.CallMediaType.AUDIO_CALL, selfDeviceId)
        } catch (t: Throwable) {
            Log.w(TAG, "Starting a call failed: ${t.javaClass.simpleName}")
            ended()
        }
    }

    /**
     * Starts or joins a group voice call for [threadId].
     *
     * When [ringIfEmpty] is true and no call is currently active (and group size <= 16), rings all
     * members via `GroupCall.ringAll()` as soon as joined; otherwise joins silently.
     */
    fun startGroupCall(threadId: Long, ringIfEmpty: Boolean = true) = executor.execute {
        reapStaleIdleState("startGroupCall")
        if (isBusy()) {
            Log.w(TAG, "startGroupCall ignored: busy (${busySummary()})")
            return@execute
        }
        startGroupCallOnExecutor(threadId, ringIfEmpty)
    }

    private fun startGroupCallOnExecutor(threadId: Long, ringIfEmpty: Boolean) {
        val engine = manager ?: run {
            Log.w(TAG, "startGroupCall ignored: engine unavailable")
            return
        }
        val info = try {
            core.groupCallPeerForThread(threadId)
        } catch (t: Throwable) {
            Log.w(TAG, "startGroupCall failed: group lookup error (${t.javaClass.simpleName})")
            null
        } ?: run {
            Log.w(TAG, "startGroupCall ignored: group lookup returned null")
            return
        }
        if (info.blocked) {
            Log.w(TAG, "startGroupCall ignored: blocked")
            return
        }

        val alreadyActive = (groupPeekCache[threadId]?.activeCount ?: 0) > 0
        val willRing = ringIfEmpty && !alreadyActive && info.memberCount in 1..GROUP_RING_MAX_MEMBERS

        callWakeLock.acquire(2 * 3600_000L)
        startAudioMonitoring()
        val routes = queryAudioRoutes()
        val initialRoute = preferredRoute(routes)
        configureCallAudio(initialRoute)

        activeGroupThreadId = threadId
        activeGroupIdBytes = info.groupId
        shouldRingGroup = willRing
        announcedGroupJoin = false
        groupJoinRequested = false
        lastGroupEraId = groupPeekCache[threadId]?.eraId
        activeCallLinkRoomId = null
        activeCallLinkIsHost = false

        update {
            CallState(
                phase = if (willRing) CallPhase.Calling else CallPhase.Connecting,
                kind = CallKind.Group,
                threadId = threadId,
                name = info.name,
                speaker = initialRoute.kind == CallAudioKind.Speaker,
                audioRoute = initialRoute,
                audioRoutes = routes,
            )
        }

        val gc = try {
            engine.createGroupCall(
                info.groupId,
                core.sfuUrl(),
                ByteArray(0),
                null,
                0.toByte(),
                AudioConfig(),
                null,
                this,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "createGroupCall failed: ${t.javaClass.simpleName}")
            null
        }
        if (gc == null) {
            ended()
            return
        }
        activeGroupCall = gc
        try {
            gc.setOutgoingAudioMuted(state.muted)
            gc.setOutgoingVideoMuted(true, false)
            gc.connect()
            groupJoinRequested = true
            gc.join()
        } catch (t: Throwable) {
            Log.w(TAG, "Group call connect/join failed: ${t.javaClass.simpleName}")
            disposeGroupCall(gc)
            ended()
        }
    }

    /** Peeks an active group call for [threadId] and emits participant count via [onGroupPeek]. */
    fun peekGroupCall(threadId: Long, delayMs: Long = 0L) {
        if (manager == null) return
        val task = Runnable {
            ioExecutor.execute {
                try {
                    val proof = core.groupCallMembershipProof(threadId)
                    val ciphers = core.groupCallMemberCiphers(threadId)
                    val members = ciphers.mapNotNull { entry ->
                        runCatching { GroupCall.GroupMemberInfo(UUID.fromString(entry.aci), entry.ciphertext) }.getOrNull()
                    }
                    val sfu = core.sfuUrl()
                    executor.execute {
                        val engine = manager ?: return@execute
                        try {
                            engine.peekGroupCall(sfu, proof, members) { peek ->
                                executor.execute {
                                    val rawCount = peek.deviceCountExcludingPendingDevices.toInt()
                                        .coerceAtLeast(peek.joinedMembers.size)
                                    val onlySelfGhost = !isBusy() &&
                                        rawCount == 1 &&
                                        peek.joinedMembers.size == 1 &&
                                        peek.joinedMembers.first().toString().equals(selfAci, ignoreCase = true)
                                    val result = GroupCallPeek(
                                        threadId = threadId,
                                        activeCount = if (onlySelfGhost) 0 else rawCount,
                                        eraId = peek.eraId,
                                    )
                                    groupPeekCache[threadId] = result
                                    onGroupPeek(result)
                                }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "peekGroupCall failed: ${t.javaClass.simpleName}")
                        }
                    }
                } catch (t: Throwable) {
                    Log.d(TAG, "Group call peek skipped: ${t.javaClass.simpleName}")
                }
            }
        }
        if (delayMs > 0L) {
            runCatching { scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS) }
        } else {
            task.run()
        }
    }

    /** Joins an audio-only Signal Call Link voice call. */
    fun joinCallLink(rootKeyBytes: ByteArray, adminPasskey: ByteArray?, displayName: String) {
        executor.execute {
            if (manager == null) {
                Log.w(TAG, "joinCallLink ignored: engine unavailable")
                return@execute
            }
            reapStaleIdleState("joinCallLink")
            if (isBusy()) {
                Log.w(TAG, "joinCallLink ignored: busy (${busySummary()})")
                return@execute
            }
            val parsedKey = try {
                CallLinkRootKey(rootKeyBytes)
            } catch (t: Throwable) {
                Log.w(TAG, "joinCallLink ignored: invalid root key (${t.javaClass.simpleName})")
                return@execute
            }
            val roomId = CallLinks.roomIdString(parsedKey)
            val isHost = adminPasskey != null && adminPasskey.isNotEmpty()
            val title = displayName.ifBlank { "Signal call" }

            callWakeLock.acquire(2 * 3600_000L)
            startAudioMonitoring()
            val routes = queryAudioRoutes()
            val initialRoute = preferredRoute(routes)
            configureCallAudio(initialRoute)

            activeGroupThreadId = 0L
            activeGroupIdBytes = null
            shouldRingGroup = false
            announcedGroupJoin = false
            groupJoinRequested = false
            lastGroupEraId = null
            activeCallLinkRoomId = roomId
            activeCallLinkIsHost = isHost

            update {
                CallState(
                    phase = CallPhase.Connecting,
                    kind = CallKind.CallLink,
                    roomId = roomId,
                    name = title,
                    speaker = initialRoute.kind == CallAudioKind.Speaker,
                    audioRoute = initialRoute,
                    audioRoutes = routes,
                    isHost = isHost,
                )
            }

            ioExecutor.execute {
                val auth = try {
                    core.callLinkAuthPresentation(rootKeyBytes)
                } catch (t: Throwable) {
                    Log.w(TAG, "Call link auth presentation failed: ${t.javaClass.simpleName}")
                    executor.execute { if (activeCallLinkRoomId == roomId && activeGroupCall == null) ended() }
                    return@execute
                }
                val endorsementKey = try {
                    core.endorsementPublicKey()
                } catch (t: Throwable) {
                    Log.w(TAG, "Endorsement public key failed: ${t.javaClass.simpleName}")
                    executor.execute { if (activeCallLinkRoomId == roomId && activeGroupCall == null) ended() }
                    return@execute
                }
                val sfu = core.sfuUrl()
                executor.execute {
                    if (activeCallLinkRoomId != roomId || state.phase == CallPhase.Idle) {
                        return@execute
                    }
                    val engine = manager
                    if (engine == null) {
                        Log.w(TAG, "joinCallLink aborted: engine unavailable")
                        ended()
                        return@execute
                    }
                    val gc = try {
                        engine.createCallLinkCall(
                            sfu,
                            endorsementKey,
                            auth,
                            parsedKey,
                            adminPasskey?.takeIf { it.isNotEmpty() },
                            ByteArray(0),
                            null,
                            0.toByte(),
                            AudioConfig(),
                            null,
                            this,
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "createCallLinkCall failed: ${t.javaClass.simpleName}")
                        null
                    }
                    if (gc == null) {
                        ended()
                        return@execute
                    }
                    activeGroupCall = gc
                    try {
                        gc.setOutgoingAudioMuted(state.muted)
                        gc.setOutgoingVideoMuted(true, false)
                        gc.connect()
                        groupJoinRequested = true
                        gc.join()
                    } catch (t: Throwable) {
                        Log.w(TAG, "Call link connect/join failed: ${t.javaClass.simpleName}")
                        disposeGroupCall(gc)
                        ended()
                    }
                }
            }
        }
    }

    /** Host moderation: approve a pending user waiting to join the active call link. */
    fun approveCallLinkUser(aci: String) = executor.execute {
        val gc = activeGroupCall ?: return@execute
        val uuid = runCatching { UUID.fromString(aci) }.getOrNull() ?: return@execute
        try {
            gc.approveUser(uuid)
            recentApprovalActions[aci.lowercase()] = SystemClock.elapsedRealtime()
            update { s -> s.copy(pendingApprovals = s.pendingApprovals.filterNot { it.aci.equals(aci, ignoreCase = true) }) }
        } catch (t: Throwable) {
            Log.w(TAG, "approveUser failed: ${t.javaClass.simpleName}")
        }
    }

    /** Host moderation: deny a pending user waiting to join the active call link. */
    fun denyCallLinkUser(aci: String) = executor.execute {
        val gc = activeGroupCall ?: return@execute
        val uuid = runCatching { UUID.fromString(aci) }.getOrNull() ?: return@execute
        try {
            gc.denyUser(uuid)
            recentApprovalActions[aci.lowercase()] = SystemClock.elapsedRealtime()
            update { s -> s.copy(pendingApprovals = s.pendingApprovals.filterNot { it.aci.equals(aci, ignoreCase = true) }) }
        } catch (t: Throwable) {
            Log.w(TAG, "denyUser failed: ${t.javaClass.simpleName}")
        }
    }

    /** Host moderation: remove a connected participant from the active call link. */
    fun removeCallLinkClient(demuxId: Long) = executor.execute {
        val gc = activeGroupCall ?: return@execute
        try {
            gc.removeClient(demuxId)
        } catch (t: Throwable) {
            Log.w(TAG, "removeClient failed: ${t.javaClass.simpleName}")
        }
    }

    // --- Call Link Management (SFU HTTPS via RingRTC CallManager) ---

    fun readCallLinkBlocking(url: String): CallLinkReadResult {
        val rootKey = CallLinks.parseRootKey(url) ?: return CallLinkReadResult.Invalid
        return readCallLinkByRootKeyBlocking(rootKey)
    }

    fun readCallLinkByRootKeyBlocking(rootKey: CallLinkRootKey, peek: Boolean = true): CallLinkReadResult {
        val engine = manager ?: return CallLinkReadResult.Failed(-1)
        val roomId = CallLinks.roomIdString(rootKey)
        val stored = runCatching { core.getCallLink(roomId) }.getOrNull()
        val effectiveRootKey = stored?.rootKey?.let { runCatching { CallLinkRootKey(it) }.getOrNull() } ?: rootKey
        val auth = try {
            core.callLinkAuthPresentation(effectiveRootKey.keyBytes)
        } catch (t: Throwable) {
            Log.w(TAG, "readCallLink auth failed: ${t.javaClass.simpleName}")
            return CallLinkReadResult.Failed(-1)
        }
        val sfu = core.sfuUrl()
        val future = CompletableFuture<CallManager.HttpResult<CallLinkState>>()
        executor.execute {
            try {
                engine.readCallLink(sfu, auth, effectiveRootKey) { res -> future.complete(res) }
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        val result = try {
            future.get(SFU_CALL_TIMEOUT_SECS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "readCallLink timed out/failed: ${t.javaClass.simpleName}")
            return CallLinkReadResult.Failed(-1)
        }
        if (!result.isSuccess || result.value == null) {
            val status = result.status.toInt()
            return if (status == PeekInfo.INVALID_CALL_LINK_STATUS.toInt() || status == 404 || status == 410) {
                if (stored != null) {
                    runCatching { core.revokeCallLink(roomId) }
                }
                CallLinkReadResult.Revoked
            } else {
                CallLinkReadResult.Failed(status)
            }
        }
        val linkState = result.value!!
        val finalRootKey = linkState.rootKey ?: effectiveRootKey
        if (linkState.hasBeenRevoked()) {
            runCatching { core.updateCallLinkState(roomId, linkState.name.orEmpty(), linkState.restrictions == CallLinkState.Restrictions.ADMIN_APPROVAL, true) }
            return CallLinkReadResult.Revoked
        }
        val requireApproval = linkState.restrictions == CallLinkState.Restrictions.ADMIN_APPROVAL
        val linkName = linkState.name.orEmpty()
        if (stored != null) {
            runCatching { core.updateCallLinkState(roomId, linkName, requireApproval, false) }
        }

        // Best-effort peek for active participant count in lobby (skipped during background list prune).
        val activeCount = if (peek) {
            val peekFuture = CompletableFuture<CallManager.HttpResult<PeekInfo>>()
            executor.execute {
                try {
                    engine.peekCallLinkCall(sfu, auth, finalRootKey) { res -> peekFuture.complete(res) }
                } catch (_: Throwable) {
                    peekFuture.complete(null)
                }
            }
            try {
                val peekRes = peekFuture.get(8, TimeUnit.SECONDS)
                if (peekRes != null && peekRes.isSuccess && peekRes.value != null) {
                    val p = peekRes.value!!
                    p.deviceCountExcludingPendingDevices.toInt().coerceAtLeast(p.joinedMembers.size)
                } else {
                    0
                }
            } catch (_: Throwable) {
                0
            }
        } else {
            0
        }

        return CallLinkReadResult.Ready(
            roomId = roomId,
            url = CallLinks.formatUrl(finalRootKey),
            rootKeyBytes = finalRootKey.keyBytes,
            adminPasskey = stored?.adminPasskey,
            name = linkName,
            requireApproval = requireApproval,
            activeCount = activeCount,
        )
    }

    fun createCallLinkBlocking(name: String, requireApproval: Boolean): CallLinkCreateResult {
        val engine = manager ?: return CallLinkCreateResult.Failed(-1)
        val initialRootKey = CallLinkRootKey.generate()
        val adminPasskey = CallLinkRootKey.generateAdminPasskey()
        val roomIdBytes = initialRootKey.deriveRoomId()
        val createAuth = try {
            core.createCallLinkAuth(roomIdBytes, initialRootKey.keyBytes)
        } catch (t: Throwable) {
            Log.w(TAG, "createCallLinkAuth failed: ${t.javaClass.simpleName}")
            return CallLinkCreateResult.Failed(-1)
        }
        val sfu = core.sfuUrl()
        val restrictions = if (requireApproval) CallLinkState.Restrictions.ADMIN_APPROVAL else CallLinkState.Restrictions.NONE
        val future = CompletableFuture<CallManager.HttpResult<CallLinkState>>()
        executor.execute {
            try {
                engine.createCallLink(
                    sfu,
                    createAuth.presentation,
                    initialRootKey,
                    adminPasskey,
                    createAuth.publicParams,
                    restrictions,
                ) { res -> future.complete(res) }
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        val result = try {
            future.get(SFU_CALL_TIMEOUT_SECS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "createCallLink failed: ${t.javaClass.simpleName}")
            return CallLinkCreateResult.Failed(-1)
        }
        if (!result.isSuccess || result.value == null) {
            return CallLinkCreateResult.Failed(result.status.toInt())
        }
        // Preserve the server-updated root key (contains V1 epoch bytes when issued).
        val finalRootKey = result.value!!.rootKey ?: initialRootKey
        val roomId = CallLinks.roomIdString(finalRootKey)
        val requestedName = name.trim()
        val savedName = if (requestedName.isNotEmpty() &&
            updateCallLinkNameBlocking(roomId, finalRootKey.keyBytes, adminPasskey, requestedName)
        ) {
            requestedName
        } else {
            ""
        }
        val now = System.currentTimeMillis()
        val row = FfiCallLinkRow(
            roomId = roomId,
            rootKey = finalRootKey.keyBytes,
            adminPasskey = adminPasskey,
            name = savedName,
            requireApproval = requireApproval,
            revoked = false,
            createdAt = now,
        )
        try {
            core.saveCallLink(row, syncToStorage = true)
        } catch (t: Throwable) {
            Log.w(TAG, "Saving created call link failed: ${t.javaClass.simpleName}")
            return CallLinkCreateResult.Failed(-1)
        }
        return CallLinkCreateResult.Created(
            CallLinkSummary(
                roomId = roomId,
                url = CallLinks.formatUrl(finalRootKey),
                rootKeyBytes = finalRootKey.keyBytes,
                adminPasskey = adminPasskey,
                name = savedName,
                requireApproval = requireApproval,
                revoked = false,
                createdAt = now,
            ),
        )
    }

    fun updateCallLinkNameBlocking(roomId: String, rootKeyBytes: ByteArray, adminPasskey: ByteArray, name: String): Boolean {
        val engine = manager ?: return false
        val rootKey = try { CallLinkRootKey(rootKeyBytes) } catch (_: Throwable) { return false }
        val auth = try { core.callLinkAuthPresentation(rootKeyBytes) } catch (_: Throwable) { return false }
        val sfu = core.sfuUrl()
        val future = CompletableFuture<CallManager.HttpResult<CallLinkState>>()
        executor.execute {
            try {
                engine.updateCallLinkName(sfu, auth, rootKey, adminPasskey, name) { res -> future.complete(res) }
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        val result = try { future.get(SFU_CALL_TIMEOUT_SECS, TimeUnit.SECONDS) } catch (_: Throwable) { return false }
        if (!result.isSuccess || result.value == null) return false
        val updated = result.value!!
        runCatching {
            core.updateCallLinkState(
                roomId,
                updated.name.orEmpty(),
                updated.restrictions == CallLinkState.Restrictions.ADMIN_APPROVAL,
                updated.hasBeenRevoked(),
            )
        }
        return true
    }

    fun updateCallLinkRestrictionsBlocking(roomId: String, rootKeyBytes: ByteArray, adminPasskey: ByteArray, requireApproval: Boolean): Boolean {
        val engine = manager ?: return false
        val rootKey = try { CallLinkRootKey(rootKeyBytes) } catch (_: Throwable) { return false }
        val auth = try { core.callLinkAuthPresentation(rootKeyBytes) } catch (_: Throwable) { return false }
        val sfu = core.sfuUrl()
        val restrictions = if (requireApproval) CallLinkState.Restrictions.ADMIN_APPROVAL else CallLinkState.Restrictions.NONE
        val future = CompletableFuture<CallManager.HttpResult<CallLinkState>>()
        executor.execute {
            try {
                engine.updateCallLinkRestrictions(sfu, auth, rootKey, adminPasskey, restrictions) { res -> future.complete(res) }
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        val result = try { future.get(SFU_CALL_TIMEOUT_SECS, TimeUnit.SECONDS) } catch (_: Throwable) { return false }
        if (!result.isSuccess || result.value == null) return false
        val updated = result.value!!
        runCatching {
            core.updateCallLinkState(
                roomId,
                updated.name.orEmpty(),
                updated.restrictions == CallLinkState.Restrictions.ADMIN_APPROVAL,
                updated.hasBeenRevoked(),
            )
        }
        return true
    }

    fun deleteCallLinkBlocking(roomId: String, rootKeyBytes: ByteArray, adminPasskey: ByteArray): CallLinkDeleteResult {
        val engine = manager ?: return CallLinkDeleteResult.Failed(-1)
        val rootKey = try { CallLinkRootKey(rootKeyBytes) } catch (_: Throwable) { return CallLinkDeleteResult.Failed(-1) }
        val auth = try { core.callLinkAuthPresentation(rootKeyBytes) } catch (_: Throwable) { return CallLinkDeleteResult.Failed(-1) }
        val sfu = core.sfuUrl()
        val future = CompletableFuture<CallManager.HttpResult<Boolean>>()
        executor.execute {
            try {
                engine.deleteCallLink(sfu, auth, rootKey, adminPasskey) { res -> future.complete(res) }
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        val result = try { future.get(SFU_CALL_TIMEOUT_SECS, TimeUnit.SECONDS) } catch (_: Throwable) { return CallLinkDeleteResult.Failed(-1) }
        if (result.isSuccess && result.value == true) {
            runCatching { core.revokeCallLink(roomId) }
            return CallLinkDeleteResult.Deleted
        }
        val status = result.status.toInt()
        return if (status == 409) CallLinkDeleteResult.InUse else CallLinkDeleteResult.Failed(status)
    }

    // --- Shared Call Controls (1:1, Group, Call Link) ---

    fun accept() = executor.execute {
        val engine = manager ?: run { ended(); return@execute }
        val groupRing = pendingGroupRing
        if (groupRing != null) {
            pendingGroupRing = null
            stopRinging()
            Notifier.cancelCall(context)
            startGroupCallOnExecutor(groupRing.threadId, ringIfEmpty = false)
            return@execute
        }
        val remote = peer ?: return@execute
        stopRinging()
        Notifier.cancelCall(context)
        startAudioMonitoring()
        val routes = queryAudioRoutes()
        val initialRoute = preferredRoute(routes)
        configureCallAudio(initialRoute)
        update {
            it.copy(
                phase = CallPhase.Connecting,
                speaker = initialRoute.kind == CallAudioKind.Speaker,
                audioRoute = initialRoute,
                audioRoutes = routes,
            )
        }
        try {
            engine.acceptCall(remote.callId)
        } catch (t: Throwable) {
            Log.w(TAG, "Answering failed: ${t.javaClass.simpleName}")
            ended()
        }
    }

    /** Declines a ringing call or ends/leaves the one in progress. */
    fun hangUp() = executor.execute {
        val engine = manager
        val groupRing = pendingGroupRing
        if (groupRing != null) {
            pendingGroupRing = null
            try {
                engine?.cancelGroupRing(groupRing.groupId, groupRing.ringId, CallManager.RingCancelReason.DeclinedByUser)
            } catch (t: Throwable) {
                Log.w(TAG, "cancelGroupRing failed: ${t.javaClass.simpleName}")
            }
            ended()
            return@execute
        }
        val gc = activeGroupCall
        if (gc != null) {
            val tid = activeGroupThreadId
            val era = lastGroupEraId
            val wasAnnounced = announcedGroupJoin
            val wasAlone = state.participants.isEmpty()
            activeGroupCall = null
            disposeGroupCall(gc)
            if (tid != 0L && wasAnnounced) {
                sendGroupCallUpdateAsync(tid, era)
            }
            if (tid != 0L && wasAlone) {
                val empty = GroupCallPeek(tid, 0, era)
                groupPeekCache[tid] = empty
                onGroupPeek(empty)
            }
            ended()
            if (tid != 0L) peekGroupCall(tid, delayMs = 1500L)
            return@execute
        }
        if (activeCallLinkRoomId != null || activeGroupThreadId != 0L) {
            // Cancelled while ZK auth or group setup was still running on ioExecutor.
            ended()
            return@execute
        }
        if (peer == null) {
            if (state.phase != CallPhase.Idle) ended()
            return@execute
        }
        if (engine == null) {
            ended()
            return@execute
        }
        try {
            engine.hangup()
        } catch (t: Throwable) {
            Log.w(TAG, "Hanging up failed: ${t.javaClass.simpleName}")
            ended()
        }
    }

    fun setMuted(muted: Boolean) = executor.execute {
        try {
            val gc = activeGroupCall
            when {
                gc != null -> gc.setOutgoingAudioMuted(muted)
                activeCallLinkRoomId != null || activeGroupThreadId != 0L -> Unit
                peer != null -> manager?.setAudioEnable(!muted)
                else -> return@execute
            }
            update { it.copy(muted = muted) }
        } catch (t: Throwable) {
            Log.w(TAG, "Muting failed: ${t.javaClass.simpleName}")
        }
    }

    fun setSpeaker(on: Boolean) = executor.execute {
        if (state.phase !in ACTIVE_AUDIO_PHASES) return@execute
        val routes = queryAudioRoutes()
        val target = if (on) {
            routes.firstOrNull { it.kind == CallAudioKind.Speaker }
                ?: CallAudioRoute(ID_SPEAKER_FALLBACK, CallAudioKind.Speaker)
        } else {
            routes.firstOrNull { it.kind == CallAudioKind.Earpiece }
                ?: routes.firstOrNull { it.kind != CallAudioKind.Speaker }
                ?: CallAudioRoute(ID_EARPIECE_FALLBACK, CallAudioKind.Earpiece)
        }
        applyAudioRoute(target)
        update { it.copy(speaker = target.kind == CallAudioKind.Speaker, audioRoute = target, audioRoutes = routes) }
    }

    fun setAudioRoute(deviceId: Int) = executor.execute {
        if (state.phase !in ACTIVE_AUDIO_PHASES) return@execute
        val routes = queryAudioRoutes()
        val target = routes.firstOrNull { it.id == deviceId } ?: return@execute
        applyAudioRoute(target)
        update { it.copy(speaker = target.kind == CallAudioKind.Speaker, audioRoute = target, audioRoutes = routes) }
    }

    fun close() = executor.execute {
        activeGroupCall?.let { gc ->
            activeGroupCall = null
            disposeGroupCall(gc)
        }
        pendingGroupRing = null
        if (peer != null || state.phase != CallPhase.Idle) {
            try { manager?.hangup() } catch (_: Throwable) { }
            ended()
        } else {
            stopAudioMonitoring()
            proximityWakeLock?.let { lock ->
                if (lock.isHeld) runCatching { lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
            }
        }
        try { manager?.close() } catch (_: Throwable) { }
        signalingExecutor.shutdown()
        ioExecutor.shutdown()
        scheduler.shutdown()
        httpExecutor.shutdown()
    }

    private fun sendGroupCallUpdateAsync(threadId: Long, eraId: String?) {
        signalingExecutor.execute {
            runCatching { core.sendGroupCallUpdate(threadId, eraId) }
        }
    }

    private fun disposeGroupCall(gc: GroupCall) {
        try { gc.leave() } catch (_: Throwable) { }
        try { gc.disconnect() } catch (_: Throwable) { }
        try { gc.dispose() } catch (_: Throwable) { }
    }

    private fun startAudioMonitoring() {
        if (audioMonitoring) return
        audioMonitoring = true
        try {
            audio.registerAudioDeviceCallback(audioDeviceCallback, null)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not register audio device callback: ${t.javaClass.simpleName}")
        }
        try {
            audio.addOnCommunicationDeviceChangedListener(executor, communicationDeviceListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not register communication device listener: ${t.javaClass.simpleName}")
        }
    }

    private fun stopAudioMonitoring() {
        if (!audioMonitoring) return
        audioMonitoring = false
        runCatching { audio.unregisterAudioDeviceCallback(audioDeviceCallback) }
        runCatching { audio.removeOnCommunicationDeviceChangedListener(communicationDeviceListener) }
    }

    private fun classifyAudioDevice(info: AudioDeviceInfo): CallAudioRoute? {
        val kind = when (info.type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallAudioKind.Earpiece
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioKind.Speaker
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID -> CallAudioKind.Bluetooth
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET -> CallAudioKind.Wired
            else -> return null
        }
        val label = if (kind == CallAudioKind.Bluetooth || info.type == AudioDeviceInfo.TYPE_USB_HEADSET) {
            info.productName?.toString()?.trim().orEmpty()
                .takeUnless { it.equals(Build.MODEL, ignoreCase = true) || it.equals(Build.PRODUCT, ignoreCase = true) }
                .orEmpty()
        } else {
            ""
        }
        return CallAudioRoute(id = info.id, kind = kind, name = label)
    }

    private fun queryAudioRoutes(): List<CallAudioRoute> {
        val devices = try {
            audio.availableCommunicationDevices
        } catch (t: Throwable) {
            Log.w(TAG, "Querying communication devices failed: ${t.javaClass.simpleName}")
            emptyList()
        }
        var earpiece: CallAudioRoute? = null
        var speaker: CallAudioRoute? = null
        val wired = LinkedHashMap<String, CallAudioRoute>()
        val bluetooth = LinkedHashMap<String, Pair<Int, CallAudioRoute>>()
        for (info in devices) {
            val route = classifyAudioDevice(info) ?: continue
            when (route.kind) {
                CallAudioKind.Earpiece -> if (earpiece == null) earpiece = route
                CallAudioKind.Speaker -> if (speaker == null) speaker = route
                CallAudioKind.Wired -> {
                    val key = info.address.takeIf { it.isNotBlank() } ?: "${info.type}:${info.id}"
                    wired.putIfAbsent(key, route)
                }
                CallAudioKind.Bluetooth -> {
                    val key = info.address.takeIf { it.isNotBlank() } ?: "bt:${info.id}"
                    val existing = bluetooth[key]
                    // Prefer classic HFP/SCO over BLE when both expose the same headset address.
                    if (existing == null || (info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && existing.first != AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) {
                        bluetooth[key] = info.type to route
                    }
                }
            }
        }
        val result = ArrayList<CallAudioRoute>(4)
        result += earpiece ?: CallAudioRoute(ID_EARPIECE_FALLBACK, CallAudioKind.Earpiece)
        result += speaker ?: CallAudioRoute(ID_SPEAKER_FALLBACK, CallAudioKind.Speaker)
        result += wired.values
        result += bluetooth.values.map { it.second }
        return result
    }

    private fun preferredRoute(routes: List<CallAudioRoute>): CallAudioRoute =
        routes.firstOrNull { it.kind == CallAudioKind.Bluetooth }
            ?: routes.firstOrNull { it.kind == CallAudioKind.Wired }
            ?: routes.firstOrNull { it.kind == CallAudioKind.Earpiece }
            ?: routes.firstOrNull { it.kind == CallAudioKind.Speaker }
            ?: CallAudioRoute(ID_EARPIECE_FALLBACK, CallAudioKind.Earpiece)

    private fun onAudioTopologyChanged(devicesAdded: Boolean) {
        if (state.phase !in ACTIVE_AUDIO_PHASES) return
        val prevIds = state.audioRoutes.map { it.id }.toSet()
        val routes = queryAudioRoutes()
        val newlyConnectedHeadset = if (devicesAdded) {
            routes.firstOrNull {
                it.id !in prevIds && (it.kind == CallAudioKind.Bluetooth || it.kind == CallAudioKind.Wired)
            }
        } else {
            null
        }
        val activeStillPresent = routes.any { it.id == state.audioRoute.id }
        val nextRoute = when {
            newlyConnectedHeadset != null -> {
                applyAudioRoute(newlyConnectedHeadset)
                newlyConnectedHeadset
            }
            !activeStillPresent -> {
                val fallback = preferredRoute(routes)
                applyAudioRoute(fallback)
                fallback
            }
            else -> routes.first { it.id == state.audioRoute.id }
        }
        update { it.copy(audioRoute = nextRoute, audioRoutes = routes, speaker = nextRoute.kind == CallAudioKind.Speaker) }
    }

    private fun configureCallAudio(route: CallAudioRoute) {
        audio.requestAudioFocus(audioFocusRequest)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        applyAudioRoute(route)
    }

    private fun applyAudioRoute(route: CallAudioRoute) {
        lastRouteSetAt = SystemClock.elapsedRealtime()
        try {
            val device = audio.availableCommunicationDevices.firstOrNull { it.id == route.id }
            if (device != null) {
                val ok = audio.setCommunicationDevice(device)
                Log.i(TAG, "Audio route kind=${route.kind} ok=$ok")
                if (!ok && (route.kind == CallAudioKind.Speaker || route.kind == CallAudioKind.Earpiece)) {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = route.kind == CallAudioKind.Speaker
                }
            } else {
                audio.clearCommunicationDevice()
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = route.kind == CallAudioKind.Speaker
                Log.i(TAG, "Audio route fallback kind=${route.kind}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Audio routing failed for kind=${route.kind}: ${t.javaClass.simpleName}")
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = route.kind == CallAudioKind.Speaker
        }
    }

    private fun resolveMissingNamesAsync(acis: Collection<String>) {
        val missing = acis.filter { it !in displayNameCache }.distinct()
        if (missing.isEmpty()) return
        ioExecutor.execute {
            val resolved = try { core.resolveDisplayNames(missing) } catch (_: Throwable) { return@execute }
            executor.execute {
                for (entry in resolved) {
                    displayNameCache[entry.aci] = entry.name
                }
                if (activeGroupCall != null) {
                    update { s ->
                        s.copy(
                            participants = s.participants.map { p -> p.copy(name = displayNameCache[p.aci] ?: p.name) },
                            pendingApprovals = s.pendingApprovals.map { p -> p.copy(name = displayNameCache[p.aci] ?: p.name) },
                        )
                    }
                }
            }
        }
    }

    // --- RingRTC GroupCall.Observer callbacks ---

    override fun requestMembershipProof(groupCall: GroupCall) {
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val tid = activeGroupThreadId
            if (tid == 0L) return@execute
            ioExecutor.execute {
                val proof = try {
                    core.groupCallMembershipProof(tid)
                } catch (t: Throwable) {
                    Log.w(TAG, "Group membership proof fetch failed: ${t.javaClass.simpleName}")
                    executor.execute {
                        if (groupCall === activeGroupCall && state.phase != CallPhase.Active) {
                            activeGroupCall = null
                            disposeGroupCall(groupCall)
                            ended()
                        }
                    }
                    return@execute
                }
                executor.execute {
                    if (groupCall !== activeGroupCall) return@execute
                    try {
                        groupCall.setMembershipProof(proof)
                    } catch (t: Throwable) {
                        Log.w(TAG, "setMembershipProof failed: ${t.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    override fun requestGroupMembers(groupCall: GroupCall) {
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val tid = activeGroupThreadId
            if (tid == 0L) return@execute
            ioExecutor.execute {
                val ciphers = try {
                    core.groupCallMemberCiphers(tid)
                } catch (t: Throwable) {
                    Log.w(TAG, "Group member ciphers fetch failed: ${t.javaClass.simpleName}")
                    return@execute
                }
                val members = ciphers.mapNotNull { entry ->
                    runCatching { GroupCall.GroupMemberInfo(UUID.fromString(entry.aci), entry.ciphertext) }.getOrNull()
                }
                executor.execute {
                    if (groupCall !== activeGroupCall) return@execute
                    try {
                        groupCall.setGroupMembers(members)
                    } catch (t: Throwable) {
                        Log.w(TAG, "setGroupMembers failed: ${t.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    override fun onLocalDeviceStateChanged(groupCall: GroupCall) {
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val local = groupCall.localDeviceState ?: return@execute
            Log.i(TAG, "GroupCall local state: conn=${local.connectionState} join=${local.joinState}")
            if (local.connectionState == GroupCall.ConnectionState.CONNECTED &&
                local.joinState == GroupCall.JoinState.NOT_JOINED &&
                !groupJoinRequested
            ) {
                groupJoinRequested = true
                try { groupCall.join() } catch (t: Throwable) {
                    Log.w(TAG, "Deferred groupCall.join failed: ${t.javaClass.simpleName}")
                }
            }
            when (local.joinState) {
                GroupCall.JoinState.PENDING -> {
                    update { it.copy(phase = CallPhase.WaitingApproval) }
                }
                GroupCall.JoinState.JOINED -> {
                    stopRinging()
                    startAudioMonitoring()
                    val routes = queryAudioRoutes()
                    val active = routes.firstOrNull { it.id == state.audioRoute.id } ?: preferredRoute(routes)
                    configureCallAudio(active)
                    try {
                        groupCall.setOutgoingVideoMuted(true, false)
                        groupCall.setOutgoingAudioMuted(state.muted)
                    } catch (_: Throwable) { }

                    if (shouldRingGroup) {
                        shouldRingGroup = false
                        val othersPresent = (groupCall.remoteDeviceStates?.size() ?: 0) > 0
                        if (!othersPresent) {
                            try {
                                groupCall.ringAll()
                            } catch (t: Throwable) {
                                Log.w(TAG, "groupCall.ringAll failed: ${t.javaClass.simpleName}")
                            }
                        }
                    }

                    val eraId = groupCall.peekInfo?.eraId ?: lastGroupEraId
                    if (eraId != null) lastGroupEraId = eraId
                    if (activeGroupThreadId != 0L && !announcedGroupJoin) {
                        announcedGroupJoin = true
                        sendGroupCallUpdateAsync(activeGroupThreadId, eraId)
                    }

                    update {
                        it.copy(
                            phase = CallPhase.Active,
                            connectedAt = it.connectedAt ?: System.currentTimeMillis(),
                            speaker = active.kind == CallAudioKind.Speaker,
                            audioRoute = active,
                            audioRoutes = routes,
                        )
                    }
                }
                GroupCall.JoinState.JOINING -> {
                    update { s -> if (s.phase == CallPhase.Idle) s else s.copy(phase = CallPhase.Connecting) }
                }
                else -> Unit
            }
        }
    }

    override fun onRemoteDeviceStatesChanged(groupCall: GroupCall) {
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val devices = groupCall.remoteDeviceStates ?: return@execute
            val list = ArrayList<CallParticipant>(devices.size())
            val acis = ArrayList<String>(devices.size())
            for (i in 0 until devices.size()) {
                val dev = devices.valueAt(i) ?: continue
                val aci = dev.userId?.toString() ?: continue
                acis += aci
                list += CallParticipant(
                    aci = aci,
                    demuxId = dev.demuxId,
                    name = displayNameCache[aci] ?: "Signal user",
                    audioMuted = dev.audioMuted == true,
                )
            }
            update { it.copy(participants = list) }
            resolveMissingNamesAsync(acis)
        }
    }

    override fun onPeekChanged(groupCall: GroupCall) {
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val peek = groupCall.peekInfo ?: return@execute
            if (peek.eraId != null) lastGroupEraId = peek.eraId
            if (activeGroupThreadId != 0L) {
                val info = GroupCallPeek(
                    threadId = activeGroupThreadId,
                    activeCount = peek.deviceCountExcludingPendingDevices.toInt().coerceAtLeast(peek.joinedMembers.size),
                    eraId = peek.eraId,
                )
                groupPeekCache[activeGroupThreadId] = info
                onGroupPeek(info)
            }
            if (activeCallLinkIsHost) {
                val nowMs = SystemClock.elapsedRealtime()
                recentApprovalActions.entries.removeIf { nowMs - it.value > 4_000L }
                val pending = peek.pendingUsers.orEmpty()
                    .map { it.toString() }
                    .filterNot { it.lowercase() in recentApprovalActions }
                    .map { aci ->
                        PendingApproval(aci = aci, name = displayNameCache[aci] ?: "Signal user")
                    }
                update { it.copy(pendingApprovals = pending) }
                resolveMissingNamesAsync(pending.map { it.aci })
            }
        }
    }

    override fun onEnded(groupCall: GroupCall, reason: CallManager.CallEndReason, summary: CallSummary) {
        Log.i(TAG, "GroupCall ended: ${reason.name}")
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val tid = activeGroupThreadId
            val era = lastGroupEraId
            val wasAnnounced = announcedGroupJoin
            val wasAlone = state.participants.isEmpty()
            activeGroupCall = null
            try { groupCall.dispose() } catch (_: Throwable) { }
            if (tid != 0L && wasAnnounced) {
                sendGroupCallUpdateAsync(tid, era)
            }
            if (tid != 0L && wasAlone) {
                val empty = GroupCallPeek(tid, 0, era)
                groupPeekCache[tid] = empty
                onGroupPeek(empty)
            }
            ended()
            if (tid != 0L) peekGroupCall(tid, delayMs = 1500L)
        }
    }

    override fun onRemoteMuteRequest(groupCall: GroupCall, mutedClientDemuxId: Long) {
        executor.execute {
            if (groupCall !== activeGroupCall) return@execute
            val localDemux = groupCall.localDeviceState?.demuxId
            if (localDemux != null && localDemux == mutedClientDemuxId) {
                try {
                    groupCall.setOutgoingAudioMuted(true)
                    update { it.copy(muted = true) }
                } catch (_: Throwable) { }
            }
        }
    }

    override fun onSpeakingNotification(groupCall: GroupCall, event: GroupCall.SpeechEvent?) = Unit
    override fun onAudioLevels(groupCall: GroupCall) = Unit
    override fun onLowBandwidthForVideo(groupCall: GroupCall, recovered: Boolean) = Unit
    override fun onReactions(groupCall: GroupCall, reactions: MutableList<GroupCall.Reaction>?) = Unit
    override fun onRaisedHands(groupCall: GroupCall, raisedHands: MutableList<Long>?) = Unit
    override fun onObservedRemoteMute(groupCall: GroupCall, mutedDemuxId: Long, muterDemuxId: Long) = Unit

    // --- RingRTC CallManager.Observer callbacks ---

    override fun onStartCall(remote: Remote?, callId: CallId, isOutgoing: Boolean?, mediaType: CallManager.CallMediaType?) {
        val current = remote as? Peer ?: return
        executor.execute {
            if (isMultiPartyBusy()) {
                try { manager?.drop(callId) } catch (_: Throwable) { }
                return@execute
            }
            current.callId = callId
            peer = current
            if (state.phase == CallPhase.Idle) {
                idlePeerSetAt = SystemClock.elapsedRealtime()
            }
            callWakeLock.acquire(2 * 3600_000L)
            ioExecutor.execute {
                val servers = try {
                    core.fetchTurnServers().flatMap { info ->
                        info.urlsWithIps.map { url ->
                            PeerConnection.IceServer.builder(url).apply {
                                info.username?.let(::setUsername)
                                info.password?.let(::setPassword)
                                info.hostname?.let(::setHostname)
                            }.createIceServer()
                        } + info.urls.map { url ->
                            PeerConnection.IceServer.builder(url).apply {
                                info.username?.let(::setUsername)
                                info.password?.let(::setPassword)
                            }.createIceServer()
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "TURN server lookup failed: ${t.javaClass.simpleName}")
                    emptyList()
                }
                Log.i(TAG, "onStartCall: outgoing=$isOutgoing turnServers=${servers.size}")
                executor.execute {
                    if (peer?.callId != callId) return@execute
                    try {
                        manager?.proceed(
                            callId, context, egl ?: throw IllegalStateException("No graphics context"),
                            AudioConfig(), VideoConfig(), NoVideo, NoVideo, NoCamera, servers,
                            false, CallManager.DataMode.NORMAL, null, 0.toByte(), false, null,
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "Could not set up the call: ${t.javaClass.simpleName}")
                        try { manager?.drop(callId) } catch (_: Throwable) { }
                        ended()
                    }
                }
            }
        }
    }

    override fun onCallEvent(remote: Remote?, event: CallManager.CallEvent) {
        val current = remote as? Peer ?: return
        Log.i(TAG, "Call event ${event.name}")
        executor.execute {
            if (isMultiPartyBusy() || peer == null || (current !== peer && current.callId != peer?.callId)) return@execute
            when (event) {
                CallManager.CallEvent.LOCAL_RINGING -> {
                    update { CallState(CallPhase.Incoming, CallKind.Direct, current.threadId, name = current.name) }
                    startRinging()
                    Notifier.incomingCall(context, current.threadId, current.name)
                }
                CallManager.CallEvent.REMOTE_RINGING -> {
                    update { it.copy(phase = CallPhase.Ringing) }
                    startRingback()
                }
                CallManager.CallEvent.LOCAL_CONNECTED, CallManager.CallEvent.REMOTE_CONNECTED -> {
                    stopRinging()
                    startAudioMonitoring()
                    val routes = queryAudioRoutes()
                    val active = routes.firstOrNull { it.id == state.audioRoute.id } ?: preferredRoute(routes)
                    configureCallAudio(active)
                    try { manager?.setAudioEnable(!state.muted) } catch (_: Throwable) { }
                    update {
                        it.copy(
                            phase = CallPhase.Active,
                            connectedAt = it.connectedAt ?: System.currentTimeMillis(),
                            speaker = active.kind == CallAudioKind.Speaker,
                            audioRoute = active,
                            audioRoutes = routes,
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    override fun onCallEnded(remote: Remote?, reason: CallManager.CallEndReason, summary: CallSummary) {
        Log.i(TAG, "Call ended: ${reason.name}")
        executor.execute {
            if (isMultiPartyBusy() || peer == null) return@execute
            if (remote is Peer && remote !== peer && remote.callId != peer?.callId) return@execute
            ended()
        }
    }

    private fun ended() {
        val lingeringGroupCall = activeGroupCall
        activeGroupCall = null
        if (lingeringGroupCall != null) {
            disposeGroupCall(lingeringGroupCall)
        }
        stopRinging()
        stopAudioMonitoring()
        Notifier.cancelCall(context)
        runCatching { audio.clearCommunicationDevice() }
        @Suppress("DEPRECATION")
        runCatching { audio.isSpeakerphoneOn = false }
        runCatching { audio.mode = AudioManager.MODE_NORMAL }
        runCatching { audio.abandonAudioFocusRequest(audioFocusRequest) }
        if (callWakeLock.isHeld) callWakeLock.release()
        peer = null
        idlePeerSetAt = 0L
        activeGroupThreadId = 0L
        activeGroupIdBytes = null
        shouldRingGroup = false
        announcedGroupJoin = false
        groupJoinRequested = false
        lastGroupEraId = null
        pendingGroupRing = null
        activeCallLinkRoomId = null
        activeCallLinkIsHost = false
        recentApprovalActions.clear()
        update { CallState() }
    }

    override fun onCallConcluded(remote: Remote?) {
        Log.i(TAG, "Call concluded")
        executor.execute {
            if (isMultiPartyBusy() || peer == null) return@execute
            if (remote is Peer && remote !== peer && remote.callId != peer?.callId) return@execute
            ended()
        }
    }
    override fun onNetworkRouteChanged(remote: Remote?, route: NetworkRoute?) = Unit
    override fun onAudioLevels(remote: Remote?, captured: Int, received: Int) = Unit
    override fun onLowBandwidthForVideo(remote: Remote?, recovered: Boolean) = Unit

    private fun sendAsync(kind: String, callId: CallId, remote: Remote?, deliver: (Peer) -> Boolean) {
        val current = remote as? Peer ?: return
        signalingExecutor.execute {
            val ok = try {
                deliver(current)
            } catch (t: Throwable) {
                Log.w(TAG, "Call signalling ($kind) not sent: ${t.javaClass.simpleName}")
                false
            }
            Log.i(TAG, "Call signalling ($kind): ok=$ok")
            run("Reporting a send") { if (ok) it.messageSent(callId) else it.messageSendFailure(callId) }
        }
    }

    private fun target(device: Int?, broadcast: Boolean?): Int? = if (broadcast == true) null else device

    override fun onSendOffer(callId: CallId, remote: Remote?, device: Int?, broadcast: Boolean?, opaque: ByteArray, mediaType: CallManager.CallMediaType?) {
        val video = mediaType == CallManager.CallMediaType.VIDEO_CALL
        sendAsync("offer", callId, remote) { core.sendCallOffer(it.aci, callId.longValue(), video, opaque, target(device, broadcast)) }
    }

    override fun onSendAnswer(callId: CallId, remote: Remote?, device: Int?, broadcast: Boolean?, opaque: ByteArray) {
        sendAsync("answer", callId, remote) { core.sendCallAnswer(it.aci, callId.longValue(), opaque, target(device, broadcast)) }
    }

    override fun onSendIceCandidates(callId: CallId, remote: Remote?, device: Int?, broadcast: Boolean?, candidates: MutableList<ByteArray>) {
        val copy = candidates.toList()
        sendAsync("ice(${copy.size})", callId, remote) { core.sendCallIceUpdates(it.aci, callId.longValue(), copy, target(device, broadcast)) }
    }

    override fun onSendHangup(callId: CallId, remote: Remote?, device: Int?, broadcast: Boolean?, type: CallManager.HangupType?, deviceId: Int?) {
        val kind = when (type) {
            CallManager.HangupType.ACCEPTED -> FfiCallHangupKind.ACCEPTED
            CallManager.HangupType.DECLINED -> FfiCallHangupKind.DECLINED
            CallManager.HangupType.BUSY -> FfiCallHangupKind.BUSY
            CallManager.HangupType.NEED_PERMISSION -> FfiCallHangupKind.NEED_PERMISSION
            else -> FfiCallHangupKind.NORMAL
        }
        sendAsync("hangup($kind)", callId, remote) { core.sendCallHangup(it.aci, callId.longValue(), kind, deviceId ?: 0, target(device, broadcast)) }
    }

    override fun onSendBusy(callId: CallId, remote: Remote?, device: Int?, broadcast: Boolean?) {
        sendAsync("busy", callId, remote) { core.sendCallBusy(it.aci, callId.longValue(), target(device, broadcast)) }
    }

    override fun onSendCallMessage(recipient: UUID, message: ByteArray, urgency: CallManager.CallMessageUrgency) {
        val urgent = urgency == CallManager.CallMessageUrgency.HANDLE_IMMEDIATELY
        val aci = recipient.toString()
        val copy = message.copyOf()
        signalingExecutor.execute {
            try {
                core.sendCallOpaque(aci, copy, urgent)
            } catch (t: Throwable) {
                Log.w(TAG, "Sending opaque call message failed: ${t.javaClass.simpleName}")
            }
        }
    }

    override fun onSendCallMessageToGroup(
        groupId: ByteArray,
        message: ByteArray,
        urgency: CallManager.CallMessageUrgency,
        overrideRecipients: MutableList<UUID>,
    ) {
        val urgent = urgency == CallManager.CallMessageUrgency.HANDLE_IMMEDIATELY
        val gidCopy = groupId.copyOf()
        val msgCopy = message.copyOf()
        val overrides = overrideRecipients.map { it.toString() }
        signalingExecutor.execute {
            try {
                core.sendCallOpaqueToGroup(gidCopy, msgCopy, urgent, overrides)
            } catch (t: Throwable) {
                Log.w(TAG, "Sending group opaque call message failed: ${t.javaClass.simpleName}")
            }
        }
    }

    override fun onSendCallMessageToAdhocGroup(
        message: ByteArray,
        urgency: CallManager.CallMessageUrgency,
        expiration: Instant,
        recipients: MutableMap<UUID, ByteArray>,
    ) {
        if (recipients.isEmpty()) return
        val urgent = urgency == CallManager.CallMessageUrgency.HANDLE_IMMEDIATELY
        val msgCopy = message.copyOf()
        val acis = recipients.keys.map { it.toString() }
        signalingExecutor.execute {
            for (aci in acis) {
                try {
                    core.sendCallOpaque(aci, msgCopy, urgent)
                } catch (t: Throwable) {
                    Log.w(TAG, "Sending ad-hoc opaque call message failed: ${t.javaClass.simpleName}")
                }
            }
        }
    }

    override fun onSendHttpRequest(
        requestId: Long,
        url: String,
        method: CallManager.HttpMethod,
        headers: MutableList<HttpHeader>?,
        body: ByteArray?,
    ) {
        val headerList = headers?.map { FfiHttpHeader(it.name, it.value) }.orEmpty()
        val methodName = method.name
        val bodyCopy = body?.copyOf()
        httpExecutor.execute {
            try {
                val reply = core.sendSfuHttpRequest(url, methodName, headerList, bodyCopy)
                run("SFU HTTP response") { it.receivedHttpResponse(requestId, reply.status, reply.body) }
            } catch (t: Throwable) {
                Log.w(TAG, "SFU HTTP request failed: ${t.javaClass.simpleName}")
                run("SFU HTTP failure") { it.httpRequestFailed(requestId) }
            }
        }
    }

    override fun onGroupCallRingUpdate(
        groupId: ByteArray,
        ringId: Long,
        sender: UUID,
        update: CallManager.RingUpdate?,
    ) {
        val gidCopy = groupId.copyOf()
        executor.execute {
            Log.i(TAG, "Group call ring update: ${update?.name}")
            when (update) {
                CallManager.RingUpdate.REQUESTED -> {
                    val info = try { core.groupCallPeerForGroupId(gidCopy) } catch (_: Throwable) { null }
                    if (info == null || info.blocked) return@execute
                    reapStaleIdleState("groupRing")
                    if (isBusy()) {
                        if (pendingGroupRing?.ringId != ringId) {
                            try {
                                manager?.cancelGroupRing(gidCopy, ringId, CallManager.RingCancelReason.Busy)
                            } catch (_: Throwable) { }
                        }
                        peekGroupCall(info.threadId)
                        return@execute
                    }
                    pendingGroupRing = IncomingGroupRing(gidCopy, ringId, info.threadId, info.name)
                    update { CallState(CallPhase.Incoming, CallKind.Group, info.threadId, name = info.name) }
                    startRinging()
                    Notifier.incomingCall(context, info.threadId, info.name, isGroup = true)
                    peekGroupCall(info.threadId)
                }
                CallManager.RingUpdate.EXPIRED_REQUEST,
                CallManager.RingUpdate.ACCEPTED_ON_ANOTHER_DEVICE,
                CallManager.RingUpdate.DECLINED_ON_ANOTHER_DEVICE,
                CallManager.RingUpdate.BUSY_LOCALLY,
                CallManager.RingUpdate.BUSY_ON_ANOTHER_DEVICE,
                CallManager.RingUpdate.CANCELLED_BY_RINGER,
                -> {
                    if (pendingGroupRing?.ringId == ringId) {
                        pendingGroupRing = null
                        ended()
                    }
                }
                null -> Unit
            }
        }
    }

    private fun startRinging() {
        if (ringtone != null) return
        ringtone = CallRingtones.play(context, looping = true)
    }

    private fun startRingback() {
        if (ringback != null) return
        try {
            ringback = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70).apply {
                startTone(ToneGenerator.TONE_SUP_RINGTONE)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "No ringback tone: ${t.javaClass.simpleName}")
        }
    }

    private fun stopRinging() {
        try { ringtone?.stop() } catch (_: Throwable) { }
        ringtone = null
        try { ringback?.stopTone() } catch (_: Throwable) { }
        try { ringback?.release() } catch (_: Throwable) { }
        ringback = null
    }

    private object NoVideo : VideoSink { override fun onFrame(frame: org.webrtc.VideoFrame?) = Unit }

    private object NoCamera : CameraControl {
        // RingRTC requires a (disabled) video track in 1:1 offers so the outgoing SDP populates
        // video codec fields (`connection.rs:659`); returning true creates a disabled VideoTrack
        // without ever opening a camera or producing frames.
        override fun hasCapturer() = true
        override fun initCapturer(observer: CapturerObserver) = Unit
        override fun setEnabled(enabled: Boolean) = Unit
        override fun flip() = Unit
        override fun setOrientation(orientation: Int?) = Unit
    }

    private object EngineLog : org.signal.ringrtc.Log.Logger {
        private val uuidRegex = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val ipv4Regex = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")

        private fun sanitize(message: String?): String =
            (message ?: "").replace(uuidRegex, "<uuid>").replace(ipv4Regex, "<ip>").take(200)

        override fun v(tag: String?, message: String?, t: Throwable?) = Unit
        override fun d(tag: String?, message: String?, t: Throwable?) = Unit
        override fun i(tag: String?, message: String?, t: Throwable?) = Unit
        override fun w(tag: String?, message: String?, t: Throwable?) { Log.w(TAG, "engine warning in $tag: ${sanitize(message)}") }
        override fun e(tag: String?, message: String?, t: Throwable?) { Log.e(TAG, "engine error in $tag: ${sanitize(message)} ${t?.javaClass?.simpleName ?: ""}") }
    }

    private companion object {
        const val TAG = "StillCall"
        val ACTIVE_AUDIO_PHASES = setOf(
            CallPhase.Calling,
            CallPhase.Ringing,
            CallPhase.Connecting,
            CallPhase.WaitingApproval,
            CallPhase.Active,
        )
    }
}
