package com.kongeskog.still.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.produceState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.nav_bar.NavigationBarItemMMD
import com.mudita.mmd.components.nav_bar.NavigationBarMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldDefaultsMMD
import com.mudita.mmd.components.text_field.TextFieldMMD
import kotlinx.coroutines.delay

data class ThreadItem(val id: Long, val title: String, val snippet: String, val time: String, val unread: Int, val pinned: Boolean = false)

/** Top-level destinations in Still's bottom navigation bar, mirroring Signal's Messages / Calls split. */
enum class HomeTab { Messages, Calls }

/** Persistent Mudita MMD bottom navigation bar switching between Messages and Calls. */
@Composable
fun HomeBottomBar(selected: HomeTab, onSelect: (HomeTab) -> Unit) {
    NavigationBarMMD {
        NavigationBarItemMMD(
            selected = selected == HomeTab.Messages,
            onClick = { onSelect(HomeTab.Messages) },
            icon = {
                Icon(
                    if (selected == HomeTab.Messages) Icons.ChatFilled else Icons.Chat,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            },
            label = {
                TextMMD(
                    stringResource(R.string.messages),
                    fontWeight = if (selected == HomeTab.Messages) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                )
            },
        )
        NavigationBarItemMMD(
            selected = selected == HomeTab.Calls,
            onClick = { onSelect(HomeTab.Calls) },
            icon = {
                Icon(
                    if (selected == HomeTab.Calls) Icons.PhoneFilled else Icons.Phone,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            },
            label = {
                TextMMD(
                    stringResource(R.string.calls),
                    fontWeight = if (selected == HomeTab.Calls) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                )
            },
        )
    }
}

/** The conversation list, laid out like the list in Messages. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ConversationListScreen(
    threads: List<ThreadItem>, status: String?, onOpen: (Long) -> Unit, onNew: () -> Unit, onSettings: () -> Unit, onSearch: () -> Unit = {},
    /** Number of archived conversations; a row at the end of the list opens them. */
    archived: Int = 0, onArchived: () -> Unit = {},
    /** Set when this screen is itself the archive. */
    onBack: (() -> Unit)? = null,
    /** Optional tap action for actionable status bars (e.g. "Signed out by Signal. Link again."). */
    onStatusClick: (() -> Unit)? = null,
    /** Hoisted scroll state so switching tabs preserves the conversation list position. */
    listState: LazyListState = rememberLazyListState(),
    /** Optional bottom navigation bar shown on the top-level Messages tab. */
    bottomBar: (@Composable () -> Unit)? = null,
    /** A long press on a conversation: what can be done with it. */
    onLongPress: (Long) -> Unit = {},
) {
    val haptics = LocalHapticFeedback.current
    Screen(if (onBack != null) stringResource(R.string.archived) else "Still", onBack, actions = {
        if (onBack == null) {
            BarAction(Icons.Search, stringResource(R.string.search), onSearch)
            BarAction(Icons.Settings, stringResource(R.string.settings), onSettings)
            BarPrimary(Icons.ChatPlus, stringResource(R.string.new_message), onNew)
        }
    }) {
        Column(Modifier.weight(1f).fillMaxWidth()) {
            if (threads.isEmpty() && archived == 0) {
                // A new account's first screen: say why it is empty and where to start.
                TextMMD(stringResource(R.string.no_conversations_yet_tap_to_write_to_som), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
            }
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                items(threads.size, key = { threads[it].id }) { i ->
                    val thread = threads[i]
                    val unread = thread.unread > 0
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .height(72.dp)
                            .combinedClickable(
                                onClick = { onOpen(thread.id) },
                                onLongClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onLongPress(thread.id)
                                },
                            )
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextMMD(
                                thread.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(8.dp))
                            // Unread is a solid dot and a bold preview, never a colour.
                            if (unread) Box(Modifier.padding(end = 6.dp).size(10.dp).background(Color.Black, CircleShape))
                            TextMMD(thread.time, style = MaterialTheme.typography.bodySmall)
                        }
                        TextMMD(
                            thread.snippet, style = MaterialTheme.typography.bodyMedium, fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // Pinned conversations come first; a solid rule closes them off from the rest.
                    if (thread.pinned && threads.getOrNull(i + 1)?.pinned == false) {
                        HorizontalDividerMMD(Modifier.padding(horizontal = 16.dp), thickness = 1.dp)
                    } else {
                        DottedDivider()
                    }
                }
                if (archived > 0) item(key = "archived") { NavRow(stringResource(R.string.archived), "$archived", onArchived) }
            }
        }
        if (status != null) {
            HorizontalDividerMMD()
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (onStatusClick != null) Modifier.clickable(onClick = onStatusClick) else Modifier)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextMMD(status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (onStatusClick != null) Icon(Icons.Chevron, null, Modifier.size(20.dp))
            }
        }
        bottomBar?.invoke()
    }
}

data class BubbleItem(
    val id: Long, val outgoing: Boolean, val sender: String?, val body: String, val footer: String,
    /** Set on a message that was not sent; a tap then tries again. */
    val failed: Boolean = false,
    /** "Author: text" of the message replied to. */
    val quote: String? = null,
    val reactions: String? = null,
    val attachments: List<AttachmentItem> = emptyList(),
    /** A centred line with no bubble: a date, a missed call, a group change. */
    val system: Boolean = false,
    /** True when this bubble continues a burst from the same sender right above it. */
    val groupedWithPrev: Boolean = false,
    /** True when the next bubble continues this same-sender burst right below it. */
    val groupedWithNext: Boolean = false,
    /** Set when the message text contains a Signal Call Link URL; renders a bordered "Join call" button. */
    val callLinkUrl: String? = null,
    /** True when the user is currently in the call for [callLinkUrl]; labels the button "Return to call". */
    val callLinkActive: Boolean = false,
)

enum class AttachmentType { Photo, Voice, File }

/** A file on a message. [path] is null until it is on this phone. */
data class AttachmentItem(val id: Long, val type: AttachmentType, val path: String?, val label: String)

/** Playback position and total duration for a voice note attachment. */
data class VoiceProgress(val positionMs: Int, val durationMs: Int)

/** Metadata for the voice note shown in the fixed top [VoicePlayerBar]. */
data class ActiveVoiceNote(
    val attachmentId: Long,
    val threadId: Long,
    val title: String,
    val path: String,
)

/** Voice note playback state shared across conversations and the pinned [VoicePlayerBar]. */
data class VoicePlaybackUi(
    /** The attachment actively playing right now, or null when idle or paused. */
    val playingId: Long? = null,
    /** The voice note shown in the fixed top bar (while playing or paused), or null. */
    val active: ActiveVoiceNote? = null,
    /** Playback speed multiplier (0.5f, 1f, 1.5f, or 2f). */
    val speed: Float = 1f,
    /** Current or saved playback progress keyed by attachment id. */
    val progress: Map<Long, VoiceProgress> = emptyMap(),
)

/** The voice note being recorded: its length so far, such as "0:05". */
data class RecordingUi(val elapsed: String)

/** A conversation in the style of Mudita's Messages app. [onSend] is null where writing is not allowed. */
@Composable
fun ConversationScreen(
    title: String,
    label: String?,
    messages: List<BubbleItem>,
    showSenders: Boolean,
    largeText: Boolean,
    enterSends: Boolean,
    /** "Author: text" of the message being replied to, shown above the composer. */
    replyingTo: String?,
    onCancelReply: () -> Unit,
    /** The text of the sent message being edited; it fills the composer. */
    editing: String? = null,
    onCancelEdit: () -> Unit = {},
    /** Set while older messages exist that are not shown. */
    onLoadEarlier: (() -> Unit)? = null,
    onBack: () -> Unit,
    onDetails: () -> Unit,
    onMessage: (Long) -> Unit,
    onRetry: (Long) -> Unit,
    onTyping: (Boolean) -> Unit,
    /** Voice note playback state (playing/paused attachment, speed, saved positions). */
    voicePlayback: VoicePlaybackUi = VoicePlaybackUi(),
    onVoiceSpeed: () -> Unit = {},
    onVoiceSeek: (Long, Int, Int) -> Unit = { _, _, _ -> },
    onAttachment: (Long) -> Unit = {},
    onAttach: () -> Unit = {},
    recording: RecordingUi? = null,
    onRecord: () -> Unit = {},
    onRecordCancel: () -> Unit = {},
    onRecordSend: () -> Unit = {},
    /** Set where a voice call can be placed (1:1 or group chat). */
    onCall: (() -> Unit)? = null,
    /** Number of people currently in an active group voice call; shows a static Join banner when > 0. */
    activeGroupCallCount: Int = 0,
    onJoinGroupCall: (() -> Unit)? = null,
    /** Invoked when the user taps the explicit "Join call" button on a Signal Call Link message. */
    onOpenCallLink: ((String) -> Unit)? = null,
    /** Stable identity for composer draft/typing state (defaults to [title]). */
    conversationKey: Any = title,
    onSend: ((String) -> Unit)?,
) {
    // Bottom-anchored LazyColumn (`reverseLayout = true`): index 0 is always the newest message,
    // so opening a conversation starts at the exact bottom on Frame 1, async photos grow upward
    // without pushing newer messages off-screen, keyboard resize stays pinned to the bottom, and
    // loading earlier messages appends above without jumping scroll position.
    val list = remember(conversationKey) { LazyListState(firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 0) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    // A tap on the messages closes the keyboard; a drag still scrolls.
    val dismissKeyboard = {
        keyboard?.hide()
        focus.clearFocus()
    }
    val tapToDismiss = Modifier.pointerInput(Unit) {
        detectTapGestures { dismissKeyboard() }
    }
    val newestId = messages.lastOrNull()?.id
    var seenNewestId by remember(conversationKey) { mutableStateOf(newestId) }
    LaunchedEffect(conversationKey, newestId) {
        if (newestId != null && newestId != seenNewestId) {
            seenNewestId = newestId
            list.scrollToItem(0)
        }
    }

    Screen(title, onBack, label, onTitle = onDetails, showVoiceBar = false, actions = {
        if (onCall != null) BarAction(Icons.Phone, stringResource(R.string.call), onCall)
        BarAction(Icons.More, stringResource(R.string.details), onDetails)
    }) {
        val topBanner = LocalVoicePlayerBar.current
        val showGroupCallBanner = activeGroupCallCount > 0 && onJoinGroupCall != null
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (messages.isEmpty()) {
                Spacer(Modifier.fillMaxSize().then(tapToDismiss))
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().then(tapToDismiss),
                    state = list,
                    reverseLayout = true,
                    contentPadding = PaddingValues(12.dp, 12.dp),
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    items(messages.size, key = { revIndex -> messages[messages.lastIndex - revIndex].id }) { revIndex ->
                        val index = messages.lastIndex - revIndex
                        val item = messages[index]
                        val topGap = when {
                            index == 0 -> 0.dp
                            item.groupedWithPrev -> 4.dp
                            else -> 16.dp
                        }
                        Bubble(
                            item, showSenders, largeText, voicePlayback, topGap,
                            onMessage, onRetry, onAttachment, onOpenCallLink, onVoiceSpeed, onVoiceSeek, dismissKeyboard,
                        )
                    }
                    if (onLoadEarlier != null) {
                        item(key = "earlier") {
                            Box(Modifier.fillMaxWidth().height(48.dp).clickable(onClick = onLoadEarlier), contentAlignment = Alignment.Center) {
                                TextMMD(stringResource(R.string.load_earlier), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
            if (topBanner != null || showGroupCallBanner) {
                // Overlay active call, voice player, and group call join banners at the top of the
                // message viewport so async peeks and playback/call transitions never shift messages.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Color.White)
                        .pointerInput(Unit) { detectTapGestures {} },
                ) {
                    topBanner?.invoke()
                    if (showGroupCallBanner) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .clickable(onClick = onJoinGroupCall!!)
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Phone, null, Modifier.size(22.dp))
                            Spacer(Modifier.width(10.dp))
                            TextMMD(
                                stringResource(R.string.group_call_active, activeGroupCallCount),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(8.dp))
                            Box(
                                Modifier
                                    .border(2.dp, Color.Black, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                TextMMD(stringResource(R.string.join), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                            }
                        }
                        HorizontalDividerMMD(thickness = 2.dp)
                    }
                }
            }
        }
        HorizontalDividerMMD()
        if (onSend == null) {
            Box(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                TextMMD(stringResource(R.string.sending_is_off_in_settings), style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            val banner = if (editing != null) stringResource(R.string.editing) else replyingTo
            if (banner != null) {
                Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(2.dp).height(28.dp).background(Color.Black))
                    TextMMD(banner, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BarAction(Icons.Close, stringResource(R.string.cancel), if (editing != null) onCancelEdit else onCancelReply)
                }
            }
            if (recording != null) {
                // Recording takes the composer's place; only the digits change while it runs.
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextMMD(stringResource(R.string.recording, recording.elapsed), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    SquareButton(Icons.Close, stringResource(R.string.discard), onRecordCancel)
                    SquareButton(Icons.Send, stringResource(R.string.send_voice_note), onRecordSend)
                }
            } else {
                Composer(conversationKey, editing, enterSends, onTyping, onAttach, onRecord, onSend)
            }
        }
        HorizontalDividerMMD()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    item: BubbleItem, showSender: Boolean, largeText: Boolean, voicePlayback: VoicePlaybackUi,
    topGap: androidx.compose.ui.unit.Dp,
    onMessage: (Long) -> Unit, onRetry: (Long) -> Unit, onAttachment: (Long) -> Unit,
    onOpenCallLink: ((String) -> Unit)?,
    onVoiceSpeed: () -> Unit, onVoiceSeek: (Long, Int, Int) -> Unit,
    onDismissKeyboard: () -> Unit,
) {
    val style = if (largeText) MaterialTheme.typography.titleLarge.copy(lineHeight = 30.sp, fontWeight = FontWeight.Normal)
    else MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp, letterSpacing = 0.2.sp)
    if (item.system) {
        Box(Modifier.fillMaxWidth().padding(top = topGap), contentAlignment = Alignment.Center) {
            TextMMD(item.body, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
        }
        return
    }
    val haptics = LocalHapticFeedback.current
    val openMessage = {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        onMessage(item.id)
    }
    val shape = if (item.outgoing) {
        RoundedCornerShape(
            topStart = 12.dp,
            topEnd = if (item.groupedWithPrev) 4.dp else 12.dp,
            bottomEnd = when {
                item.groupedWithNext -> 4.dp
                item.groupedWithPrev -> 12.dp
                else -> 0.dp
            },
            bottomStart = 12.dp,
        )
    } else {
        RoundedCornerShape(
            topStart = if (item.groupedWithPrev) 4.dp else 12.dp,
            topEnd = 12.dp,
            bottomEnd = 12.dp,
            bottomStart = if (item.groupedWithNext) 4.dp else 12.dp,
        )
    }
    Column(
        Modifier.fillMaxWidth().padding(
            top = topGap,
            start = if (item.outgoing) 30.dp else 0.dp,
            end = if (item.outgoing) 0.dp else 30.dp,
        ),
        horizontalAlignment = if (item.outgoing) Alignment.End else Alignment.Start,
    ) {
        if (showSender && !item.outgoing && item.sender != null && !item.groupedWithPrev) {
            TextMMD(item.sender, Modifier.padding(start = 4.dp, bottom = 4.dp), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
        }
        // Direction is carried by border weight and corner, never by fill.
        // Long-press anywhere on a bubble (text, photo, voice note, or file) vibrates and opens message actions.
        Column(
            Modifier
                .border(if (item.outgoing) 2.dp else 1.dp, Color.Black, shape)
                .combinedClickable(onClick = onDismissKeyboard, onLongClick = openMessage)
                .padding(10.dp, 8.dp),
        ) {
            if (item.quote != null) {
                Row(Modifier.padding(bottom = 6.dp).height(IntrinsicSize.Min)) {
                    Box(Modifier.width(2.dp).fillMaxHeight().background(Color.Black))
                    TextMMD(item.quote, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            item.attachments.forEach { file ->
                if (file.type == AttachmentType.Photo && file.path != null) {
                    BubbleImage(file.path, onClick = { onAttachment(file.id) }, onLongClick = openMessage)
                } else if (file.type == AttachmentType.Voice && file.path != null) {
                    VoiceNoteAttachment(
                        file = file,
                        voicePlayback = voicePlayback,
                        onPlayPause = { onAttachment(file.id) },
                        onSpeed = onVoiceSpeed,
                        onSeek = { targetMs, durationMs -> onVoiceSeek(file.id, targetMs, durationMs) },
                        onLongClick = openMessage,
                    )
                } else {
                    Row(
                        Modifier
                            .heightIn(min = 48.dp)
                            .combinedClickable(onClick = { onAttachment(file.id) }, onLongClick = openMessage),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val icon = when (file.type) {
                            AttachmentType.Voice -> Icons.Play
                            AttachmentType.Photo -> Icons.Attach
                            AttachmentType.File -> Icons.File
                        }
                        Icon(icon, null, Modifier.size(28.dp))
                        TextMMD(file.label, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (item.body.isNotEmpty()) TextMMD(item.body, style = style)
            if (item.callLinkUrl != null && onOpenCallLink != null) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .border(2.dp, Color.Black, RoundedCornerShape(8.dp))
                        .combinedClickable(onClick = { onOpenCallLink(item.callLinkUrl) }, onLongClick = openMessage)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Phone, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    TextMMD(
                        stringResource(if (item.callLinkActive) R.string.return_to_call else R.string.join_call),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        if (item.reactions != null) {
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier
                    .border(1.dp, Color.Black, RoundedCornerShape(12.dp))
                    .combinedClickable(onClick = onDismissKeyboard, onLongClick = openMessage)
                    .padding(8.dp, 2.dp),
            ) {
                TextMMD(item.reactions, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (item.footer.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            if (item.failed) {
                Box(Modifier.height(48.dp).clickable { onRetry(item.id) }.padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                    TextMMD(item.footer, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                }
            } else {
                TextMMD(item.footer, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Composer(
    conversation: Any, editing: String?, enterSends: Boolean, onTyping: (Boolean) -> Unit,
    onAttach: () -> Unit, onRecord: () -> Unit, onSend: (String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var draft by remember(conversation) { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    // A newly opened conversation shows a blinking cursor like Messages. It is drawn, not real
    // focus, because real focus always raises the keyboard. Gone after a send.
    var justOpened by remember(conversation) { mutableStateOf(true) }
    var typing by remember(conversation) { mutableStateOf(false) }
    // Starting an edit puts the old text in the field; leaving it empties the field again.
    LaunchedEffect(editing) { draft = editing.orEmpty() }
    val send = {
        if (draft.isNotBlank()) {
            onSend(draft.trim())
            draft = ""
            typing = false
            justOpened = false
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarAction(Icons.Attach, stringResource(R.string.photo), onAttach)
        // Pulled left: the field's own 16dp inset on top of the button's margin left the cursor adrift.
        Box(Modifier.weight(1f).offset(x = (-10).dp), contentAlignment = Alignment.CenterStart) {
            TextFieldMMD(
                value = draft,
                onValueChange = {
                    draft = it
                    // One "started" per burst of typing, one "stopped" when the field empties.
                    if (it.isNotEmpty() != typing) {
                        typing = it.isNotEmpty()
                        onTyping(typing)
                    }
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
                textStyle = MaterialTheme.typography.bodyLarge,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = if (enterSends) ImeAction.Send else ImeAction.Default,
                ),
                keyboardActions = KeyboardActions(onSend = { send() }),
                maxLines = 4,
                // Borderless, like Messages: the rules above and below already bound the composer.
                colors = TextFieldDefaultsMMD.colors(focusedIndicatorColor = Color.White, unfocusedIndicatorColor = Color.White),
            )
            if (justOpened && !focused && draft.isEmpty()) DrawnCursor()
        }
        // An empty field offers a voice note instead, as Signal does.
        if (draft.isEmpty()) SquareButton(Icons.Mic, stringResource(R.string.record_voice_note), onRecord) else SquareButton(Icons.Send, stringResource(R.string.send), send)
    }
}

/** A photo inside a bubble, decoded small off the main thread. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BubbleImage(path: String, onClick: () -> Unit, onLongClick: () -> Unit) {
    val image by produceState<ImageBitmap?>(null, path) { value = withContext(Dispatchers.IO) { decode(path, 480) } }
    val bitmap = image
    if (bitmap == null) {
        Box(Modifier.size(200.dp, 120.dp).combinedClickable(onClick = onClick, onLongClick = onLongClick))
    } else {
        Image(
            bitmap, stringResource(R.string.photo),
            Modifier
                .padding(bottom = 4.dp)
                .widthIn(max = 260.dp)
                .heightIn(max = 320.dp)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick),
            contentScale = ContentScale.Fit,
        )
    }
}

/** Optional hooks allowing the app layer to decrypt encrypted `.stla` media directly in RAM. */
object AttachmentMedia {
    @Volatile
    var readBytes: ((String) -> ByteArray?)? = null

    /** Optional hook to read audio duration (ms) for a local/vaulted voice note path. */
    @Volatile
    var probeDurationMs: ((String) -> Int?)? = null

    private val durationCache = ConcurrentHashMap<String, Int>()

    fun cachedDurationMs(path: String?): Int? = path?.let { durationCache[it] }

    fun loadDurationMs(path: String): Int? {
        durationCache[path]?.let { return it }
        val probed = probeDurationMs?.invoke(path)?.takeIf { it > 0 } ?: return null
        durationCache[path] = probed
        return probed
    }
}

/** Decodes a picture no larger than about [maxSide] pixels on its longer side. */
fun decode(path: String, maxSide: Int): ImageBitmap? = try {
    val loader = AttachmentMedia.readBytes
    if (loader != null && path.endsWith(".stla")) {
        val bytes = loader(path) ?: return null
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        } finally {
            bytes.fill(0)
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }
} catch (_: Throwable) {
    null
}

/** One photo, as large as the screen allows, with an optional top-bar save action. */
@Composable
fun PhotoScreen(
    path: String,
    onBack: () -> Unit,
    saveStatus: String? = null,
    saved: Boolean = false,
    onSave: (() -> Unit)? = null,
) {
    val image by produceState<ImageBitmap?>(null, path) { value = withContext(Dispatchers.IO) { decode(path, 1200) } }
    Screen(
        title = stringResource(R.string.photo),
        onBack = onBack,
        label = saveStatus,
        actions = {
            if (onSave != null) {
                BarAction(
                    icon = if (saved) Icons.Check else Icons.Download,
                    label = stringResource(R.string.save_photo),
                    onClick = onSave,
                )
            }
        },
    ) {
        image?.let { Image(it, stringResource(R.string.photo), Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

/**
 * Voice note bubble content: always rendered in full player layout (Play/Pause, remaining MM:SS,
 * monochrome 1×/1.5×/2×/0.5× speed pill, and tappable E Ink seek bar) so playback never shifts layout.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VoiceNoteAttachment(
    file: AttachmentItem,
    voicePlayback: VoicePlaybackUi,
    onPlayPause: () -> Unit,
    onSpeed: () -> Unit,
    onSeek: (Int, Int) -> Unit,
    onLongClick: () -> Unit,
) {
    val isPlaying = voicePlayback.playingId == file.id
    val progress = voicePlayback.progress[file.id]
    val probedDuration by produceState(initialValue = AttachmentMedia.cachedDurationMs(file.path), file.path) {
        val p = file.path
        if (value == null && p != null) {
            value = withContext(Dispatchers.IO) { AttachmentMedia.loadDurationMs(p) }
        }
    }
    val durationMs = progress?.durationMs?.takeIf { it > 0 } ?: probedDuration ?: 0
    val positionMs = progress?.positionMs ?: 0

    val timeLabel = when {
        durationMs > 0 -> formatVoiceRemaining(positionMs, durationMs)
        else -> file.label
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .combinedClickable(onClick = onPlayPause, onLongClick = onLongClick),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (isPlaying) Icons.Pause else Icons.Play,
                    stringResource(if (isPlaying) R.string.pause else R.string.play),
                    Modifier.size(28.dp),
                )
                TextMMD(
                    timeLabel,
                    Modifier.padding(start = 8.dp, end = 8.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            VoiceSpeedChip(
                speed = voicePlayback.speed,
                onClick = onSpeed,
                onLongClick = onLongClick,
            )
        }
        VoiceProgressBar(
            positionMs = positionMs,
            durationMs = durationMs,
            onSeek = { targetMs -> onSeek(targetMs, durationMs) },
            onLongClick = onLongClick,
        )
    }
}

/** Monochrome 1×/1.5×/2×/0.5× playback speed toggle shared by voice bubbles and [VoicePlayerBar]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VoiceSpeedChip(
    speed: Float,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val speedLabel = formatPlaybackSpeed(speed)
    val speedActive = abs(speed - 1f) > 0.05f
    val speedDescription = "${stringResource(R.string.playback_speed)} $speedLabel"
    Box(
        Modifier
            .sizeIn(minWidth = 52.dp, minHeight = 48.dp)
            .semantics { contentDescription = speedDescription }
            .then(
                if (onLongClick != null) Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                else Modifier.clickable(onClick = onClick),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .widthIn(min = 50.dp)
                .height(34.dp)
                .then(
                    if (speedActive) Modifier.background(Color.Black, RoundedCornerShape(8.dp))
                    else Modifier.border(1.5.dp, Color.Black, RoundedCornerShape(8.dp)),
                )
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            TextMMD(
                speedLabel,
                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                color = if (speedActive) Color.White else Color.Black,
                maxLines = 1,
            )
        }
    }
}

/**
 * Slim fixed top bar shown while a voice note is playing or paused, styled like [ActiveCallBar].
 * Lets the user scroll or navigate across screens while controlling playback and speed.
 */
@Composable
fun VoicePlayerBar(
    title: String,
    positionMs: Int,
    durationMs: Int,
    playing: Boolean,
    speed: Float,
    onTogglePlay: () -> Unit,
    onSpeed: () -> Unit,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
) {
    val timeLabel = when {
        durationMs > 0 -> formatVoiceRemaining(positionMs, durationMs)
        else -> stringResource(R.string.voice_note)
    }
    Column(Modifier.fillMaxWidth().background(Color.White).pointerInput(Unit) { detectTapGestures {} }) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(48.dp).clickable(onClick = onTogglePlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (playing) Icons.Pause else Icons.Play,
                    stringResource(if (playing) R.string.pause else R.string.play),
                    Modifier.size(26.dp),
                )
            }
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(onClick = onOpen)
                    .padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                TextMMD(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextMMD(
                    timeLabel,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
            }
            VoiceSpeedChip(speed = speed, onClick = onSpeed)
            Box(
                Modifier.size(48.dp).clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Close, stringResource(R.string.close), Modifier.size(24.dp))
            }
        }
        HorizontalDividerMMD(thickness = 2.dp)
    }
}

/** High-contrast E Ink seek bar: solid black elapsed track, dotted remaining track, tap to seek. */
@Composable
private fun VoiceProgressBar(
    positionMs: Int,
    durationMs: Int,
    onSeek: (Int) -> Unit,
    onLongClick: () -> Unit,
) {
    val currentDuration by rememberUpdatedState(durationMs)
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    Box(
        Modifier
            .fillMaxWidth()
            .height(32.dp)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { offset ->
                        val dur = currentDuration
                        if (dur <= 0) return@detectTapGestures
                        val pad = 6.dp.toPx()
                        val track = (size.width - 2f * pad).coerceAtLeast(1f)
                        val ratio = ((offset.x - pad) / track).coerceIn(0f, 1f)
                        currentOnSeek((ratio * dur).toInt())
                    },
                    onLongPress = { currentOnLongClick() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val pad = 6.dp.toPx()
            val y = size.height / 2f
            val startX = pad
            val endX = (size.width - pad).coerceAtLeast(startX)
            val currentX = startX + (endX - startX) * fraction
            if (currentX < endX) {
                drawLine(
                    color = Color.Black,
                    start = Offset(currentX, y),
                    end = Offset(endX, y),
                    strokeWidth = 2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())),
                )
            }
            if (currentX > startX) {
                drawLine(
                    color = Color.Black,
                    start = Offset(startX, y),
                    end = Offset(currentX, y),
                    strokeWidth = 4.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
            drawCircle(color = Color.Black, radius = 6.dp.toPx(), center = Offset(currentX, y))
        }
    }
}

internal fun formatVoiceRemaining(positionMs: Int, durationMs: Int): String {
    val totalSec = (durationMs / 1000).coerceAtLeast(if (durationMs > 0) 1 else 0)
    val elapsedSec = (positionMs / 1000).coerceAtLeast(0)
    val remainingSec = (totalSec - elapsedSec).coerceAtLeast(0)
    val hours = remainingSec / 3600
    val minutes = (remainingSec % 3600) / 60
    val seconds = remainingSec % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(minutes, seconds)
}

internal fun formatPlaybackSpeed(speed: Float): String = when {
    speed >= 1.9f -> "2×"
    speed >= 1.4f -> "1.5×"
    speed <= 0.6f -> "0.5×"
    else -> "1×"
}

/** Matches the text field's own cursor. Takes no touches, so a tap reaches the field below. */
@Composable
private fun DrawnCursor() {
    var on by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            on = !on
        }
    }
    if (on) Box(Modifier.padding(start = 16.dp).size(2.dp, 25.dp).background(Color.Black))
}

data class MessageActionsUi(
    val body: String, val sent: String, val status: String?, val own: Boolean,
    val canWrite: Boolean = true,
    /** Our own text, recent enough that Signal still lets it be changed. */
    val canEdit: Boolean = false,
    /** True when the message has text that can be copied to the clipboard. */
    val canCopy: Boolean = true,
    /** Label for downloading or saving attachments on this message, or null if none. */
    val saveLabel: String? = null,
    /** Status shown under the save/download action while in progress or once complete. */
    val saveStatus: String? = null,
    /** True once the message's attachments have been saved to storage. */
    val saved: Boolean = false,
)

/** What can be done with one message. A full screen, not a pop-up: overlays ghost on this display. */
@Composable
fun MessageScreen(
    state: MessageActionsUi,
    onBack: () -> Unit,
    onReact: (String) -> Unit,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    onCopy: () -> Unit,
    onDeleteForMe: () -> Unit,
    onDeleteForEveryone: () -> Unit,
    onSaveAttachment: () -> Unit = {},
) {
    Screen(stringResource(R.string.message), onBack, label = listOfNotNull(state.sent, state.status).joinToString(" · ")) {
        TextMMD(state.body, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
        HorizontalDividerMMD(thickness = 1.dp)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (state.canWrite) {
                Row(Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("👍", "❤️", "😂", "😮", "😢", "🙏").forEach { emoji ->
                        Box(Modifier.weight(1f).fillMaxHeight().clickable { onReact(emoji) }, contentAlignment = Alignment.Center) {
                            TextMMD(emoji, style = MaterialTheme.typography.headlineLarge)
                        }
                    }
                }
                DottedDivider()
                ListRow(stringResource(R.string.reply), onClick = onReply) { Icon(Icons.Reply, null, Modifier.size(24.dp)) }
            }
            if (state.saveLabel != null) {
                ListRow(state.saveLabel, detail = state.saveStatus, onClick = onSaveAttachment) {
                    Icon(if (state.saved) Icons.Check else Icons.Download, null, Modifier.size(24.dp))
                }
            }
            if (state.canEdit) ListRow(stringResource(R.string.edit), onClick = onEdit)
            if (state.canCopy) ListRow(stringResource(R.string.copy), onClick = onCopy)
            ListRow(stringResource(R.string.delete_for_me), onClick = onDeleteForMe)
            if (state.own && state.canWrite) ListRow(stringResource(R.string.delete_for_everyone), onClick = onDeleteForEveryone)
        }
    }
}

data class ChatActionsUi(val title: String, val unread: Boolean, val pinned: Boolean, val archived: Boolean)

/**
 * What can be done with a conversation from the list, as Signal offers on a long press. A full
 * screen, not a pop-up: overlays ghost on this display. In the archive, as in Signal, only taking
 * it out and deleting are offered.
 */
@Composable
fun ChatActionsScreen(
    state: ChatActionsUi, onBack: () -> Unit,
    onRead: (Boolean) -> Unit, onPin: (Boolean) -> Unit, onArchive: (Boolean) -> Unit, onDelete: () -> Unit,
) {
    var deleting by remember { mutableStateOf(false) }
    Screen(state.title, onBack) {
        if (!state.archived) {
            ListRow(stringResource(if (state.unread) R.string.mark_read else R.string.mark_unread), onClick = { onRead(state.unread) })
            ListRow(stringResource(if (state.pinned) R.string.unpin_chat else R.string.pin_chat), onClick = { onPin(!state.pinned) })
        }
        ListRow(stringResource(if (state.archived) R.string.unarchive else R.string.archive), onClick = { onArchive(!state.archived) })
        ListRow(stringResource(if (deleting) R.string.tap_again_to_delete else R.string.delete), onClick = { if (deleting) onDelete() else deleting = true })
    }
}


enum class CallAudioKindUi { Earpiece, Speaker, Bluetooth, Wired }

/** One selectable audio output endpoint shown on [CallAudioScreen]. */
data class CallAudioOption(val id: Int, val kind: CallAudioKindUi, val label: String)

/** One remote participant connected in a group or call-link voice call. */
data class CallParticipantUi(val aci: String, val demuxId: Long, val name: String, val muted: Boolean)

/** One person waiting for host approval to join a call link. */
data class PendingApprovalUi(val aci: String, val name: String)

data class CallUi(
    val name: String,
    val status: String,
    val incoming: Boolean,
    val muted: Boolean,
    val audioKind: CallAudioKindUi = CallAudioKindUi.Earpiece,
    val audioLabel: String = "",
    /** True when Bluetooth or wired headphones are connected in addition to phone and speaker. */
    val hasMultipleAudio: Boolean = false,
    val subtitle: String = "Signal",
    /** True for group voice calls and call links; renders static participant roster & optional host bar. */
    val isMultiParty: Boolean = false,
    val isHost: Boolean = false,
    val participants: List<CallParticipantUi> = emptyList(),
    val pendingApprovals: List<PendingApprovalUi> = emptyList(),
    val waitingForApproval: Boolean = false,
)

/**
 * A voice call (1:1, group, or call link), laid out like the Kompakt's own phone call screens:
 * status and name at the top, optional static participant list for multi-party calls, round buttons
 * with a label under each, and the lowered handset at the bottom. Only the timer changes while a call runs.
 */
@Composable
fun CallScreen(
    state: CallUi,
    onAnswer: () -> Unit,
    onEnd: () -> Unit,
    onMute: (Boolean) -> Unit,
    onAudio: () -> Unit,
    /** Minimizes the call screen so the user can browse messages while staying on the call. */
    onMinimize: (() -> Unit)? = null,
    onApproveUser: (String) -> Unit = {},
    onDenyUser: (String) -> Unit = {},
    onRemoveParticipant: ((Long) -> Unit)? = null,
) {
    val audioIcon = when {
        !state.hasMultipleAudio -> Icons.Speaker
        state.audioKind == CallAudioKindUi.Bluetooth -> Icons.Bluetooth
        state.audioKind == CallAudioKindUi.Wired -> Icons.Headset
        state.audioKind == CallAudioKindUi.Speaker -> Icons.Speaker
        else -> Icons.Phone
    }
    val audioLabel = when {
        !state.hasMultipleAudio -> stringResource(R.string.speaker)
        state.audioLabel.isNotBlank() -> state.audioLabel
        state.audioKind == CallAudioKindUi.Bluetooth -> stringResource(R.string.bluetooth)
        state.audioKind == CallAudioKindUi.Wired -> stringResource(R.string.headset)
        state.audioKind == CallAudioKindUi.Speaker -> stringResource(R.string.speaker)
        else -> stringResource(R.string.phone_earpiece)
    }
    val audioFilled = if (state.hasMultipleAudio) state.audioKind != CallAudioKindUi.Earpiece else state.audioKind == CallAudioKindUi.Speaker
    val audioOutlined = state.hasMultipleAudio && state.audioKind == CallAudioKindUi.Earpiece

    if (state.isMultiParty && !state.incoming) {
        // Compact header + single-row bottom controls so the participant roster and host approval bar
        // have generous room on Kompakt's 480x800 E-Ink screen.
        Column(Modifier.fillMaxSize().background(Color.White)) {
            Row(
                Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onMinimize != null) {
                    BarAction(Icons.Back, stringResource(R.string.back), onMinimize)
                    Spacer(Modifier.width(4.dp))
                } else {
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    val headerMeta = if (!state.waitingForApproval && state.participants.isNotEmpty()) {
                        "${state.status} · ${stringResource(R.string.in_call_count, state.participants.size + 1)}"
                    } else {
                        "${state.status} · ${state.subtitle}"
                    }
                    TextMMD(
                        headerMeta,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextMMD(
                        state.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            HorizontalDividerMMD()

            if (state.isHost && state.pendingApprovals.isNotEmpty()) {
                val pending = state.pendingApprovals.first()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .border(2.dp, Color.Black, RoundedCornerShape(10.dp))
                        .padding(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextMMD(
                            stringResource(R.string.wants_to_join, pending.name),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (state.pendingApprovals.size > 1) {
                            Spacer(Modifier.width(8.dp))
                            TextMMD(
                                stringResource(R.string.request_counter, 1, state.pendingApprovals.size),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SecondaryButton(
                            stringResource(R.string.deny),
                            Modifier.weight(1f),
                            onClick = { onDenyUser(pending.aci) },
                        )
                        PrimaryButton(
                            stringResource(R.string.allow),
                            Modifier.weight(1f),
                            onClick = { onApproveUser(pending.aci) },
                        )
                    }
                }
                HorizontalDividerMMD(thickness = 1.dp)
            }

            var confirmingRemove by remember { mutableStateOf<Long?>(null) }
            LaunchedEffect(state.participants) {
                val target = confirmingRemove
                if (target != null && state.participants.none { it.demuxId == target }) {
                    confirmingRemove = null
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                if (state.waitingForApproval) {
                    item(key = "waiting_approval") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 28.dp)) {
                            TextMMD(
                                stringResource(R.string.waiting_for_approval_title),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(8.dp))
                            TextMMD(
                                stringResource(R.string.waiting_for_approval_body),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                } else if (state.participants.isEmpty()) {
                    item(key = "alone") {
                        TextMMD(
                            stringResource(R.string.call_only_you),
                            Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                } else {
                    item(key = "self") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextMMD(
                                stringResource(if (state.isHost) R.string.you_host_label else R.string.you_label),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (state.muted) {
                                Spacer(Modifier.width(8.dp))
                                Icon(Icons.MicOff, stringResource(R.string.mute), Modifier.size(22.dp))
                            }
                        }
                        DottedDivider()
                    }
                    items(state.participants.size, key = { state.participants[it].demuxId }) { i ->
                        val p = state.participants[i]
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextMMD(
                                p.name,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (p.muted) {
                                Spacer(Modifier.width(8.dp))
                                Icon(Icons.MicOff, stringResource(R.string.mute), Modifier.size(22.dp))
                            }
                            if (state.isHost && onRemoveParticipant != null) {
                                Spacer(Modifier.width(10.dp))
                                val confirming = confirmingRemove == p.demuxId
                                Box(
                                    Modifier
                                        .heightIn(min = 48.dp)
                                        .then(
                                            if (confirming) Modifier.background(Color.Black, RoundedCornerShape(8.dp))
                                            else Modifier.border(1.dp, Color.Black, RoundedCornerShape(8.dp)),
                                        )
                                        .clickable {
                                            if (confirming) {
                                                confirmingRemove = null
                                                onRemoveParticipant(p.demuxId)
                                            } else {
                                                confirmingRemove = p.demuxId
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    TextMMD(
                                        if (confirming) stringResource(R.string.confirm_remove) else stringResource(R.string.remove),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (confirming) Color.White else Color.Black,
                                    )
                                }
                            }
                        }
                        DottedDivider()
                    }
                }
            }

            HorizontalDividerMMD(thickness = 1.dp)
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp, horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                CallButton(Icons.MicOff, stringResource(R.string.mute), filled = state.muted, outlined = false, compact = true) { onMute(!state.muted) }
                CallButton(audioIcon, audioLabel, filled = audioFilled, outlined = audioOutlined, compact = true, onClick = onAudio)
                CallButton(Icons.Phone, stringResource(R.string.leave_call), filled = false, lowered = true, compact = true, onClick = onEnd)
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().background(Color.White), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!state.incoming && onMinimize != null) {
            Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                BarAction(Icons.Back, stringResource(R.string.back), onMinimize)
            }
            Spacer(Modifier.height(16.dp))
        } else {
            Spacer(Modifier.height(72.dp))
        }
        TextMMD(state.status, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
        Spacer(Modifier.height(12.dp))
        TextMMD(
            state.name, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        TextMMD(state.subtitle, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.weight(1f))
        if (state.incoming) {
            Row(Modifier.padding(bottom = 40.dp), verticalAlignment = Alignment.Top) {
                CallButton(Icons.Phone, stringResource(R.string.decline), filled = false, lowered = true, onClick = onEnd)
                Spacer(Modifier.width(104.dp))
                CallButton(Icons.Phone, stringResource(R.string.accept), filled = true, onClick = onAnswer)
            }
        } else {
            Row(Modifier.padding(bottom = 40.dp), verticalAlignment = Alignment.Top) {
                CallButton(Icons.MicOff, stringResource(R.string.mute), filled = state.muted, outlined = false) { onMute(!state.muted) }
                Spacer(Modifier.width(72.dp))
                CallButton(audioIcon, audioLabel, filled = audioFilled, outlined = audioOutlined, onClick = onAudio)
            }
            Box(Modifier.padding(bottom = 32.dp)) {
                CallButton(Icons.Phone, stringResource(R.string.end_call), filled = false, lowered = true, onClick = onEnd)
            }
        }
    }
}

/** Full-screen audio output picker for calls when Bluetooth or wired headphones are available. */
@Composable
fun CallAudioScreen(options: List<CallAudioOption>, selectedId: Int, onSelect: (Int) -> Unit, onBack: () -> Unit) {
    Screen(stringResource(R.string.audio), onBack) {
        LazyColumn(Modifier.fillMaxSize()) {
            items(options.size, key = { options[it].id }) { i ->
                val option = options[i]
                ChoiceRow(option.label, option.id == selectedId) { onSelect(option.id) }
            }
        }
    }
}

/** Slim top bar shown while browsing messages during an active voice call; tap to return to the call. */
@Composable
fun ActiveCallBar(name: String, status: String, onReturn: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Color.White).clickable(onClick = onReturn)) {
        Row(
            Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Phone, stringResource(R.string.return_to_call), Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            TextMMD(
                name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
            TextMMD(
                status,
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
        HorizontalDividerMMD(thickness = 2.dp)
    }
}

/**
 * A round call button with its label underneath. Filled black means "on" or "accept";
 * an outline with a lowered handset means hanging up; a bare icon is a switch that is off.
 */
@Composable
private fun CallButton(
    icon: ImageVector,
    label: String,
    filled: Boolean,
    outlined: Boolean = true,
    lowered: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val circleSize = if (compact) 58.dp else 72.dp
    val iconSize = if (compact) 28.dp else 36.dp
    val width = if (compact) 96.dp else 112.dp
    Column(Modifier.width(width).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(circleSize)
                .then(if (filled) Modifier.background(Color.Black, CircleShape) else if (outlined) Modifier.border(2.dp, Color.Black, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(iconSize).then(if (lowered) Modifier.rotate(135f) else Modifier), tint = if (filled) Color.White else Color.Black)
        }
        TextMMD(label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
