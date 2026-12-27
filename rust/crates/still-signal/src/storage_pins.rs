//! Writing Still's narrow per-conversation and call-link changes to Signal's Storage Service.
//!
//! The order of steps and the checks before a write follow Molly and Signal-Android
//! (`StorageSyncJob`, `StorageSyncValidations`). Those clients rebuild whole records from their
//! own settings. Still does not know most of these settings, so it replaces only:
//! - the pin list and Note to Self archived/unread marks in `AccountRecord`,
//! - `archived`, `markedUnread`, `blocked` (+ `blockedAtTimestamp`), and `mutedUntilTimestamp`
//!   in existing `ContactRecord` and `GroupV2Record` entries,
//! - `CallLinkRecord` entries (create/update active links and write deletion tombstones with
//!   `adminPasskey` stripped and `deletedAtTimestampMs` set).
//!
//! Every other byte of each modified record and of the manifest is copied untouched, including
//! fields and record types newer than the protos Still knows.

use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use http::{HeaderMap, HeaderValue, Method, StatusCode};
use libsignal_core::{Aci, ServiceId};
use prost::Message as _;
use prost::encoding::{DecodeContext, WireType, decode_key, decode_varint, skip_field};

use crate::calling::{derive_call_link_room_id, validate_call_link_root_key};
use crate::cipher::parse_aci;
use crate::directory::{StorageKey, aes_256_gcm_decrypt_signal, aes_256_gcm_encrypt_signal};
use crate::env::STORAGE_HTTP_HOST;
use crate::proto::signalservice::account_record::{
    PinnedConversation,
    pinned_conversation::{Contact, Identifier},
};
use crate::proto::signalservice::{
    AccountRecord, CallLinkRecord, ContactRecord, GroupV2Record, ManifestRecord, ReadOperation,
    StorageItem, StorageItems, StorageManifest, StorageRecord, WriteOperation, manifest_record,
    storage_record,
};
use crate::transport::SignalTransport;
use crate::{Result, SignalError};

const MAX_ATTEMPTS: usize = 3;
const RAW_ID_LEN: usize = 16;
/// Records asked for in one read, as Signal-Android does.
const READ_BATCH: usize = 1000;
/// Signal-Android's `Long.MAX_VALUE` sentinel for "muted indefinitely".
pub const MUTED_FOREVER_TIMESTAMP: u64 = i64::MAX as u64;

// Field numbers in `StorageService.proto`.
const MANIFEST_VERSION: u32 = 1;
const MANIFEST_IDENTIFIERS: u32 = 2;
const MANIFEST_SOURCE_DEVICE: u32 = 3;
const RECORD_CONTACT: u32 = 1;
const RECORD_GROUP_V2: u32 = 3;
const RECORD_ACCOUNT: u32 = 4;
const RECORD_CALL_LINK: u32 = 7;
const ACCOUNT_PINS: u32 = 14;
const ACCOUNT_NOTE_TO_SELF_ARCHIVED: u32 = 5;
const ACCOUNT_NOTE_TO_SELF_MARKED_UNREAD: u32 = 10;
const CONTACT_BLOCKED: u32 = 9;
const CONTACT_ARCHIVED: u32 = 11;
const CONTACT_MARKED_UNREAD: u32 = 12;
const CONTACT_MUTED_UNTIL: u32 = 13;
const CONTACT_BLOCKED_AT: u32 = 27;
const GROUP_BLOCKED: u32 = 2;
const GROUP_ARCHIVED: u32 = 4;
const GROUP_MARKED_UNREAD: u32 = 5;
const GROUP_MUTED_UNTIL: u32 = 6;
const GROUP_BLOCKED_AT: u32 = 13;
const CALL_LINK_ROOT_KEY: u32 = 1;
const CALL_LINK_ADMIN_PASSKEY: u32 = 2;
const CALL_LINK_DELETED_AT: u32 = 3;

const TYPE_CONTACT: i32 = manifest_record::identifier::Type::Contact as i32;
const TYPE_GROUP_V2: i32 = manifest_record::identifier::Type::Groupv2 as i32;
const TYPE_ACCOUNT: i32 = manifest_record::identifier::Type::Account as i32;
const TYPE_CALL_LINK: i32 = manifest_record::identifier::Type::CallLink as i32;

/// A conversation as the Storage Service names it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PinTarget {
    Contact { aci: Aci, e164: Option<String> },
    Group { master_key: [u8; 32] },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PinChange {
    pub target: PinTarget,
    pub pinned: bool,
}

/// Whose per-conversation marks a [`FlagChange`] sets. Note to Self keeps archived/unread in the
/// account record; everyone else keeps archived/unread/blocked/muted in their contact or group
/// record.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FlagTarget {
    NoteToSelf,
    Conversation(PinTarget),
}

/// New per-conversation flags for one conversation; `None` leaves a flag as it is.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FlagChange {
    pub target: FlagTarget,
    pub archived: Option<bool>,
    pub marked_unread: Option<bool>,
    pub blocked: Option<bool>,
    pub muted: Option<bool>,
}

/// A Signal Call Link creation/update or permanent deletion tombstone to sync to Storage Service.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CallLinkChange {
    Upsert {
        room_id: [u8; 32],
        root_key: Vec<u8>,
        admin_passkey: Option<Vec<u8>>,
    },
    Delete {
        room_id: [u8; 32],
        root_key: Vec<u8>,
        deleted_at_ms: u64,
    },
}

fn now_millis_u64() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(1)
        .max(1)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PinOutcome {
    /// The account already has these pins and marks.
    Unchanged,
    /// The account moved from version `previous` to `version`.
    Written { previous: u64, version: u64 },
}

/// The three requests a change needs; a trait so that tests can stand in for the server.
pub trait StorageRemote: Sync {
    /// `None` if the account has no Storage Service data.
    fn manifest(&self) -> impl Future<Output = Result<Option<StorageManifest>>> + Send;
    fn read(&self, operation: ReadOperation) -> impl Future<Output = Result<StorageItems>> + Send;
    /// `false` if another device wrote first.
    fn write(&self, operation: WriteOperation) -> impl Future<Output = Result<bool>> + Send;
}

/// `storage.signal.org`, with the header from [`crate::directory::fetch_storage_auth`].
pub struct SignalStorage<'a> {
    pub transport: &'a SignalTransport,
    pub auth_header: &'a str,
}

impl SignalStorage<'_> {
    async fn request(
        &self,
        method: Method,
        path: &str,
        body: Option<Vec<u8>>,
    ) -> Result<crate::transport::HttpReply> {
        let mut headers = HeaderMap::new();
        headers.insert(
            http::header::AUTHORIZATION,
            HeaderValue::from_str(self.auth_header)
                .map_err(|_| SignalError::Config("invalid auth"))?,
        );
        if body.is_some() {
            headers.insert(
                http::header::CONTENT_TYPE,
                HeaderValue::from_static("application/x-protobuf"),
            );
        }
        self.transport
            .https_request(
                STORAGE_HTTP_HOST,
                method,
                path,
                headers,
                body.map(Bytes::from),
                Duration::from_secs(30),
            )
            .await
    }
}

impl StorageRemote for SignalStorage<'_> {
    async fn manifest(&self) -> Result<Option<StorageManifest>> {
        let path = "/v1/storage/manifest";
        let reply = self.request(Method::GET, path, None).await?;
        if reply.status == StatusCode::NOT_FOUND {
            return Ok(None);
        }
        let reply = reply.ensure_success("/v1/storage/manifest")?;
        Ok(Some(StorageManifest::decode(reply.body)?))
    }

    async fn read(&self, operation: ReadOperation) -> Result<StorageItems> {
        let body = Some(operation.encode_to_vec());
        let reply = self
            .request(Method::PUT, "/v1/storage/read", body)
            .await?
            .ensure_success("/v1/storage/read")?;
        Ok(StorageItems::decode(reply.body)?)
    }

    async fn write(&self, operation: WriteOperation) -> Result<bool> {
        let path = "/v1/storage?sendRemoteManifestOnConflict=false";
        let body = Some(operation.encode_to_vec());
        let reply = self.request(Method::PUT, path, body).await?;
        if reply.status == StatusCode::CONFLICT {
            return Ok(false);
        }
        reply.ensure_success("/v1/storage")?;
        Ok(true)
    }
}

/// Applies `changes` to the pins the account has now. Pins made elsewhere stay as they are, and
/// nothing is written if the account already matches.
pub async fn change_pins(
    remote: &impl StorageRemote,
    storage_key: &StorageKey,
    device_id: u32,
    changes: &[PinChange],
) -> Result<PinOutcome> {
    change_storage(remote, storage_key, device_id, changes, &[], &[]).await
}

/// Applies pin changes, conversation flags (archived, unread, blocked, muted), and call link
/// creations/deletions in one atomic Storage Service write. Whatever else is in the records stays
/// byte-for-byte untouched, and nothing is written if the account already matches.
///
/// Contacts or groups without an existing record are left out (Still does not synthesize contact
/// or group records). Call links that do not exist remotely yet are inserted as `TYPE_CALL_LINK`
/// records (or deletion tombstones) so linked devices stay in step.
pub async fn change_storage(
    remote: &impl StorageRemote,
    storage_key: &StorageKey,
    device_id: u32,
    pins: &[PinChange],
    flags: &[FlagChange],
    call_links: &[CallLinkChange],
) -> Result<PinOutcome> {
    let call_links = collapse_call_link_changes(call_links)?;
    let now_ms = now_millis_u64();

    for _ in 0..MAX_ATTEMPTS {
        // Read afresh each time: a conflict means that another device wrote in between.
        let wire = remote
            .manifest()
            .await?
            .ok_or(SignalError::Config("account has no storage manifest"))?;
        let manifest = aes_256_gcm_decrypt_signal(
            &storage_key.derive_manifest_key(wire.version),
            &wire.value,
        )?;
        let decoded = ManifestRecord::decode(manifest.as_slice())?;
        if decoded.version != wire.version {
            return Err(SignalError::Verification("storage manifest version"));
        }
        // Accounts without it still await their primary device's move to the current format.
        if decoded.record_ikm.is_empty() {
            return Err(SignalError::Config("storage manifest without record key"));
        }
        let ikm = decoded.record_ikm.as_slice();
        let account_id = account_id(&decoded)?;

        let note_to_self = flags
            .iter()
            .filter(|f| f.target == FlagTarget::NoteToSelf)
            .fold(FlagPatch::default(), |acc, f| FlagPatch {
                archived: f.archived.or(acc.archived),
                marked_unread: f.marked_unread.or(acc.marked_unread),
                blocked: None,
                muted: None,
            });
        let others: Vec<&FlagChange> = flags
            .iter()
            .filter(|f| f.target != FlagTarget::NoteToSelf)
            .collect();
        let wants = |kind: Kind| {
            others.iter().any(|f| match &f.target {
                FlagTarget::Conversation(PinTarget::Contact { .. }) => kind == Kind::Contact,
                FlagTarget::Conversation(PinTarget::Group { .. }) => kind == Kind::Group,
                FlagTarget::NoteToSelf => false,
            })
        };
        let needs_account = !pins.is_empty() || !note_to_self.is_empty();
        let needs_call_links = !call_links.is_empty();
        let wanted: Vec<(Vec<u8>, Kind)> = decoded
            .identifiers
            .iter()
            .filter_map(|id| {
                let kind = match id.r#type {
                    TYPE_ACCOUNT if needs_account => Kind::Account,
                    TYPE_CONTACT if wants(Kind::Contact) => Kind::Contact,
                    TYPE_GROUP_V2 if wants(Kind::Group) => Kind::Group,
                    TYPE_CALL_LINK if needs_call_links => Kind::CallLink,
                    _ => return None,
                };
                Some((id.raw.clone(), kind))
            })
            .collect();

        let mut records: Vec<(Vec<u8>, Kind, Vec<u8>)> = Vec::with_capacity(wanted.len());
        for batch in wanted.chunks(READ_BATCH) {
            let items = remote
                .read(ReadOperation {
                    read_key: batch.iter().map(|(id, _)| id.clone()).collect(),
                })
                .await?;
            for item in items.items {
                let Some((_, kind)) = batch.iter().find(|(id, _)| *id == item.key) else {
                    return Err(SignalError::Verification("storage record not asked for"));
                };
                let key = StorageKey::derive_item_key_from_record_ikm(ikm, &item.key);
                match aes_256_gcm_decrypt_signal(&key, &item.value) {
                    Ok(record) => records.push((item.key, *kind, record.to_vec())),
                    // A record Still cannot read is not one it changes.
                    Err(_) if *kind != Kind::Account => {}
                    Err(e) => return Err(e),
                }
            }
        }

        // The records to replace (old_id, new_content) and insert (record_type, new_content).
        let mut replaced: Vec<(Vec<u8>, Vec<u8>)> = Vec::new();
        let mut inserted: Vec<(i32, Vec<u8>)> = Vec::new();

        if needs_account {
            let Some((_, _, record)) = records.iter().find(|(id, ..)| *id == account_id) else {
                return Err(SignalError::Verification("account record missing"));
            };
            let mut changed = with_pins(record, pins)?;
            let current = changed.as_deref().unwrap_or(record);
            if let Some(next) = with_flags(current, Kind::Account, note_to_self, now_ms)? {
                changed = Some(next);
            }
            if let Some(next) = changed {
                replaced.push((account_id.clone(), next));
            }
        }

        let mut matched_call_links: HashSet<[u8; 32]> = HashSet::new();
        for (id, kind, record) in &records {
            match *kind {
                Kind::Account => continue,
                Kind::Contact | Kind::Group => {
                    let marks = others
                        .iter()
                        .filter(|f| {
                            matches!(&f.target, FlagTarget::Conversation(t) if kind.names(record, t))
                        })
                        .fold(FlagPatch::default(), |acc, f| FlagPatch {
                            archived: f.archived.or(acc.archived),
                            marked_unread: f.marked_unread.or(acc.marked_unread),
                            blocked: f.blocked.or(acc.blocked),
                            muted: f.muted.or(acc.muted),
                        });
                    if marks.is_empty() {
                        continue;
                    }
                    if let Some(next) = with_flags(record, *kind, marks, now_ms)? {
                        replaced.push((id.clone(), next));
                    }
                }
                Kind::CallLink => {
                    let Some(room_id) = call_link_room_id_of(record) else {
                        continue;
                    };
                    let Some(change) = call_links.get(&room_id) else {
                        continue;
                    };
                    matched_call_links.insert(room_id);
                    if let Some(next) = with_call_link(record, change)? {
                        replaced.push((id.clone(), next));
                    }
                }
            }
        }

        // Insert CallLinkRecords that do not exist in the manifest yet (new links or tombstones).
        let mut unmatched: Vec<([u8; 32], &CallLinkChange)> = call_links
            .iter()
            .filter(|(room_id, _)| !matched_call_links.contains(*room_id))
            .map(|(room_id, change)| (*room_id, change))
            .collect();
        unmatched.sort_by_key(|(room_id, _)| *room_id);
        for (_, change) in unmatched {
            inserted.push((TYPE_CALL_LINK, new_call_link_record(change)?));
        }

        if replaced.is_empty() && inserted.is_empty() {
            return Ok(PinOutcome::Unchanged);
        }

        let mut used_ids: HashSet<Vec<u8>> = decoded
            .identifiers
            .iter()
            .map(|id| id.raw.clone())
            .collect();
        let replaced_ids: Vec<(Vec<u8>, Vec<u8>)> = replaced
            .iter()
            .map(|(old, _)| (old.clone(), fresh_storage_id(&mut used_ids)))
            .collect();
        let inserted_ids: Vec<(Vec<u8>, i32)> = inserted
            .iter()
            .map(|(kind, _)| (fresh_storage_id(&mut used_ids), *kind))
            .collect();

        let version = wire.version + 1;
        let new_manifest =
            next_manifest(&manifest, version, device_id, &replaced_ids, &inserted_ids)?;
        validate(&manifest, &new_manifest, &replaced_ids, &inserted_ids)?;

        let mut insert_item = Vec::with_capacity(replaced.len() + inserted.len());
        for ((_, record), (_, new_id)) in replaced.iter().zip(&replaced_ids) {
            insert_item.push(StorageItem {
                value: aes_256_gcm_encrypt_signal(
                    &StorageKey::derive_item_key_from_record_ikm(ikm, new_id),
                    record,
                )?,
                key: new_id.clone(),
            });
        }
        for ((_, record), (new_id, _)) in inserted.iter().zip(&inserted_ids) {
            insert_item.push(StorageItem {
                value: aes_256_gcm_encrypt_signal(
                    &StorageKey::derive_item_key_from_record_ikm(ikm, new_id),
                    record,
                )?,
                key: new_id.clone(),
            });
        }
        let operation = WriteOperation {
            manifest: Some(StorageManifest {
                version,
                value: aes_256_gcm_encrypt_signal(
                    &storage_key.derive_manifest_key(version),
                    &new_manifest,
                )?,
            }),
            insert_item,
            delete_key: replaced_ids.into_iter().map(|(old, _)| old).collect(),
            clear_all: false,
        };
        if remote.write(operation).await? {
            return Ok(PinOutcome::Written {
                previous: wire.version,
                version,
            });
        }
        log::info!("storage write conflicted with another device; reading again");
    }
    Err(SignalError::Transport(
        "storage write kept conflicting".into(),
    ))
}

fn fresh_storage_id(used: &mut HashSet<Vec<u8>>) -> Vec<u8> {
    loop {
        let mut new_id = vec![0u8; RAW_ID_LEN];
        rand::RngCore::fill_bytes(&mut rand::rng(), &mut new_id);
        if used.insert(new_id.clone()) {
            return new_id;
        }
    }
}

/// Validates and collapses multiple changes for the same call link `room_id`.
/// A deletion always wins over an upsert, and longer (V1 21B) root keys win over V0 (16B).
fn collapse_call_link_changes(
    changes: &[CallLinkChange],
) -> Result<HashMap<[u8; 32], CallLinkChange>> {
    let mut out: HashMap<[u8; 32], CallLinkChange> = HashMap::new();
    for change in changes {
        let (room_id, root_key) = match change {
            CallLinkChange::Upsert {
                room_id, root_key, ..
            }
            | CallLinkChange::Delete {
                room_id, root_key, ..
            } => (*room_id, root_key.as_slice()),
        };
        validate_call_link_root_key(root_key)?;
        if derive_call_link_room_id(root_key)? != room_id {
            return Err(SignalError::Verification("call link room id mismatch"));
        }
        match (out.get_mut(&room_id), change) {
            (None, c) => {
                out.insert(room_id, c.clone());
            }
            (
                Some(CallLinkChange::Delete {
                    root_key: cur_rk,
                    deleted_at_ms: cur_ts,
                    ..
                }),
                CallLinkChange::Delete {
                    root_key: new_rk,
                    deleted_at_ms: new_ts,
                    ..
                },
            ) => {
                if new_rk.len() > cur_rk.len() {
                    *cur_rk = new_rk.clone();
                }
                *cur_ts = (*cur_ts).max(*new_ts);
            }
            (Some(CallLinkChange::Delete { .. }), CallLinkChange::Upsert { .. }) => {
                // Deletion always wins over upsert.
            }
            (
                Some(slot @ CallLinkChange::Upsert { .. }),
                CallLinkChange::Delete {
                    root_key: new_rk,
                    deleted_at_ms,
                    ..
                },
            ) => {
                let prev_rk = match slot {
                    CallLinkChange::Upsert { root_key, .. } => root_key.clone(),
                    _ => unreachable!(),
                };
                let best_rk = if new_rk.len() >= prev_rk.len() {
                    new_rk.clone()
                } else {
                    prev_rk
                };
                *slot = CallLinkChange::Delete {
                    room_id,
                    root_key: best_rk,
                    deleted_at_ms: *deleted_at_ms,
                };
            }
            (
                Some(CallLinkChange::Upsert {
                    root_key: cur_rk,
                    admin_passkey: cur_admin,
                    ..
                }),
                CallLinkChange::Upsert {
                    root_key: new_rk,
                    admin_passkey: new_admin,
                    ..
                },
            ) => {
                if new_rk.len() > cur_rk.len() {
                    *cur_rk = new_rk.clone();
                }
                if new_admin.as_deref().is_some_and(|b| !b.is_empty()) {
                    *cur_admin = new_admin.clone();
                }
            }
        }
    }
    Ok(out)
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
struct FlagPatch {
    archived: Option<bool>,
    marked_unread: Option<bool>,
    blocked: Option<bool>,
    muted: Option<bool>,
}

impl FlagPatch {
    fn is_empty(self) -> bool {
        self.archived.is_none()
            && self.marked_unread.is_none()
            && self.blocked.is_none()
            && self.muted.is_none()
    }
}

/// The kinds of record Still changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    Contact,
    Group,
    Account,
    CallLink,
}

impl Kind {
    /// Whether a decrypted record of this kind is the one for `target`.
    fn names(self, record: &[u8], target: &PinTarget) -> bool {
        match (
            StorageRecord::decode(record).ok().and_then(|r| r.record),
            target,
        ) {
            (Some(storage_record::Record::Contact(c)), PinTarget::Contact { aci, .. }) => {
                self == Kind::Contact && parse_aci(Some(&c.aci), Some(&c.aci_binary)) == Some(*aci)
            }
            (Some(storage_record::Record::GroupV2(g)), PinTarget::Group { master_key }) => {
                self == Kind::Group && g.master_key == master_key
            }
            _ => false,
        }
    }
}

fn call_link_room_id_of(record: &[u8]) -> Option<[u8; 32]> {
    let Some(storage_record::Record::CallLink(cl)) =
        StorageRecord::decode(record).ok().and_then(|r| r.record)
    else {
        return None;
    };
    derive_call_link_room_id(&cl.root_key).ok()
}

/// The record with new flags applied, or `None` if it already matches.
fn with_flags(record: &[u8], kind: Kind, patch: FlagPatch, now_ms: u64) -> Result<Option<Vec<u8>>> {
    let (record_field, archived_field, unread_field, blocked_field, blocked_at_field, muted_field) =
        match kind {
            Kind::Contact => (
                RECORD_CONTACT,
                CONTACT_ARCHIVED,
                CONTACT_MARKED_UNREAD,
                Some(CONTACT_BLOCKED),
                Some(CONTACT_BLOCKED_AT),
                Some(CONTACT_MUTED_UNTIL),
            ),
            Kind::Group => (
                RECORD_GROUP_V2,
                GROUP_ARCHIVED,
                GROUP_MARKED_UNREAD,
                Some(GROUP_BLOCKED),
                Some(GROUP_BLOCKED_AT),
                Some(GROUP_MUTED_UNTIL),
            ),
            Kind::Account => (
                RECORD_ACCOUNT,
                ACCOUNT_NOTE_TO_SELF_ARCHIVED,
                ACCOUNT_NOTE_TO_SELF_MARKED_UNREAD,
                None,
                None,
                None,
            ),
            Kind::CallLink => {
                return Err(SignalError::Verification("storage record of another kind"));
            }
        };
    let [(number, inner)] = fields(record)?[..] else {
        return Err(SignalError::Verification(
            "storage record with several parts",
        ));
    };
    if number != record_field {
        return Err(SignalError::Verification("storage record of another kind"));
    }
    let inner = payload(inner)?;

    // What other clients will read must be the old record with only the requested flags changed.
    let old = StorageRecord::decode(record)?.record;
    let mut expected = old.clone();
    let mut next_blocked_at: Option<u64> = None;
    let mut next_muted_until: Option<u64> = None;
    match expected.as_mut() {
        Some(storage_record::Record::Contact(ContactRecord {
            archived: a,
            marked_unread: u,
            blocked: b,
            blocked_at_timestamp: bat,
            muted_until_timestamp: m,
            ..
        }))
        | Some(storage_record::Record::GroupV2(GroupV2Record {
            archived: a,
            marked_unread: u,
            blocked: b,
            blocked_at_timestamp: bat,
            muted_until_timestamp: m,
            ..
        })) => {
            *a = patch.archived.unwrap_or(*a);
            *u = patch.marked_unread.unwrap_or(*u);
            if let Some(blocked) = patch.blocked {
                *b = blocked;
                if blocked {
                    if *bat == 0 {
                        *bat = now_ms;
                        next_blocked_at = Some(now_ms);
                    }
                } else {
                    *bat = 0;
                    next_blocked_at = Some(0);
                }
            }
            if let Some(muted) = patch.muted {
                if muted {
                    if *m <= now_ms {
                        *m = MUTED_FOREVER_TIMESTAMP;
                        next_muted_until = Some(MUTED_FOREVER_TIMESTAMP);
                    }
                } else if *m != 0 {
                    *m = 0;
                    next_muted_until = Some(0);
                }
            }
        }
        Some(storage_record::Record::Account(AccountRecord {
            note_to_self_archived: a,
            note_to_self_marked_unread: u,
            ..
        })) => {
            *a = patch.archived.unwrap_or(*a);
            *u = patch.marked_unread.unwrap_or(*u);
        }
        _ => return Err(SignalError::Verification("storage record of another kind")),
    }
    if expected == old {
        return Ok(None);
    }

    let bool_marks = [
        (Some(archived_field), patch.archived),
        (Some(unread_field), patch.marked_unread),
        (blocked_field, patch.blocked),
    ];
    let u64_marks = [
        (blocked_at_field, next_blocked_at),
        (muted_field, next_muted_until),
    ];
    let mut new_inner = Vec::with_capacity(inner.len() + 24);
    for (number, field) in fields(inner)? {
        let strip_bool = bool_marks
            .iter()
            .any(|(n, value)| *n == Some(number) && value.is_some());
        let strip_u64 = u64_marks
            .iter()
            .any(|(n, value)| *n == Some(number) && value.is_some());
        if !strip_bool && !strip_u64 {
            new_inner.extend_from_slice(field);
        }
    }
    for (number, value) in bool_marks {
        // proto3 leaves out a false bool, as other clients do.
        if let (Some(number), Some(true)) = (number, value) {
            prost::encoding::bool::encode(number, &true, &mut new_inner);
        }
    }
    for (number, value) in u64_marks {
        // proto3 leaves out 0 uint64 values.
        if let (Some(number), Some(val)) = (number, value)
            && val > 0
        {
            prost::encoding::uint64::encode(number, &val, &mut new_inner);
        }
    }
    let mut new_record = Vec::with_capacity(new_inner.len() + 4);
    put_bytes(record_field, &new_inner, &mut new_record);
    if StorageRecord::decode(new_record.as_slice())?.record == expected {
        Ok(Some(new_record))
    } else {
        Err(SignalError::Verification("rewritten storage record"))
    }
}

/// Patches an existing `CallLinkRecord` byte-preservingly, or returns `None` if already in sync.
fn with_call_link(record: &[u8], change: &CallLinkChange) -> Result<Option<Vec<u8>>> {
    let [(RECORD_CALL_LINK, inner)] = fields(record)?[..] else {
        return Err(SignalError::Verification("not a call link record"));
    };
    let inner = payload(inner)?;
    let Some(storage_record::Record::CallLink(old)) = StorageRecord::decode(record)?.record else {
        return Err(SignalError::Verification("not a call link record"));
    };

    let mut expected = old.clone();
    let (replace_root, replace_admin, replace_deleted) = match change {
        CallLinkChange::Upsert {
            root_key,
            admin_passkey,
            ..
        } => {
            // Signal revocations are permanent: never un-delete a revoked call link.
            if old.deleted_at_timestamp_ms > 0 {
                return Ok(None);
            }
            let next_root = (root_key.len() > old.root_key.len()).then(|| root_key.clone());
            if let Some(ref rk) = next_root {
                expected.root_key = rk.clone();
            }
            let next_admin = admin_passkey
                .as_deref()
                .filter(|b| !b.is_empty() && old.admin_passkey.is_empty())
                .map(|b| Some(b.to_vec()));
            if let Some(Some(ref ap)) = next_admin {
                expected.admin_passkey = ap.clone();
            }
            (next_root, next_admin, None)
        }
        CallLinkChange::Delete {
            root_key,
            deleted_at_ms,
            ..
        } => {
            let next_root = (root_key.len() > old.root_key.len()).then(|| root_key.clone());
            if let Some(ref rk) = next_root {
                expected.root_key = rk.clone();
            }
            // Signal invariant: a deleted CallLinkRecord MUST have an empty adminPasskey.
            let next_admin = (!old.admin_passkey.is_empty()).then_some(None);
            expected.admin_passkey.clear();
            let target_deleted = old.deleted_at_timestamp_ms.max(*deleted_at_ms).max(1);
            let next_deleted =
                (old.deleted_at_timestamp_ms != target_deleted).then_some(target_deleted);
            expected.deleted_at_timestamp_ms = target_deleted;
            (next_root, next_admin, next_deleted)
        }
    };

    if expected == old {
        return Ok(None);
    }
    verify_call_link_invariant(&expected)?;

    let mut new_inner = Vec::with_capacity(inner.len() + 32);
    for (number, field) in fields(inner)? {
        let strip = (number == CALL_LINK_ROOT_KEY && replace_root.is_some())
            || (number == CALL_LINK_ADMIN_PASSKEY && replace_admin.is_some())
            || (number == CALL_LINK_DELETED_AT && replace_deleted.is_some());
        if !strip {
            new_inner.extend_from_slice(field);
        }
    }
    if let Some(rk) = replace_root {
        put_bytes(CALL_LINK_ROOT_KEY, &rk, &mut new_inner);
    }
    if let Some(Some(ap)) = replace_admin {
        put_bytes(CALL_LINK_ADMIN_PASSKEY, &ap, &mut new_inner);
    }
    if let Some(ts) = replace_deleted {
        prost::encoding::uint64::encode(CALL_LINK_DELETED_AT, &ts, &mut new_inner);
    }

    let mut new_record = Vec::with_capacity(new_inner.len() + 4);
    put_bytes(RECORD_CALL_LINK, &new_inner, &mut new_record);
    match StorageRecord::decode(new_record.as_slice())?.record {
        Some(storage_record::Record::CallLink(cl)) if cl == expected => Ok(Some(new_record)),
        _ => Err(SignalError::Verification("rewritten call link record")),
    }
}

/// Encodes a fresh `StorageRecord` for a `CallLinkRecord` not yet present in the manifest.
fn new_call_link_record(change: &CallLinkChange) -> Result<Vec<u8>> {
    let cl = match change {
        CallLinkChange::Upsert {
            root_key,
            admin_passkey,
            ..
        } => CallLinkRecord {
            root_key: root_key.clone(),
            admin_passkey: admin_passkey
                .as_deref()
                .filter(|b| !b.is_empty())
                .map(ToOwned::to_owned)
                .unwrap_or_default(),
            deleted_at_timestamp_ms: 0,
        },
        CallLinkChange::Delete {
            root_key,
            deleted_at_ms,
            ..
        } => CallLinkRecord {
            root_key: root_key.clone(),
            admin_passkey: Vec::new(),
            deleted_at_timestamp_ms: (*deleted_at_ms).max(1),
        },
    };
    verify_call_link_invariant(&cl)?;
    let record = StorageRecord {
        record: Some(storage_record::Record::CallLink(cl.clone())),
    }
    .encode_to_vec();
    match StorageRecord::decode(record.as_slice())?.record {
        Some(storage_record::Record::CallLink(decoded)) if decoded == cl => Ok(record),
        _ => Err(SignalError::Verification("encoded call link record")),
    }
}

fn verify_call_link_invariant(cl: &CallLinkRecord) -> Result<()> {
    validate_call_link_root_key(&cl.root_key)?;
    if cl.deleted_at_timestamp_ms > 0 && !cl.admin_passkey.is_empty() {
        return Err(SignalError::Verification(
            "deleted call link must not carry admin passkey",
        ));
    }
    Ok(())
}

/// The id of the one account record a manifest must list.
fn account_id(manifest: &ManifestRecord) -> Result<Vec<u8>> {
    let mut ids = manifest
        .identifiers
        .iter()
        .filter(|id| id.r#type == TYPE_ACCOUNT);
    match (ids.next(), ids.next()) {
        (Some(id), None) => Ok(id.raw.clone()),
        _ => Err(SignalError::Verification("storage manifest account record")),
    }
}

/// The storage record with `changes` applied to its pins, or `None` if they change nothing.
fn with_pins(record: &[u8], changes: &[PinChange]) -> Result<Option<Vec<u8>>> {
    let [(RECORD_ACCOUNT, account)] = fields(record)?[..] else {
        return Err(SignalError::Verification("not an account record"));
    };
    let account = payload(account)?;
    AccountRecord::decode(account)?;

    let (old_pins, rest): (Vec<_>, Vec<_>) = fields(account)?
        .into_iter()
        .partition(|(number, _)| *number == ACCOUNT_PINS);
    let old_pins: Vec<Vec<u8>> = old_pins
        .into_iter()
        .map(|(_, field)| Ok(payload(field)?.to_vec()))
        .collect::<Result<_>>()?;

    let mut pins = old_pins.clone();
    for change in changes {
        let is_target = |pin: &Vec<u8>| names(pin, &change.target);
        if !change.pinned {
            pins.retain(|pin| !is_target(pin));
        } else if !pins.iter().any(is_target) {
            pins.push(pin(&change.target).encode_to_vec());
        }
    }
    if pins == old_pins {
        return Ok(None);
    }

    let mut new_account: Vec<u8> = rest.iter().flat_map(|(_, field)| *field).copied().collect();
    for pin in &pins {
        put_bytes(ACCOUNT_PINS, pin, &mut new_account);
    }
    let mut new_record = Vec::new();
    put_bytes(RECORD_ACCOUNT, &new_account, &mut new_record);

    // What other clients will read must be the old record with the new pins.
    let mut expected = AccountRecord::decode(account)?;
    expected.pinned_conversations = pins
        .iter()
        .map(|pin| PinnedConversation::decode(pin.as_slice()))
        .collect::<std::result::Result<_, _>>()?;
    match StorageRecord::decode(new_record.as_slice())?.record {
        Some(storage_record::Record::Account(a)) if a == expected => Ok(Some(new_record)),
        _ => Err(SignalError::Verification("rewritten account record")),
    }
}

/// The manifest for the next version, with replaced records under new ids and inserted records
/// appended, preserving all unknown manifest fields byte-for-byte.
fn next_manifest(
    manifest: &[u8],
    version: u64,
    device_id: u32,
    replaced: &[(Vec<u8>, Vec<u8>)],
    inserted: &[(Vec<u8>, i32)],
) -> Result<Vec<u8>> {
    let mut next = Vec::with_capacity(manifest.len() + 8 + inserted.len() * 24);
    prost::encoding::uint64::encode(MANIFEST_VERSION, &version, &mut next);
    prost::encoding::uint32::encode(MANIFEST_SOURCE_DEVICE, &device_id, &mut next);
    for (number, field) in fields(manifest)? {
        if matches!(number, MANIFEST_VERSION | MANIFEST_SOURCE_DEVICE) {
            continue;
        }
        if number == MANIFEST_IDENTIFIERS {
            let old = manifest_record::Identifier::decode(payload(field)?)?;
            if let Some((_, new_id)) = replaced.iter().find(|(old_id, _)| *old_id == old.raw) {
                let id = manifest_record::Identifier {
                    raw: new_id.clone(),
                    r#type: old.r#type,
                };
                put_bytes(MANIFEST_IDENTIFIERS, &id.encode_to_vec(), &mut next);
                continue;
            }
        }
        next.extend_from_slice(field);
    }
    for (new_id, kind) in inserted {
        let id = manifest_record::Identifier {
            raw: new_id.clone(),
            r#type: *kind,
        };
        put_bytes(MANIFEST_IDENTIFIERS, &id.encode_to_vec(), &mut next);
    }
    Ok(next)
}

/// The checks of `StorageSyncValidations` that apply to replacing and inserting records.
fn validate(
    old: &[u8],
    new: &[u8],
    replaced: &[(Vec<u8>, Vec<u8>)],
    inserted: &[(Vec<u8>, i32)],
) -> Result<()> {
    let old = ManifestRecord::decode(old)?;
    let new = ManifestRecord::decode(new)?;
    let ids = |m: &ManifestRecord| -> HashSet<(Vec<u8>, i32)> {
        m.identifiers
            .iter()
            .map(|id| (id.raw.clone(), id.r#type))
            .collect()
    };
    let raw_ids: HashSet<&[u8]> = new.identifiers.iter().map(|id| id.raw.as_slice()).collect();
    let mut expected = ids(&old);
    let mut changed = !replaced.is_empty() || !inserted.is_empty();
    for (old_id, new_id) in replaced {
        let kind = old
            .identifiers
            .iter()
            .find(|id| id.raw == *old_id)
            .map(|id| id.r#type);
        changed &= kind.is_some_and(|kind| {
            expected.remove(&(old_id.clone(), kind)) && expected.insert((new_id.clone(), kind))
        });
    }
    for (new_id, kind) in inserted {
        changed &= expected.insert((new_id.clone(), *kind));
    }

    let valid = changed
        && new.version == old.version + 1
        && new.record_ikm == old.record_ikm
        && raw_ids.len() == new.identifiers.len()
        && ids(&new) == expected
        && account_id(&new).is_ok();
    if !valid {
        return Err(SignalError::Verification("rewritten storage manifest"));
    }
    Ok(())
}

/// Whether an encoded `PinnedConversation` names `target`. One that Still cannot read does not.
fn names(pin: &[u8], target: &PinTarget) -> bool {
    let identifier = PinnedConversation::decode(pin)
        .ok()
        .and_then(|p| p.identifier);
    match (identifier, target) {
        (Some(Identifier::Contact(c)), PinTarget::Contact { aci, .. }) => {
            parse_aci(Some(&c.service_id), Some(&c.service_id_binary)) == Some(*aci)
        }
        (Some(Identifier::GroupMasterKey(key)), PinTarget::Group { master_key }) => {
            key == master_key
        }
        _ => false,
    }
}

fn pin(target: &PinTarget) -> PinnedConversation {
    PinnedConversation {
        identifier: Some(match target {
            PinTarget::Contact { aci, e164 } => Identifier::Contact(Contact {
                service_id: String::new(),
                e164: e164.clone().unwrap_or_default(),
                service_id_binary: ServiceId::from(*aci).service_id_binary(),
            }),
            PinTarget::Group { master_key } => Identifier::GroupMasterKey(master_key.to_vec()),
        }),
    }
}

/// Splits an encoded message into its fields: the number, and the whole field with its key.
fn fields(message: &[u8]) -> Result<Vec<(u32, &[u8])>> {
    let mut out = Vec::new();
    let mut rest = message;
    while !rest.is_empty() {
        let start = rest;
        let (number, wire_type) = decode_key(&mut rest)?;
        skip_field(wire_type, number, &mut rest, DecodeContext::default())?;
        out.push((number, &start[..start.len() - rest.len()]));
    }
    Ok(out)
}

/// The content of a length-delimited field from [`fields`].
fn payload(mut field: &[u8]) -> Result<&[u8]> {
    let (_, wire_type) = decode_key(&mut field)?;
    if wire_type != WireType::LengthDelimited {
        return Err(SignalError::Verification("storage field type"));
    }
    decode_varint(&mut field)?;
    Ok(field)
}

fn put_bytes(number: u32, content: &[u8], out: &mut Vec<u8>) {
    prost::encoding::encode_key(number, WireType::LengthDelimited, out);
    prost::encoding::encode_varint(content.len() as u64, out);
    out.extend_from_slice(content);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::sync::Mutex;

    const IKM: [u8; 32] = [0xA5; 32];
    const ACCOUNT_ID: [u8; 16] = [0xAC; 16];

    fn key() -> StorageKey {
        StorageKey::from_master_key([0x5A; 32])
    }

    fn contact(byte: u8) -> PinTarget {
        PinTarget::Contact {
            aci: Aci::from_uuid_bytes([byte; 16]),
            e164: None,
        }
    }

    fn group(byte: u8) -> PinTarget {
        PinTarget::Group {
            master_key: [byte; 32],
        }
    }

    fn change(target: PinTarget, pinned: bool) -> PinChange {
        PinChange { target, pinned }
    }

    /// A field newer than the protos Still knows.
    fn unknown_field() -> Vec<u8> {
        let mut out = Vec::new();
        put_bytes(1999, b"from a newer client", &mut out);
        out
    }

    type Items = HashMap<Vec<u8>, Vec<u8>>;

    /// Behaves like `storage.signal.org`, and lets other devices write first `rivals` times.
    struct Server {
        state: Mutex<(u64, Vec<u8>, Items)>,
        rivals: Mutex<usize>,
        writes: Mutex<usize>,
    }

    impl Server {
        fn new(pins: &[PinnedConversation], ikm: &[u8]) -> Self {
            let mut account = AccountRecord {
                profile_key: vec![7; 32],
                given_name: "Ada".into(),
                read_receipts: true,
                username: "ada.01".into(),
                pinned_conversations: pins.to_vec(),
                ..Default::default()
            }
            .encode_to_vec();
            account.extend(unknown_field());
            let mut record = Vec::new();
            put_bytes(RECORD_ACCOUNT, &account, &mut record);

            let mut manifest = ManifestRecord {
                version: 41,
                source_device: 1,
                identifiers: vec![
                    manifest_record::Identifier {
                        raw: vec![1; 16],
                        r#type: 1,
                    },
                    manifest_record::Identifier {
                        raw: ACCOUNT_ID.to_vec(),
                        r#type: TYPE_ACCOUNT,
                    },
                    // A kind of record newer than the protos Still knows.
                    manifest_record::Identifier {
                        raw: vec![2; 16],
                        r#type: 77,
                    },
                ],
                record_ikm: ikm.to_vec(),
            }
            .encode_to_vec();
            manifest.extend(unknown_field());

            let item_key = StorageKey::derive_item_key_from_record_ikm(ikm, &ACCOUNT_ID);
            let items = HashMap::from([
                (vec![1; 16], b"contact".to_vec()),
                (vec![2; 16], b"unknown".to_vec()),
                (
                    ACCOUNT_ID.to_vec(),
                    aes_256_gcm_encrypt_signal(&item_key, &record).unwrap(),
                ),
            ]);
            let value =
                aes_256_gcm_encrypt_signal(&key().derive_manifest_key(41), &manifest).unwrap();
            Self {
                state: Mutex::new((41, value, items)),
                rivals: Mutex::new(0),
                writes: Mutex::new(0),
            }
        }

        fn manifest_bytes(&self) -> Vec<u8> {
            let state = self.state.lock().unwrap();
            aes_256_gcm_decrypt_signal(&key().derive_manifest_key(state.0), &state.1)
                .unwrap()
                .to_vec()
        }

        fn account_bytes(&self) -> Vec<u8> {
            let manifest = ManifestRecord::decode(self.manifest_bytes().as_slice()).unwrap();
            let id = account_id(&manifest).unwrap();
            let state = self.state.lock().unwrap();
            let item_key = StorageKey::derive_item_key_from_record_ikm(&manifest.record_ikm, &id);
            let record = aes_256_gcm_decrypt_signal(&item_key, &state.2[&id]).unwrap();
            payload(fields(&record).unwrap()[0].1).unwrap().to_vec()
        }

        /// Adds records of other kinds, each with a field newer than the protos Still knows.
        fn with(self, records: &[(u8, i32, storage_record::Record)]) -> Self {
            let mut manifest = ManifestRecord::decode(self.manifest_bytes().as_slice()).unwrap();
            {
                let mut state = self.state.lock().unwrap();
                for (byte, kind, record) in records {
                    let id = vec![*byte; 16];
                    let mut inner = match record {
                        storage_record::Record::Contact(c) => c.encode_to_vec(),
                        storage_record::Record::GroupV2(g) => g.encode_to_vec(),
                        storage_record::Record::CallLink(cl) => cl.encode_to_vec(),
                        _ => unreachable!(),
                    };
                    inner.extend(unknown_field());
                    let mut plain = Vec::new();
                    let field_no = match *kind {
                        TYPE_CONTACT => RECORD_CONTACT,
                        TYPE_GROUP_V2 => RECORD_GROUP_V2,
                        TYPE_CALL_LINK => RECORD_CALL_LINK,
                        _ => unreachable!(),
                    };
                    put_bytes(field_no, &inner, &mut plain);
                    let item_key =
                        StorageKey::derive_item_key_from_record_ikm(&manifest.record_ikm, &id);
                    state.2.insert(
                        id.clone(),
                        aes_256_gcm_encrypt_signal(&item_key, &plain).unwrap(),
                    );
                    manifest.identifiers.push(manifest_record::Identifier {
                        raw: id,
                        r#type: *kind,
                    });
                }
                state.1 = aes_256_gcm_encrypt_signal(
                    &key().derive_manifest_key(state.0),
                    &manifest.encode_to_vec(),
                )
                .unwrap();
            }
            self
        }

        /// The decrypted records of one kind, by id.
        fn records(&self, kind: i32) -> Vec<(Vec<u8>, Vec<u8>)> {
            let manifest = ManifestRecord::decode(self.manifest_bytes().as_slice()).unwrap();
            let state = self.state.lock().unwrap();
            manifest
                .identifiers
                .iter()
                .filter(|id| id.r#type == kind)
                .filter_map(|id| {
                    let item_key =
                        StorageKey::derive_item_key_from_record_ikm(&manifest.record_ikm, &id.raw);
                    // The placeholder from `new` is not readable, as some records are not.
                    let record = aes_256_gcm_decrypt_signal(&item_key, &state.2[&id.raw]).ok()?;
                    Some((id.raw.clone(), record.to_vec()))
                })
                .collect()
        }

        fn pins(&self) -> Vec<PinnedConversation> {
            AccountRecord::decode(self.account_bytes().as_slice())
                .unwrap()
                .pinned_conversations
        }

        fn store(&self, op: WriteOperation) -> bool {
            let mut state = self.state.lock().unwrap();
            let manifest = op.manifest.unwrap();
            if manifest.version != state.0 + 1 || op.clear_all {
                return false;
            }
            state.0 = manifest.version;
            state.1 = manifest.value;
            for id in op.delete_key {
                assert!(state.2.remove(&id).is_some(), "deleted an unknown record");
            }
            for item in op.insert_item {
                assert!(state.2.insert(item.key, item.value).is_none());
            }
            true
        }
    }

    impl StorageRemote for Server {
        async fn manifest(&self) -> Result<Option<StorageManifest>> {
            let state = self.state.lock().unwrap();
            Ok(Some(StorageManifest {
                version: state.0,
                value: state.1.clone(),
            }))
        }

        async fn read(&self, op: ReadOperation) -> Result<StorageItems> {
            let state = self.state.lock().unwrap();
            Ok(StorageItems {
                items: op
                    .read_key
                    .into_iter()
                    .filter_map(|key| {
                        let value = state.2.get(&key)?.clone();
                        Some(StorageItem { key, value })
                    })
                    .collect(),
            })
        }

        async fn write(&self, op: WriteOperation) -> Result<bool> {
            let rival = {
                let mut rivals = self.rivals.lock().unwrap();
                let left = *rivals;
                *rivals = left.saturating_sub(1);
                left
            };
            if rival > 0 {
                // The phone pins another conversation just before this write arrives.
                let (phone, key) = (Quiet(self), key());
                let changes = [change(contact(0x40 + rival as u8), true)];
                Box::pin(change_pins(&phone, &key, 1, &changes))
                    .await
                    .unwrap();
            }
            *self.writes.lock().unwrap() += 1;
            Ok(self.store(op))
        }
    }

    /// The same server without rivals.
    struct Quiet<'a>(&'a Server);

    impl StorageRemote for Quiet<'_> {
        async fn manifest(&self) -> Result<Option<StorageManifest>> {
            self.0.manifest().await
        }
        async fn read(&self, op: ReadOperation) -> Result<StorageItems> {
            self.0.read(op).await
        }
        async fn write(&self, op: WriteOperation) -> Result<bool> {
            Ok(self.0.store(op))
        }
    }

    /// Every field of `message` but those numbered `but`.
    fn others(message: &[u8], but: &[u32]) -> Vec<Vec<u8>> {
        fields(message)
            .unwrap()
            .into_iter()
            .filter(|(number, _)| !but.contains(number))
            .map(|(_, field)| field.to_vec())
            .collect()
    }

    #[tokio::test]
    async fn a_change_touches_nothing_but_the_pins() {
        let release_notes = PinnedConversation {
            identifier: Some(Identifier::ReleaseNotes(Default::default())),
        };
        let server = Server::new(
            &[release_notes.clone(), pin(&contact(1)), pin(&group(2))],
            &IKM,
        );
        let (account, manifest) = (server.account_bytes(), server.manifest_bytes());

        let outcome = change_pins(
            &server,
            &key(),
            3,
            &[change(contact(1), false), change(group(9), true)],
        )
        .await
        .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 41,
                version: 42
            }
        );
        assert_eq!(
            server.pins(),
            [release_notes, pin(&group(2)), pin(&group(9))]
        );
        assert_eq!(
            others(&account, &[ACCOUNT_PINS]),
            others(&server.account_bytes(), &[ACCOUNT_PINS])
        );

        let next = server.manifest_bytes();
        let decoded = ManifestRecord::decode(next.as_slice()).unwrap();
        assert_eq!((decoded.version, decoded.source_device), (42, 3));
        assert_ne!(account_id(&decoded).unwrap(), ACCOUNT_ID);
        let kept = |m: &[u8], id: &[u8]| -> Vec<Vec<u8>> {
            others(m, &[MANIFEST_VERSION, MANIFEST_SOURCE_DEVICE])
                .into_iter()
                .filter(|f| !f.windows(id.len()).any(|w| w == id))
                .collect()
        };
        assert_eq!(
            kept(&manifest, &ACCOUNT_ID),
            kept(&next, &account_id(&decoded).unwrap())
        );
        assert_eq!(server.state.lock().unwrap().2.len(), 3);
    }

    #[tokio::test]
    async fn nothing_is_written_when_the_account_already_matches() {
        // The phone may name a contact by string; it is still the same contact.
        let by_string = PinnedConversation {
            identifier: Some(Identifier::Contact(Contact {
                service_id: Aci::from_uuid_bytes([1; 16]).service_id_string(),
                ..Default::default()
            })),
        };
        let server = Server::new(&[by_string], &IKM);
        let changes = [change(contact(1), true), change(group(5), false)];
        let outcome = change_pins(&server, &key(), 2, &changes).await.unwrap();
        assert_eq!(outcome, PinOutcome::Unchanged);
        assert_eq!(*server.writes.lock().unwrap(), 0);
    }

    #[tokio::test]
    async fn a_conflict_keeps_what_the_other_device_wrote() {
        let server = Server::new(&[pin(&contact(1))], &IKM);
        *server.rivals.lock().unwrap() = 1;
        let outcome = change_pins(&server, &key(), 2, &[change(contact(2), true)])
            .await
            .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 42,
                version: 43
            }
        );
        assert_eq!(
            server.pins(),
            [pin(&contact(1)), pin(&contact(0x41)), pin(&contact(2))]
        );

        *server.rivals.lock().unwrap() = 99;
        let lost = change_pins(&server, &key(), 2, &[change(contact(3), true)]).await;
        assert!(lost.is_err());
        assert!(!server.pins().contains(&pin(&contact(3))));
    }

    #[tokio::test]
    async fn an_account_still_cannot_read_safely_is_left_alone() {
        let changes = [change(contact(2), true)];

        let no_ikm = Server::new(&[], &[]);
        assert!(change_pins(&no_ikm, &key(), 2, &changes).await.is_err());

        let server = Server::new(&[], &IKM);
        let wrong_key = StorageKey::from_master_key([0; 32]);
        assert!(change_pins(&server, &wrong_key, 2, &changes).await.is_err());

        server.state.lock().unwrap().2.remove(ACCOUNT_ID.as_slice());
        assert!(change_pins(&server, &key(), 2, &changes).await.is_err());

        for s in [&no_ikm, &server] {
            assert_eq!(*s.writes.lock().unwrap(), 0);
        }
    }

    fn flags(
        target: FlagTarget,
        archived: Option<bool>,
        marked_unread: Option<bool>,
    ) -> FlagChange {
        FlagChange {
            target,
            archived,
            marked_unread,
            blocked: None,
            muted: None,
        }
    }

    fn server_with_ada_and_a_group() -> Server {
        let ada = ContactRecord {
            aci_binary: Aci::from_uuid_bytes([1; 16]).service_id_binary(),
            given_name: "Ada".into(),
            profile_key: vec![3; 32],
            ..Default::default()
        };
        let grace = ContactRecord {
            aci: Aci::from_uuid_bytes([4; 16]).service_id_string(),
            archived: true,
            ..Default::default()
        };
        let family = GroupV2Record {
            master_key: vec![2; 32],
            marked_unread: true,
            ..Default::default()
        };
        Server::new(&[pin(&group(2))], &IKM).with(&[
            (0x11, TYPE_CONTACT, storage_record::Record::Contact(ada)),
            (0x12, TYPE_CONTACT, storage_record::Record::Contact(grace)),
            (0x13, TYPE_GROUP_V2, storage_record::Record::GroupV2(family)),
        ])
    }

    #[tokio::test]
    async fn archived_and_unread_marks_touch_nothing_else() {
        let server = server_with_ada_and_a_group();
        let (contacts, groups) = (server.records(TYPE_CONTACT), server.records(TYPE_GROUP_V2));
        let account = server.account_bytes();

        let changes = [
            flags(FlagTarget::Conversation(contact(1)), Some(true), Some(true)),
            flags(FlagTarget::Conversation(group(2)), None, Some(false)),
            flags(FlagTarget::NoteToSelf, Some(true), None),
            // No record of its own: left out.
            flags(FlagTarget::Conversation(contact(9)), Some(true), None),
        ];
        let outcome = change_storage(&server, &key(), 3, &[], &changes, &[])
            .await
            .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 41,
                version: 42
            }
        );
        assert_eq!(*server.writes.lock().unwrap(), 1);

        // Ada's record has a new id and the marks; every other byte is as before.
        let after = server.records(TYPE_CONTACT);
        let (old_ada, new_ada) = (
            &contacts[0],
            after
                .iter()
                .find(|(id, _)| *id != contacts[0].0 && *id != contacts[1].0)
                .unwrap(),
        );
        let inner = |r: &[u8]| payload(fields(r).unwrap()[0].1).unwrap().to_vec();
        assert_eq!(
            others(
                &inner(&old_ada.1),
                &[CONTACT_ARCHIVED, CONTACT_MARKED_UNREAD]
            ),
            others(
                &inner(&new_ada.1),
                &[CONTACT_ARCHIVED, CONTACT_MARKED_UNREAD]
            )
        );
        let ada = ContactRecord::decode(inner(&new_ada.1).as_slice()).unwrap();
        assert!(ada.archived && ada.marked_unread);
        // Grace was not asked about and keeps her record.
        assert!(after.contains(&contacts[1]));

        let group_after = server.records(TYPE_GROUP_V2);
        assert_ne!(group_after[0].0, groups[0].0);
        assert_eq!(
            others(&inner(&groups[0].1), &[GROUP_MARKED_UNREAD]),
            others(&inner(&group_after[0].1), &[GROUP_MARKED_UNREAD])
        );
        assert!(
            !GroupV2Record::decode(inner(&group_after[0].1).as_slice())
                .unwrap()
                .marked_unread
        );

        let new_account = server.account_bytes();
        assert!(
            AccountRecord::decode(new_account.as_slice())
                .unwrap()
                .note_to_self_archived
        );
        assert_eq!(
            others(&account, &[ACCOUNT_NOTE_TO_SELF_ARCHIVED]),
            others(&new_account, &[ACCOUNT_NOTE_TO_SELF_ARCHIVED])
        );
        assert_eq!(server.pins(), [pin(&group(2))]);
        assert_eq!(server.state.lock().unwrap().2.len(), 6);

        // Asking again changes nothing.
        let again = change_storage(&server, &key(), 3, &[], &changes, &[])
            .await
            .unwrap();
        assert_eq!(again, PinOutcome::Unchanged);
        assert_eq!(*server.writes.lock().unwrap(), 1);
    }

    #[tokio::test]
    async fn pins_and_marks_go_out_in_one_write() {
        let server = server_with_ada_and_a_group();
        let outcome = change_storage(
            &server,
            &key(),
            2,
            &[change(group(2), false)],
            &[
                flags(FlagTarget::Conversation(group(2)), Some(true), None),
                flags(FlagTarget::Conversation(contact(4)), Some(false), None),
            ],
            &[],
        )
        .await
        .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 41,
                version: 42
            }
        );
        assert!(server.pins().is_empty());
        let inner = |r: &[u8]| payload(fields(r).unwrap()[0].1).unwrap().to_vec();
        let group =
            GroupV2Record::decode(inner(&server.records(TYPE_GROUP_V2)[0].1).as_slice()).unwrap();
        assert!(group.archived && group.marked_unread);
        let unarchived = server
            .records(TYPE_CONTACT)
            .iter()
            .map(|(_, r)| ContactRecord::decode(inner(r).as_slice()).unwrap())
            .filter(|c| !c.aci.is_empty())
            .all(|c| !c.archived);
        assert!(unarchived);
    }

    #[tokio::test]
    async fn blocked_and_muted_sync_without_touching_unknown_fields() {
        let server = server_with_ada_and_a_group();
        let (contacts, groups) = (server.records(TYPE_CONTACT), server.records(TYPE_GROUP_V2));
        let inner = |r: &[u8]| payload(fields(r).unwrap()[0].1).unwrap().to_vec();

        let changes = [
            FlagChange {
                target: FlagTarget::Conversation(contact(1)),
                archived: None,
                marked_unread: None,
                blocked: Some(true),
                muted: Some(true),
            },
            FlagChange {
                target: FlagTarget::Conversation(group(2)),
                archived: None,
                marked_unread: None,
                blocked: Some(true),
                muted: Some(true),
            },
            // Blocked/muted are ignored for Note to Self (no AccountRecord fields exist for them).
            FlagChange {
                target: FlagTarget::NoteToSelf,
                archived: None,
                marked_unread: None,
                blocked: Some(true),
                muted: Some(true),
            },
        ];
        let outcome = change_storage(&server, &key(), 2, &[], &changes, &[])
            .await
            .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 41,
                version: 42
            }
        );

        let after_contacts = server.records(TYPE_CONTACT);
        let new_ada = after_contacts
            .iter()
            .find(|(id, _)| *id != contacts[0].0 && *id != contacts[1].0)
            .unwrap();
        assert_eq!(
            others(
                &inner(&contacts[0].1),
                &[CONTACT_BLOCKED, CONTACT_BLOCKED_AT, CONTACT_MUTED_UNTIL]
            ),
            others(
                &inner(&new_ada.1),
                &[CONTACT_BLOCKED, CONTACT_BLOCKED_AT, CONTACT_MUTED_UNTIL]
            )
        );
        let ada = ContactRecord::decode(inner(&new_ada.1).as_slice()).unwrap();
        assert!(ada.blocked && ada.blocked_at_timestamp > 0);
        assert_eq!(ada.muted_until_timestamp, MUTED_FOREVER_TIMESTAMP);

        let new_group = &server.records(TYPE_GROUP_V2)[0];
        assert_eq!(
            others(
                &inner(&groups[0].1),
                &[GROUP_BLOCKED, GROUP_BLOCKED_AT, GROUP_MUTED_UNTIL]
            ),
            others(
                &inner(&new_group.1),
                &[GROUP_BLOCKED, GROUP_BLOCKED_AT, GROUP_MUTED_UNTIL]
            )
        );
        let grp = GroupV2Record::decode(inner(&new_group.1).as_slice()).unwrap();
        assert!(grp.blocked && grp.blocked_at_timestamp > 0);
        assert_eq!(grp.muted_until_timestamp, MUTED_FOREVER_TIMESTAMP);

        // Unblocking and unmuting clears blocked/blockedAt/mutedUntil cleanly.
        let undo = [
            FlagChange {
                target: FlagTarget::Conversation(contact(1)),
                archived: None,
                marked_unread: None,
                blocked: Some(false),
                muted: Some(false),
            },
            FlagChange {
                target: FlagTarget::Conversation(group(2)),
                archived: None,
                marked_unread: None,
                blocked: Some(false),
                muted: Some(false),
            },
        ];
        let outcome = change_storage(&server, &key(), 2, &[], &undo, &[])
            .await
            .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 42,
                version: 43
            }
        );
        let ada = server
            .records(TYPE_CONTACT)
            .into_iter()
            .map(|(_, r)| ContactRecord::decode(inner(&r).as_slice()).unwrap())
            .find(|c| !c.aci_binary.is_empty())
            .unwrap();
        assert!(!ada.blocked && ada.blocked_at_timestamp == 0 && ada.muted_until_timestamp == 0);
        let grp =
            GroupV2Record::decode(inner(&server.records(TYPE_GROUP_V2)[0].1).as_slice()).unwrap();
        assert!(!grp.blocked && grp.blocked_at_timestamp == 0 && grp.muted_until_timestamp == 0);
    }

    #[tokio::test]
    async fn call_links_insert_delete_tombstone_and_never_resurrect() {
        let existing_rk = vec![0x31u8; 16];
        let existing_room = derive_call_link_room_id(&existing_rk).unwrap();
        let existing_cl = CallLinkRecord {
            root_key: existing_rk.clone(),
            admin_passkey: vec![0xAA; 32],
            deleted_at_timestamp_ms: 0,
        };
        let server = server_with_ada_and_a_group().with(&[(
            0x44,
            TYPE_CALL_LINK,
            storage_record::Record::CallLink(existing_cl),
        )]);
        let orig_links = server.records(TYPE_CALL_LINK);
        assert_eq!(orig_links.len(), 1);
        let inner = |r: &[u8]| payload(fields(r).unwrap()[0].1).unwrap().to_vec();

        // 1. Insert a brand-new call link + delete the existing one in the same atomic write.
        let new_rk = vec![0x52u8; 16];
        let new_room = derive_call_link_room_id(&new_rk).unwrap();
        let outcome = change_storage(
            &server,
            &key(),
            1,
            &[],
            &[],
            &[
                CallLinkChange::Upsert {
                    room_id: new_room,
                    root_key: new_rk.clone(),
                    admin_passkey: Some(vec![0xBB; 32]),
                },
                CallLinkChange::Delete {
                    room_id: existing_room,
                    root_key: existing_rk.clone(),
                    deleted_at_ms: 1_765_000_000_000,
                },
            ],
        )
        .await
        .unwrap();
        assert_eq!(
            outcome,
            PinOutcome::Written {
                previous: 41,
                version: 42
            }
        );

        let after_links = server.records(TYPE_CALL_LINK);
        assert_eq!(after_links.len(), 2);
        let deleted_raw = after_links
            .iter()
            .find(|(_, r)| call_link_room_id_of(r) == Some(existing_room))
            .unwrap();
        assert_ne!(deleted_raw.0, orig_links[0].0);
        // Unknown fields on the replaced CallLinkRecord were preserved verbatim.
        assert_eq!(
            others(
                &inner(&orig_links[0].1),
                &[
                    CALL_LINK_ROOT_KEY,
                    CALL_LINK_ADMIN_PASSKEY,
                    CALL_LINK_DELETED_AT
                ]
            ),
            others(
                &inner(&deleted_raw.1),
                &[
                    CALL_LINK_ROOT_KEY,
                    CALL_LINK_ADMIN_PASSKEY,
                    CALL_LINK_DELETED_AT
                ]
            )
        );
        let deleted_cl = CallLinkRecord::decode(inner(&deleted_raw.1).as_slice()).unwrap();
        assert_eq!(deleted_cl.root_key, existing_rk);
        assert!(deleted_cl.admin_passkey.is_empty());
        assert_eq!(deleted_cl.deleted_at_timestamp_ms, 1_765_000_000_000);

        let inserted_raw = after_links
            .iter()
            .find(|(_, r)| call_link_room_id_of(r) == Some(new_room))
            .unwrap();
        let inserted_cl = CallLinkRecord::decode(inner(&inserted_raw.1).as_slice()).unwrap();
        assert_eq!(inserted_cl.root_key, new_rk);
        assert_eq!(inserted_cl.admin_passkey, vec![0xBB; 32]);
        assert_eq!(inserted_cl.deleted_at_timestamp_ms, 0);

        // 2. Trying to upsert the already-deleted call link is a strict no-op (never resurrected).
        let noop = change_storage(
            &server,
            &key(),
            1,
            &[],
            &[],
            &[CallLinkChange::Upsert {
                room_id: existing_room,
                root_key: existing_rk,
                admin_passkey: Some(vec![0xCC; 32]),
            }],
        )
        .await
        .unwrap();
        assert_eq!(noop, PinOutcome::Unchanged);

        // 3. Deleting a call link not yet in Storage Service writes a tombstone record.
        let ghost_rk = vec![0x73u8; 16];
        let ghost_room = derive_call_link_room_id(&ghost_rk).unwrap();
        let tomb = change_storage(
            &server,
            &key(),
            1,
            &[],
            &[],
            &[CallLinkChange::Delete {
                room_id: ghost_room,
                root_key: ghost_rk.clone(),
                deleted_at_ms: 1_765_000_009_000,
            }],
        )
        .await
        .unwrap();
        assert_eq!(
            tomb,
            PinOutcome::Written {
                previous: 42,
                version: 43
            }
        );
        let ghost_raw = server
            .records(TYPE_CALL_LINK)
            .into_iter()
            .find(|(_, r)| call_link_room_id_of(r) == Some(ghost_room))
            .unwrap();
        let ghost_cl = CallLinkRecord::decode(inner(&ghost_raw.1).as_slice()).unwrap();
        assert_eq!(ghost_cl.root_key, ghost_rk);
        assert!(ghost_cl.admin_passkey.is_empty());
        assert_eq!(ghost_cl.deleted_at_timestamp_ms, 1_765_000_009_000);
    }

    #[test]
    fn a_manifest_that_lost_or_repeats_a_record_is_refused() {
        let server = Server::new(&[], &IKM);
        let old = server.manifest_bytes();
        let swap = [(ACCOUNT_ID.to_vec(), vec![0xBB; 16])];
        let inserted = [(vec![0xCC; 16], TYPE_CALL_LINK)];
        let good = next_manifest(&old, 42, 2, &swap, &inserted).unwrap();
        assert!(validate(&old, &good, &swap, &inserted).is_ok());

        let broken = |edit: fn(&mut ManifestRecord)| {
            let mut m = ManifestRecord::decode(good.as_slice()).unwrap();
            edit(&mut m);
            validate(&old, &m.encode_to_vec(), &swap, &inserted)
        };
        assert!(broken(|_| {}).is_ok());
        assert!(broken(|m| m.version += 1).is_err());
        assert!(broken(|m| m.record_ikm = vec![1; 32]).is_err());
        assert!(broken(|m| drop(m.identifiers.remove(0))).is_err());
        assert!(broken(|m| m.identifiers.push(m.identifiers[0].clone())).is_err());
        assert!(broken(|m| { m.identifiers.retain(|id| id.r#type != TYPE_ACCOUNT) }).is_err());
    }
}
