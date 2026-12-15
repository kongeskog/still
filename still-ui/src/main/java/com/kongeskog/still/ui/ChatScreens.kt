package com.kongeskog.still.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.buttons.OutlinedButtonMMD
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldDefaultsMMD
import com.mudita.mmd.components.text_field.TextFieldMMD
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class ThreadItem(val id: Long, val title: String, val snippet: String, val time: String, val unread: Int)

/** The conversation list, laid out like the list in Messages. */
@Composable
fun ConversationListScreen(
    threads: List<ThreadItem>, status: String?, onOpen: (Long) -> Unit, onNew: () -> Unit, onSettings: () -> Unit, onSearch: () -> Unit = {},
    /** Number of archived conversations; a row at the end of the list opens them. */
    archived: Int = 0, onArchived: () -> Unit = {},
    /** Set when this screen is itself the archive. */
    onBack: (() -> Unit)? = null,
    /** Optional tap action for actionable status bars (e.g. "Signed out by Signal. Link again."). */
    onStatusClick: (() -> Unit)? = null,
) {
    Screen(if (onBack != null) stringResource(R.string.archived) else "Still", onBack, actions = {
        if (onBack == null) {
            BarAction(Icons.Search, stringResource(R.string.search), onSearch)
            BarAction(Icons.Settings, stringResource(R.string.settings), onSettings)
            BarPrimary(Icons.Plus, stringResource(R.string.new_message), onNew)
        }
    }) {
        Column(Modifier.weight(1f).fillMaxWidth()) {
            if (threads.isEmpty() && archived == 0) {
                // A new account's first screen: say why it is empty and where to start.
                TextMMD(stringResource(R.string.no_conversations_yet_tap_to_write_to_som), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(threads.size, key = { threads[it].id }) { i ->
                    val thread = threads[i]
                    val unread = thread.unread > 0
                    Column(
                        Modifier.fillMaxWidth().height(72.dp).clickable { onOpen(thread.id) }.padding(horizontal = 16.dp),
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
                    DottedDivider()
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
    /** Set on a poll, whose question is the [body]. */
    val poll: PollUi? = null,
    /** A centred line with no bubble: a date, a missed call, a group change. */
    val system: Boolean = false,
    /** True when this bubble continues a burst from the same sender right above it. */
    val groupedWithPrev: Boolean = false,
    /** True when the next bubble continues this same-sender burst right below it. */
    val groupedWithNext: Boolean = false,
)

data class PollOptionUi(val text: String, val votes: Int, val chosen: Boolean)

data class PollUi(val options: List<PollOptionUi>, val allowMultiple: Boolean, val ended: Boolean, val canVote: Boolean)

enum class AttachmentType { Photo, Voice, File }

/** A file on a message. [path] is null until it is on this phone. */
data class AttachmentItem(val id: Long, val type: AttachmentType, val path: String?, val label: String)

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
    /** The voice note that is playing, if any. */
    playing: Long? = null,
    onAttachment: (Long) -> Unit = {},
    onAttach: () -> Unit = {},
    /** A tap on an option of a poll: the message and the option's position. */
    onVote: (Long, Int) -> Unit = { _, _ -> },
    /** "View votes" under a poll: the message. */
    onPollVotes: (Long) -> Unit = {},
    recording: RecordingUi? = null,
    onRecord: () -> Unit = {},
    onRecordCancel: () -> Unit = {},
    onRecordSend: () -> Unit = {},
    /** Set where a voice call can be placed: a conversation with one other person. */
    onCall: (() -> Unit)? = null,
    /** Stable identity for composer draft/typing state (defaults to [title]). */
    conversationKey: Any = title,
    /** Unsent text from an earlier visit; [onDraft] reports every change to it. */
    draft: String = "",
    onDraft: (String) -> Unit = {},
    onSend: ((String) -> Unit)?,
) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (messages.size - 1).coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    var height by remember { mutableIntStateOf(0) }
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
    LaunchedEffect(messages.lastOrNull()?.id) {
        if (messages.isNotEmpty()) list.scrollToItem(messages.lastIndex, Int.MAX_VALUE / 2)
    }

    Screen(title, onBack, label, onTitle = onDetails, actions = {
        if (onCall != null) BarAction(Icons.Phone, stringResource(R.string.call), onCall)
        BarAction(Icons.More, stringResource(R.string.details), onDetails)
    }) {
        if (messages.isEmpty()) {
            Spacer(Modifier.weight(1f).fillMaxWidth().then(tapToDismiss))
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().then(tapToDismiss).onSizeChanged { size ->
                    // The keyboard takes height from the bottom; keep the newest text in view.
                    val lost = height - size.height
                    height = size.height
                    if (lost > 0) scope.launch { list.scrollBy(lost.toFloat()) }
                },
                state = list,
                contentPadding = PaddingValues(12.dp, 12.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Bottom),
            ) {
                if (onLoadEarlier != null) {
                    item(key = "earlier") {
                        Box(Modifier.fillMaxWidth().height(48.dp).clickable(onClick = onLoadEarlier), contentAlignment = Alignment.Center) {
                            TextMMD(stringResource(R.string.load_earlier), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                items(messages.size, key = { messages[it].id }) { index ->
                    val item = messages[index]
                    val topGap = when {
                        index == 0 -> 0.dp
                        item.groupedWithPrev -> 4.dp
                        else -> 16.dp
                    }
                    Bubble(item, showSenders, largeText, playing, topGap, onMessage, onRetry, onAttachment, onVote, onPollVotes, dismissKeyboard)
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
                Composer(conversationKey, draft, onDraft, editing, enterSends, onTyping, onAttach, onRecord, onSend)
            }
        }
        HorizontalDividerMMD()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    item: BubbleItem, showSender: Boolean, largeText: Boolean, playing: Long?,
    topGap: androidx.compose.ui.unit.Dp,
    onMessage: (Long) -> Unit, onRetry: (Long) -> Unit, onAttachment: (Long) -> Unit, onVote: (Long, Int) -> Unit, onPollVotes: (Long) -> Unit,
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
                } else {
                    Row(
                        Modifier
                            .heightIn(min = 48.dp)
                            .combinedClickable(onClick = { onAttachment(file.id) }, onLongClick = openMessage),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val icon = when (file.type) {
                            AttachmentType.Voice -> if (playing == file.id) Icons.Stop else Icons.Play
                            AttachmentType.Photo -> Icons.Attach
                            AttachmentType.File -> Icons.File
                        }
                        Icon(icon, null, Modifier.size(28.dp))
                        TextMMD(file.label, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (item.body.isNotEmpty()) TextMMD(item.body, style = style, fontWeight = if (item.poll != null) FontWeight.Bold else null)
            if (item.poll != null) PollOptions(item.poll, style, onVote = { onVote(item.id, it) }, onVotes = { onPollVotes(item.id) }, onLongClick = openMessage)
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

/** The options of a poll with their votes; a tap votes, another takes it back. Below them, who voted. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PollOptions(poll: PollUi, style: TextStyle, onVote: (Int) -> Unit, onVotes: () -> Unit, onLongClick: () -> Unit) {
    val caption = when {
        poll.ended -> R.string.poll_final_results
        poll.allowMultiple -> R.string.poll_select_several
        else -> R.string.poll_select_one
    }
    TextMMD(stringResource(caption), style = MaterialTheme.typography.bodySmall)
    poll.options.forEachIndexed { position, option ->
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .combinedClickable(onClick = { if (poll.canVote) onVote(position) }, onLongClick = onLongClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (option.chosen) Icons.Chosen else Icons.Choice,
                if (option.chosen) stringResource(R.string.selected) else null,
                Modifier.size(24.dp),
            )
            TextMMD(option.text, Modifier.weight(1f).padding(horizontal = 8.dp), style = style)
            TextMMD("${option.votes}", style = style, fontWeight = FontWeight.Bold)
        }
    }
    Spacer(Modifier.height(8.dp))
    // As in Signal: nothing to open before the first vote, and "results" once the poll is over.
    if (poll.options.none { it.votes > 0 }) {
        Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
            TextMMD(stringResource(R.string.poll_no_votes), style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        OutlinedButtonMMD(onVotes, Modifier.fillMaxWidth().height(48.dp)) {
            TextMMD(
                stringResource(if (poll.ended) R.string.poll_view_results else R.string.poll_view_votes),
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, maxLines = 1,
            )
        }
    }
}

@Composable
private fun Composer(
    conversation: Any, saved: String, onDraft: (String) -> Unit, editing: String?, enterSends: Boolean, onTyping: (Boolean) -> Unit,
    onAttach: () -> Unit, onRecord: () -> Unit, onSend: (String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var draft by remember(conversation) { mutableStateOf(saved) }
    var wasEditing by remember(conversation) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    // A newly opened conversation shows a blinking cursor like Messages. It is drawn, not real
    // focus, because real focus always raises the keyboard. Gone after a send.
    var justOpened by remember(conversation) { mutableStateOf(true) }
    var typing by remember(conversation) { mutableStateOf(false) }
    // Starting an edit puts the old text in the field; leaving it empties the field again.
    LaunchedEffect(editing) {
        if (editing != null || wasEditing) draft = editing.orEmpty()
        wasEditing = editing != null
    }
    // The text of an edit belongs to that edit, not to the next message.
    LaunchedEffect(draft, editing) { if (editing == null) onDraft(draft) }
    val send = {
        if (draft.isNotBlank()) {
            onSend(draft.trim())
            draft = ""
            typing = false
            justOpened = false
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarAction(Icons.PlusCircle, stringResource(R.string.attach), onAttach)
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

/** Optional hook allowing the app layer to decrypt encrypted `.stla` images directly in RAM. */
object AttachmentMedia {
    @Volatile
    var readBytes: ((String) -> ByteArray?)? = null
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

/** One photo, as large as the screen allows. */
@Composable
fun PhotoScreen(path: String, onBack: () -> Unit) {
    val image by produceState<ImageBitmap?>(null, path) { value = withContext(Dispatchers.IO) { decode(path, 1200) } }
    Screen(stringResource(R.string.photo), onBack) {
        image?.let { Image(it, stringResource(R.string.photo), Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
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
    /** Our own poll that still takes votes. */
    val canEndPoll: Boolean = false,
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
    onEndPoll: () -> Unit = {},
) {
    // Ending a poll asks once more in the same row, as deleting a conversation does.
    var ending by remember { mutableStateOf(false) }
    Screen(stringResource(R.string.message), onBack, label = listOfNotNull(state.sent, state.status).joinToString(" · ")) {
        TextMMD(state.body, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
        HorizontalDividerMMD(thickness = 1.dp)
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
        if (state.canEdit) ListRow(stringResource(R.string.edit), onClick = onEdit)
        if (state.canEndPoll) ListRow(stringResource(if (ending) R.string.tap_again_to_end else R.string.end_poll), onClick = { if (ending) onEndPoll() else ending = true })
        if (state.canCopy) ListRow(stringResource(R.string.copy), onClick = onCopy)
        ListRow(stringResource(R.string.delete_for_me), onClick = onDeleteForMe)
        if (state.own && state.canWrite) ListRow(stringResource(R.string.delete_for_everyone), onClick = onDeleteForEveryone)
    }
}

/** One option of a poll with the names of those who chose it. [leading] marks the option with the most votes. */
data class PollVotesOption(val text: String, val voters: List<String>, val leading: Boolean)

data class PollVotesUi(
    val question: String,
    val ended: Boolean,
    val options: List<PollVotesOption>,
    /** Our own poll that still takes votes. */
    val canEnd: Boolean = false,
)

/** Who voted for what in a poll, as Signal's poll details show it. */
@Composable
fun PollVotesScreen(state: PollVotesUi, onBack: () -> Unit, onEnd: () -> Unit) {
    var ending by remember { mutableStateOf(false) }
    Screen(stringResource(if (state.ended) R.string.poll_results else R.string.poll_details), onBack) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                TextMMD(stringResource(R.string.question), Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp), style = MaterialTheme.typography.bodySmall)
                TextMMD(state.question, Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 12.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                HorizontalDividerMMD(thickness = 1.dp)
            }
            state.options.forEachIndexed { index, option ->
                item(key = "option$index") {
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextMMD(option.text, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        if (option.leading) Icon(Icons.Star, stringResource(R.string.poll_winner), Modifier.padding(horizontal = 6.dp).size(20.dp))
                        if (option.voters.isNotEmpty()) {
                            TextMMD(pluralStringResource(R.plurals.poll_votes, option.voters.size, option.voters.size), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    if (option.voters.isEmpty()) {
                        TextMMD(stringResource(R.string.poll_no_votes), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                    option.voters.forEach { name ->
                        TextMMD(
                            name, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    DottedDivider()
                }
            }
            if (state.canEnd) item {
                ListRow(stringResource(if (ending) R.string.tap_again_to_end else R.string.end_poll), onClick = { if (ending) onEnd() else ending = true })
            }
        }
    }
}

/** What can be added to a conversation. */
@Composable
fun AttachScreen(onBack: () -> Unit, onPhoto: () -> Unit, onFile: () -> Unit, /** Null where polls are not offered. */ onPoll: (() -> Unit)?) {
    Screen(stringResource(R.string.attach), onBack) {
        NavRow(stringResource(R.string.choose_photo), onClick = onPhoto)
        NavRow(stringResource(R.string.choose_file), onClick = onFile)
        if (onPoll != null) NavRow(stringResource(R.string.create_poll), onClick = onPoll)
    }
}

/** Signal's limits for a poll. */
private const val POLL_MAX_CHARS = 100
private const val POLL_MIN_OPTIONS = 2
private const val POLL_MAX_OPTIONS = 10

/** A question and its options. An empty line for one more option appears as the last one is filled. */
@Composable
fun NewPollScreen(onBack: () -> Unit, onSend: (question: String, options: List<String>, allowMultiple: Boolean) -> Unit) {
    var question by remember { mutableStateOf("") }
    var options by remember { mutableStateOf(List(POLL_MIN_OPTIONS) { "" }) }
    var allowMultiple by remember { mutableStateOf(false) }
    val filled = options.map { it.trim() }.filter { it.isNotEmpty() }
    Screen(stringResource(R.string.create_poll), onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            PollField(question, stringResource(R.string.question)) { question = it }
            options.forEachIndexed { i, text ->
                PollField(text, stringResource(R.string.option_n, i + 1)) { changed ->
                    val next = options.toMutableList().also { it[i] = changed }
                    if (next.last().isNotBlank() && next.size < POLL_MAX_OPTIONS) next += ""
                    options = next
                }
            }
            SwitchRow(stringResource(R.string.multiple_answers), allowMultiple) { allowMultiple = it }
        }
        PrimaryButton(
            stringResource(R.string.send), Modifier.fillMaxWidth().padding(16.dp, 8.dp),
            enabled = question.isNotBlank() && filled.size >= POLL_MIN_OPTIONS,
        ) { onSend(question.trim(), filled, allowMultiple) }
    }
}

@Composable
private fun PollField(value: String, hint: String, onChange: (String) -> Unit) {
    TextFieldMMD(
        value = value, onValueChange = { onChange(it.take(POLL_MAX_CHARS)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
        placeholder = { TextMMD(hint, style = MaterialTheme.typography.bodyLarge) },
    )
}

enum class CallAudioKindUi { Earpiece, Speaker, Bluetooth, Wired }

/** One selectable audio output endpoint shown on [CallAudioScreen]. */
data class CallAudioOption(val id: Int, val kind: CallAudioKindUi, val label: String)

data class CallUi(
    val name: String,
    val status: String,
    val incoming: Boolean,
    val muted: Boolean,
    val audioKind: CallAudioKindUi = CallAudioKindUi.Earpiece,
    val audioLabel: String = "",
    /** True when Bluetooth or wired headphones are connected in addition to phone and speaker. */
    val hasMultipleAudio: Boolean = false,
)

/**
 * A voice call, laid out like the Kompakt's own phone call screens: status and name at the
 * top, round buttons with a label under each, and the red-button equivalent (an outlined
 * circle with a lowered handset) at the bottom. Only the timer changes while a call runs.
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
) {
    Column(Modifier.fillMaxSize().background(Color.White), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!state.incoming && onMinimize != null) {
            Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                BarAction(Icons.Back, stringResource(R.string.back), onMinimize)
            }
            Spacer(Modifier.height(16.dp))
        } else {
            Spacer(Modifier.height(72.dp))
        }
        TextMMD(state.status, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        TextMMD(
            state.name, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        TextMMD("Signal", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.weight(1f))
        if (state.incoming) {
            Row(Modifier.padding(bottom = 40.dp), verticalAlignment = Alignment.Top) {
                CallButton(Icons.Phone, stringResource(R.string.decline), filled = false, lowered = true, onClick = onEnd)
                Spacer(Modifier.width(104.dp))
                CallButton(Icons.Phone, stringResource(R.string.accept), filled = true, onClick = onAnswer)
            }
        } else {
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
            Row(Modifier.padding(bottom = 40.dp), verticalAlignment = Alignment.Top) {
                CallButton(Icons.MicOff, stringResource(R.string.mute), filled = state.muted, outlined = false) { onMute(!state.muted) }
                Spacer(Modifier.width(72.dp))
                CallButton(audioIcon, audioLabel, filled = audioFilled, outlined = audioOutlined, onClick = onAudio)
            }
            Box(Modifier.padding(bottom = 32.dp)) { CallButton(Icons.Phone, stringResource(R.string.end_call), filled = false, lowered = true, onClick = onEnd) }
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
            TextMMD(status, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        HorizontalDividerMMD(thickness = 2.dp)
    }
}

/**
 * A round call button with its label underneath. Filled black means "on" or "accept";
 * an outline with a lowered handset means hanging up; a bare icon is a switch that is off.
 */
@Composable
private fun CallButton(icon: ImageVector, label: String, filled: Boolean, outlined: Boolean = true, lowered: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.width(112.dp).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(72.dp)
                .then(if (filled) Modifier.background(Color.Black, CircleShape) else if (outlined) Modifier.border(2.dp, Color.Black, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(36.dp).then(if (lowered) Modifier.rotate(135f) else Modifier), tint = if (filled) Color.White else Color.Black)
        }
        TextMMD(label, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
