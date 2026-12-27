package com.kongeskog.still.ui

import android.content.ClipboardManager
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldMMD
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.Modifier

data class ContactItem(val id: Long, val name: String, val number: String?)

/** People to start a conversation with, narrowed as a name is typed. */
@Composable
fun ContactsScreen(
    contacts: List<ContactItem>, onBack: () -> Unit, title: String = stringResource(R.string.new_message),
    /** Set where starting a group is offered. */
    onNewGroup: (() -> Unit)? = null,
    /** Set where creating or joining Signal Call Links is offered. */
    onCallLinks: (() -> Unit)? = null,
    onOpen: (Long) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val shown = if (query.isBlank()) contacts else contacts.filter { it.name.contains(query.trim(), ignoreCase = true) }
    Screen(title, onBack) {
        TextFieldMMD(
            value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
            placeholder = { TextMMD(stringResource(R.string.search), style = MaterialTheme.typography.bodyLarge) },
        )
        LazyColumn(Modifier.fillMaxSize()) {
            if (onNewGroup != null && query.isBlank()) item(key = "group") { NavRow(stringResource(R.string.new_group), onClick = onNewGroup) }
            if (onCallLinks != null && query.isBlank()) item(key = "call_links") { NavRow(stringResource(R.string.call_links), onClick = onCallLinks) }
            items(shown.size, key = { shown[it].id }) { i ->
                val contact = shown[i]
                ListRow(contact.name, contact.number, onClick = { onOpen(contact.id) })
            }
        }
    }
}

/** Names a new group and picks who is in it. */
@Composable
fun NewGroupScreen(contacts: List<ContactItem>, busy: Boolean, onBack: () -> Unit, onCreate: (String, List<Long>) -> Unit) {
    var name by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(emptySet<Long>()) }
    Screen(stringResource(R.string.new_group), onBack) {
        TextFieldMMD(
            value = name, onValueChange = { name = it.take(32) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
            placeholder = { TextMMD(stringResource(R.string.group_name), style = MaterialTheme.typography.bodyLarge) },
        )
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(contacts.size, key = { contacts[it].id }) { i ->
                val contact = contacts[i]
                ChoiceRow(contact.name, contact.id in picked) { picked = if (contact.id in picked) picked - contact.id else picked + contact.id }
            }
        }
        PrimaryButton(
            if (busy) stringResource(R.string.creating) else stringResource(R.string.create), Modifier.fillMaxWidth().padding(16.dp, 8.dp),
            enabled = !busy && name.isNotBlank() && picked.isNotEmpty(),
        ) { onCreate(name.trim(), picked.toList()) }
    }
}

data class DetailsUi(
    val title: String, val label: String?, val isGroup: Boolean, val timer: String,
    /** False in a group whose settings only its admins may change, when this account is not one. */
    val canEdit: Boolean,
    val muted: Boolean,
    val pinned: Boolean = false,
    val blocked: Boolean = false,
    val archived: Boolean = false,
    /** A group we are still in. */
    val canLeave: Boolean = false,
    val members: List<ContactItem>,
)

/** A conversation's details: its timer and, for a group, who is in it. */
@Composable
fun DetailsScreen(
    state: DetailsUi, onBack: () -> Unit, onTimer: () -> Unit, onRename: () -> Unit, onMute: (Boolean) -> Unit,
    onDelete: () -> Unit, onMember: (Long) -> Unit,
    onPin: (Boolean) -> Unit = {}, onBlock: (Boolean) -> Unit = {}, onSafetyNumber: () -> Unit = {},
    onAddMember: () -> Unit = {}, onLeave: () -> Unit = {}, onArchive: (Boolean) -> Unit = {},
    onSendFile: () -> Unit = {},
) {
    // Deleting and leaving ask once more in the same row, so no other line moves.
    var confirming by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    Screen(state.title, onBack, state.label) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                NavRow(stringResource(R.string.send_file), onClick = onSendFile)
                if (state.isGroup && state.canEdit) NavRow(stringResource(R.string.group_name), state.title, onRename)
                if (state.canEdit) NavRow(stringResource(R.string.disappearing_messages), state.timer, onTimer)
                else ListRow(stringResource(R.string.disappearing_messages), state.timer)
                SwitchRow(stringResource(R.string.mute), state.muted, onMute)
                SwitchRow(stringResource(R.string.pin), state.pinned, onPin)
                SwitchRow(stringResource(R.string.archive), state.archived, onArchive)
                SwitchRow(stringResource(R.string.block), state.blocked, onBlock)
                if (!state.isGroup) NavRow(stringResource(R.string.safety_number), onClick = onSafetyNumber)
                if (state.isGroup && state.canEdit) NavRow(stringResource(R.string.add_member), onClick = onAddMember)
                if (state.canLeave) ListRow(if (leaving) stringResource(R.string.tap_again_to_leave) else stringResource(R.string.leave_group), onClick = { if (leaving) onLeave() else leaving = true })
                ListRow(if (confirming) stringResource(R.string.tap_again_to_delete) else stringResource(R.string.delete_conversation), onClick = { if (confirming) onDelete() else confirming = true })
            }
            items(state.members.size, key = { state.members[it].id }) { i ->
                val member = state.members[i]
                ListRow(member.name, onClick = { onMember(member.id) })
            }
        }
    }
}

/** One member of a group: write to them, or take them out. */
@Composable
fun MemberScreen(name: String, canRemove: Boolean, onBack: () -> Unit, onMessage: () -> Unit, onRemove: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    Screen(name, onBack) {
        NavRow(stringResource(R.string.message), onClick = onMessage)
        if (canRemove) ListRow(if (confirming) stringResource(R.string.tap_again_to_remove) else stringResource(R.string.remove_from_group), onClick = { if (confirming) onRemove() else confirming = true })
    }
}

/** The sixty digits both people can compare, set in the same four rows of three as Signal shows them. */
@Composable
fun SafetyNumberScreen(name: String, digits: String?, onBack: () -> Unit) {
    Screen(stringResource(R.string.safety_number), onBack, label = name) {
        if (digits == null) {
            TextMMD(stringResource(R.string.no_messages_exchanged_yet), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
        } else {
            Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                digits.chunked(5).chunked(3).forEach { row ->
                    TextMMD(row.joinToString("  "), Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace))
                }
            }
        }
    }
}

data class SearchItem(val messageId: Long, val threadId: Long, val title: String, val body: String, val time: String)

@Composable
fun SearchScreen(
    threads: List<ThreadItem> = emptyList(),
    results: List<SearchItem>,
    onBack: () -> Unit,
    onQuery: (String) -> Unit,
    onOpen: (Long) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val matchingThreads = remember(threads, q) {
        if (q.isEmpty()) threads
        else threads.filter {
            it.title.contains(q, ignoreCase = true) || it.snippet.contains(q, ignoreCase = true)
        }
    }
    SearchBarScreen(
        query = query,
        onQueryChange = {
            query = it
            onQuery(it)
        },
        placeholder = stringResource(R.string.search_messages),
        onBack = onBack,
    ) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (q.isEmpty()) {
                items(threads.size, key = { "t_${threads[it].id}" }) { i ->
                    val t = threads[i]
                    ListRow(t.title, t.snippet, onClick = { onOpen(t.id) }) {
                        TextMMD(t.time, style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
                items(matchingThreads.size, key = { "t_${matchingThreads[it].id}" }) { i ->
                    val t = matchingThreads[i]
                    ListRow(t.title, t.snippet, onClick = { onOpen(t.id) }) {
                        TextMMD(t.time, style = MaterialTheme.typography.bodySmall)
                    }
                }
                val filteredHits = results.filter { hit ->
                    matchingThreads.none { it.id == hit.threadId && it.snippet == hit.body }
                }
                items(filteredHits.size, key = { "m_${filteredHits[it].messageId}" }) { i ->
                    val hit = filteredHits[i]
                    ListRow(hit.title, hit.body, onClick = { onOpen(hit.threadId) }) {
                        TextMMD(hit.time, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/** Seconds of each offered timer, as in Signal. */
val TIMER_CHOICES = listOf(0, 30, 300, 3600, 28800, 86400, 604800, 2419200)

@Composable
fun TimerScreen(current: Int, format: (Int) -> String, onBack: () -> Unit, onPick: (Int) -> Unit) {
    Screen(stringResource(R.string.disappearing_messages), onBack) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            (TIMER_CHOICES + current).distinct().sorted().forEach { seconds ->
                ChoiceRow(format(seconds), seconds == current) { onPick(seconds) }
            }
        }
    }
}

/** One line of text to change, such as a group's or call link's name. */
@Composable
fun RenameScreen(
    title: String,
    current: String,
    onBack: () -> Unit,
    maxLength: Int = 32,
    busy: Boolean = false,
    error: String? = null,
    allowBlank: Boolean = false,
    onSave: (String) -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    Screen(title, onBack) {
        TextFieldMMD(
            value = text, onValueChange = { text = it.take(maxLength) }, modifier = Modifier.fillMaxWidth().padding(16.dp),
            textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
        )
        if (error != null) {
            TextMMD(
                error,
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
            )
        }
        val trimmed = text.trim()
        PrimaryButton(
            if (busy) stringResource(R.string.working) else stringResource(R.string.save),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            enabled = !busy && (allowBlank || trimmed.isNotEmpty()) && trimmed != current.trim(),
        ) { onSave(trimmed) }
    }
}

/** One step that cannot be taken back: a single line saying what it does, and the button. */
@Composable
fun ConfirmScreen(title: String, line: String, action: String, busy: Boolean, error: String?, onBack: () -> Unit, onConfirm: () -> Unit) {
    Screen(title, onBack) {
        TextMMD(error ?: line, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
        PrimaryButton(if (busy) stringResource(R.string.working) else action, Modifier.fillMaxWidth().padding(horizontal = 16.dp), enabled = !busy, onClick = onConfirm)
    }
}

/** Confirmation screen for linking another device, with optional message history transfer toggle and live progress. */
@Composable
fun LinkConfirmScreen(
    title: String,
    line: String,
    action: String,
    supportsHistoryTransfer: Boolean,
    transferHistory: Boolean,
    onTransferHistoryChange: (Boolean) -> Unit,
    busy: Boolean,
    status: String?,
    error: String?,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Screen(title, onBack = { if (busy) onCancel() else onBack() }) {
        TextMMD(error ?: status ?: line, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
        if (supportsHistoryTransfer && !busy) {
            SwitchRow(stringResource(R.string.transfer_history), transferHistory, onTransferHistoryChange)
            Spacer(Modifier.height(16.dp))
        }
        PrimaryButton(
            if (busy) (status ?: stringResource(R.string.working)) else action,
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            enabled = !busy,
            onClick = onConfirm,
        )
        if (busy) {
            Spacer(Modifier.height(12.dp))
            SecondaryButton(
                stringResource(R.string.cancel),
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                onClick = onCancel,
            )
        }
    }
}

enum class SettingsPage { Main, Account, Devices, Privacy, Notifications, Ringtone, Chats, About }

/** One other device on the account, as the Linked devices screen shows it. */
data class DeviceRow(val id: Int, val name: String, val lastSeen: String)

/** One built-in phone ringtone listed on the Call ringtone screen. */
data class RingtoneOption(val title: String, val uri: String)

data class SettingsUi(
    val number: String, val device: String, val connection: String, val version: String,
    /** True once Still is the account's main device rather than a linked one. */
    val isMain: Boolean = false,
    /** True when Signal has revoked this device's credentials and it must link again. */
    val signedOut: Boolean = false,
    val updateDue: Boolean = false,
    val librariesUpdated: String = "",
    /** Null while they have not been read (or could not be); empty means only this device. */
    val devices: List<DeviceRow>? = null,
    val deviceStatus: String? = null,
    val deviceBusy: Boolean = false,
    val devicesRefreshing: Boolean = false,
    val devicesUpdatedAt: String? = null,
    val readReceipts: Boolean, val typingIndicators: Boolean,
    val notifications: Boolean, val preview: Int,
    val ringtoneLabel: String = "",
    val ringtoneMode: String = "default",
    val ringtoneUri: String? = null,
    val systemRingtones: List<RingtoneOption> = emptyList(),
    val enterSends: Boolean, val largeText: Boolean,
)

interface SettingsActions {
    fun readReceipts(on: Boolean)
    fun typingIndicators(on: Boolean)
    fun notifications(on: Boolean)
    fun preview(choice: Int)
    fun ringtoneDefault()
    fun ringtoneSilent()
    fun ringtoneSystem(uri: String, title: String)
    fun enterSends(on: Boolean)
    fun largeText(on: Boolean)
    fun checks()
    fun transferHistory()
    fun makeMain()
    fun scanDevice()
    fun removeDevice(id: Int)
    fun refreshDevices()
}

/** Settings as plain rows, one topic per screen. Labels only: a row says what it is and nothing more. */
@Composable
fun SettingsScreen(page: SettingsPage, state: SettingsUi, actions: SettingsActions, onBack: () -> Unit, onOpen: (SettingsPage) -> Unit) {
    val title = when (page) {
        SettingsPage.Main -> stringResource(R.string.settings)
        SettingsPage.Account -> stringResource(R.string.account)
        SettingsPage.Devices -> stringResource(R.string.linked_devices)
        SettingsPage.Privacy -> stringResource(R.string.privacy)
        SettingsPage.Notifications -> stringResource(R.string.notifications)
        SettingsPage.Ringtone -> stringResource(R.string.call_ringtone)
        SettingsPage.Chats -> stringResource(R.string.chats)
        SettingsPage.About -> stringResource(R.string.about)
    }
    Screen(title, onBack) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            when (page) {
                SettingsPage.Main -> {
                    NavRow(stringResource(R.string.account), state.number) { onOpen(SettingsPage.Account) }
                    NavRow(stringResource(R.string.privacy)) { onOpen(SettingsPage.Privacy) }
                    NavRow(stringResource(R.string.notifications)) { onOpen(SettingsPage.Notifications) }
                    NavRow(stringResource(R.string.chats)) { onOpen(SettingsPage.Chats) }
                    NavRow(stringResource(R.string.about)) { onOpen(SettingsPage.About) }
                }
                SettingsPage.Account -> {
                    ListRow(stringResource(R.string.number), state.number)
                    ListRow(stringResource(R.string.this_device), state.device)
                    ListRow(stringResource(R.string.connection), state.connection)
                    if (state.isMain && !state.signedOut) {
                        val count = state.devices?.let { stringResource(R.string.devices_other, it.size) }
                        NavRow(stringResource(R.string.linked_devices), count) { onOpen(SettingsPage.Devices) }
                    }
                    if (state.signedOut) {
                        NavRow(stringResource(R.string.link_to_signal), onClick = actions::transferHistory)
                    } else if (!state.isMain) {
                        NavRow(stringResource(R.string.transfer_history), onClick = actions::transferHistory)
                        NavRow(stringResource(R.string.make_this_the_main_device), onClick = actions::makeMain)
                    }
                }
                SettingsPage.Devices -> {
                    var confirmingRemoveId by remember(state.devices) { mutableStateOf<Int?>(null) }
                    NavRow(if (state.deviceBusy) stringResource(R.string.linking) else stringResource(R.string.link_a_new_device)) {
                        if (!state.deviceBusy) actions.scanDevice()
                    }
                    ListRow(
                        if (state.devicesRefreshing) stringResource(R.string.refreshing) else stringResource(R.string.refresh),
                        state.devicesUpdatedAt?.let { stringResource(R.string.updated_at, it) },
                        onClick = { if (!state.devicesRefreshing) actions.refreshDevices() },
                    )
                    state.deviceStatus?.let { ListRow(stringResource(R.string.last_result), it) }
                    val devices = state.devices
                    when {
                        devices == null && state.devicesRefreshing -> ListRow(stringResource(R.string.devices), stringResource(R.string.refreshing))
                        devices == null -> ListRow(stringResource(R.string.devices), stringResource(R.string.could_not_be_read))
                        devices.isEmpty() -> ListRow(stringResource(R.string.devices), stringResource(R.string.none))
                        else -> devices.forEach { d ->
                            val label = d.name.ifBlank { stringResource(R.string.unnamed_device) }
                            ListRow(label, stringResource(R.string.last_active, d.lastSeen))
                            val removing = confirmingRemoveId == d.id
                            ListRow(
                                if (removing) stringResource(R.string.tap_again_to_remove) else stringResource(R.string.remove_device, label),
                                onClick = {
                                    if (!state.deviceBusy) {
                                        if (removing) {
                                            confirmingRemoveId = null
                                            actions.removeDevice(d.id)
                                        } else {
                                            confirmingRemoveId = d.id
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                SettingsPage.Privacy -> {
                    SwitchRow(stringResource(R.string.read_receipts), state.readReceipts, actions::readReceipts)
                    SwitchRow(stringResource(R.string.typing_indicators), state.typingIndicators, actions::typingIndicators)
                }
                SettingsPage.Notifications -> {
                    SwitchRow(stringResource(R.string.notifications), state.notifications, actions::notifications)
                    NavRow(stringResource(R.string.call_ringtone), state.ringtoneLabel) { onOpen(SettingsPage.Ringtone) }
                    listOf(stringResource(R.string.name_and_message), stringResource(R.string.name_only), stringResource(R.string.no_name_or_message)).forEachIndexed { i, text ->
                        ChoiceRow(text, state.preview == i) { actions.preview(i) }
                    }
                }
                SettingsPage.Ringtone -> {
                    ChoiceRow(stringResource(R.string.system_default), state.ringtoneMode == "default") { actions.ringtoneDefault() }
                    ChoiceRow(stringResource(R.string.silent), state.ringtoneMode == "silent") { actions.ringtoneSilent() }
                    state.systemRingtones.forEach { rt ->
                        ChoiceRow(rt.title, state.ringtoneMode == "system" && state.ringtoneUri == rt.uri) {
                            actions.ringtoneSystem(rt.uri, rt.title)
                        }
                    }
                }
                SettingsPage.Chats -> {
                    SwitchRow(stringResource(R.string.large_text), state.largeText, actions::largeText)
                    SwitchRow(stringResource(R.string.enter_key_sends), state.enterSends, actions::enterSends)
                }
                SettingsPage.About -> {
                    ListRow("Still", state.version)
                    ListRow(if (state.updateDue) stringResource(R.string.update_due) else stringResource(R.string.up_to_date), stringResource(R.string.libraries_from, state.librariesUpdated))
                    NavRow(stringResource(R.string.library_checks), onClick = actions::checks)
                }
            }
        }
    }
}

// --- Signal Calls Tab & Call Links ---

data class ActiveGroupCallItem(
    val threadId: Long,
    val title: String,
    val activeCount: Int,
)

data class CallTargetItem(
    val id: Long,
    val isGroup: Boolean,
    val name: String,
    val detail: String?,
)

data class CallLinkItem(
    val roomId: String,
    val name: String,
    val url: String,
    val requireApproval: Boolean,
    val isAdmin: Boolean,
    val revoked: Boolean = false,
)

@Composable
private fun CallLinkRow(link: CallLinkItem, onClick: () -> Unit) {
    val title = link.name.ifBlank { stringResource(R.string.signal_call) }
    val approval = if (link.requireApproval) {
        stringResource(R.string.approval_required)
    } else {
        stringResource(R.string.open_to_anyone)
    }
    val detail = if (link.isAdmin) approval else "$approval · ${stringResource(R.string.call_link_guest)}"
    Row(
        Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Link, null, Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            TextMMD(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextMMD(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Chevron, null, Modifier.size(24.dp))
    }
    DottedDivider()
}

/**
 * Top-level Calls tab mirroring Signal's Calls screen:
 * - Top bar shows Search, Settings, and primary Phone+ button to search contacts/groups and start a call.
 * - "Create a call link" is pinned at the top of the list, followed by any live group calls
 *   and saved/synced Signal Call Links.
 */
@Composable
fun CallsHomeScreen(
    links: List<CallLinkItem>,
    activeGroupCalls: List<ActiveGroupCallItem> = emptyList(),
    inCall: Boolean = false,
    status: String? = null,
    onStatusClick: (() -> Unit)? = null,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    onNewCall: () -> Unit,
    onCreateLink: () -> Unit,
    onSelectLink: (String) -> Unit,
    onJoinGroupCall: (Long) -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    bottomBar: (@Composable () -> Unit)? = null,
) {
    Screen(stringResource(R.string.calls), onBack = null, actions = {
        BarAction(Icons.Search, stringResource(R.string.search), onSearch)
        BarAction(Icons.Settings, stringResource(R.string.settings), onSettings)
        BarPrimary(Icons.PhonePlus, stringResource(R.string.new_call), onNewCall)
    }) {
        Column(Modifier.weight(1f).fillMaxWidth()) {
            // Pinned at the top of the Calls list (matches Signal's Calls tab).
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(72.dp)
                    .clickable(onClick = onCreateLink)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .border(2.dp, Color.Black, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Link, null, Modifier.size(22.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    TextMMD(
                        stringResource(R.string.create_call_link),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextMMD(
                        stringResource(R.string.create_call_link_detail),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(Icons.Chevron, null, Modifier.size(24.dp))
            }
            HorizontalDividerMMD(thickness = 1.dp)

            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                if (!inCall && activeGroupCalls.isNotEmpty()) {
                    items(activeGroupCalls.size, key = { "group_${activeGroupCalls[it].threadId}" }) { i ->
                        val g = activeGroupCalls[i]
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(72.dp)
                                .clickable { onJoinGroupCall(g.threadId) }
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Phone, null, Modifier.size(22.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                TextMMD(
                                    g.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextMMD(
                                    stringResource(R.string.group_call_active, g.activeCount),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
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
                        DottedDivider()
                    }
                }
                if (links.isEmpty() && activeGroupCalls.isEmpty()) {
                    item(key = "empty") {
                        TextMMD(
                            stringResource(R.string.no_calls_yet),
                            Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                } else {
                    items(links.size, key = { links[it].roomId }) { i ->
                        val link = links[i]
                        CallLinkRow(link) { onSelectLink(link.roomId) }
                    }
                }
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

/** Navbar-integrated live filter over saved Signal Call Links; shows all links by default. */
@Composable
fun CallLinksSearchScreen(
    links: List<CallLinkItem>,
    onBack: () -> Unit,
    onSelectLink: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val fallbackTitle = stringResource(R.string.signal_call)
    val shown = remember(links, q, fallbackTitle) {
        if (q.isEmpty()) links
        else links.filter { link ->
            val title = link.name.ifBlank { fallbackTitle }
            title.contains(q, ignoreCase = true) || link.url.contains(q, ignoreCase = true)
        }
    }
    SearchBarScreen(
        query = query,
        onQueryChange = { query = it },
        placeholder = stringResource(R.string.search_call_links),
        onBack = onBack,
    ) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (links.isEmpty()) {
                item(key = "empty") {
                    TextMMD(
                        stringResource(R.string.no_call_links_yet),
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            } else {
                items(shown.size, key = { shown[it].roomId }) { i ->
                    val link = shown[i]
                    CallLinkRow(link) { onSelectLink(link.roomId) }
                }
            }
        }
    }
}

/** Searchable picker opened from the Calls tab's Phone+ action to place a 1:1 or group voice call. */
@Composable
fun NewCallScreen(
    targets: List<CallTargetItem>,
    inCall: Boolean,
    onBack: () -> Unit,
    onCall: (CallTargetItem) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val shown = if (q.isEmpty()) targets else targets.filter {
        it.name.contains(q, ignoreCase = true) || (it.detail?.contains(q, ignoreCase = true) == true)
    }
    Screen(stringResource(R.string.new_call), onBack) {
        TextFieldMMD(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.bodyLarge,
            singleLine = true,
            placeholder = { TextMMD(stringResource(R.string.search), style = MaterialTheme.typography.bodyLarge) },
        )
        if (inCall) {
            TextMMD(
                stringResource(R.string.already_in_call_hint),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
            )
            HorizontalDividerMMD(thickness = 1.dp)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown.size, key = { "${if (shown[it].isGroup) "g" else "c"}_${shown[it].id}" }) { i ->
                val target = shown[i]
                ListRow(
                    title = target.name,
                    detail = target.detail,
                    onClick = if (inCall) null else ({ onCall(target) }),
                ) {
                    Icon(Icons.Phone, stringResource(R.string.call), Modifier.size(22.dp))
                }
            }
        }
    }
}

/** Lists saved/synced Signal Call Links, with actions to create a new link or paste an existing one. */
@Composable
fun CallLinksScreen(
    links: List<CallLinkItem>,
    onBack: () -> Unit,
    onCreate: () -> Unit,
    onOpenLink: () -> Unit,
    onSelect: (String) -> Unit,
) {
    Screen(stringResource(R.string.call_links), onBack, actions = {
        BarPrimary(Icons.Plus, stringResource(R.string.new_call_link), onCreate)
    }) {
        LazyColumn(Modifier.fillMaxSize()) {
            item(key = "open_link") {
                NavRow(stringResource(R.string.open_call_link), onClick = onOpenLink)
            }
            if (links.isEmpty()) {
                item(key = "empty") {
                    TextMMD(
                        stringResource(R.string.no_call_links_yet),
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            } else {
                items(links.size, key = { links[it].roomId }) { i ->
                    val link = links[i]
                    val title = link.name.ifBlank { stringResource(R.string.signal_call) }
                    val approval = if (link.requireApproval) {
                        stringResource(R.string.approval_required)
                    } else {
                        stringResource(R.string.open_to_anyone)
                    }
                    val detail = if (link.isAdmin) approval else "$approval · ${stringResource(R.string.call_link_guest)}"
                    NavRow(title, detail) { onSelect(link.roomId) }
                }
            }
        }
    }
}

/** Creates a new Signal Call Link with an optional name and approval requirement. */
@Composable
fun CreateCallLinkScreen(
    busy: Boolean,
    error: String?,
    onBack: () -> Unit,
    onCreate: (name: String, requireApproval: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var requireApproval by remember { mutableStateOf(true) }
    Screen(stringResource(R.string.new_call_link), onBack) {
        TextFieldMMD(
            value = name,
            onValueChange = { name = it.take(64) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            textStyle = MaterialTheme.typography.bodyLarge,
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
            placeholder = { TextMMD(stringResource(R.string.call_name_optional), style = MaterialTheme.typography.bodyLarge) },
        )
        SwitchRow(stringResource(R.string.require_approval), requireApproval) { requireApproval = it }
        if (error != null) {
            TextMMD(error, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            if (busy) stringResource(R.string.creating) else stringResource(R.string.create),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            enabled = !busy,
        ) { onCreate(name.trim(), requireApproval) }
    }
}

/** Paste a Signal Call Link URL manually (e.g. from SMS or email) to inspect and join it. */
@Composable
fun OpenCallLinkScreen(
    error: String?,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var pasteNotice by remember { mutableStateOf<String?>(null) }
    val emptyNotice = stringResource(R.string.clipboard_empty)
    Screen(stringResource(R.string.open_call_link), onBack) {
        TextFieldMMD(
            value = text,
            onValueChange = {
                text = it
                pasteNotice = null
            },
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            textStyle = MaterialTheme.typography.bodyLarge,
            singleLine = true,
            placeholder = { TextMMD(stringResource(R.string.paste_call_link), style = MaterialTheme.typography.bodyLarge) },
        )
        val shownError = error ?: pasteNotice
        if (shownError != null) {
            TextMMD(shownError, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SecondaryButton(
                stringResource(R.string.paste),
                Modifier.weight(1f),
            ) {
                val clip = context.getSystemService(ClipboardManager::class.java)
                    ?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                    ?.toString()
                    ?.trim()
                if (!clip.isNullOrEmpty()) {
                    text = clip
                    pasteNotice = null
                } else {
                    pasteNotice = emptyNotice
                }
            }
            PrimaryButton(
                stringResource(R.string.open),
                Modifier.weight(1f),
                enabled = text.isNotBlank(),
            ) { onOpen(text.trim()) }
        }
    }
}

/** Details, sharing, and host settings for one Signal Call Link. */
@Composable
fun CallLinkDetailsScreen(
    link: CallLinkItem,
    inCall: Boolean,
    inThisCall: Boolean = false,
    busy: Boolean,
    copied: Boolean,
    error: String?,
    onBack: () -> Unit,
    onJoin: () -> Unit,
    onCopy: () -> Unit,
    onSendToChat: () -> Unit,
    onRename: () -> Unit,
    onRequireApprovalChange: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    var confirmingDelete by remember(link.roomId) { mutableStateOf(false) }
    val title = link.name.ifBlank { stringResource(R.string.signal_call) }
    Screen(title, onBack, label = stringResource(R.string.call_link)) {
        if (link.revoked) {
            TextMMD(
                stringResource(R.string.link_revoked),
                Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
            return@Screen
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .border(1.dp, Color.Black, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                TextMMD(
                    link.url,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, lineHeight = 19.sp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PrimaryButton(
                stringResource(if (inThisCall) R.string.return_to_call else R.string.join_call),
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                enabled = inThisCall || (!inCall && !busy),
                onClick = onJoin,
            )
            if (inCall && !inThisCall) {
                TextMMD(
                    stringResource(R.string.already_in_call_hint),
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SecondaryButton(
                    if (copied) stringResource(R.string.copied) else stringResource(R.string.copy),
                    Modifier.weight(1f),
                    onClick = onCopy,
                )
                SecondaryButton(
                    stringResource(R.string.send),
                    Modifier.weight(1f),
                    onClick = onSendToChat,
                )
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDividerMMD(thickness = 1.dp)
            if (error != null) {
                TextMMD(
                    error,
                    Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                )
                DottedDivider()
            }
            if (link.isAdmin) {
                NavRow(stringResource(R.string.call_name), title, onClick = { if (!busy) onRename() })
                SwitchRow(stringResource(R.string.require_approval), link.requireApproval) {
                    if (!busy) onRequireApprovalChange(it)
                }
                ListRow(
                    if (confirmingDelete) stringResource(R.string.tap_again_to_delete) else stringResource(R.string.delete_link),
                    onClick = {
                        if (!busy) {
                            if (confirmingDelete) {
                                confirmingDelete = false
                                onDelete()
                            } else {
                                confirmingDelete = true
                            }
                        }
                    },
                )
            } else {
                ListRow(
                    stringResource(R.string.require_approval),
                    if (link.requireApproval) stringResource(R.string.approval_required) else stringResource(R.string.open_to_anyone),
                )
                ListRow(stringResource(R.string.call_link_not_admin), bold = false)
            }
        }
    }
}

sealed interface CallLinkLobbyUi {
    data object Loading : CallLinkLobbyUi
    data class Ready(
        val name: String,
        val requireApproval: Boolean,
        val activeCount: Int,
        val url: String,
        val isAdmin: Boolean = false,
    ) : CallLinkLobbyUi
    data class Error(val message: String, val retryable: Boolean = true) : CallLinkLobbyUi
}

/** Pre-join screen for inspecting a Signal Call Link before connecting audio. */
@Composable
fun CallLinkLobbyScreen(
    state: CallLinkLobbyUi,
    inCall: Boolean,
    inThisCall: Boolean = false,
    onBack: () -> Unit,
    onJoin: () -> Unit,
    onRetry: () -> Unit,
) {
    Screen(stringResource(R.string.signal_call), onBack, label = stringResource(R.string.call_link)) {
        when (state) {
            CallLinkLobbyUi.Loading -> {
                TextMMD(stringResource(R.string.checking_link), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
            }
            is CallLinkLobbyUi.Error -> {
                TextMMD(state.message, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
                if (state.retryable) {
                    SecondaryButton(
                        stringResource(R.string.try_again),
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        onClick = onRetry,
                    )
                }
            }
            is CallLinkLobbyUi.Ready -> {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    TextMMD(
                        state.name.ifBlank { stringResource(R.string.signal_call) },
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(8.dp))
                    val approvalText = if (state.requireApproval) {
                        stringResource(R.string.approval_required)
                    } else {
                        stringResource(R.string.open_to_anyone)
                    }
                    val countText = if (state.activeCount > 0) {
                        stringResource(R.string.in_call_count, state.activeCount)
                    } else {
                        stringResource(R.string.call_empty)
                    }
                    TextMMD("$approvalText · $countText", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(4.dp))
                    TextMMD(stringResource(R.string.audio_only_call), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(24.dp))
                    val joinLabel = when {
                        inThisCall -> stringResource(R.string.return_to_call)
                        state.requireApproval && !state.isAdmin -> stringResource(R.string.ask_to_join)
                        else -> stringResource(R.string.join_call)
                    }
                    PrimaryButton(
                        joinLabel,
                        Modifier.fillMaxWidth(),
                        enabled = inThisCall || !inCall,
                        onClick = onJoin,
                    )
                    if (inCall && !inThisCall) {
                        Spacer(Modifier.height(10.dp))
                        TextMMD(stringResource(R.string.already_in_call_hint), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

/** Picks an existing conversation to send a Signal Call Link to. */
@Composable
fun SendCallLinkPickerScreen(
    threads: List<ThreadItem>,
    onBack: () -> Unit,
    onPick: (Long) -> Unit,
) {
    Screen(stringResource(R.string.send_call_link_to), onBack) {
        LazyColumn(Modifier.fillMaxSize()) {
            items(threads.size, key = { threads[it].id }) { i ->
                val t = threads[i]
                ListRow(t.title, onClick = { onPick(t.id) })
            }
        }
    }
}
