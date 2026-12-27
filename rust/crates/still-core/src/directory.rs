//! Contact, profile, and group metadata synchronization.
//!
//! Port of Kotlin `Names.kt`:
//! - Storage Service sync (contacts, Groups v2 master keys, blocked/archived/unread/pinned state);
//!   read-only except for pins and archived or unread marks changed here
//! - Profile name fetch & decryption (using contact `ProfileKey`s, 30-day refresh cadence)
//! - Groups v2 state fetch & decryption (daily ZK credentials, title, members, timer, `canEdit`)

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use libsignal_core::{Aci, Pni};
use libsignal_net::chat::ChatConnection;
use prost::Message as _;
use still_signal::SignalError;
use still_signal::calling::{
    build_call_link_auth_presentation, call_link_room_id_b64, derive_call_link_public_params,
    derive_call_link_room_id, fetch_create_call_link_credential,
    present_create_call_link_credential, validate_call_link_root_key,
};
use still_signal::cdn::{CdnRemoteId, decrypt_attachment, download_cdn_object};
use still_signal::cipher::{parse_aci, parse_pni};
use still_signal::directory::{
    DailyAuthCredentials, DecryptedGroupState, GroupCandidate, StorageKey,
    build_add_members_actions, build_groups_v2_auth_header, build_modify_timer_actions,
    build_modify_title_actions, build_new_group, build_remove_members_actions,
    fetch_daily_auth_credentials, fetch_external_group_credential, fetch_group_state,
    fetch_profile_credential, fetch_profile_name, fetch_storage_auth, fetch_storage_manifest,
    group_id_b64_from_master_key, parse_device_contacts_stream, patch_group, put_new_group,
    read_storage_records, today_redemption_seconds,
};
use still_signal::proto::groups as gp;
use still_signal::proto::signalservice::{
    AttachmentPointer, StorageRecord, account_record, attachment_pointer, storage_record,
};
use still_signal::storage_pins::{
    CallLinkChange, FlagChange, FlagTarget, PinChange, PinOutcome, PinTarget, SignalStorage,
    change_storage,
};
use still_signal::transport::SignalTransport;
use still_store::StillStore;
use still_store::account::{AccountDao, keys};
use still_store::call_links::CallLinkDao;
use still_store::chats::{ChatDao, Flag, RecipientRow, ThreadRow};
use tokio::sync::Mutex;
use zkgroup::groups::{GroupMasterKey, GroupSecretParams};

use crate::sender::SendQueue;
use crate::{CoreError, Result};

const CONTACTS_REQUESTED_AT_KEY: &str = "contacts.requested_at";
const CONTACTS_MAX_AGE_MS: i64 = 7 * 24 * 3600 * 1000;
const MAX_CONTACTS_SIZE: usize = 50 * 1024 * 1024;
const PROFILE_MAX_AGE_MS: i64 = 30 * 24 * 3600 * 1000;
const STORAGE_CHECK_EVERY_MS: i64 = 6 * 3600 * 1000;
const PINS_RETRY_AFTER_MS: i64 = 5 * 60 * 1000;
/// Bumped whenever Still adds support for reading new Storage Service fields/records (v2 adds
/// `TYPE_CALL_LINK`, `mutedUntilTimestamp`, `markedUnread`, and exact pin ordering).
const CURRENT_STORAGE_READ_FORMAT: i64 = 2;
// ManifestRecord.Identifier.Type
const TYPE_CONTACT: i32 = 1;
const TYPE_GROUP_V2: i32 = 3;
const TYPE_ACCOUNT: i32 = 4;
const TYPE_CALL_LINK: i32 = 7;

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Manages Storage Service, Profile, and Groups v2 synchronization.
pub struct Directory {
    store: StillStore,
    transport: Arc<SignalTransport>,
    last_storage_check_ms: AtomicI64,
    /// Another device announced a change that has not been read yet.
    storage_changed: AtomicBool,
    /// Pins are not sent again before this time, after an attempt failed.
    pins_retry_at_ms: AtomicI64,
    refresh_in_flight: AtomicBool,
    refresh_pending: AtomicBool,
    credentials: Mutex<Option<DailyAuthCredentials>>,
}

impl Directory {
    pub fn new(store: StillStore, transport: Arc<SignalTransport>) -> Self {
        Self {
            store,
            transport,
            last_storage_check_ms: AtomicI64::new(0),
            storage_changed: AtomicBool::new(false),
            pins_retry_at_ms: AtomicI64::new(0),
            refresh_in_flight: AtomicBool::new(false),
            refresh_pending: AtomicBool::new(false),
            credentials: Mutex::new(None),
        }
    }

    /// Runs a single-flight best-effort refresh pass: Storage Service (if due), pins changed here,
    /// unfetched Groups v2, and stale/missing Profiles. Logs categories/counts only — never PII.
    pub async fn refresh(&self, send_queue: &SendQueue, auth_ws: &ChatConnection) {
        if self
            .refresh_in_flight
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            self.refresh_pending.store(true, Ordering::Release);
            return;
        }
        struct InFlightGuard<'a>(&'a AtomicBool);
        impl Drop for InFlightGuard<'_> {
            fn drop(&mut self) {
                self.0.store(false, Ordering::Release);
            }
        }
        let _guard = InFlightGuard(&self.refresh_in_flight);

        loop {
            self.refresh_pending.store(false, Ordering::Release);
            if let Err(e) = self.refresh_storage_if_due(auth_ws).await {
                log::warn!("storage sync failed: {}", error_category(&e));
            }
            if let Err(e) = self.send_pending_changes(send_queue, auth_ws).await {
                log::warn!("pin sync failed: {}", error_category(&e));
                self.pins_retry_at_ms
                    .store(now_millis() + PINS_RETRY_AFTER_MS, Ordering::Relaxed);
            }
            if let Err(e) = self.refresh_groups(auth_ws).await {
                log::warn!("group refresh failed: {}", error_category(&e));
            }
            if let Err(e) = self.refresh_profiles(auth_ws).await {
                log::warn!("profile refresh failed: {}", error_category(&e));
            }
            if !self.refresh_pending.swap(false, Ordering::AcqRel) {
                break;
            }
        }
    }

    /// Makes the next refresh read the Storage Service, however recent the last check was.
    pub fn note_storage_changed(&self) {
        self.storage_changed.store(true, Ordering::Release);
    }

    /// Whether the Storage Service should be read now. Takes the announced change, so that one
    /// arriving during the read counts for the next pass.
    fn take_storage_due(&self, now: i64) -> bool {
        let announced = self.storage_changed.swap(false, Ordering::AcqRel);
        let last = self.last_storage_check_ms.load(Ordering::Relaxed);
        announced || last <= 0 || now.saturating_sub(last) >= STORAGE_CHECK_EVERY_MS
    }

    /// Reads Signal's Storage Service when another device announced a change, or if at least
    /// 6 hours have elapsed since the last check.
    pub async fn refresh_storage_if_due(&self, auth_ws: &ChatConnection) -> Result<()> {
        let now = now_millis();
        if !self.take_storage_due(now) {
            return Ok(());
        }
        let read = self.read_storage(auth_ws, now).await;
        if read.is_err() {
            self.note_storage_changed(); // try again on the next refresh
        }
        read
    }

    async fn read_storage(&self, auth_ws: &ChatConnection, now: i64) -> Result<()> {
        let (master_key, stored_version, read_format) = self.store.with_conn(|conn| {
            let acct = AccountDao::new(conn);
            Ok((
                acct.master_key()?,
                acct.get_i64(keys::STORAGE_VERSION)?,
                acct.get_i64(keys::STORAGE_READ_FORMAT)?,
            ))
        })?;

        let Some(master_key) = master_key else {
            log::warn!("No account entropy pool or master key; cannot read storage service");
            self.last_storage_check_ms.store(now, Ordering::Relaxed);
            return Ok(());
        };

        let storage_key = StorageKey::from_master_key(*master_key);
        let auth = fetch_storage_auth(auth_ws).await?;
        let Some(manifest) = fetch_storage_manifest(&self.transport, &auth, &storage_key).await?
        else {
            self.last_storage_check_ms.store(now, Ordering::Relaxed);
            return Ok(());
        };

        if stored_version == Some(manifest.version as i64)
            && read_format == Some(CURRENT_STORAGE_READ_FORMAT)
        {
            self.last_storage_check_ms.store(now, Ordering::Relaxed);
            return Ok(());
        }

        let raw_keys: Vec<Vec<u8>> = manifest
            .identifiers
            .iter()
            .filter(|id| {
                matches!(
                    id.r#type,
                    TYPE_CONTACT | TYPE_GROUP_V2 | TYPE_ACCOUNT | TYPE_CALL_LINK
                )
            })
            .map(|id| id.raw.clone())
            .collect();

        let record_ikm =
            (!manifest.record_ikm.is_empty()).then_some(manifest.record_ikm.as_slice());
        let records =
            read_storage_records(&self.transport, &auth, &storage_key, record_ikm, raw_keys)
                .await?;

        let call_links_read = records
            .iter()
            .filter(|r| matches!(r.record, Some(storage_record::Record::CallLink(_))))
            .count();
        let (contacts, groups) = apply_storage_records(&self.store, &records, manifest.version)?;
        self.last_storage_check_ms.store(now, Ordering::Relaxed);
        log::info!(
            "Read {contacts} contacts, {groups} groups, and {call_links_read} call links from storage service (v{})",
            manifest.version
        );
        Ok(())
    }

    /// Lets the next refresh send pending pins and marks, even if an attempt failed just now.
    pub fn retry_pins_now(&self) {
        self.pins_retry_at_ms.store(0, Ordering::Relaxed);
    }

    /// Writes pending pins, conversation flags (archived, unread, blocked, muted), and call link
    /// creations/deletions changed on this device to Signal's Storage Service, then announces the
    /// manifest update to linked devices.
    async fn send_pending_changes(
        &self,
        send_queue: &SendQueue,
        auth_ws: &ChatConnection,
    ) -> Result<()> {
        if now_millis() < self.pins_retry_at_ms.load(Ordering::Relaxed) {
            return Ok(());
        }
        let (pending, changes) = pending_pin_changes(&self.store)?;
        let (pending_flags, flags) = pending_flag_changes(&self.store)?;
        let (pending_links, call_links) = pending_call_link_changes(&self.store)?;
        if pending.is_empty() && pending_flags.is_empty() && pending_links.is_empty() {
            return Ok(());
        }
        if !changes.is_empty() || !flags.is_empty() || !call_links.is_empty() {
            let (master_key, device_id) = self.store.with_conn(|conn| {
                let acct = AccountDao::new(conn);
                Ok((acct.master_key()?, acct.device_id()?))
            })?;
            let Some(master_key) = master_key else {
                return Err(SignalError::Config("no key for the storage service").into());
            };
            let storage_key = StorageKey::from_master_key(*master_key);
            let auth = fetch_storage_auth(auth_ws).await?;
            let remote = SignalStorage {
                transport: &self.transport,
                auth_header: &auth,
            };
            let outcome = change_storage(
                &remote,
                &storage_key,
                device_id,
                &changes,
                &flags,
                &call_links,
            )
            .await?;
            if let PinOutcome::Written { previous, version } = outcome {
                log::info!("Wrote storage service changes (v{version})");
                if !note_own_write(&self.store, previous, version)? {
                    // Another device wrote before us; read what it changed.
                    self.note_storage_changed();
                    self.refresh_pending.store(true, Ordering::Release);
                }
                send_queue.announce_storage_change(auth_ws).await;
            }
        }
        self.store.with_conn(|conn| {
            let dao = ChatDao::new(conn);
            for (thread_id, pinned) in pending {
                dao.remove_pending_pin(thread_id, pinned)?;
            }
            for (thread_id, flag, value) in pending_flags {
                dao.remove_pending_flag(thread_id, flag, value)?;
            }
            let links = CallLinkDao::new(conn);
            for (room_id, deleted_at_ms) in pending_links {
                links.remove_pending_sync(&room_id, deleted_at_ms)?;
            }
            Ok(())
        })?;
        Ok(())
    }

    /// Fetches profile display names for recipients whose profile key is known and stale (>30d).
    pub async fn refresh_profiles(&self, auth_ws: &ChatConnection) -> Result<usize> {
        let before = now_millis().saturating_sub(PROFILE_MAX_AGE_MS);
        let candidates = self
            .store
            .with_conn(|conn| ChatDao::new(conn).recipients_needing_profile(before, 200))?;

        let mut updated = 0usize;
        for recipient in candidates {
            let Some(aci_str) = recipient.aci.as_deref() else {
                continue;
            };
            let Some(aci) = Aci::parse_from_service_id_string(aci_str) else {
                continue;
            };
            let Some(pk_bytes) = recipient
                .profile_key
                .as_deref()
                .and_then(|b| <[u8; 32]>::try_from(b).ok())
            else {
                continue;
            };

            let (fetched, should_stamp) = match fetch_profile_name(auth_ws, aci, pk_bytes).await {
                Ok(name) => (name, true),
                Err(
                    ref e @ (SignalError::RateLimited(_)
                    | SignalError::Transport(_)
                    | SignalError::Connect(_)),
                ) => {
                    log::debug!(
                        "transient profile fetch error: {}",
                        signal_error_category(e)
                    );
                    // Do not stamp profileFetchedAt for transient network/429 failures.
                    if matches!(e, SignalError::RateLimited(_)) {
                        break;
                    }
                    (None, false)
                }
                Err(e) => {
                    log::debug!("profile fetch error: {}", signal_error_category(&e));
                    (None, true)
                }
            };
            if should_stamp {
                let final_name = fetched.as_deref().or(recipient.profile_name.as_deref());
                self.store.with_conn(|conn| {
                    ChatDao::new(conn).set_profile(recipient.id, final_name, now_millis())
                })?;
                updated += 1;
            }
        }
        Ok(updated)
    }

    /// Fetches state for every Groups v2 thread with `groupRevision < 0`.
    pub async fn refresh_groups(&self, auth_ws: &ChatConnection) -> Result<usize> {
        requeue_groups_once(&self.store)?;
        let (self_aci, self_pni, auth_salt, groups) = self.store.with_conn(|conn| {
            let acct = AccountDao::new(conn);
            let aci = acct.aci()?;
            let pni = acct.pni()?;
            let salt = acct.get_bytes(keys::AUTH_CREDENTIAL_SALT)?;
            let groups = ChatDao::new(conn).groups_never_fetched()?;
            Ok((aci, pni, salt, groups))
        })?;
        if groups.is_empty() {
            return Ok(0);
        }
        let Some(aci) = parse_aci(self_aci.as_deref(), None) else {
            return Ok(0);
        };
        let pni = parse_pni(self_pni.as_deref(), None);
        if pni.is_none() && auth_salt.as_deref().is_none_or(|s| s.is_empty()) {
            log::warn!("Cannot fetch Groups v2 without PNI or auth credential salt");
            return Ok(0);
        }

        let mut fetched = 0usize;
        for thread in groups {
            match self
                .fetch_group(
                    auth_ws,
                    &thread,
                    aci,
                    pni,
                    auth_salt.as_deref().map(Vec::as_slice),
                )
                .await
            {
                Ok(()) => fetched += 1,
                Err(CoreError::Signal(SignalError::HttpStatus { endpoint, status })) => {
                    log::warn!("group fetch failed: {endpoint} returned HTTP {status}");
                }
                Err(e) => log::warn!("group fetch failed: {}", error_category(&e)),
            }
        }
        Ok(fetched)
    }

    /// Fetches and stores one Groups v2 thread's title, members, profile keys, and editability.
    pub async fn fetch_group(
        &self,
        auth_ws: &ChatConnection,
        thread: &ThreadRow,
        self_aci: Aci,
        self_pni: Option<Pni>,
        auth_salt: Option<&[u8]>,
    ) -> Result<()> {
        let Some(master_key) = thread
            .group_master_key
            .as_deref()
            .and_then(|b| <[u8; 32]>::try_from(b).ok())
        else {
            return Ok(());
        };
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));
        let auth = self
            .group_authorization(auth_ws, self_aci, self_pni, auth_salt, &params)
            .await?;

        let state = match fetch_group_state(&self.transport, master_key, &auth).await {
            Ok(state) => state,
            Err(SignalError::HttpStatus {
                status: 403 | 404, ..
            }) => {
                // No longer a member or group gone: pin revision to 0 so we stop asking.
                self.store.with_conn(|conn| {
                    ChatDao::new(conn).set_group(
                        thread.id,
                        thread.title.as_deref(),
                        0,
                        thread.expire_timer,
                        false,
                    )
                })?;
                return Ok(());
            }
            Err(e) => return Err(e.into()),
        };

        let member_count = state.members.len();
        apply_group_state(
            &self.store,
            thread.id,
            &self_aci.service_id_string(),
            &state,
        )?;
        log::info!("Fetched group state ({member_count} members)");
        Ok(())
    }

    /// Requests a contacts sync from the primary device (at most once per week, linked devices only).
    pub async fn request_contacts_if_due(
        &self,
        send_queue: &SendQueue,
        auth_ws: &ChatConnection,
    ) -> Result<()> {
        let (device_id, last) = self.store.with_conn(|conn| {
            let acct = AccountDao::new(conn);
            Ok((
                acct.device_id()?,
                acct.get_i64(CONTACTS_REQUESTED_AT_KEY)?.unwrap_or(0),
            ))
        })?;
        if device_id <= 1 || now_millis().saturating_sub(last) < CONTACTS_MAX_AGE_MS {
            return Ok(());
        }
        if send_queue.send_contacts_sync_request(auth_ws).await {
            self.store.with_conn(|conn| {
                AccountDao::new(conn).put_i64(CONTACTS_REQUESTED_AT_KEY, now_millis())
            })?;
            log::info!("Requested contacts sync from primary device");
        }
        Ok(())
    }

    /// Downloads, decrypts, and imports a `SyncMessage.Contacts` attachment into `recipient`.
    pub async fn import_contacts_attachment(&self, pointer_proto: &[u8]) -> Result<usize> {
        let pointer = AttachmentPointer::decode(pointer_proto).map_err(SignalError::from)?;
        let remote_id = match pointer.attachment_identifier.as_ref() {
            Some(attachment_pointer::AttachmentIdentifier::CdnId(id)) => CdnRemoteId::Numeric(*id),
            Some(attachment_pointer::AttachmentIdentifier::CdnKey(key)) => {
                CdnRemoteId::StringKey(key.clone())
            }
            None => return Ok(0),
        };
        let cdn_number = pointer.cdn_number.unwrap_or(0);
        let key_material = pointer
            .key
            .as_deref()
            .ok_or(SignalError::Crypto("contacts pointer missing key"))?;
        let digest = pointer
            .digest
            .as_deref()
            .ok_or(SignalError::Crypto("contacts pointer missing digest"))?;
        let ciphertext =
            download_cdn_object(&self.transport, cdn_number, &remote_id, MAX_CONTACTS_SIZE).await?;
        let plaintext = decrypt_attachment(
            &ciphertext,
            key_material,
            digest,
            pointer.size.map(|s| s as usize),
        )?;
        let contacts = parse_device_contacts_stream(&plaintext)?;
        let mut count = 0usize;
        self.store.transaction(|conn| {
            let dao = ChatDao::new(conn);
            for c in &contacts {
                let Some(aci) = parse_aci(c.aci.as_deref(), c.aci_binary.as_deref()) else {
                    continue;
                };
                let id = upsert_recipient(&dao, &aci.service_id_string(), c.number.as_deref())?;
                if let Some(name) = c.name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    dao.set_recipient_name(id, Some(name))?;
                }
                count += 1;
            }
            Ok(())
        })?;
        log::info!("Imported {count} contacts from primary sync");
        Ok(count)
    }

    /// Creates a new Groups v2 group on Signal's server, stores its thread locally, and returns `thread_id`.
    pub async fn create_group(
        &self,
        auth_ws: &ChatConnection,
        name: &str,
        contact_ids: &[i64],
    ) -> Result<i64> {
        let (self_aci, self_pni, auth_salt, own_pk) = self.self_group_creds()?;
        let own_cred = fetch_profile_credential(auth_ws, self_aci, own_pk).await?;
        let creator = GroupCandidate {
            aci: self_aci,
            credential: Some(own_cred),
        };
        let mut members = Vec::with_capacity(contact_ids.len());
        for &cid in contact_ids {
            if let Some(cand) = self.candidate_for(auth_ws, cid).await {
                members.push(cand);
            }
        }

        let mut randomness = [0u8; 32];
        rand::RngCore::fill_bytes(&mut rand::rng(), &mut randomness);
        let params = GroupSecretParams::generate(randomness);
        let group = build_new_group(&params, name, &creator, &members, 0)?;
        let auth = self
            .group_authorization(
                auth_ws,
                self_aci,
                self_pni,
                auth_salt.as_deref().map(Vec::as_slice),
                &params,
            )
            .await?;
        put_new_group(&self.transport, &auth, &group).await?;

        let master_key_bytes = zkgroup::serialize(&params.get_master_key());
        let master_key: [u8; 32] = master_key_bytes
            .as_slice()
            .try_into()
            .map_err(|_| SignalError::Crypto("master key length"))?;
        let group_id = group_id_b64_from_master_key(master_key);
        let thread_id = self.store.with_conn(|conn| {
            ChatDao::new(conn).insert_thread(&ThreadRow {
                id: 0,
                recipient_id: None,
                group_id: Some(group_id),
                group_master_key: Some(master_key.to_vec()),
                title: Some(name.to_owned()),
                last_message_at: 0,
                snippet: None,
                unread: 0,
                expire_timer: 0,
                group_revision: -1,
                can_edit: true,
                muted: false,
                pinned: false,
                blocked: false,
                archived: false,
            })
        })?;
        if let Some(thread) = self
            .store
            .with_conn(|c| ChatDao::new(c).thread(thread_id))?
        {
            let _ = self
                .fetch_group(
                    auth_ws,
                    &thread,
                    self_aci,
                    self_pni,
                    auth_salt.as_deref().map(Vec::as_slice),
                )
                .await;
        }
        log::info!("Created group v2");
        Ok(thread_id)
    }

    /// Renames a Groups v2 group and returns `(signed_change_bytes, former_member_acis)`.
    pub async fn change_group_title(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
        title: &str,
    ) -> Result<(Vec<u8>, Vec<String>)> {
        let title = title.to_owned();
        self.patch_group_with(auth_ws, thread_id, move |params, version, _| {
            Ok(build_modify_title_actions(params, version, &title))
        })
        .await
    }

    /// Updates a Groups v2 disappearing-messages timer and returns `(signed_change_bytes, former_member_acis)`.
    pub async fn change_group_timer(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
        seconds: u32,
    ) -> Result<(Vec<u8>, Vec<String>)> {
        self.patch_group_with(auth_ws, thread_id, move |params, version, _| {
            Ok(build_modify_timer_actions(params, version, seconds))
        })
        .await
    }

    /// Adds or invites a contact to a Groups v2 group and returns `(signed_change_bytes, former_member_acis)`.
    pub async fn add_group_member(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
        contact_id: i64,
    ) -> Result<(Vec<u8>, Vec<String>)> {
        let candidate = self
            .candidate_for(auth_ws, contact_id)
            .await
            .ok_or(SignalError::Config("contact has no ACI"))?;
        self.patch_group_with(auth_ws, thread_id, move |params, version, self_aci| {
            build_add_members_actions(params, version, self_aci, &[candidate])
        })
        .await
    }

    /// Removes a member from a Groups v2 group and returns `(signed_change_bytes, former_member_acis)`.
    pub async fn remove_group_member(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
        member_id: i64,
    ) -> Result<(Vec<u8>, Vec<String>)> {
        let aci_str = self
            .store
            .with_conn(|conn| Ok(ChatDao::new(conn).recipient(member_id)?.and_then(|r| r.aci)))?
            .ok_or(SignalError::Config("member has no ACI"))?;
        let aci =
            parse_aci(Some(&aci_str), None).ok_or(SignalError::Config("invalid member ACI"))?;
        self.patch_group_with(auth_ws, thread_id, move |params, version, _| {
            Ok(build_remove_members_actions(params, version, &[aci]))
        })
        .await
    }

    /// Leaves a Groups v2 group and returns `(signed_change_bytes, former_member_acis)`.
    pub async fn leave_group(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
    ) -> Result<(Vec<u8>, Vec<String>)> {
        let res = self
            .patch_group_with(auth_ws, thread_id, move |params, version, self_aci| {
                Ok(build_remove_members_actions(params, version, &[self_aci]))
            })
            .await?;
        self.store
            .with_conn(|conn| ChatDao::new(conn).set_group_members(thread_id, &[]))?;
        Ok(res)
    }

    async fn patch_group_with<F>(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
        build: F,
    ) -> Result<(Vec<u8>, Vec<String>)>
    where
        F: FnOnce(&GroupSecretParams, u32, Aci) -> still_signal::Result<gp::group_change::Actions>,
    {
        let (self_aci, self_pni, auth_salt) = self.self_group_auth_creds()?;
        if let Some(t) = self
            .store
            .with_conn(|c| ChatDao::new(c).thread(thread_id))?
        {
            let _ = self
                .fetch_group(
                    auth_ws,
                    &t,
                    self_aci,
                    self_pni,
                    auth_salt.as_deref().map(Vec::as_slice),
                )
                .await;
        }
        let (thread, former_members) = self.store.with_conn(|conn| {
            let dao = ChatDao::new(conn);
            Ok((dao.thread(thread_id)?, dao.member_acis(thread_id)?))
        })?;
        let thread = thread.ok_or(SignalError::Config("group thread missing"))?;
        let master_key: [u8; 32] = thread
            .group_master_key
            .as_deref()
            .and_then(|b| b.try_into().ok())
            .ok_or(SignalError::Config("group missing master key"))?;
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));
        let next_version = (thread.group_revision.max(0) as u32).saturating_add(1);
        let actions = build(&params, next_version, self_aci)?;
        let auth = self
            .group_authorization(
                auth_ws,
                self_aci,
                self_pni,
                auth_salt.as_deref().map(Vec::as_slice),
                &params,
            )
            .await?;
        let signed = patch_group(&self.transport, &auth, &actions).await?;
        // After leaving, the server returns 403 on fetch; ignore failure.
        let _ = self
            .fetch_group(
                auth_ws,
                &thread,
                self_aci,
                self_pni,
                auth_salt.as_deref().map(Vec::as_slice),
            )
            .await;
        log::info!("Patched group v2 to revision {next_version}");
        Ok((signed.encode_to_vec(), former_members))
    }

    async fn candidate_for(
        &self,
        auth_ws: &ChatConnection,
        recipient_id: i64,
    ) -> Option<GroupCandidate> {
        let recipient = self
            .store
            .with_conn(|conn| ChatDao::new(conn).recipient(recipient_id))
            .ok()??;
        let aci = parse_aci(recipient.aci.as_deref(), None)?;
        let credential = match recipient
            .profile_key
            .as_deref()
            .and_then(|b| <[u8; 32]>::try_from(b).ok())
        {
            Some(pk) => fetch_profile_credential(auth_ws, aci, pk).await.ok(),
            None => None,
        };
        Some(GroupCandidate { aci, credential })
    }

    #[allow(clippy::type_complexity)]
    fn self_group_auth_creds(
        &self,
    ) -> Result<(Aci, Option<Pni>, Option<zeroize::Zeroizing<Vec<u8>>>)> {
        let (aci_s, pni_s, salt_b) = self.store.with_conn(|conn| {
            let acct = AccountDao::new(conn);
            Ok((
                acct.aci()?,
                acct.pni()?,
                acct.get_bytes(keys::AUTH_CREDENTIAL_SALT)?,
            ))
        })?;
        let aci =
            parse_aci(aci_s.as_deref(), None).ok_or(SignalError::Config("account missing ACI"))?;
        let pni = parse_pni(pni_s.as_deref(), None);
        if pni.is_none() && salt_b.as_deref().is_none_or(|s| s.is_empty()) {
            return Err(SignalError::Config("account missing PNI and auth credential salt").into());
        }
        Ok((aci, pni, salt_b))
    }

    #[allow(clippy::type_complexity)]
    fn self_group_creds(
        &self,
    ) -> Result<(
        Aci,
        Option<Pni>,
        Option<zeroize::Zeroizing<Vec<u8>>>,
        [u8; 32],
    )> {
        let (aci, pni, salt_b) = self.self_group_auth_creds()?;
        let pk_b = self
            .store
            .with_conn(|conn| AccountDao::new(conn).get_bytes(keys::PROFILE_KEY))?;
        let pk: [u8; 32] = pk_b
            .as_deref()
            .and_then(|b| b.as_slice().try_into().ok())
            .ok_or(SignalError::Config("account missing profile key"))?;
        Ok((aci, pni, salt_b, pk))
    }

    /// Ensures a Groups v2 thread's member list has been fetched at least once (`group_revision >= 0`).
    pub async fn ensure_group_fetched(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
    ) -> Result<()> {
        let thread = self
            .store
            .with_conn(|conn| ChatDao::new(conn).thread(thread_id))?;
        let Some(t) = thread else {
            return Ok(());
        };
        if t.group_revision >= 0 || t.group_master_key.is_none() {
            return Ok(());
        }
        let (self_aci, self_pni, auth_salt) = self.self_group_auth_creds()?;
        self.fetch_group(
            auth_ws,
            &t,
            self_aci,
            self_pni,
            auth_salt.as_deref().map(Vec::as_slice),
        )
        .await
    }

    /// Fetches a Groups v2 external membership credential token (`GET /v2/groups/token`)
    /// for RingRTC `GroupCall.setMembershipProof` and `CallManager.peekGroupCall`.
    pub async fn group_membership_proof(
        &self,
        auth_ws: &ChatConnection,
        thread_id: i64,
    ) -> Result<Vec<u8>> {
        let (self_aci, self_pni, auth_salt) = self.self_group_auth_creds()?;
        let master_key: [u8; 32] = self
            .store
            .with_conn(|conn| ChatDao::new(conn).thread(thread_id))?
            .and_then(|t| t.group_master_key)
            .and_then(|b| b.try_into().ok())
            .ok_or(SignalError::Config("group thread missing master key"))?;
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));
        let auth = self
            .group_authorization(
                auth_ws,
                self_aci,
                self_pni,
                auth_salt.as_deref().map(Vec::as_slice),
                &params,
            )
            .await?;
        match fetch_external_group_credential(&self.transport, &auth).await {
            Ok(token) => Ok(token),
            Err(SignalError::HttpStatus { status: 401, .. }) => {
                *self.credentials.lock().await = None;
                let fresh_auth = self
                    .group_authorization(
                        auth_ws,
                        self_aci,
                        self_pni,
                        auth_salt.as_deref().map(Vec::as_slice),
                        &params,
                    )
                    .await?;
                Ok(fetch_external_group_credential(&self.transport, &fresh_auth).await?)
            }
            Err(e) => Err(e.into()),
        }
    }

    /// Builds a serialized `CallLinkAuthCredentialPresentation` for reading, peeking, updating,
    /// or joining a Signal Call Link.
    pub async fn call_link_auth_presentation(
        &self,
        auth_ws: &ChatConnection,
        root_key: &[u8],
    ) -> Result<Vec<u8>> {
        validate_call_link_root_key(root_key)?;
        let aci_str = self.store.with_conn(|conn| AccountDao::new(conn).aci())?;
        let self_aci = parse_aci(aci_str.as_deref(), None)
            .ok_or(SignalError::Config("account missing ACI"))?;
        let today = today_redemption_seconds();
        let (cred, from_cache) = {
            let mut guard = self.credentials.lock().await;
            let cached = guard
                .as_ref()
                .and_then(|daily| daily.call_link.get(&today).cloned());
            match cached {
                Some(c) => (c, true),
                None => {
                    let fresh = fetch_daily_auth_credentials(auth_ws, today).await?;
                    let c = fresh
                        .call_link
                        .get(&today)
                        .cloned()
                        .ok_or(SignalError::Crypto(
                            "missing call link credential for today",
                        ))?;
                    *guard = Some(fresh);
                    (c, false)
                }
            }
        };
        match build_call_link_auth_presentation(self_aci, today, root_key, &cred) {
            Ok(pres) => Ok(pres),
            Err(_) if from_cache => {
                let fresh = fetch_daily_auth_credentials(auth_ws, today).await?;
                let c = fresh
                    .call_link
                    .get(&today)
                    .cloned()
                    .ok_or(SignalError::Crypto(
                        "missing call link credential for today",
                    ))?;
                *self.credentials.lock().await = Some(fresh);
                Ok(build_call_link_auth_presentation(
                    self_aci, today, root_key, &c,
                )?)
            }
            Err(e) => Err(e.into()),
        }
    }

    /// Requests a `CreateCallLinkCredential` from Signal and builds `(presentation_bytes, public_params_bytes)`
    /// for RingRTC `CallManager.createCallLink`.
    pub async fn create_call_link_auth(
        &self,
        auth_ws: &ChatConnection,
        room_id: &[u8],
        root_key: &[u8],
    ) -> Result<(Vec<u8>, Vec<u8>)> {
        validate_call_link_root_key(root_key)?;
        if room_id.len() != 32 || derive_call_link_room_id(root_key)?.as_slice() != room_id {
            return Err(SignalError::Crypto("call link room id mismatch").into());
        }
        let aci_str = self.store.with_conn(|conn| AccountDao::new(conn).aci())?;
        let self_aci = parse_aci(aci_str.as_deref(), None)
            .ok_or(SignalError::Config("account missing ACI"))?;
        let cred = fetch_create_call_link_credential(auth_ws, room_id, self_aci).await?;
        let presentation = present_create_call_link_credential(&cred, room_id, root_key, self_aci)?;
        let public_params = derive_call_link_public_params(root_key)?;
        Ok((presentation, public_params))
    }

    async fn group_authorization(
        &self,
        auth_ws: &ChatConnection,
        self_aci: Aci,
        self_pni: Option<Pni>,
        auth_salt: Option<&[u8]>,
        params: &GroupSecretParams,
    ) -> Result<zeroize::Zeroizing<String>> {
        let today = today_redemption_seconds();
        let (cred, from_cache) = {
            let mut guard = self.credentials.lock().await;
            let cached = guard
                .as_ref()
                .and_then(|daily| daily.group.get(&today).cloned());
            match cached {
                Some(c) => (c, true),
                None => {
                    let fresh = fetch_daily_auth_credentials(auth_ws, today).await?;
                    let c = fresh
                        .group
                        .get(&today)
                        .cloned()
                        .ok_or(SignalError::Crypto("missing group credential for today"))?;
                    *guard = Some(fresh);
                    (c, false)
                }
            }
        };
        match build_groups_v2_auth_header(self_aci, self_pni, auth_salt, today, params, &cred) {
            Ok(header) => Ok(header),
            Err(_) if from_cache => {
                let fresh = fetch_daily_auth_credentials(auth_ws, today).await?;
                let c = fresh
                    .group
                    .get(&today)
                    .cloned()
                    .ok_or(SignalError::Crypto("missing group credential for today"))?;
                *self.credentials.lock().await = Some(fresh);
                Ok(build_groups_v2_auth_header(
                    self_aci, self_pni, auth_salt, today, params, &c,
                )?)
            }
            Err(e) => Err(e.into()),
        }
    }
}

/// Conversations pinned (`true`) or unpinned here that the account does not know of yet.
type PendingPins = Vec<(i64, bool)>;

/// The pins changed here, as stored and as the Storage Service names them. A conversation that it
/// has no name for (a contact without an ACI) is missing from the second list.
fn pending_pin_changes(store: &StillStore) -> Result<(PendingPins, Vec<PinChange>)> {
    Ok(store.with_conn(|conn| {
        let dao = ChatDao::new(conn);
        let pending = dao.pending_pins()?;
        let mut changes = Vec::with_capacity(pending.len());
        for &(thread_id, pinned) in &pending {
            let Some(thread) = dao.thread(thread_id)? else {
                continue;
            };
            let target = if let Some(key) = thread.group_master_key {
                key.try_into()
                    .ok()
                    .map(|master_key| PinTarget::Group { master_key })
            } else if let Some(id) = thread.recipient_id {
                dao.recipient(id)?.and_then(|r| {
                    let aci = parse_aci(r.aci.as_deref(), None)?;
                    Some(PinTarget::Contact { aci, e164: r.e164 })
                })
            } else {
                None
            };
            changes.extend(target.map(|target| PinChange { target, pinned }));
        }
        Ok((pending, changes))
    })?)
}

/// Archived and unread marks changed here that the account does not know of yet.
type PendingFlags = Vec<(i64, Flag, bool)>;

/// The archived and unread marks changed here, as stored and as the Storage Service names them.
/// Note to Self keeps them in the account record. A conversation that the service has no name
/// for (a contact without an ACI) is missing from the second list.
fn pending_flag_changes(store: &StillStore) -> Result<(PendingFlags, Vec<FlagChange>)> {
    Ok(store.with_conn(|conn| {
        let dao = ChatDao::new(conn);
        let self_aci = AccountDao::new(conn).aci()?;
        let pending = dao.pending_flags()?;
        let mut changes = Vec::with_capacity(pending.len());
        for &(thread_id, flag, value) in &pending {
            let Some(thread) = dao.thread(thread_id)? else {
                continue;
            };
            let target = if let Some(key) = thread.group_master_key {
                key.try_into()
                    .ok()
                    .map(|master_key| FlagTarget::Conversation(PinTarget::Group { master_key }))
            } else if let Some(id) = thread.recipient_id {
                dao.recipient(id)?.and_then(|r| {
                    let aci = parse_aci(r.aci.as_deref(), None)?;
                    Some(if r.aci.is_some() && r.aci == self_aci {
                        FlagTarget::NoteToSelf
                    } else {
                        FlagTarget::Conversation(PinTarget::Contact { aci, e164: r.e164 })
                    })
                })
            } else {
                None
            };
            changes.extend(target.map(|target| FlagChange {
                target,
                archived: (flag == Flag::Archived).then_some(value),
                marked_unread: (flag == Flag::MarkedUnread).then_some(value),
                blocked: (flag == Flag::Blocked).then_some(value),
                muted: (flag == Flag::Muted).then_some(value),
            }));
        }
        Ok((pending, changes))
    })?)
}

/// Call link creations/updates (`deleted_at_ms == 0`) or revocations (`> 0`) pending Storage sync.
type PendingCallLinks = Vec<(String, i64)>;

fn pending_call_link_changes(
    store: &StillStore,
) -> Result<(PendingCallLinks, Vec<CallLinkChange>)> {
    Ok(store.with_conn(|conn| {
        let dao = CallLinkDao::new(conn);
        let pending = dao.pending_syncs()?;
        let mut changes = Vec::with_capacity(pending.len());
        for (room_id_b64, deleted_at_ms) in &pending {
            let Some(row) = dao.get_by_room_id(room_id_b64)? else {
                continue;
            };
            let Ok(room_id) = derive_call_link_room_id(&row.root_key) else {
                continue;
            };
            if *deleted_at_ms > 0 || row.revoked {
                let ts = if *deleted_at_ms > 0 {
                    *deleted_at_ms as u64
                } else {
                    now_millis().max(1) as u64
                };
                changes.push(CallLinkChange::Delete {
                    room_id,
                    root_key: row.root_key,
                    deleted_at_ms: ts,
                });
            } else {
                changes.push(CallLinkChange::Upsert {
                    room_id,
                    root_key: row.root_key,
                    admin_passkey: row.admin_passkey,
                });
            }
        }
        Ok((pending, changes))
    })?)
}

/// Remembers that this device wrote `version`, so that it is not read back. Returns `false` if
/// `previous` had changes that were not read yet (or if the local DB hasn't performed a full
/// `CURRENT_STORAGE_READ_FORMAT` read yet).
fn note_own_write(store: &StillStore, previous: u64, version: u64) -> Result<bool> {
    Ok(store.transaction(|conn| {
        let acct = AccountDao::new(conn);
        let up_to_date = acct.get_i64(keys::STORAGE_VERSION)? == Some(previous as i64)
            && acct.get_i64(keys::STORAGE_READ_FORMAT)? == Some(CURRENT_STORAGE_READ_FORMAT);
        if up_to_date {
            acct.put_i64(keys::STORAGE_VERSION, version as i64)?;
        }
        Ok(up_to_date)
    })?)
}

/// Applies decrypted Storage Service records atomically into the local database (contacts,
/// Groups v2 threads, blocked/archived/unread marks, pinned conversations, and `storage.version`).
/// Marks and pins changed here and not yet written win over what was read, as in Molly.
pub fn apply_storage_records(
    store: &StillStore,
    records: &[StorageRecord],
    version: u64,
) -> Result<(usize, usize)> {
    let mut contacts = 0usize;
    let mut groups = 0usize;

    let now_ms = now_millis().max(0) as u64;

    store.transaction(|conn| {
        let dao = ChatDao::new(conn);

        for rec in records {
            match rec.record.as_ref() {
                Some(storage_record::Record::Contact(c)) => {
                    let Some(aci) = parse_aci(Some(&c.aci), Some(&c.aci_binary)) else {
                        continue;
                    };
                    let aci_str = aci.service_id_string();
                    let e164 = (!c.e164.is_empty()).then_some(c.e164.as_str());
                    let id = upsert_recipient(&dao, &aci_str, e164)?;

                    if c.profile_key.len() == 32 {
                        dao.set_recipient_profile_key(id, &c.profile_key)?;
                    }

                    // What the user calls them wins: nickname, else system address-book name.
                    let nick = c
                        .nickname
                        .as_ref()
                        .and_then(|n| join_name(&n.given, &n.family));
                    let sys = join_name(&c.system_given_name, &c.system_family_name);
                    if let Some(display) = nick.or(sys) {
                        dao.set_recipient_name(id, Some(&display))?;
                    }
                    if let Some(profile) = join_name(&c.given_name, &c.family_name) {
                        dao.set_profile_name_if_missing(id, &profile)?;
                    }

                    let muted = c.muted_until_timestamp > now_ms;
                    if let Some(thread) = dao.thread_by_recipient(id)? {
                        dao.set_blocked(thread.id, c.blocked)?;
                        dao.set_archived(thread.id, c.archived)?;
                        dao.set_marked_unread(thread.id, c.marked_unread)?;
                        dao.set_muted(thread.id, muted)?;
                    } else if c.blocked {
                        dao.insert_thread(&ThreadRow {
                            id: 0,
                            recipient_id: Some(id),
                            group_id: None,
                            group_master_key: None,
                            title: None,
                            last_message_at: 0,
                            snippet: None,
                            unread: 0,
                            expire_timer: 0,
                            group_revision: -1,
                            can_edit: false,
                            muted,
                            pinned: false,
                            blocked: true,
                            archived: c.archived,
                        })?;
                    }
                    contacts += 1;
                }
                Some(storage_record::Record::GroupV2(g)) => {
                    let Ok(master_key) = <[u8; 32]>::try_from(g.master_key.as_slice()) else {
                        continue;
                    };
                    let group_id = group_id_b64_from_master_key(master_key);
                    let muted = g.muted_until_timestamp > now_ms;
                    if let Some(existing) = dao.thread_by_group(&group_id)? {
                        dao.set_blocked(existing.id, g.blocked)?;
                        dao.set_archived(existing.id, g.archived)?;
                        dao.set_marked_unread(existing.id, g.marked_unread)?;
                        dao.set_muted(existing.id, muted)?;
                    } else {
                        dao.insert_thread(&ThreadRow {
                            id: 0,
                            recipient_id: None,
                            group_id: Some(group_id),
                            group_master_key: Some(master_key.to_vec()),
                            title: None,
                            last_message_at: 0,
                            snippet: None,
                            unread: 0,
                            expire_timer: 0,
                            group_revision: -1,
                            can_edit: false,
                            muted,
                            pinned: false,
                            blocked: g.blocked,
                            archived: g.archived,
                        })?;
                    }
                    groups += 1;
                }
                Some(storage_record::Record::CallLink(cl)) => {
                    let revoked = cl.deleted_at_timestamp_ms > 0;
                    // Signal invariant: ignore corrupted records with both adminPasskey and deletion timestamp.
                    if revoked && !cl.admin_passkey.is_empty() {
                        continue;
                    }
                    let Ok(room_id) = call_link_room_id_b64(&cl.root_key) else {
                        continue;
                    };
                    let link_dao = CallLinkDao::new(conn);
                    let already_revoked_locally = link_dao
                        .get_by_room_id(&room_id)?
                        .is_some_and(|r| r.revoked);
                    let admin =
                        (!cl.admin_passkey.is_empty()).then_some(cl.admin_passkey.as_slice());
                    link_dao.upsert_from_sync(
                        &room_id,
                        &cl.root_key,
                        admin,
                        revoked,
                        now_millis(),
                    )?;
                    // Self-heal: if this device previously revoked the link (e.g. under read-only
                    // 0.2.6) while Storage Service still lists it active, queue its deletion
                    // tombstone so Desktop and linked devices drop it too.
                    if !revoked && already_revoked_locally {
                        link_dao.add_pending_sync(&room_id, now_millis().max(1))?;
                    }
                }
                _ => {}
            }
        }

        // Pins come last, once every conversation they can reference exists.
        if let Some(account) = records.iter().find_map(|r| match r.record.as_ref() {
            Some(storage_record::Record::Account(a)) => Some(a),
            _ => None,
        }) {
            // Note to Self keeps its marks in the account record.
            if let Some(aci) = AccountDao::new(conn).aci()?
                && let Some(thread_id) = dao.thread_id_by_aci(&aci)?
            {
                dao.set_archived(thread_id, account.note_to_self_archived)?;
                dao.set_marked_unread(thread_id, account.note_to_self_marked_unread)?;
            }
            // Pins keep the account's order, as in Signal: the first one is shown on top.
            let pending = dao.pending_pins()?;
            dao.clear_pins()?;
            let mut position = 0;
            for pin in &account.pinned_conversations {
                let tid = match pin.identifier.as_ref() {
                    Some(account_record::pinned_conversation::Identifier::GroupMasterKey(mk)) => {
                        <[u8; 32]>::try_from(mk.as_slice())
                            .ok()
                            .map(group_id_b64_from_master_key)
                            .and_then(|gid| dao.thread_by_group(&gid).ok().flatten())
                            .map(|t| t.id)
                    }
                    Some(account_record::pinned_conversation::Identifier::Contact(c)) => {
                        if let Some(aci) =
                            parse_aci(Some(&c.service_id), Some(&c.service_id_binary))
                        {
                            let id = upsert_recipient(&dao, &aci.service_id_string(), None)?;
                            match dao.thread_by_recipient(id)? {
                                Some(t) => Some(t.id),
                                None => Some(dao.insert_thread(&ThreadRow {
                                    id: 0,
                                    recipient_id: Some(id),
                                    group_id: None,
                                    group_master_key: None,
                                    title: None,
                                    last_message_at: 0,
                                    snippet: None,
                                    unread: 0,
                                    expire_timer: 0,
                                    group_revision: -1,
                                    can_edit: false,
                                    muted: false,
                                    pinned: false,
                                    blocked: false,
                                    archived: false,
                                })?),
                            }
                        } else {
                            None
                        }
                    }
                    _ => None,
                };
                if let Some(tid) = tid {
                    position += 1;
                    dao.set_pin_position(tid, position)?;
                }
            }
            dao.reapply_pending_pins(&pending)?;
        }
        dao.reapply_pending_flags()?;

        let acct = AccountDao::new(conn);
        acct.put_i64(keys::STORAGE_VERSION, version as i64)?;
        acct.put_i64(keys::STORAGE_READ_FORMAT, CURRENT_STORAGE_READ_FORMAT)?;
        Ok(())
    })?;

    Ok((contacts, groups))
}

/// Still 0.2.0-0.2.3 could not read group titles and timers, and stored groups as fetched without
/// them. Queues all groups once so existing installs pick both up.
pub fn requeue_groups_once(store: &StillStore) -> Result<()> {
    store.transaction(|conn| {
        let acct = AccountDao::new(conn);
        if acct.get_i64(keys::GROUPS_REQUEUED)?.is_none() {
            ChatDao::new(conn).mark_all_groups_stale()?;
            acct.put_i64(keys::GROUPS_REQUEUED, 1)?;
        }
        Ok(())
    })?;
    Ok(())
}

/// Persists a decrypted Groups v2 state atomically (members, profile keys, title, revision, timer, editability).
pub fn apply_group_state(
    store: &StillStore,
    thread_id: i64,
    self_aci: &str,
    state: &DecryptedGroupState,
) -> Result<()> {
    store.transaction(|conn| {
        let dao = ChatDao::new(conn);
        let mut member_ids = Vec::with_capacity(state.members.len());
        let mut is_admin = false;

        for m in &state.members {
            let aci_str = m.aci.service_id_string();
            if aci_str == self_aci && m.is_admin {
                is_admin = true;
            }
            let rid = upsert_recipient(&dao, &aci_str, None)?;
            if let Some(pk) = m.profile_key {
                dao.set_recipient_profile_key(rid, &pk)?;
            }
            member_ids.push(rid);
        }

        dao.set_group_members(thread_id, &member_ids)?;
        dao.set_group(
            thread_id,
            state.title.as_deref().filter(|s| !s.trim().is_empty()),
            state.revision as i32,
            state.expire_timer_secs as i32,
            is_admin || state.attributes_open_to_members,
        )?;
        Ok(())
    })?;
    Ok(())
}

fn upsert_recipient(dao: &ChatDao<'_>, aci: &str, e164: Option<&str>) -> still_store::Result<i64> {
    if let Some(existing) = dao.recipient_by_aci(aci)? {
        if let Some(num) = e164
            && existing.e164.as_deref() != Some(num)
        {
            dao.set_recipient_number(existing.id, num)?;
        }
        return Ok(existing.id);
    }
    dao.insert_recipient(&RecipientRow {
        id: 0,
        aci: Some(aci.to_owned()),
        pni: None,
        e164: e164.map(ToOwned::to_owned),
        name: None,
        profile_key: None,
        profile_name: None,
        profile_fetched_at: 0,
        expire_timer_version: 0,
    })
}

fn join_name(given: &str, family: &str) -> Option<String> {
    let g = given.trim();
    let f = family.trim();
    match (g.is_empty(), f.is_empty()) {
        (true, true) => None,
        (false, true) => Some(g.to_owned()),
        (true, false) => Some(f.to_owned()),
        (false, false) => Some(format!("{g} {f}")),
    }
}

fn signal_error_category(e: &SignalError) -> &'static str {
    match e {
        SignalError::HttpStatus { .. } => "http_status",
        SignalError::Transport(_) => "transport",
        SignalError::Connect(_) => "connect",
        SignalError::Crypto(_) => "crypto",
        SignalError::ProtoDecode(_) => "proto_decode",
        SignalError::Protocol(_) | SignalError::Undecryptable { .. } => "protocol",
        SignalError::Curve(_) => "curve",
        SignalError::AuthFailed => "auth_failed",
        SignalError::ClientDeprecated => "client_deprecated",
        SignalError::Config(_) => "config",
        SignalError::InvalidEnvelope(_) => "invalid_envelope",
        SignalError::RateLimited(_) => "rate_limited",
        SignalError::Verification(_) => "verification",
    }
}

fn error_category(e: &CoreError) -> &'static str {
    match e {
        CoreError::Store(_) => "store",
        CoreError::Signal(se) => signal_error_category(se),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct TempDb(std::path::PathBuf);

    impl TempDb {
        fn open(name: &str) -> (Self, StillStore) {
            let file = format!("still-{name}-{}.db", std::process::id());
            let path = std::env::temp_dir().join(file);
            let store = StillStore::open(&path, &[0x44; 32]).unwrap();
            (Self(path), store)
        }
    }

    impl Drop for TempDb {
        fn drop(&mut self) {
            for end in ["", "-wal", "-shm"] {
                let _ = std::fs::remove_file(format!("{}{end}", self.0.display()));
            }
        }
    }

    fn account_with_pin(aci: Aci) -> StorageRecord {
        account_with_pins(&[aci])
    }

    fn account_with_pins(acis: &[Aci]) -> StorageRecord {
        let pin = |aci: &Aci| account_record::PinnedConversation {
            identifier: Some(account_record::pinned_conversation::Identifier::Contact(
                account_record::pinned_conversation::Contact {
                    service_id: aci.service_id_string(),
                    ..Default::default()
                },
            )),
        };
        StorageRecord {
            record: Some(storage_record::Record::Account(
                still_signal::proto::signalservice::AccountRecord {
                    pinned_conversations: acis.iter().map(pin).collect(),
                    ..Default::default()
                },
            )),
        }
    }

    #[test]
    fn pins_keep_the_account_order_and_new_ones_go_last() {
        let (_db, store) = TempDb::open("pin-order");
        let [ada, grace, alan] = [1, 2, 3].map(|b| Aci::from_uuid_bytes([b; 16]));
        let thread_of = |aci: Aci| {
            store
                .with_conn(|c| ChatDao::new(c).thread_id_by_aci(&aci.service_id_string()))
                .unwrap()
                .unwrap()
        };
        let shown = || -> Vec<i64> {
            let threads = store.with_conn(|c| ChatDao::new(c).threads(false)).unwrap();
            threads.iter().filter(|t| t.pinned).map(|t| t.id).collect()
        };

        apply_storage_records(&store, &[account_with_pins(&[grace, ada])], 5).unwrap();
        let (ada_id, grace_id) = (thread_of(ada), thread_of(grace));
        // A newer message does not move a pin up.
        store
            .with_conn(|c| ChatDao::new(c).touch_thread(ada_id, 2_000, Some("hi"), 0))
            .unwrap();
        assert_eq!(shown(), [grace_id, ada_id]);

        // Another device reorders the pins.
        apply_storage_records(&store, &[account_with_pins(&[ada, grace])], 6).unwrap();
        assert_eq!(shown(), [ada_id, grace_id]);

        // Pinned here: goes last, and stays there when a read does not know it yet.
        apply_storage_records(&store, &[account_with_pins(&[ada, grace, alan])], 7).unwrap();
        let alan_id = thread_of(alan);
        apply_storage_records(&store, &[account_with_pins(&[ada])], 8).unwrap();
        store
            .with_conn(|c| {
                let dao = ChatDao::new(c);
                dao.set_pinned(alan_id, true)?;
                dao.add_pending_pin(alan_id, true)?;
                dao.set_pinned(grace_id, true)?;
                dao.add_pending_pin(grace_id, true)
            })
            .unwrap();
        assert_eq!(shown(), [ada_id, alan_id, grace_id]);
        apply_storage_records(&store, &[account_with_pins(&[ada])], 9).unwrap();
        assert_eq!(shown(), [ada_id, alan_id, grace_id]);
        let (pending, _) = pending_pin_changes(&store).unwrap();
        assert_eq!(pending, [(alan_id, true), (grace_id, true)]);
    }

    #[test]
    fn pins_changed_here_survive_a_read_until_the_account_has_them() {
        let (_db, store) = TempDb::open("pins");
        let (ada, grace) = (Aci::from_uuid_bytes([1; 16]), Aci::from_uuid_bytes([2; 16]));
        apply_storage_records(&store, &[account_with_pin(ada)], 5).unwrap();
        apply_storage_records(&store, &[account_with_pin(grace)], 6).unwrap();
        let pinned = || -> Vec<i64> {
            let threads = store.with_conn(|c| ChatDao::new(c).threads(false)).unwrap();
            threads.iter().filter(|t| t.pinned).map(|t| t.id).collect()
        };
        let [grace_id] = pinned()[..] else {
            panic!("only the pin of the last read counts");
        };
        let ada_id = store
            .with_conn(|c| ChatDao::new(c).thread_id_by_aci(&ada.service_id_string()))
            .unwrap()
            .unwrap();

        // Pinned and unpinned here, then a read that does not know it yet.
        store
            .with_conn(|c| {
                let dao = ChatDao::new(c);
                dao.add_pending_pin(ada_id, true)?;
                dao.add_pending_pin(grace_id, false)
            })
            .unwrap();
        apply_storage_records(&store, &[account_with_pin(grace)], 7).unwrap();
        assert_eq!(pinned(), [ada_id]);

        let (pending, changes) = pending_pin_changes(&store).unwrap();
        assert_eq!(pending, [(grace_id, false), (ada_id, true)]);
        let contact = |aci| PinTarget::Contact { aci, e164: None };
        let change = |target, pinned| PinChange { target, pinned };
        assert_eq!(
            changes,
            [change(contact(grace), false), change(contact(ada), true)]
        );

        // A pin changed again while it was being written stays pending.
        store
            .with_conn(|c| {
                let dao = ChatDao::new(c);
                dao.add_pending_pin(grace_id, true)?;
                dao.remove_pending_pin(ada_id, true)?;
                dao.remove_pending_pin(grace_id, false)
            })
            .unwrap();
        assert_eq!(pending_pin_changes(&store).unwrap().0, [(grace_id, true)]);

        // Linking again forgets what was meant for the old account.
        store
            .with_conn(|c| AccountDao::new(c).clear_device_protocol_tables())
            .unwrap();
        assert!(pending_pin_changes(&store).unwrap().0.is_empty());
    }

    fn contact_record(aci: Aci, archived: bool, marked_unread: bool) -> StorageRecord {
        StorageRecord {
            record: Some(storage_record::Record::Contact(
                still_signal::proto::signalservice::ContactRecord {
                    aci: aci.service_id_string(),
                    archived,
                    marked_unread,
                    ..Default::default()
                },
            )),
        }
    }

    #[test]
    fn archived_and_unread_marks_follow_the_account_unless_changed_here() {
        let (_db, store) = TempDb::open("marks");
        let (me, ada) = (Aci::from_uuid_bytes([7; 16]), Aci::from_uuid_bytes([1; 16]));
        store
            .with_conn(|c| AccountDao::new(c).put_str(keys::ACI, &me.service_id_string()))
            .unwrap();
        // Pins make both conversations exist; Note to Self is pinned too.
        let mut account = account_with_pin(ada);
        if let Some(storage_record::Record::Account(a)) = account.record.as_mut() {
            a.pinned_conversations
                .extend(account_with_pin(me).record.and_then(|r| match r {
                    storage_record::Record::Account(b) => Some(b.pinned_conversations[0].clone()),
                    _ => None,
                }));
            a.note_to_self_marked_unread = true;
        }
        apply_storage_records(&store, &[account.clone()], 5).unwrap();
        apply_storage_records(
            &store,
            &[contact_record(ada, true, true), account.clone()],
            6,
        )
        .unwrap();
        let id_of = |aci: Aci| {
            store
                .with_conn(|c| ChatDao::new(c).thread_id_by_aci(&aci.service_id_string()))
                .unwrap()
                .unwrap()
        };
        let (ada_id, me_id) = (id_of(ada), id_of(me));
        let state = |id| {
            store
                .with_conn(|c| {
                    let dao = ChatDao::new(c);
                    let t = dao.thread(id)?.unwrap();
                    Ok((t.archived, t.unread, dao.is_marked_unread(id)?))
                })
                .unwrap()
        };
        assert_eq!(state(ada_id), (true, 1, true));
        assert_eq!(state(me_id), (false, 1, true));
        assert!(
            pending_flag_changes(&store).unwrap().0.is_empty(),
            "read, not changed here"
        );

        // Read and taken out of the archive here; a read that does not know it yet.
        store
            .with_conn(|c| {
                let dao = ChatDao::new(c);
                dao.mark_thread_read(ada_id, 10)?;
                dao.set_archived(ada_id, false)?;
                dao.add_pending_flag(ada_id, Flag::Archived, false)?;
                dao.mark_thread_read(me_id, 10)?;
                Ok(())
            })
            .unwrap();
        apply_storage_records(&store, &[contact_record(ada, true, true), account], 7).unwrap();
        assert_eq!(state(ada_id), (false, 0, false));
        assert_eq!(state(me_id), (false, 0, false));

        let (pending, changes) = pending_flag_changes(&store).unwrap();
        assert_eq!(
            pending,
            [
                (ada_id, Flag::Archived, false),
                (ada_id, Flag::MarkedUnread, false),
                (me_id, Flag::MarkedUnread, false)
            ]
        );
        let contact = FlagTarget::Conversation(PinTarget::Contact {
            aci: ada,
            e164: None,
        });
        assert_eq!(
            changes,
            [
                FlagChange {
                    target: contact.clone(),
                    archived: Some(false),
                    marked_unread: None,
                    blocked: None,
                    muted: None,
                },
                FlagChange {
                    target: contact,
                    archived: None,
                    marked_unread: Some(false),
                    blocked: None,
                    muted: None,
                },
                FlagChange {
                    target: FlagTarget::NoteToSelf,
                    archived: None,
                    marked_unread: Some(false),
                    blocked: None,
                    muted: None,
                },
            ]
        );

        // Once written, the account's word counts again.
        store
            .with_conn(|c| {
                let dao = ChatDao::new(c);
                for (id, flag, value) in pending {
                    dao.remove_pending_flag(id, flag, value)?;
                }
                Ok(())
            })
            .unwrap();
        apply_storage_records(&store, &[contact_record(ada, true, false)], 8).unwrap();
        assert_eq!(state(ada_id), (true, 0, false));
    }

    #[test]
    fn blocked_muted_and_call_links_queue_for_storage_sync() {
        let (_db, store) = TempDb::open("flags-and-links");
        let ada = Aci::from_uuid_bytes([7; 16]);
        let muted_contact = StorageRecord {
            record: Some(storage_record::Record::Contact(
                still_signal::proto::signalservice::ContactRecord {
                    aci_binary: ada.service_id_binary(),
                    blocked: true,
                    muted_until_timestamp: still_signal::storage_pins::MUTED_FOREVER_TIMESTAMP,
                    ..Default::default()
                },
            )),
        };
        apply_storage_records(&store, &[muted_contact], 10).unwrap();
        let tid = store
            .with_conn(|c| ChatDao::new(c).thread_id_by_aci(&ada.service_id_string()))
            .unwrap()
            .unwrap();
        let row = store
            .with_conn(|c| ChatDao::new(c).thread(tid))
            .unwrap()
            .unwrap();
        assert!(row.blocked && row.muted);

        // Local unblock + unmute stays pending and wins over stale reads until cleared.
        store
            .transaction(|c| {
                let dao = ChatDao::new(c);
                dao.set_blocked(tid, false)?;
                dao.add_pending_flag(tid, Flag::Blocked, false)?;
                dao.set_muted(tid, false)?;
                dao.add_pending_flag(tid, Flag::Muted, false)
            })
            .unwrap();
        let (_, changes) = pending_flag_changes(&store).unwrap();
        assert_eq!(changes.len(), 2);
        assert!(changes.iter().any(|c| c.blocked == Some(false)));
        assert!(changes.iter().any(|c| c.muted == Some(false)));

        // Call link pending sync: upsert queued, then overridden by deletion tombstone.
        let rk = vec![0x42u8; 16];
        let room_b64 = call_link_room_id_b64(&rk).unwrap();
        let room_bytes = derive_call_link_room_id(&rk).unwrap();
        store
            .transaction(|c| {
                let dao = CallLinkDao::new(c);
                dao.upsert(&still_store::call_links::CallLinkRow {
                    room_id: room_b64.clone(),
                    root_key: rk.clone(),
                    admin_passkey: Some(vec![0xAB; 32]),
                    name: "Standup".into(),
                    require_approval: true,
                    revoked: false,
                    created_at: 1000,
                })?;
                dao.add_pending_sync(&room_b64, 0)
            })
            .unwrap();
        let (pending, link_changes) = pending_call_link_changes(&store).unwrap();
        assert_eq!(pending, vec![(room_b64.clone(), 0)]);
        assert_eq!(
            link_changes,
            vec![CallLinkChange::Upsert {
                room_id: room_bytes,
                root_key: rk.clone(),
                admin_passkey: Some(vec![0xAB; 32]),
            }]
        );

        store
            .transaction(|c| {
                let dao = CallLinkDao::new(c);
                dao.mark_revoked(&room_b64)?;
                dao.add_pending_sync(&room_b64, 99_000)?;
                // A stale upsert must never downgrade a pending deletion.
                dao.add_pending_sync(&room_b64, 0)
            })
            .unwrap();
        let (pending, link_changes) = pending_call_link_changes(&store).unwrap();
        assert_eq!(pending, vec![(room_b64.clone(), 99_000)]);
        assert_eq!(
            link_changes,
            vec![CallLinkChange::Delete {
                room_id: room_bytes,
                root_key: rk.clone(),
                deleted_at_ms: 99_000,
            }]
        );

        // Self-heal: if a locally revoked link has no pending sync (e.g. revoked on 0.2.6) and a
        // Storage Service read still shows it active, apply_storage_records queues a tombstone.
        store
            .with_conn(|c| CallLinkDao::new(c).remove_pending_sync(&room_b64, 99_000))
            .unwrap();
        assert!(pending_call_link_changes(&store).unwrap().0.is_empty());
        let stale_remote_link = StorageRecord {
            record: Some(storage_record::Record::CallLink(
                still_signal::proto::signalservice::CallLinkRecord {
                    root_key: rk.clone(),
                    admin_passkey: vec![0xAB; 32],
                    deleted_at_timestamp_ms: 0,
                },
            )),
        };
        apply_storage_records(&store, &[stale_remote_link], 11).unwrap();
        let (healed_pending, healed_changes) = pending_call_link_changes(&store).unwrap();
        assert_eq!(healed_pending.len(), 1);
        assert!(healed_pending[0].1 > 0);
        assert!(matches!(
            healed_changes.as_slice(),
            [CallLinkChange::Delete { room_id, .. }] if *room_id == room_bytes
        ));
    }

    #[test]
    fn an_own_write_is_not_read_back_unless_others_wrote_before_it() {
        let (_db, store) = TempDb::open("own-write");
        apply_storage_records(&store, &[], 5).unwrap();
        assert!(note_own_write(&store, 5, 6).unwrap());
        assert!(note_own_write(&store, 6, 7).unwrap());
        assert!(!note_own_write(&store, 8, 9).unwrap());
        let version = store
            .with_conn(|c| AccountDao::new(c).get_i64(keys::STORAGE_VERSION))
            .unwrap();
        assert_eq!(version, Some(7));
    }

    #[test]
    fn an_announced_storage_change_is_read_without_waiting() {
        let (_db, store) = TempDb::open("due");
        let directory = Directory::new(store, Arc::new(SignalTransport::production().unwrap()));
        let now = now_millis();

        assert!(directory.take_storage_due(now), "never checked");
        directory
            .last_storage_check_ms
            .store(now, Ordering::Relaxed);
        assert!(!directory.take_storage_due(now + 1));

        directory.note_storage_changed();
        assert!(directory.take_storage_due(now + 1));
        assert!(!directory.take_storage_due(now + 1), "read once");

        assert!(directory.take_storage_due(now + STORAGE_CHECK_EVERY_MS));
    }
}
