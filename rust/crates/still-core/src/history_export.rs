//! Primary-device Link-and-Sync message history exporter.
//!
//! Serializes Still's local encrypted database into Signal's standard Link-and-Sync
//! `Backup.proto` archive format (`BackupInfo` + `Frame`s -> `PaddedGzip` -> AES-256-CBC ->
//! trailing HMAC-SHA256), optionally re-uploading locally vaulted media to Signal's transit CDN
//! so newly linked devices (Signal Desktop, Signal iOS, or another Still install) receive full
//! message history AND attachments, then validates the finished archive using Signal's official
//! `libsignal-message-backup` validator (`Purpose::DeviceTransfer`) before uploading.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use libsignal_core::ServiceId;
use libsignal_net::chat::ChatConnection;
use libsignal_protocol::PublicKey;
use prost::Message as _;
use still_signal::SignalError;
use still_signal::backup::{
    BackupArchiveWriter, derive_history_backup_secrets, validate_backup_archive_file,
};
use still_signal::cdn::{encrypt_attachment, upload_cdn_object};
use still_signal::cipher::{parse_aci, parse_pni};
use still_signal::env::USER_AGENT;
use still_signal::proto::backup::{
    AccountData, BackupInfo, Chat, ChatItem, Contact, FilePointer, Frame, Group, MessageAttachment,
    Quote, Reaction, Recipient, Self_, SendStatus, StandardMessage, Text, account_data, chat_item,
    contact, file_pointer, frame, group, message_attachment, quote, recipient, send_status,
};
use still_signal::proto::signalservice::{AttachmentPointer, attachment_pointer};
use still_signal::transport::SignalTransport;
use still_store::StillStore;
use still_store::account::{AccountDao, keys};
use still_store::chats::{
    AttachmentRow, ChatDao, MESSAGE_KIND_NORMAL, MESSAGE_STATUS_DELIVERED, MESSAGE_STATUS_FAILED,
    MESSAGE_STATUS_READ, MESSAGE_STATUS_SENDING, MESSAGE_STATUS_SENT, MessageRow, RecipientRow,
};

use crate::Result;
use crate::attachments::AttachmentManager;

const SELF_BACKUP_RECIPIENT_ID: u64 = 1;
const VOICE_POINTER_FLAG: u32 = 1;
/// Reuse existing transit CDN pointers uploaded within 40 days (5-day safety margin under Signal's 45-day TTL).
const TRANSIT_REUSE_WINDOW_MS: u64 = 40 * 24 * 60 * 60 * 1000;
/// Maximum JavaScript Date timestamp accepted by `libsignal-message-backup`.
const MAX_SAFE_TIMESTAMP_MS: u64 = 100_000_000 * 1000 * 60 * 60 * 24;
/// Fallback minimum valid timestamp (2000-01-01) when a legacy row has timestamp 0.
const MIN_REASONABLE_TIMESTAMP_MS: u64 = 946_684_800_000;
const MEDIA_UPLOAD_ATTEMPTS: usize = 3;

fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(MIN_REASONABLE_TIMESTAMP_MS)
}

/// RAII temporary file guard that deletes the encrypted archive from disk on drop.
pub struct TempArchiveFile {
    path: PathBuf,
}

impl TempArchiveFile {
    pub fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempArchiveFile {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
    }
}

/// Summary of an exported and validated Link-and-Sync backup archive.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ExportStats {
    pub recipients: usize,
    pub chats: usize,
    pub messages: usize,
    pub attachments_linked: usize,
    pub archive_bytes: u64,
}

/// Prepares local attachments for Link-and-Sync export by reusing recent transit CDN pointers
/// (< 40 days old) and re-uploading older or local-only vaulted attachments to Signal's transit CDN.
///
/// Updates each re-uploaded row's persisted `pointer` BLOB so subsequent links reuse it cleanly.
/// Failures on individual files are logged and skipped (falling back to an invalid locator) so a
/// single missing or oversized attachment never aborts the entire history transfer.
pub async fn prepare_media_for_export<F, C>(
    store: &StillStore,
    transport: &SignalTransport,
    auth_ws: &ChatConnection,
    attachments: &AttachmentManager,
    mut on_progress: F,
    is_cancelled: C,
) -> Result<usize>
where
    F: FnMut(&str),
    C: Fn() -> bool,
{
    let now_ms = now_millis();
    let all_rows = store.with_conn(|conn| ChatDao::new(conn).all_attachments())?;

    let to_upload: Vec<AttachmentRow> = all_rows
        .into_iter()
        .filter(|row| {
            let has_fresh_pointer = row
                .pointer
                .as_deref()
                .and_then(|raw| decode_usable_transit_pointer(raw, now_ms, true))
                .is_some();
            if has_fresh_pointer {
                return false;
            }
            row.local_path
                .as_deref()
                .is_some_and(|p| Path::new(p).exists())
        })
        .collect();

    let total = to_upload.len();
    if total == 0 {
        return Ok(0);
    }

    let mut uploaded_count = 0usize;
    for (idx, row) in to_upload.iter().enumerate() {
        if is_cancelled() {
            return Err(SignalError::Transport("cancelled".into()).into());
        }
        on_progress(&format!("Uploading media {}/{total}…", idx + 1));

        let Some(local_path) = row.local_path.as_deref() else {
            continue;
        };
        let plaintext = match attachments.read_attachment_bytes(Path::new(local_path)) {
            Ok(bytes) => bytes,
            Err(e) => {
                log::warn!(
                    "History export: skipping unreadable local attachment #{}: {e}",
                    row.id
                );
                continue;
            }
        };

        let encrypted = match encrypt_attachment(&plaintext) {
            Ok(enc) => enc,
            Err(e) => {
                log::warn!(
                    "History export: failed to encrypt attachment #{}: {e}",
                    row.id
                );
                continue;
            }
        };
        drop(plaintext);

        let wire = Bytes::from(encrypted.ciphertext);
        let mut uploaded = None;
        for attempt in 0..MEDIA_UPLOAD_ATTEMPTS {
            if is_cancelled() {
                return Err(SignalError::Transport("cancelled".into()).into());
            }
            match upload_cdn_object(transport, auth_ws, wire.clone()).await {
                Ok(obj) => {
                    uploaded = Some(obj);
                    break;
                }
                Err(SignalError::RateLimited(wait)) => {
                    if attempt + 1 < MEDIA_UPLOAD_ATTEMPTS {
                        tokio::time::sleep(wait.min(Duration::from_secs(30))).await;
                    }
                }
                Err(e) => {
                    log::warn!(
                        "History export: attachment #{} upload attempt {}/{} failed: {e}",
                        row.id,
                        attempt + 1,
                        MEDIA_UPLOAD_ATTEMPTS
                    );
                    if attempt + 1 < MEDIA_UPLOAD_ATTEMPTS {
                        tokio::time::sleep(Duration::from_secs(2u64 << attempt)).await;
                    }
                }
            }
        }

        let Some(uploaded) = uploaded else {
            continue;
        };

        let mut rand_bytes = [0u8; 16];
        rand::RngCore::fill_bytes(&mut rand::rng(), &mut rand_bytes);
        let client_uuid = uuid::Builder::from_random_bytes(rand_bytes).into_uuid();

        let ptr = AttachmentPointer {
            content_type: Some(row.content_type.clone()),
            key: Some(encrypted.key.to_vec()),
            size: Some(encrypted.plaintext_len as u32),
            digest: Some(encrypted.digest.to_vec()),
            file_name: row.file_name.clone(),
            flags: if row.voice_note {
                Some(VOICE_POINTER_FLAG)
            } else {
                None
            },
            cdn_number: Some(uploaded.cdn_number),
            upload_timestamp: Some(uploaded.upload_timestamp_ms),
            client_uuid: Some(client_uuid.as_bytes().to_vec()),
            attachment_identifier: Some(attachment_pointer::AttachmentIdentifier::CdnKey(
                uploaded.cdn_key,
            )),
            ..Default::default()
        };

        let encoded = ptr.encode_to_vec();
        if let Err(e) =
            store.with_conn(|conn| ChatDao::new(conn).set_attachment_pointer(row.id, &encoded))
        {
            log::warn!(
                "History export: failed to persist refreshed pointer for attachment #{}: {e}",
                row.id
            );
            continue;
        }
        uploaded_count += 1;
    }

    Ok(uploaded_count)
}

/// Streams Still's encrypted database into a temporary encrypted Link-and-Sync archive file in
/// `work_dir` and validates it with Signal's official `libsignal-message-backup` validator
/// (`Purpose::DeviceTransfer`).
pub async fn export_and_validate_archive<F, C>(
    store: &StillStore,
    work_dir: &Path,
    ephemeral_key: [u8; 32],
    mut on_progress: F,
    is_cancelled: C,
) -> Result<(TempArchiveFile, ExportStats)>
where
    F: FnMut(&str),
    C: Fn() -> bool,
{
    on_progress("Exporting history…");
    let (temp_file, stats, self_aci) = export_store_to_temp_file(
        store,
        work_dir,
        ephemeral_key,
        &mut on_progress,
        &is_cancelled,
    )?;

    if is_cancelled() {
        return Err(SignalError::Transport("cancelled".into()).into());
    }

    on_progress("Verifying archive…");
    validate_backup_archive_file(temp_file.path(), ephemeral_key, self_aci).await?;
    Ok((temp_file, stats))
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ChatKind {
    SelfChat,
    Contact,
    Group,
}

struct ExportedChatInfo {
    backup_chat_id: u64,
    recipient_backup_id: u64,
    kind: ChatKind,
    /// Backup recipient IDs for group members (used for OutgoingMessageDetails sendStatus).
    member_backup_ids: Vec<u64>,
}

/// Exports the local encrypted store to a temporary encrypted backup archive file (without network).
pub fn export_store_to_temp_file<F, C>(
    store: &StillStore,
    work_dir: &Path,
    ephemeral_key: [u8; 32],
    on_progress: &mut F,
    is_cancelled: &C,
) -> Result<(TempArchiveFile, ExportStats, libsignal_core::Aci)>
where
    F: FnMut(&str),
    C: Fn() -> bool,
{
    std::fs::create_dir_all(work_dir).map_err(still_store::StoreError::from)?;
    let mut suffix = [0u8; 8];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut suffix);
    let path = work_dir.join(format!("transfer_archive_{}.bin", hex::encode(suffix)));
    let temp = TempArchiveFile { path };

    let backup_time_ms = now_millis().clamp(MIN_REASONABLE_TIMESTAMP_MS, MAX_SAFE_TIMESTAMP_MS);

    // Snapshot all account + chat metadata in one read transaction.
    let snapshot = store.with_conn(|conn| {
        let acct = AccountDao::new(conn);
        let aci_str = acct.aci()?;
        let profile_key = acct.get_bytes(keys::PROFILE_KEY)?;
        let media_root = acct.get_bytes(keys::MEDIA_ROOT_BACKUP_KEY)?;
        let read_receipts = acct
            .get_string(keys::SETTING_READ_RECEIPTS)?
            .map(|v| v != "false")
            .unwrap_or(true);
        let typing_indicators = acct
            .get_string(keys::SETTING_TYPING)?
            .map(|v| v != "false")
            .unwrap_or(true);

        let dao = ChatDao::new(conn);
        let recipients = dao.all_recipients()?;
        let threads = dao.all_threads()?;
        let pins = dao.pinned_thread_ids()?;
        let messages = dao.all_messages_chronological()?;

        let mut group_members: HashMap<i64, Vec<i64>> = HashMap::new();
        for t in &threads {
            if t.group_master_key.is_some() {
                group_members.insert(t.id, dao.group_member_ids(t.id)?);
            }
        }

        let identity_keys: HashMap<String, Vec<u8>> =
            dao.aci_identity_keys()?.into_iter().collect();

        let mut attachments_by_msg: HashMap<i64, Vec<AttachmentRow>> = HashMap::new();
        for a in dao.all_attachments()? {
            attachments_by_msg.entry(a.message_id).or_default().push(a);
        }

        let mut reactions_by_msg: HashMap<i64, Vec<(i64, String)>> = HashMap::new();
        for m in &messages {
            let rx = dao.reactions_of(m.id)?;
            if !rx.is_empty() {
                reactions_by_msg.insert(m.id, rx);
            }
        }

        Ok((
            aci_str,
            profile_key,
            media_root,
            read_receipts,
            typing_indicators,
            recipients,
            threads,
            pins,
            messages,
            group_members,
            identity_keys,
            attachments_by_msg,
            reactions_by_msg,
        ))
    })?;

    let (
        aci_str,
        profile_key,
        media_root,
        read_receipts,
        typing_indicators,
        recipients,
        threads,
        pins,
        messages,
        group_members,
        identity_keys,
        attachments_by_msg,
        reactions_by_msg,
    ) = snapshot;

    let self_aci_str = aci_str
        .as_deref()
        .ok_or(SignalError::Config("history export missing local ACI"))?;
    let self_aci = parse_aci(Some(self_aci_str), None)
        .ok_or(SignalError::Config("history export invalid local ACI"))?;
    let profile_key_bytes = profile_key
        .filter(|k| k.len() == 32)
        .ok_or(SignalError::Config(
            "history export missing 32-byte profile key",
        ))?;
    let media_root_bytes = media_root
        .filter(|k| k.len() == 32)
        .ok_or(SignalError::Config(
            "history export missing 32-byte media root backup key",
        ))?;

    let secrets = derive_history_backup_secrets(ephemeral_key, self_aci);
    let file = std::fs::File::create(temp.path()).map_err(still_store::StoreError::from)?;
    let mut writer = BackupArchiveWriter::new(std::io::BufWriter::new(file), &secrets)?;

    // 1. BackupInfo header.
    writer.write_backup_info(&BackupInfo {
        version: 1,
        backup_time_ms,
        media_root_backup_key: media_root_bytes.to_vec(),
        current_app_version: USER_AGENT.to_owned(),
        first_app_version: USER_AGENT.to_owned(),
        debug_info: Vec::new(),
    })?;

    // 2. AccountData (must be frame #1).
    let self_row = recipients
        .iter()
        .find(|r| r.aci.as_deref() == Some(self_aci_str));
    let (self_given, self_family) = self_row
        .and_then(|r| r.profile_name.as_deref().or(r.name.as_deref()))
        .map(split_name)
        .unwrap_or_default();

    writer.write_frame(&Frame {
        item: Some(frame::Item::Account(AccountData {
            profile_key: profile_key_bytes.to_vec(),
            given_name: self_given,
            family_name: self_family,
            account_settings: Some(account_data::AccountSettings {
                read_receipts,
                typing_indicators,
                phone_number_sharing_mode: account_data::PhoneNumberSharingMode::Nobody as i32,
                default_sent_media_quality: account_data::SentMediaQuality::Standard as i32,
                app_theme: account_data::AppTheme::System as i32,
                calls_use_less_data_setting: account_data::CallsUseLessDataSetting::Never as i32,
                unread_badge_type: account_data::account_settings::UnreadBadgeType::UnreadMessages
                    as i32,
                ..Default::default()
            }),
            ..Default::default()
        })),
    })?;

    // 3. Recipients: Self first, then deduplicated Contacts, then deduplicated Groups.
    writer.write_frame(&Frame {
        item: Some(frame::Item::Recipient(Recipient {
            id: SELF_BACKUP_RECIPIENT_ID,
            destination: Some(recipient::Destination::Self_(Self_::default())),
        })),
    })?;

    let mut next_recipient_id: u64 = SELF_BACKUP_RECIPIENT_ID + 1;
    let mut recipients_emitted = 1usize;

    let mut db_recipient_to_backup: HashMap<i64, u64> = HashMap::new();
    let mut db_recipient_aci_bytes: HashMap<i64, [u8; 16]> = HashMap::new();
    let mut valid_sender_backup_ids: HashSet<u64> = HashSet::new();
    valid_sender_backup_ids.insert(SELF_BACKUP_RECIPIENT_ID);

    // Map 1:1 thread blocked status & expire_timer_version by DB recipient ID.
    let mut blocked_by_db_recipient: HashMap<i64, bool> = HashMap::new();
    for t in &threads {
        if let Some(rid) = t.recipient_id
            && t.group_master_key.is_none()
        {
            blocked_by_db_recipient.insert(rid, t.blocked);
        }
    }

    let mut seen_acis: HashSet<[u8; 16]> = HashSet::new();
    let mut seen_pnis: HashSet<[u8; 16]> = HashSet::new();
    let mut seen_e164s: HashSet<u64> = HashSet::new();
    // Reserve our own ACI so we never emit a Contact colliding with Self.
    seen_acis.insert(*ServiceId::from(self_aci).raw_uuid().as_bytes());

    let mut db_recipient_by_id: HashMap<i64, &RecipientRow> = HashMap::new();
    for r in &recipients {
        db_recipient_by_id.insert(r.id, r);
        if r.aci.as_deref() == Some(self_aci_str) {
            db_recipient_to_backup.insert(r.id, SELF_BACKUP_RECIPIENT_ID);
            db_recipient_aci_bytes.insert(r.id, *ServiceId::from(self_aci).raw_uuid().as_bytes());
            continue;
        }

        let aci_bytes = r
            .aci
            .as_deref()
            .and_then(|s| parse_aci(Some(s), None))
            .map(|a| *ServiceId::from(a).raw_uuid().as_bytes())
            .filter(|b| seen_acis.insert(*b));

        if let Some(b) = aci_bytes {
            db_recipient_aci_bytes.insert(r.id, b);
        }

        let pni_bytes = r
            .pni
            .as_deref()
            .and_then(|s| parse_pni(Some(s), None))
            .map(|p| *ServiceId::from(p).raw_uuid().as_bytes())
            .filter(|b| seen_pnis.insert(*b));

        let e164_u64 = r
            .e164
            .as_deref()
            .and_then(parse_e164_u64)
            .filter(|n| seen_e164s.insert(*n));

        if aci_bytes.is_none() && pni_bytes.is_none() && e164_u64.is_none() {
            continue;
        }

        let backup_id = next_recipient_id;
        next_recipient_id += 1;

        let (sys_given, sys_family) = r.name.as_deref().map(split_name).unwrap_or_default();
        let (prof_given, prof_family) = r
            .profile_name
            .as_deref()
            .map(split_name)
            .unwrap_or_default();

        let profile_key = r.profile_key.clone().filter(|k| k.len() == 32);
        let identity_key = r
            .aci
            .as_deref()
            .and_then(|aci| identity_keys.get(aci))
            .filter(|raw| PublicKey::deserialize(raw).is_ok())
            .cloned();

        let blocked = blocked_by_db_recipient.get(&r.id).copied().unwrap_or(false);

        let contact_proto = Contact {
            aci: aci_bytes.map(|b| b.to_vec()),
            pni: pni_bytes.map(|b| b.to_vec()),
            e164: e164_u64,
            blocked,
            visibility: contact::Visibility::Visible as i32,
            registration: Some(contact::Registration::Registered(contact::Registered {})),
            profile_key,
            profile_sharing: true,
            profile_given_name: (!prof_given.is_empty()).then_some(prof_given),
            profile_family_name: (!prof_family.is_empty()).then_some(prof_family),
            identity_key,
            identity_state: contact::IdentityState::Default as i32,
            system_given_name: sys_given,
            system_family_name: sys_family,
            ..Default::default()
        };

        writer.write_frame(&Frame {
            item: Some(frame::Item::Recipient(Recipient {
                id: backup_id,
                destination: Some(recipient::Destination::Contact(contact_proto)),
            })),
        })?;

        db_recipient_to_backup.insert(r.id, backup_id);
        if aci_bytes.is_some() || e164_u64.is_some() {
            valid_sender_backup_ids.insert(backup_id);
        }
        recipients_emitted += 1;
    }

    // Group recipients (one per unique 32-byte group_master_key).
    let mut seen_group_mks: HashSet<[u8; 32]> = HashSet::new();
    let mut db_thread_group_backup_id: HashMap<i64, u64> = HashMap::new();
    let mut db_thread_member_backup_ids: HashMap<i64, Vec<u64>> = HashMap::new();

    for t in &threads {
        let Some(mk_slice) = t.group_master_key.as_deref() else {
            continue;
        };
        let Ok(mk) = <[u8; 32]>::try_from(mk_slice) else {
            continue;
        };
        if !seen_group_mks.insert(mk) {
            continue;
        }

        let backup_id = next_recipient_id;
        next_recipient_id += 1;

        let mut member_protos = Vec::new();
        let mut member_backup_ids = Vec::new();
        let mut seen_member_acis: HashSet<[u8; 16]> = HashSet::new();

        if let Some(member_db_ids) = group_members.get(&t.id) {
            for &mid in member_db_ids {
                if let Some(&aci_b) = db_recipient_aci_bytes.get(&mid)
                    && seen_member_acis.insert(aci_b)
                {
                    member_protos.push(group::Member {
                        user_id: aci_b.to_vec(),
                        role: group::member::Role::Default as i32,
                        joined_at_version: 0,
                        label_emoji: String::new(),
                        label_string: String::new(),
                    });
                    if let Some(&b_id) = db_recipient_to_backup.get(&mid)
                        && b_id != SELF_BACKUP_RECIPIENT_ID
                    {
                        member_backup_ids.push(b_id);
                    }
                }
            }
        }

        // Ensure self ACI is listed in group snapshot members if not already present.
        let self_aci_bytes = *ServiceId::from(self_aci).raw_uuid().as_bytes();
        if seen_member_acis.insert(self_aci_bytes) {
            member_protos.push(group::Member {
                user_id: self_aci_bytes.to_vec(),
                role: group::member::Role::Default as i32,
                joined_at_version: 0,
                label_emoji: String::new(),
                label_string: String::new(),
            });
        }

        let title_blob = t
            .title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| group::GroupAttributeBlob {
                content: Some(group::group_attribute_blob::Content::Title(s.to_owned())),
            });
        let timer_blob = (t.expire_timer > 0).then_some(group::GroupAttributeBlob {
            content: Some(
                group::group_attribute_blob::Content::DisappearingMessagesDuration(
                    t.expire_timer as u32,
                ),
            ),
        });

        let snapshot = group::GroupSnapshot {
            title: title_blob,
            disappearing_messages_timer: timer_blob,
            access_control: Some(group::AccessControl {
                attributes: group::access_control::AccessRequired::Member as i32,
                members: group::access_control::AccessRequired::Member as i32,
                add_from_invite_link: group::access_control::AccessRequired::Unsatisfiable as i32,
                member_label: group::access_control::AccessRequired::Member as i32,
            }),
            version: t.group_revision.max(0) as u32,
            members: member_protos,
            ..Default::default()
        };

        let group_proto = Group {
            master_key: mk.to_vec(),
            whitelisted: true,
            blocked: t.blocked,
            snapshot: Some(snapshot),
            ..Default::default()
        };

        writer.write_frame(&Frame {
            item: Some(frame::Item::Recipient(Recipient {
                id: backup_id,
                destination: Some(recipient::Destination::Group(group_proto)),
            })),
        })?;

        db_thread_group_backup_id.insert(t.id, backup_id);
        db_thread_member_backup_ids.insert(t.id, member_backup_ids);
        recipients_emitted += 1;
    }

    // 4. Chats (one per unique recipient backup ID).
    let mut next_chat_id: u64 = 1;
    // Pins keep the order they are shown in, the first one on top.
    let pinned_order_of: HashMap<i64, u32> = pins
        .iter()
        .zip(1u32..)
        .map(|(&thread_id, order)| (thread_id, order))
        .collect();
    let mut seen_chat_recipients: HashSet<u64> = HashSet::new();
    let mut exported_chats: HashMap<i64, ExportedChatInfo> = HashMap::new();
    let mut chats_emitted = 0usize;

    for t in &threads {
        let (recipient_backup_id, kind, timer_version, member_backup_ids) =
            if let Some(&gid) = db_thread_group_backup_id.get(&t.id) {
                (
                    gid,
                    ChatKind::Group,
                    0u32,
                    db_thread_member_backup_ids
                        .remove(&t.id)
                        .unwrap_or_default(),
                )
            } else if let Some(db_rid) = t.recipient_id
                && let Some(&bid) = db_recipient_to_backup.get(&db_rid)
            {
                let kind = if bid == SELF_BACKUP_RECIPIENT_ID {
                    ChatKind::SelfChat
                } else {
                    ChatKind::Contact
                };
                let tv = db_recipient_by_id
                    .get(&db_rid)
                    .map(|r| r.expire_timer_version.max(1) as u32)
                    .unwrap_or(1);
                (bid, kind, tv, Vec::new())
            } else {
                continue;
            };

        if !seen_chat_recipients.insert(recipient_backup_id) {
            continue;
        }

        let chat_id = next_chat_id;
        next_chat_id += 1;

        let pinned_order = pinned_order_of.get(&t.id).copied();

        let (expiration_timer_ms, expire_timer_version) =
            if kind != ChatKind::Group && t.expire_timer > 0 {
                (
                    Some((t.expire_timer as u64).saturating_mul(1000)),
                    timer_version.max(1),
                )
            } else {
                (None, 0)
            };

        let mute_until_ms = t.muted.then_some(i64::MAX as u64);

        writer.write_frame(&Frame {
            item: Some(frame::Item::Chat(Chat {
                id: chat_id,
                recipient_id: recipient_backup_id,
                archived: t.archived,
                pinned_order,
                expiration_timer_ms,
                mute_until_ms,
                marked_unread: t.unread > 0,
                expire_timer_version,
                ..Default::default()
            })),
        })?;

        exported_chats.insert(
            t.id,
            ExportedChatInfo {
                backup_chat_id: chat_id,
                recipient_backup_id,
                kind,
                member_backup_ids,
            },
        );
        chats_emitted += 1;
    }

    // 5. ChatItems in global chronological render order.
    let mut messages_emitted = 0usize;
    let mut attachments_linked = 0usize;

    for (idx, msg) in messages.iter().enumerate() {
        if idx % 250 == 0 {
            if is_cancelled() {
                return Err(SignalError::Transport("cancelled".into()).into());
            }
            if messages_emitted > 0 {
                on_progress(&format!("Exporting history… {messages_emitted} messages"));
            }
        }

        let Some(chat_info) = exported_chats.get(&msg.thread_id) else {
            continue;
        };

        let Some((frame, linked_att)) = build_chat_item_frame(
            msg,
            chat_info,
            backup_time_ms,
            &db_recipient_to_backup,
            &valid_sender_backup_ids,
            attachments_by_msg
                .get(&msg.id)
                .map(Vec::as_slice)
                .unwrap_or(&[]),
            reactions_by_msg
                .get(&msg.id)
                .map(Vec::as_slice)
                .unwrap_or(&[]),
        ) else {
            continue;
        };

        writer.write_frame(&frame)?;
        messages_emitted += 1;
        attachments_linked += linked_att;
    }

    let archive_bytes = writer.finish()?;
    Ok((
        temp,
        ExportStats {
            recipients: recipients_emitted,
            chats: chats_emitted,
            messages: messages_emitted,
            attachments_linked,
            archive_bytes,
        },
        self_aci,
    ))
}

fn build_chat_item_frame(
    msg: &MessageRow,
    chat: &ExportedChatInfo,
    backup_time_ms: u64,
    db_recipient_to_backup: &HashMap<i64, u64>,
    valid_sender_backup_ids: &HashSet<u64>,
    attachments: &[AttachmentRow],
    reactions: &[(i64, String)],
) -> Option<(Frame, usize)> {
    if msg.kind != MESSAGE_KIND_NORMAL {
        return None;
    }

    let outgoing = msg.sender_id.is_none();
    let author_id = if outgoing {
        SELF_BACKUP_RECIPIENT_ID
    } else {
        let db_sender = msg.sender_id?;
        let &bid = db_recipient_to_backup.get(&db_sender)?;
        if bid == SELF_BACKUP_RECIPIENT_ID || !valid_sender_backup_ids.contains(&bid) {
            return None;
        }
        // libsignal-message-backup rejects incoming messages from wrong contact in 1:1 / Note to Self.
        match chat.kind {
            ChatKind::SelfChat => return None,
            ChatKind::Contact if bid != chat.recipient_backup_id => return None,
            _ => {}
        }
        bid
    };

    let date_sent = clamp_timestamp(msg.sent_at, backup_time_ms);
    let date_received = clamp_timestamp(msg.received_at, date_sent);

    let (directional_details, send_status_started) = if outgoing {
        let targets: Vec<u64> = match chat.kind {
            ChatKind::SelfChat => vec![SELF_BACKUP_RECIPIENT_ID],
            ChatKind::Contact => vec![chat.recipient_backup_id],
            ChatKind::Group => chat.member_backup_ids.clone(),
        };
        let status_started = !matches!(msg.status, MESSAGE_STATUS_SENDING | MESSAGE_STATUS_FAILED);
        let send_status: Vec<SendStatus> = targets
            .into_iter()
            .map(|rid| SendStatus {
                recipient_id: rid,
                timestamp: date_received,
                delivery_status: Some(map_delivery_status(msg.status)),
            })
            .collect();
        (
            chat_item::DirectionalDetails::Outgoing(chat_item::OutgoingMessageDetails {
                send_status,
                date_received,
            }),
            status_started,
        )
    } else {
        (
            chat_item::DirectionalDetails::Incoming(chat_item::IncomingMessageDetails {
                date_received,
                date_server_sent: Some(date_sent),
                read: !msg.unread,
                sealed_sender: true,
            }),
            !msg.unread,
        )
    };

    // Disappearing-message expiration rules enforced by `libsignal-message-backup` (`Purpose::DeviceTransfer`).
    let (expires_in_ms, expire_start_date) = if msg.expires_in > 0 {
        let dur_ms = (msg.expires_in as u64).saturating_mul(1000);
        let started = match msg.expire_started_at {
            Some(ts) => Some(clamp_timestamp(ts, date_sent)),
            None if send_status_started => Some(date_received.max(date_sent)),
            None => None,
        };
        if let Some(start) = started
            && start.saturating_add(dur_ms) <= backup_time_ms
        {
            // Already expired before backup creation; validator rejects with ExpirationTooSoon.
            return None;
        }
        (Some(dur_ms), started)
    } else {
        (None, None)
    };

    let raw_body = msg.body.as_deref().filter(|b| !b.is_empty());
    let is_pure_voice_message = attachments.len() == 1
        && attachments[0].voice_note
        && matches!(raw_body, None | Some("Voice note"));

    let mut linked_attachments = 0usize;
    let mut proto_attachments = Vec::with_capacity(attachments.len());
    for att in attachments {
        let (msg_att, is_linked) =
            build_message_attachment(att, is_pure_voice_message, backup_time_ms);
        if is_linked {
            linked_attachments += 1;
        }
        proto_attachments.push(msg_att);
    }

    let text = if is_pure_voice_message {
        None
    } else {
        raw_body.map(|b| Text {
            body: b.to_owned(),
            body_ranges: Vec::new(),
        })
    };

    if text.is_none() && proto_attachments.is_empty() {
        return None;
    }

    let quote = msg
        .quote_text
        .as_deref()
        .filter(|q| !q.is_empty())
        .and_then(|qtext| {
            let author_bid = msg
                .quote_author_id
                .and_then(|db_id| db_recipient_to_backup.get(&db_id).copied())
                .filter(|bid| valid_sender_backup_ids.contains(bid))?;
            Some(Quote {
                target_sent_timestamp: msg.quote_sent_at.map(|t| clamp_timestamp(t, date_sent)),
                author_id: author_bid,
                text: Some(Text {
                    body: qtext.to_owned(),
                    body_ranges: Vec::new(),
                }),
                attachments: Vec::new(),
                r#type: quote::Type::Normal as i32,
                private_reply_descriptor: None,
            })
        });

    let mut seen_reactors: HashSet<u64> = HashSet::new();
    let mut proto_reactions = Vec::new();
    for (idx, (reactor_db_id, emoji)) in reactions.iter().enumerate() {
        if emoji.is_empty() {
            continue;
        }
        let reactor_bid = if *reactor_db_id == 0 {
            SELF_BACKUP_RECIPIENT_ID
        } else {
            let Some(&bid) = db_recipient_to_backup.get(reactor_db_id) else {
                continue;
            };
            if !valid_sender_backup_ids.contains(&bid) {
                continue;
            }
            bid
        };
        if !seen_reactors.insert(reactor_bid) {
            continue;
        }
        proto_reactions.push(Reaction {
            emoji: emoji.clone(),
            author_id: reactor_bid,
            sent_timestamp: date_sent,
            sort_order: (idx as u64) + 1,
        });
    }

    let std_msg = StandardMessage {
        quote,
        text,
        attachments: proto_attachments,
        link_preview: Vec::new(),
        long_text: None,
        reactions: proto_reactions,
    };

    let item = ChatItem {
        chat_id: chat.backup_chat_id,
        author_id,
        date_sent,
        expire_start_date,
        expires_in_ms,
        revisions: Vec::new(),
        sms: false,
        directional_details: Some(directional_details),
        item: Some(chat_item::Item::StandardMessage(std_msg)),
        pin_details: None,
    };

    Some((
        Frame {
            item: Some(frame::Item::ChatItem(item)),
        },
        linked_attachments,
    ))
}

struct UsableTransitPointer {
    key: Vec<u8>,
    digest: Vec<u8>,
    size: u32,
    cdn_key: String,
    cdn_number: u32,
    upload_timestamp: Option<u64>,
    client_uuid: Option<Vec<u8>>,
}

fn decode_usable_transit_pointer(
    raw: &[u8],
    now_ms: u64,
    require_recent: bool,
) -> Option<UsableTransitPointer> {
    let ptr = AttachmentPointer::decode(raw).ok()?;
    let key = ptr.key.filter(|k| k.len() == 64)?;
    let digest = ptr.digest.filter(|d| d.len() == 32)?;
    let cdn_number = ptr.cdn_number.filter(|&n| n == 2 || n == 3)?;
    let cdn_key = match ptr.attachment_identifier? {
        attachment_pointer::AttachmentIdentifier::CdnKey(k) if !k.is_empty() => k,
        _ => return None,
    };
    let upload_timestamp = ptr
        .upload_timestamp
        .filter(|ts| (MIN_REASONABLE_TIMESTAMP_MS..=MAX_SAFE_TIMESTAMP_MS).contains(ts));
    if require_recent {
        let ts = upload_timestamp?;
        if now_ms.saturating_sub(ts) > TRANSIT_REUSE_WINDOW_MS {
            return None;
        }
    }
    let client_uuid = ptr.client_uuid.filter(|u| u.len() == 16);
    Some(UsableTransitPointer {
        key,
        digest,
        size: ptr.size.unwrap_or(0),
        cdn_key,
        cdn_number,
        upload_timestamp,
        client_uuid,
    })
}

fn build_message_attachment(
    row: &AttachmentRow,
    allow_voice_flag: bool,
    now_ms: u64,
) -> (MessageAttachment, bool) {
    let usable = row
        .pointer
        .as_deref()
        .and_then(|raw| decode_usable_transit_pointer(raw, now_ms, false));

    let (locator_info, client_uuid, linked) = match usable {
        Some(ptr) => {
            let size = if ptr.size > 0 {
                ptr.size
            } else {
                row.size.clamp(0, u32::MAX as i64) as u32
            };
            (
                file_pointer::LocatorInfo {
                    key: ptr.key,
                    size,
                    transit_cdn_key: Some(ptr.cdn_key),
                    transit_cdn_number: Some(ptr.cdn_number),
                    transit_tier_upload_timestamp: ptr.upload_timestamp,
                    media_tier_cdn_number: None,
                    local_key: None,
                    integrity_check: Some(
                        file_pointer::locator_info::IntegrityCheck::EncryptedDigest(ptr.digest),
                    ),
                },
                ptr.client_uuid,
                true,
            )
        }
        None => (file_pointer::LocatorInfo::default(), None, false),
    };

    let content_type = (!row.content_type.trim().is_empty()).then(|| row.content_type.clone());
    let file_name = row
        .file_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);

    let flag = if allow_voice_flag && row.voice_note {
        message_attachment::Flag::VoiceMessage as i32
    } else {
        message_attachment::Flag::None as i32
    };

    (
        MessageAttachment {
            pointer: Some(FilePointer {
                content_type,
                file_name,
                locator_info: Some(locator_info),
                ..Default::default()
            }),
            flag,
            was_downloaded: row.local_path.is_some(),
            client_uuid,
        },
        linked,
    )
}

fn map_delivery_status(status: i32) -> send_status::DeliveryStatus {
    match status {
        MESSAGE_STATUS_SENDING => send_status::DeliveryStatus::Pending(send_status::Pending {}),
        MESSAGE_STATUS_SENT => send_status::DeliveryStatus::Sent(send_status::Sent {
            sealed_sender: true,
        }),
        MESSAGE_STATUS_DELIVERED => {
            send_status::DeliveryStatus::Delivered(send_status::Delivered {
                sealed_sender: true,
            })
        }
        MESSAGE_STATUS_READ => send_status::DeliveryStatus::Read(send_status::Read {
            sealed_sender: true,
        }),
        MESSAGE_STATUS_FAILED => send_status::DeliveryStatus::Failed(send_status::Failed {
            reason: send_status::failed::FailureReason::Network as i32,
        }),
        _ => send_status::DeliveryStatus::Sent(send_status::Sent {
            sealed_sender: true,
        }),
    }
}

fn clamp_timestamp(raw: i64, fallback: u64) -> u64 {
    if raw <= 0 {
        return fallback.clamp(MIN_REASONABLE_TIMESTAMP_MS, MAX_SAFE_TIMESTAMP_MS);
    }
    let u = raw as u64;
    if u < MIN_REASONABLE_TIMESTAMP_MS {
        fallback.clamp(MIN_REASONABLE_TIMESTAMP_MS, MAX_SAFE_TIMESTAMP_MS)
    } else {
        u.min(MAX_SAFE_TIMESTAMP_MS)
    }
}

fn parse_e164_u64(raw: &str) -> Option<u64> {
    let digits: String = raw.chars().filter(char::is_ascii_digit).collect();
    if digits.len() < 4 || digits.len() > 15 {
        return None;
    }
    digits.parse::<u64>().ok().filter(|&n| n > 0)
}

fn split_name(full: &str) -> (String, String) {
    let trimmed = full.trim();
    if trimmed.is_empty() {
        return (String::new(), String::new());
    }
    match trimmed.split_once(char::is_whitespace) {
        Some((given, rest)) => (given.trim().to_owned(), rest.trim().to_owned()),
        None => (trimmed.to_owned(), String::new()),
    }
}
