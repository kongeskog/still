//! BoltFFI boundary for Still's Rust core.
//!
//! Installs `1Password/zeroizing-alloc` as the global Rust allocator so every heap allocation
//! inside this shared library is scrubbed to zeros immediately upon deallocation.

use std::path::Path;
use std::sync::{Arc, OnceLock, RwLock};

use boltffi::*;
use still_core::calls::{CallHangupKind, OutgoingCallMessage};
use still_core::engine::{
    AttachmentKind, DecodedCallSignaling, EngineEventSink, MessageNotification, StillEngine,
};
use still_core::labels::Labels;
use still_core::platform::{LinkState, PlatformPower};
use zeroize::Zeroizing;
use zeroizing_alloc::ZeroAlloc;

#[global_allocator]
static ALLOC: ZeroAlloc<std::alloc::System> = ZeroAlloc(std::alloc::System);

boltffi::scaffolding!();

// --- Minimal privacy-safe log forwarder to Android Logcat via FfiEventCallback ---

static LOG_SINK: OnceLock<RwLock<Option<Arc<dyn FfiEventCallback>>>> = OnceLock::new();
static LOGGER_INSTALLED: OnceLock<()> = OnceLock::new();

struct FfiLogger;

impl log::Log for FfiLogger {
    fn enabled(&self, metadata: &log::Metadata<'_>) -> bool {
        metadata.level() <= log::Level::Info
    }

    fn log(&self, record: &log::Record<'_>) {
        if !self.enabled(record.metadata()) {
            return;
        }
        let target = record.target();
        if !target.starts_with("still_") {
            return;
        }
        let cb = LOG_SINK
            .get()
            .and_then(|lock| lock.read().ok())
            .and_then(|guard| guard.as_ref().map(Arc::clone));
        if let Some(cb) = cb {
            let level = match record.level() {
                log::Level::Error => 6,
                log::Level::Warn => 5,
                log::Level::Info => 4,
                log::Level::Debug => 3,
                log::Level::Trace => 2,
            };
            cb.on_log(level, target.to_owned(), format!("{}", record.args()));
        }
    }

    fn flush(&self) {}
}

static FFI_LOGGER: FfiLogger = FfiLogger;

fn install_logger(cb: Arc<dyn FfiEventCallback>) {
    let slot = LOG_SINK.get_or_init(|| RwLock::new(None));
    if let Ok(mut guard) = slot.write() {
        *guard = Some(cb);
    }
    LOGGER_INSTALLED.get_or_init(|| {
        let _ = log::set_logger(&FFI_LOGGER);
        log::set_max_level(log::LevelFilter::Info);
    });
}

fn clear_logger() {
    if let Some(slot) = LOG_SINK.get()
        && let Ok(mut guard) = slot.write()
    {
        *guard = None;
    }
}

// --- BoltFFI Data Types ---

#[data]
#[derive(Clone, Debug)]
pub struct CoreDiagnostics {
    pub sqlite_version: String,
    pub codec_version: String,
    pub cipher_suite: String,
    pub signal_chat_host: String,
    pub kyber1024_pub_bytes: u32,
    pub db_roundtrip_ok: bool,
    pub wrong_key_rejected: bool,
    pub zeroizing_alloc_active: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct StillFfiError {
    pub message: String,
}

fn to_ffi_err(e: impl std::fmt::Display) -> StillFfiError {
    StillFfiError {
        message: e.to_string(),
    }
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiAccountInfo {
    pub number: Option<String>,
    pub device_id: i32,
    pub aci: String,
}

#[data]
#[derive(Copy, Clone, Debug)]
pub struct FfiSettings {
    pub read_receipts: bool,
    pub typing_indicators: bool,
    pub notifications: bool,
    pub preview: i32,
    pub enter_sends: bool,
    pub large_text: bool,
}

/// Translations of [`Labels`]; templates contain one `{}`.
#[data]
#[derive(Clone, Debug)]
pub struct FfiLabels {
    pub unnamed_group: String,
    pub note_to_self: String,
    pub unknown_contact: String,
    pub unknown: String,
    pub you: String,
    pub mention_you: String,
    pub mention_someone: String,
    pub photo: String,
    pub voice_note: String,
    pub file: String,
    pub attachment: String,
    pub sticker: String,
    pub contact: String,
    pub payment: String,
    pub badge: String,
    pub view_once: String,
    pub view_once_unsupported: String,
    pub poll: String,
    pub poll_unsupported: String,
    pub poll_question: String,
    pub voice_call: String,
    pub video_call: String,
    pub group_updated: String,
    pub group_call_started: String,
    pub left_group: String,
    pub timer_off: String,
    pub timer_set: String,
    pub weeks: String,
    pub days: String,
    pub hours: String,
    pub minutes: String,
    pub seconds: String,
    pub history_waiting: String,
    pub history_downloading: String,
    pub history_reading: String,
    pub history_progress: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiThreadSummary {
    pub id: i64,
    pub title: String,
    pub snippet: String,
    pub time: i64,
    pub unread: i32,
    pub is_group: bool,
    pub is_self: bool,
    pub expire_timer: i32,
    pub can_edit: bool,
    pub muted: bool,
    pub pinned: bool,
    pub blocked: bool,
    pub archived: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiContact {
    pub id: i64,
    pub name: String,
    pub number: Option<String>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiMember {
    pub id: i64,
    pub name: String,
}

#[data]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FfiAttachmentKind {
    Photo,
    Voice,
    File,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiChatAttachment {
    pub id: i64,
    pub kind: FfiAttachmentKind,
    pub path: Option<String>,
    pub name: String,
    pub size: i64,
    pub content_type: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiChatMessage {
    pub id: i64,
    pub outgoing: bool,
    pub sender: Option<String>,
    pub body: String,
    pub sent_at: i64,
    pub status: i32,
    pub edited: bool,
    pub quote: Option<String>,
    pub reactions: Option<String>,
    pub attachments: Vec<FfiChatAttachment>,
    pub is_event: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiSearchHit {
    pub message_id: i64,
    pub thread_id: i64,
    pub title: String,
    pub body: String,
    pub time: i64,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiMessageNotification {
    pub thread_id: i64,
    pub title: String,
    pub sender: String,
    pub is_group: bool,
    pub body: String,
    pub time_ms: i64,
    pub preview_mode: i32,
}

#[data]
#[derive(Clone, Debug)]
pub enum FfiLinkState {
    Connecting,
    ShowCode { url: String },
    Registering,
    Linked,
    Failed { reason: String },
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiLinkedDevice {
    pub id: i32,
    pub name: String,
    pub last_seen: i64,
}

#[data]
#[derive(Clone, Copy, Debug)]
pub struct FfiLinkCodeInfo {
    pub valid: bool,
    pub supports_history_transfer: bool,
}

#[data]
#[derive(Clone, Debug)]
pub enum FfiLinkDeviceOutcome {
    Linked,
    LinkedWithoutHistory { reason: String },
    BadCode,
    LimitReached,
    NotPrimary,
    NotConnected,
    Failed { reason: String },
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCallPeerInfo {
    pub aci: String,
    pub thread_id: i64,
    pub name: String,
    pub blocked: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCallIdentityKeys {
    pub remote_public_key_32: Vec<u8>,
    pub local_public_key_32: Vec<u8>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiTurnServer {
    pub username: Option<String>,
    pub password: Option<String>,
    pub hostname: Option<String>,
    pub urls: Vec<String>,
    pub urls_with_ips: Vec<String>,
}

#[data]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FfiCallHangupKind {
    Normal,
    Accepted,
    Declined,
    Busy,
    NeedPermission,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCallOffer {
    pub call_id: i64,
    pub video: bool,
    pub opaque: Vec<u8>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCallAnswer {
    pub call_id: i64,
    pub opaque: Vec<u8>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCallIceUpdate {
    pub call_id: i64,
    pub opaque: Vec<u8>,
}

#[data]
#[derive(Copy, Clone, Debug)]
pub struct FfiCallHangup {
    pub call_id: i64,
    pub kind: FfiCallHangupKind,
    pub device_id: i32,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiIncomingCall {
    pub sender_aci: String,
    pub sender_device_id: i32,
    pub age_seconds: i64,
    pub offer: Option<FfiCallOffer>,
    pub answer: Option<FfiCallAnswer>,
    pub ice_updates: Vec<FfiCallIceUpdate>,
    pub hangup: Option<FfiCallHangup>,
    pub busy_call_id: Option<i64>,
    pub opaque: Option<Vec<u8>>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiHttpHeader {
    pub name: String,
    pub value: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCallingHttpReply {
    pub status: i32,
    pub body: Vec<u8>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiGroupCallPeerInfo {
    pub thread_id: i64,
    pub group_id: Vec<u8>,
    pub name: String,
    pub member_count: i32,
    pub blocked: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiGroupCallMemberCipher {
    pub aci: String,
    pub ciphertext: Vec<u8>,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiDisplayNameEntry {
    pub aci: String,
    pub name: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct FfiCreateCallLinkAuth {
    pub presentation: Vec<u8>,
    pub public_params: Vec<u8>,
}

#[data]
#[derive(Clone)]
pub struct FfiCallLinkRow {
    pub room_id: String,
    pub root_key: Vec<u8>,
    pub admin_passkey: Option<Vec<u8>>,
    pub name: String,
    pub require_approval: bool,
    pub revoked: bool,
    pub created_at: i64,
}

impl std::fmt::Debug for FfiCallLinkRow {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FfiCallLinkRow")
            .field("room_id", &self.room_id)
            .field("root_key_len", &self.root_key.len())
            .field("has_admin_passkey", &self.admin_passkey.is_some())
            .field("name_len", &self.name.len())
            .field("require_approval", &self.require_approval)
            .field("revoked", &self.revoked)
            .field("created_at", &self.created_at)
            .finish()
    }
}

// --- Platform & Event Callback Traits ---

#[export]
pub trait FfiPlatformPower: Send + Sync {
    fn is_interactive(&self) -> bool;
    fn hold_wakelock(&self, millis: i64);
    fn release_wakelock(&self);
    fn sleep_awake(&self, millis: i64);
    fn cancel_sleep(&self);
}

#[export]
pub trait FfiEventCallback: Send + Sync {
    fn on_connection_state(&self, label: String);
    fn on_data_changed(&self);
    fn on_new_message(&self, notification: FfiMessageNotification);
    fn on_read_elsewhere(&self, thread_id: i64);
    fn on_typing(&self, thread_id: i64, started: bool);
    fn on_history_status(&self, status: Option<String>);
    fn on_link_transfer_status(&self, status: Option<String>);
    fn on_link_state(&self, state: FfiLinkState);
    fn on_incoming_call(&self, call: FfiIncomingCall);
    fn on_group_call_update(&self, thread_id: i64, era_id: Option<String>);
    fn on_log(&self, level: i32, tag: String, message: String);
}

struct PowerAdapter(Arc<dyn FfiPlatformPower>);

impl PlatformPower for PowerAdapter {
    fn is_interactive(&self) -> bool {
        self.0.is_interactive()
    }

    fn hold_wakelock(&self, millis: u64) {
        self.0.hold_wakelock(millis as i64);
    }

    fn release_wakelock(&self) {
        self.0.release_wakelock();
    }

    fn sleep_awake(&self, millis: u64) {
        self.0.sleep_awake(millis as i64);
    }

    fn cancel_sleep(&self) {
        self.0.cancel_sleep();
    }
}

struct EventAdapter(Arc<dyn FfiEventCallback>);

impl EngineEventSink for EventAdapter {
    fn on_connection_state(&self, label: String) {
        self.0.on_connection_state(label);
    }

    fn on_data_changed(&self) {
        self.0.on_data_changed();
    }

    fn on_new_message(&self, n: MessageNotification) {
        self.0.on_new_message(FfiMessageNotification {
            thread_id: n.thread_id,
            title: n.title,
            sender: n.sender,
            is_group: n.is_group,
            body: n.body,
            time_ms: n.time_ms,
            preview_mode: n.preview_mode,
        });
    }

    fn on_read_elsewhere(&self, thread_id: i64) {
        self.0.on_read_elsewhere(thread_id);
    }

    fn on_typing(&self, thread_id: i64, started: bool) {
        self.0.on_typing(thread_id, started);
    }

    fn on_history_status(&self, status: Option<String>) {
        self.0.on_history_status(status);
    }

    fn on_link_transfer_status(&self, status: Option<String>) {
        self.0.on_link_transfer_status(status);
    }

    fn on_link_state(&self, state: LinkState) {
        let ffi = match state {
            LinkState::Connecting => FfiLinkState::Connecting,
            LinkState::ShowCode(url) => FfiLinkState::ShowCode { url },
            LinkState::Registering => FfiLinkState::Registering,
            LinkState::Linked => FfiLinkState::Linked,
            LinkState::Failed(reason) => FfiLinkState::Failed { reason },
        };
        self.0.on_link_state(ffi);
    }

    fn on_incoming_call(&self, call: DecodedCallSignaling) {
        self.0.on_incoming_call(FfiIncomingCall {
            sender_aci: call.sender_aci,
            sender_device_id: call.sender_device_id,
            age_seconds: call.age_seconds,
            offer: call.offer.map(|o| FfiCallOffer {
                call_id: o.call_id,
                video: o.video,
                opaque: o.opaque,
            }),
            answer: call.answer.map(|a| FfiCallAnswer {
                call_id: a.call_id,
                opaque: a.opaque,
            }),
            ice_updates: call
                .ice_updates
                .into_iter()
                .map(|u| FfiCallIceUpdate {
                    call_id: u.call_id,
                    opaque: u.opaque,
                })
                .collect(),
            hangup: call.hangup.map(|h| FfiCallHangup {
                call_id: h.call_id,
                kind: match h.kind {
                    CallHangupKind::Normal => FfiCallHangupKind::Normal,
                    CallHangupKind::Accepted => FfiCallHangupKind::Accepted,
                    CallHangupKind::Declined => FfiCallHangupKind::Declined,
                    CallHangupKind::Busy => FfiCallHangupKind::Busy,
                    CallHangupKind::NeedPermission => FfiCallHangupKind::NeedPermission,
                },
                device_id: h.device_id,
            }),
            busy_call_id: call.busy_call_id,
            opaque: call.opaque,
        });
    }

    fn on_group_call_update(&self, thread_id: i64, era_id: Option<String>) {
        self.0.on_group_call_update(thread_id, era_id);
    }
}

// --- Exported Stateful StillCore Handle ---

#[export]
pub struct StillCore {
    inner: StillEngine,
}

#[export]
impl StillCore {
    pub fn open(
        db_path: String,
        legacy_plaintext_path: Option<String>,
        attachments_dir: String,
        db_key: Vec<u8>,
        power: Arc<dyn FfiPlatformPower>,
        events: Arc<dyn FfiEventCallback>,
    ) -> Result<Self, StillFfiError> {
        let log_cb = Arc::clone(&events);
        let key = Zeroizing::new(db_key);
        let engine = StillEngine::open_or_migrate(
            Path::new(&db_path),
            legacy_plaintext_path.as_deref().map(Path::new),
            Path::new(&attachments_dir),
            &key,
            Arc::new(PowerAdapter(power)),
            Arc::new(EventAdapter(events)),
        )
        .map_err(to_ffi_err)?;
        install_logger(log_cb);
        Ok(Self { inner: engine })
    }

    /// Sets the text the core writes into conversations; call again when the language changes.
    pub fn set_labels(&self, labels: FfiLabels) {
        self.inner.set_labels(Labels {
            unnamed_group: labels.unnamed_group,
            note_to_self: labels.note_to_self,
            unknown_contact: labels.unknown_contact,
            unknown: labels.unknown,
            you: labels.you,
            mention_you: labels.mention_you,
            mention_someone: labels.mention_someone,
            photo: labels.photo,
            voice_note: labels.voice_note,
            file: labels.file,
            attachment: labels.attachment,
            sticker: labels.sticker,
            contact: labels.contact,
            payment: labels.payment,
            badge: labels.badge,
            view_once: labels.view_once,
            view_once_unsupported: labels.view_once_unsupported,
            poll: labels.poll,
            poll_unsupported: labels.poll_unsupported,
            poll_question: labels.poll_question,
            voice_call: labels.voice_call,
            video_call: labels.video_call,
            group_updated: labels.group_updated,
            group_call_started: labels.group_call_started,
            left_group: labels.left_group,
            timer_off: labels.timer_off,
            timer_set: labels.timer_set,
            weeks: labels.weeks,
            days: labels.days,
            hours: labels.hours,
            minutes: labels.minutes,
            seconds: labels.seconds,
            history_waiting: labels.history_waiting,
            history_downloading: labels.history_downloading,
            history_reading: labels.history_reading,
            history_progress: labels.history_progress,
        });
    }

    pub fn account_info(&self) -> Result<Option<FfiAccountInfo>, StillFfiError> {
        let info = self.inner.account_info().map_err(to_ffi_err)?;
        Ok(info.map(|a| FfiAccountInfo {
            number: a.number,
            device_id: a.device_id,
            aci: a.aci,
        }))
    }

    pub fn start_receiving(&self) -> Result<bool, StillFfiError> {
        self.inner.start_receiving().map_err(to_ffi_err)
    }

    pub fn notify_network_changed(&self) {
        self.inner.notify_network_changed();
    }

    pub fn shutdown(&self) {
        self.inner.shutdown();
        clear_logger();
    }

    // --- Settings ---

    pub fn settings(&self) -> Result<FfiSettings, StillFfiError> {
        let s = self.inner.settings().map_err(to_ffi_err)?;
        Ok(FfiSettings {
            read_receipts: s.read_receipts,
            typing_indicators: s.typing_indicators,
            notifications: s.notifications,
            preview: s.preview,
            enter_sends: s.enter_sends,
            large_text: s.large_text,
        })
    }

    pub fn update_settings(&self, settings: FfiSettings) -> Result<(), StillFfiError> {
        self.inner
            .update_settings(still_core::engine::AppSettings {
                read_receipts: settings.read_receipts,
                typing_indicators: settings.typing_indicators,
                notifications: settings.notifications,
                preview: settings.preview,
                enter_sends: settings.enter_sends,
                large_text: settings.large_text,
            })
            .map_err(to_ffi_err)
    }

    // --- Queries ---

    pub fn threads(&self, archived: bool) -> Result<Vec<FfiThreadSummary>, StillFfiError> {
        let list = self.inner.threads(archived).map_err(to_ffi_err)?;
        Ok(list.into_iter().map(map_thread).collect())
    }

    pub fn archived_count(&self) -> Result<i32, StillFfiError> {
        self.inner.archived_count().map_err(to_ffi_err)
    }

    pub fn thread(&self, id: i64) -> Result<Option<FfiThreadSummary>, StillFfiError> {
        let row = self.inner.thread(id).map_err(to_ffi_err)?;
        Ok(row.map(map_thread))
    }

    pub fn contacts(&self) -> Result<Vec<FfiContact>, StillFfiError> {
        let list = self.inner.contacts().map_err(to_ffi_err)?;
        Ok(list
            .into_iter()
            .map(|c| FfiContact {
                id: c.id,
                name: c.name,
                number: c.number,
            })
            .collect())
    }

    pub fn thread_with(&self, contact_id: i64) -> Result<i64, StillFfiError> {
        self.inner.thread_with(contact_id).map_err(to_ffi_err)
    }

    pub fn group_members(&self, thread_id: i64) -> Result<Vec<FfiMember>, StillFfiError> {
        let list = self.inner.group_members(thread_id).map_err(to_ffi_err)?;
        Ok(list
            .into_iter()
            .map(|m| FfiMember {
                id: m.id,
                name: m.name,
            })
            .collect())
    }

    pub fn messages(
        &self,
        thread_id: i64,
        limit: i32,
    ) -> Result<Vec<FfiChatMessage>, StillFfiError> {
        let list = self.inner.messages(thread_id, limit).map_err(to_ffi_err)?;
        Ok(list.into_iter().map(map_chat_message).collect())
    }

    pub fn message(&self, message_id: i64) -> Result<Option<FfiChatMessage>, StillFfiError> {
        let row = self.inner.message(message_id).map_err(to_ffi_err)?;
        Ok(row.map(map_chat_message))
    }

    pub fn search(&self, query: String) -> Result<Vec<FfiSearchHit>, StillFfiError> {
        let list = self.inner.search(&query).map_err(to_ffi_err)?;
        Ok(list
            .into_iter()
            .map(|h| FfiSearchHit {
                message_id: h.message_id,
                thread_id: h.thread_id,
                title: h.title,
                body: h.body,
                time: h.time,
            })
            .collect())
    }

    pub fn safety_number(&self, thread_id: i64) -> Result<Option<String>, StillFfiError> {
        self.inner.safety_number(thread_id).map_err(to_ffi_err)
    }

    pub fn read_attachment_bytes(&self, local_path: String) -> Result<Vec<u8>, StillFfiError> {
        self.inner
            .read_attachment_bytes(&local_path)
            .map_err(to_ffi_err)
    }

    pub fn decrypt_attachment_to_file(
        &self,
        local_path: String,
        dest_path: String,
    ) -> Result<(), StillFfiError> {
        self.inner
            .decrypt_attachment_to_file(&local_path, &dest_path)
            .map_err(to_ffi_err)
    }

    // --- Commands ---

    pub fn send_text(
        &self,
        thread_id: i64,
        text: String,
        reply_to: Option<i64>,
    ) -> Result<(), StillFfiError> {
        self.inner
            .send_text(thread_id, &text, reply_to)
            .map_err(to_ffi_err)
    }

    pub fn send_file(
        &self,
        thread_id: i64,
        source_path: String,
        content_type: String,
        file_name: Option<String>,
        voice_note: bool,
    ) -> Result<(), StillFfiError> {
        self.inner
            .send_file(
                thread_id,
                &source_path,
                &content_type,
                file_name.as_deref(),
                voice_note,
            )
            .map_err(to_ffi_err)
    }

    pub fn retry_message(&self, message_id: i64, thread_id: i64) -> Result<(), StillFfiError> {
        self.inner
            .retry_message(message_id, thread_id)
            .map_err(to_ffi_err)
    }

    pub fn download_attachment(&self, attachment_id: i64) {
        self.inner.download_attachment(attachment_id);
    }

    pub fn mark_read(&self, thread_id: i64) -> Result<(), StillFfiError> {
        self.inner.mark_read(thread_id).map_err(to_ffi_err)
    }

    pub fn mark_unread(&self, thread_id: i64) -> Result<(), StillFfiError> {
        self.inner.mark_unread(thread_id).map_err(to_ffi_err)
    }

    pub fn react(&self, message_id: i64, emoji: String) {
        self.inner.react(message_id, &emoji);
    }

    pub fn edit_message(&self, message_id: i64, text: String) {
        self.inner.edit_message(message_id, &text);
    }

    pub fn delete_for_me(&self, message_id: i64) -> Result<(), StillFfiError> {
        self.inner.delete_for_me(message_id).map_err(to_ffi_err)
    }

    pub fn delete_for_everyone(&self, message_id: i64) {
        self.inner.delete_for_everyone(message_id);
    }

    pub fn clear_conversation(&self, thread_id: i64) -> Result<(), StillFfiError> {
        self.inner.clear_conversation(thread_id).map_err(to_ffi_err)
    }

    pub fn set_muted(&self, thread_id: i64, muted: bool) -> Result<(), StillFfiError> {
        self.inner.set_muted(thread_id, muted).map_err(to_ffi_err)
    }

    pub fn set_pinned(&self, thread_id: i64, pinned: bool) -> Result<(), StillFfiError> {
        self.inner.set_pinned(thread_id, pinned).map_err(to_ffi_err)
    }

    pub fn set_blocked(&self, thread_id: i64, blocked: bool) -> Result<(), StillFfiError> {
        self.inner
            .set_blocked(thread_id, blocked)
            .map_err(to_ffi_err)
    }

    pub fn set_archived(&self, thread_id: i64, archived: bool) -> Result<(), StillFfiError> {
        self.inner
            .set_archived(thread_id, archived)
            .map_err(to_ffi_err)
    }

    pub fn set_timer(&self, thread_id: i64, seconds: i32) {
        self.inner.set_timer(thread_id, seconds);
    }

    pub fn typing(&self, thread_id: i64, started: bool) {
        self.inner.typing(thread_id, started);
    }

    pub fn create_group(
        &self,
        name: String,
        contact_ids: Vec<i64>,
    ) -> Result<Option<i64>, StillFfiError> {
        self.inner
            .create_group(&name, &contact_ids)
            .map_err(to_ffi_err)
    }

    pub fn rename_group(&self, thread_id: i64, name: String) {
        self.inner.rename_group(thread_id, &name);
    }

    pub fn add_group_member(&self, thread_id: i64, contact_id: i64) {
        self.inner.add_group_member(thread_id, contact_id);
    }

    pub fn remove_group_member(&self, thread_id: i64, member_id: i64) {
        self.inner.remove_group_member(thread_id, member_id);
    }

    pub fn leave_group(&self, thread_id: i64) {
        self.inner.leave_group(thread_id);
    }

    // --- Linking & Primary Device ---

    pub fn start_linking(&self, device_name: String) {
        self.inner.start_linking(&device_name);
    }

    pub fn cancel_linking(&self) {
        self.inner.cancel_linking();
    }

    pub fn become_main_device(&self) -> Option<String> {
        self.inner.become_main_device()
    }

    pub fn linked_devices(&self) -> Option<Vec<FfiLinkedDevice>> {
        self.inner.linked_devices().map(|list| {
            list.into_iter()
                .map(|d| FfiLinkedDevice {
                    id: d.id,
                    name: d.name,
                    last_seen: d.last_seen,
                })
                .collect()
        })
    }

    pub fn remove_linked_device(&self, device_id: i32) -> bool {
        self.inner.remove_linked_device(device_id)
    }

    pub fn inspect_link_code(&self, code: String) -> FfiLinkCodeInfo {
        let info = self.inner.inspect_link_code(&code);
        FfiLinkCodeInfo {
            valid: info.valid,
            supports_history_transfer: info.supports_history_transfer,
        }
    }

    pub fn cancel_link_other_device(&self) {
        self.inner.cancel_link_other_device();
    }

    pub fn link_other_device(&self, code: String, transfer_history: bool) -> FfiLinkDeviceOutcome {
        match self.inner.link_other_device(&code, transfer_history) {
            still_core::linking::LinkDeviceOutcome::Linked => FfiLinkDeviceOutcome::Linked,
            still_core::linking::LinkDeviceOutcome::LinkedWithoutHistory(reason) => {
                FfiLinkDeviceOutcome::LinkedWithoutHistory { reason }
            }
            still_core::linking::LinkDeviceOutcome::BadCode => FfiLinkDeviceOutcome::BadCode,
            still_core::linking::LinkDeviceOutcome::LimitReached => {
                FfiLinkDeviceOutcome::LimitReached
            }
            still_core::linking::LinkDeviceOutcome::NotPrimary => FfiLinkDeviceOutcome::NotPrimary,
            still_core::linking::LinkDeviceOutcome::NotConnected => {
                FfiLinkDeviceOutcome::NotConnected
            }
            still_core::linking::LinkDeviceOutcome::Failed(reason) => {
                FfiLinkDeviceOutcome::Failed { reason }
            }
        }
    }

    // --- RingRTC Calling Bridge ---

    pub fn call_peer_for_thread(
        &self,
        thread_id: i64,
    ) -> Result<Option<FfiCallPeerInfo>, StillFfiError> {
        let info = self
            .inner
            .call_peer_for_thread(thread_id)
            .map_err(to_ffi_err)?;
        Ok(info.map(|p| FfiCallPeerInfo {
            aci: p.aci,
            thread_id: p.thread_id,
            name: p.name,
            blocked: p.blocked,
        }))
    }

    pub fn call_peer_for_aci(&self, aci: String) -> Result<Option<FfiCallPeerInfo>, StillFfiError> {
        let info = self.inner.call_peer_for_aci(&aci).map_err(to_ffi_err)?;
        Ok(info.map(|p| FfiCallPeerInfo {
            aci: p.aci,
            thread_id: p.thread_id,
            name: p.name,
            blocked: p.blocked,
        }))
    }

    pub fn call_identity_keys(
        &self,
        remote_aci: String,
    ) -> Result<Option<FfiCallIdentityKeys>, StillFfiError> {
        let keys = self
            .inner
            .call_identity_keys(&remote_aci)
            .map_err(to_ffi_err)?;
        Ok(keys.map(|k| FfiCallIdentityKeys {
            remote_public_key_32: k.remote_public_key_32,
            local_public_key_32: k.local_public_key_32,
        }))
    }

    pub fn fetch_turn_servers(&self) -> Result<Vec<FfiTurnServer>, StillFfiError> {
        let servers = self.inner.fetch_turn_servers().map_err(to_ffi_err)?;
        Ok(servers
            .into_iter()
            .map(|s| FfiTurnServer {
                username: s.username,
                password: s.password,
                hostname: s.hostname,
                urls: s.urls,
                urls_with_ips: s.urls_with_ips,
            })
            .collect())
    }

    pub fn send_call_offer(
        &self,
        remote_aci: String,
        call_id: i64,
        video: bool,
        opaque: Vec<u8>,
        destination_device_id: Option<i32>,
    ) -> bool {
        self.inner.send_call_signaling(
            &remote_aci,
            OutgoingCallMessage::Offer {
                call_id: call_id as u64,
                video,
                opaque,
                destination_device_id: destination_device_id.map(|d| d as u32),
            },
        )
    }

    pub fn send_call_answer(
        &self,
        remote_aci: String,
        call_id: i64,
        opaque: Vec<u8>,
        destination_device_id: Option<i32>,
    ) -> bool {
        self.inner.send_call_signaling(
            &remote_aci,
            OutgoingCallMessage::Answer {
                call_id: call_id as u64,
                opaque,
                destination_device_id: destination_device_id.map(|d| d as u32),
            },
        )
    }

    pub fn send_call_ice_updates(
        &self,
        remote_aci: String,
        call_id: i64,
        candidates: Vec<Vec<u8>>,
        destination_device_id: Option<i32>,
    ) -> bool {
        self.inner.send_call_signaling(
            &remote_aci,
            OutgoingCallMessage::IceUpdates {
                call_id: call_id as u64,
                candidates,
                destination_device_id: destination_device_id.map(|d| d as u32),
            },
        )
    }

    pub fn send_call_hangup(
        &self,
        remote_aci: String,
        call_id: i64,
        kind: FfiCallHangupKind,
        device_id: i32,
        destination_device_id: Option<i32>,
    ) -> bool {
        let kind = match kind {
            FfiCallHangupKind::Normal => CallHangupKind::Normal,
            FfiCallHangupKind::Accepted => CallHangupKind::Accepted,
            FfiCallHangupKind::Declined => CallHangupKind::Declined,
            FfiCallHangupKind::Busy => CallHangupKind::Busy,
            FfiCallHangupKind::NeedPermission => CallHangupKind::NeedPermission,
        };
        self.inner.send_call_signaling(
            &remote_aci,
            OutgoingCallMessage::Hangup {
                call_id: call_id as u64,
                kind,
                device_id: device_id as u32,
                destination_device_id: destination_device_id.map(|d| d as u32),
            },
        )
    }

    pub fn send_call_busy(
        &self,
        remote_aci: String,
        call_id: i64,
        destination_device_id: Option<i32>,
    ) -> bool {
        self.inner.send_call_signaling(
            &remote_aci,
            OutgoingCallMessage::Busy {
                call_id: call_id as u64,
                destination_device_id: destination_device_id.map(|d| d as u32),
            },
        )
    }

    // --- Group Calls & Call Links ---

    pub fn sfu_url(&self) -> String {
        StillEngine::sfu_url().to_owned()
    }

    pub fn endorsement_public_key(&self) -> Result<Vec<u8>, StillFfiError> {
        self.inner.endorsement_public_key().map_err(to_ffi_err)
    }

    pub fn send_sfu_http_request(
        &self,
        url: String,
        method: String,
        headers: Vec<FfiHttpHeader>,
        body: Option<Vec<u8>>,
    ) -> Result<FfiCallingHttpReply, StillFfiError> {
        let pairs: Vec<(String, String)> = headers.into_iter().map(|h| (h.name, h.value)).collect();
        let reply = self
            .inner
            .send_sfu_http_request(&url, &method, &pairs, body.as_deref())
            .map_err(to_ffi_err)?;
        Ok(FfiCallingHttpReply {
            status: i32::from(reply.status),
            body: reply.body,
        })
    }

    pub fn group_call_peer_for_thread(
        &self,
        thread_id: i64,
    ) -> Result<Option<FfiGroupCallPeerInfo>, StillFfiError> {
        let info = self
            .inner
            .group_call_peer_for_thread(thread_id)
            .map_err(to_ffi_err)?;
        Ok(info.map(|g| FfiGroupCallPeerInfo {
            thread_id: g.thread_id,
            group_id: g.group_id,
            name: g.name,
            member_count: g.member_count as i32,
            blocked: g.blocked,
        }))
    }

    pub fn group_call_peer_for_group_id(
        &self,
        group_id: Vec<u8>,
    ) -> Result<Option<FfiGroupCallPeerInfo>, StillFfiError> {
        let info = self
            .inner
            .group_call_peer_for_group_id(&group_id)
            .map_err(to_ffi_err)?;
        Ok(info.map(|g| FfiGroupCallPeerInfo {
            thread_id: g.thread_id,
            group_id: g.group_id,
            name: g.name,
            member_count: g.member_count as i32,
            blocked: g.blocked,
        }))
    }

    pub fn group_call_member_ciphers(
        &self,
        thread_id: i64,
    ) -> Result<Vec<FfiGroupCallMemberCipher>, StillFfiError> {
        let list = self
            .inner
            .group_call_member_ciphers(thread_id)
            .map_err(to_ffi_err)?;
        Ok(list
            .into_iter()
            .map(|m| FfiGroupCallMemberCipher {
                aci: m.aci,
                ciphertext: m.ciphertext,
            })
            .collect())
    }

    pub fn group_call_membership_proof(&self, thread_id: i64) -> Result<Vec<u8>, StillFfiError> {
        self.inner
            .group_call_membership_proof(thread_id)
            .map_err(to_ffi_err)
    }

    pub fn send_call_opaque(&self, remote_aci: String, data: Vec<u8>, urgent: bool) -> bool {
        self.inner
            .send_call_signaling(&remote_aci, OutgoingCallMessage::Opaque { data, urgent })
    }

    pub fn send_call_opaque_to_group(
        &self,
        group_id: Vec<u8>,
        data: Vec<u8>,
        urgent: bool,
        override_acis: Vec<String>,
    ) -> bool {
        self.inner
            .send_call_opaque_to_group(&group_id, data, urgent, &override_acis)
    }

    pub fn send_group_call_update(&self, thread_id: i64, era_id: Option<String>) {
        self.inner.send_group_call_update(thread_id, era_id);
    }

    pub fn resolve_display_names(
        &self,
        acis: Vec<String>,
    ) -> Result<Vec<FfiDisplayNameEntry>, StillFfiError> {
        let list = self
            .inner
            .resolve_display_names(&acis)
            .map_err(to_ffi_err)?;
        Ok(list
            .into_iter()
            .map(|(aci, name)| FfiDisplayNameEntry { aci, name })
            .collect())
    }

    pub fn call_link_auth_presentation(&self, root_key: Vec<u8>) -> Result<Vec<u8>, StillFfiError> {
        self.inner
            .call_link_auth_presentation(&root_key)
            .map_err(to_ffi_err)
    }

    pub fn create_call_link_auth(
        &self,
        room_id: Vec<u8>,
        root_key: Vec<u8>,
    ) -> Result<FfiCreateCallLinkAuth, StillFfiError> {
        let (presentation, public_params) = self
            .inner
            .create_call_link_auth(&room_id, &root_key)
            .map_err(to_ffi_err)?;
        Ok(FfiCreateCallLinkAuth {
            presentation,
            public_params,
        })
    }

    pub fn list_call_links(&self) -> Result<Vec<FfiCallLinkRow>, StillFfiError> {
        let rows = self.inner.list_call_links().map_err(to_ffi_err)?;
        Ok(rows.into_iter().map(map_call_link_row).collect())
    }

    pub fn get_call_link(&self, room_id: String) -> Result<Option<FfiCallLinkRow>, StillFfiError> {
        let row = self.inner.get_call_link(&room_id).map_err(to_ffi_err)?;
        Ok(row.map(map_call_link_row))
    }

    pub fn save_call_link(
        &self,
        row: FfiCallLinkRow,
        sync_to_storage: bool,
    ) -> Result<(), StillFfiError> {
        self.inner
            .save_call_link(
                still_core::engine::CallLinkRow {
                    room_id: row.room_id,
                    root_key: row.root_key,
                    admin_passkey: row.admin_passkey,
                    name: row.name,
                    require_approval: row.require_approval,
                    revoked: row.revoked,
                    created_at: row.created_at,
                },
                sync_to_storage,
            )
            .map_err(to_ffi_err)
    }

    pub fn update_call_link_state(
        &self,
        room_id: String,
        name: String,
        require_approval: bool,
        revoked: bool,
    ) -> Result<(), StillFfiError> {
        self.inner
            .update_call_link_state(&room_id, &name, require_approval, revoked)
            .map_err(to_ffi_err)
    }

    pub fn revoke_call_link(&self, room_id: String) -> Result<(), StillFfiError> {
        self.inner.revoke_call_link(&room_id).map_err(to_ffi_err)
    }

    pub fn refresh_storage_now(&self) {
        self.inner.refresh_storage_now();
    }
}

fn map_call_link_row(r: still_core::engine::CallLinkRow) -> FfiCallLinkRow {
    FfiCallLinkRow {
        room_id: r.room_id,
        root_key: r.root_key,
        admin_passkey: r.admin_passkey,
        name: r.name,
        require_approval: r.require_approval,
        revoked: r.revoked,
        created_at: r.created_at,
    }
}

fn map_thread(t: still_core::engine::ThreadSummary) -> FfiThreadSummary {
    FfiThreadSummary {
        id: t.id,
        title: t.title,
        snippet: t.snippet,
        time: t.time,
        unread: t.unread,
        is_group: t.is_group,
        is_self: t.is_self,
        expire_timer: t.expire_timer,
        can_edit: t.can_edit,
        muted: t.muted,
        pinned: t.pinned,
        blocked: t.blocked,
        archived: t.archived,
    }
}

fn map_chat_message(m: still_core::engine::ChatMessage) -> FfiChatMessage {
    FfiChatMessage {
        id: m.id,
        outgoing: m.outgoing,
        sender: m.sender,
        body: m.body,
        sent_at: m.sent_at,
        status: m.status,
        edited: m.edited,
        quote: m.quote,
        reactions: m.reactions,
        attachments: m
            .attachments
            .into_iter()
            .map(|a| FfiChatAttachment {
                id: a.id,
                kind: match a.kind {
                    AttachmentKind::Photo => FfiAttachmentKind::Photo,
                    AttachmentKind::Voice => FfiAttachmentKind::Voice,
                    AttachmentKind::File => FfiAttachmentKind::File,
                },
                path: a.path,
                name: a.name,
                size: a.size,
                content_type: a.content_type,
            })
            .collect(),
        is_event: m.is_event,
    }
}

// --- Top-level Diagnostic & Metadata Functions ---

#[export]
pub fn libraries_updated() -> String {
    StillEngine::libraries_updated().to_owned()
}

/// Runs the core self-check (encrypted AES-256/HMAC-SHA512 SQLite + AttachmentVault + ML-KEM-1024 +
/// libsignal-net/BoringSSL + ZeroAlloc) against `db_path` using the 32-byte `db_key`.
#[export]
pub fn run_core_self_check(
    db_path: String,
    db_key: Vec<u8>,
) -> Result<CoreDiagnostics, StillFfiError> {
    let key = Zeroizing::new(db_key);
    let report = still_core::run_self_check(&db_path, &key).map_err(to_ffi_err)?;

    Ok(CoreDiagnostics {
        sqlite_version: report.sqlite_version,
        codec_version: report.codec_version,
        cipher_suite: report.cipher_suite,
        signal_chat_host: report.signal_chat_host,
        kyber1024_pub_bytes: report.kyber1024_pub_bytes,
        db_roundtrip_ok: report.db_roundtrip_ok,
        wrong_key_rejected: report.wrong_key_rejected,
        zeroizing_alloc_active: true,
    })
}

/// Opens an unauthenticated WebSocket to Signal via Rust `libsignal-net` + BoringSSL TLS 1.3
/// and disconnects cleanly. Used by the on-device library checks screen.
#[export]
pub fn run_live_connect_check() -> Result<String, StillFfiError> {
    still_core::engine::run_live_connect_check().map_err(to_ffi_err)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn ffi_self_check_runs_under_zeroizing_alloc() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let path = std::env::temp_dir().join(format!("still-ffi-selfcheck-{nanos}.db"));
        let key = vec![0x42u8; 32];

        let diag =
            run_core_self_check(path.to_string_lossy().into_owned(), key).expect("ffi self-check");
        assert!(diag.db_roundtrip_ok);
        assert!(diag.wrong_key_rejected);
        assert!(diag.zeroizing_alloc_active);
        assert_eq!(diag.cipher_suite, "sqlcipher-v4-aes256-hmac-sha512");
        assert!(diag.kyber1024_pub_bytes > 1500);
        assert!(!diag.signal_chat_host.is_empty());

        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(path.with_extension("db-wal"));
        let _ = std::fs::remove_file(path.with_extension("db-shm"));
    }
}
