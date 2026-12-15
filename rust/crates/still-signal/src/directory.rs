//! Storage Service (read + CallLink delta write), Profile decryption/fetch, and Groups v2 ZK auth.
//!
//! Mirrors Kotlin `Names.kt` (`StorageServiceApi`, `ProfileCipher`, `GroupsV2Api`).
//! Storage Service writes are strictly scoped to `CallLinkRecord` (type 7) delta operations
//! that copy every other manifest identifier verbatim untouched.

use std::collections::HashMap;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64;
use bytes::Bytes;
use hkdf::Hkdf;
use hmac::{Hmac, KeyInit as _, Mac as _};
use http::{HeaderMap, HeaderValue, Method};
use libsignal_account_keys::SvrKey;
use libsignal_core::{Aci, Pni};
use libsignal_net::chat::ChatConnection;
use prost::Message as _;
use serde::Deserialize;
use sha2::Sha256;
use signal_crypto::{Aes256GcmDecryption, Aes256GcmEncryption};
use zeroize::Zeroizing;
use zkgroup::auth::AuthCredentialWithPniResponse;
use zkgroup::call_links::CallLinkAuthCredentialResponse;
use zkgroup::groups::{GroupMasterKey, GroupSecretParams};
use zkgroup::profiles::{
    ExpiringProfileKeyCredential, ExpiringProfileKeyCredentialResponse, ProfileKey,
};

use crate::env::{STORAGE_HTTP_HOST, zk_group_server_public_params};
use crate::proto::groups::{self as gp, Group};
use crate::proto::signalservice::{
    CallLinkRecord, ContactDetails, ManifestRecord, ReadOperation, StorageItem, StorageItems,
    StorageManifest, StorageRecord, WriteOperation, manifest_record, storage_record,
};
use crate::transport::SignalTransport;
use crate::{Result, SignalError};

type HmacSha256 = Hmac<Sha256>;

const GCM_IV_LEN: usize = 12;
const GCM_TAG_LEN: usize = 16;

// --- Shared AES-256-GCM (12B IV + ciphertext + 16B tag) helper matching SignalStorageCipher & ProfileCipher ---

pub fn aes_256_gcm_decrypt_signal(key: &[u8; 32], blob: &[u8]) -> Result<Zeroizing<Vec<u8>>> {
    if blob.len() < GCM_IV_LEN + GCM_TAG_LEN {
        return Err(SignalError::Crypto("AES-GCM ciphertext too short"));
    }
    let iv = &blob[..GCM_IV_LEN];
    let ct_and_tag = &blob[GCM_IV_LEN..];
    let split = ct_and_tag.len() - GCM_TAG_LEN;
    let mut buf = Zeroizing::new(ct_and_tag[..split].to_vec());
    let tag = &ct_and_tag[split..];

    let mut dec = Aes256GcmDecryption::new(key, iv, &[])
        .map_err(|_| SignalError::Crypto("AES-GCM init failed"))?;
    dec.decrypt(&mut buf);
    dec.verify_tag(tag)
        .map_err(|_| SignalError::Crypto("AES-GCM tag verification failed"))?;
    Ok(buf)
}

pub fn aes_256_gcm_encrypt_signal(key: &[u8; 32], plaintext: &[u8]) -> Result<Vec<u8>> {
    let mut iv = [0u8; GCM_IV_LEN];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut iv);
    let mut buf = plaintext.to_vec();
    let mut enc = Aes256GcmEncryption::new(key, &iv, &[])
        .map_err(|_| SignalError::Crypto("AES-GCM init failed"))?;
    enc.encrypt(&mut buf);
    let tag = enc.compute_tag();

    let mut out = Vec::with_capacity(GCM_IV_LEN + buf.len() + GCM_TAG_LEN);
    out.extend_from_slice(&iv);
    out.extend_from_slice(&buf);
    out.extend_from_slice(&tag);
    Ok(out)
}

// --- Read-only Storage Service ---

#[derive(Clone)]
pub struct StorageKey {
    key: Zeroizing<[u8; 32]>,
}

impl StorageKey {
    pub fn from_master_key(master_key: [u8; 32]) -> Self {
        let svr = SvrKey::new(master_key);
        Self {
            key: Zeroizing::new(svr.derive_storage_service_key()),
        }
    }

    pub fn from_raw(key: [u8; 32]) -> Self {
        Self {
            key: Zeroizing::new(key),
        }
    }

    pub fn derive_manifest_key(&self, version: u64) -> Zeroizing<[u8; 32]> {
        self.hmac_label(&format!("Manifest_{version}"))
    }

    pub fn derive_legacy_item_key(&self, raw_id: &[u8]) -> Zeroizing<[u8; 32]> {
        self.hmac_label(&format!("Item_{}", BASE64.encode(raw_id)))
    }

    pub fn derive_item_key_from_record_ikm(
        record_ikm: &[u8],
        raw_id: &[u8],
    ) -> Zeroizing<[u8; 32]> {
        let mut info = Vec::with_capacity(37 + raw_id.len());
        info.extend_from_slice(b"20240801_SIGNAL_STORAGE_SERVICE_ITEM_");
        info.extend_from_slice(raw_id);
        let hk = Hkdf::<Sha256>::new(None, record_ikm);
        let mut out = Zeroizing::new([0u8; 32]);
        hk.expand(&info, &mut *out).expect("32 bytes valid");
        out
    }

    fn hmac_label(&self, label: &str) -> Zeroizing<[u8; 32]> {
        let mut mac = HmacSha256::new_from_slice(&*self.key).expect("valid key");
        mac.update(label.as_bytes());
        let bytes = mac.finalize().into_bytes();
        let mut out = Zeroizing::new([0u8; 32]);
        out.copy_from_slice(&bytes);
        out
    }

    pub fn decrypt_manifest(&self, manifest: &StorageManifest) -> Result<ManifestRecord> {
        let key = self.derive_manifest_key(manifest.version);
        let plain = aes_256_gcm_decrypt_signal(&key, &manifest.value)?;
        Ok(ManifestRecord::decode(plain.as_slice())?)
    }

    pub fn decrypt_item(
        &self,
        record_ikm: Option<&[u8]>,
        item: &StorageItem,
    ) -> Result<StorageRecord> {
        let key = match record_ikm {
            Some(ikm) if !ikm.is_empty() => Self::derive_item_key_from_record_ikm(ikm, &item.key),
            _ => self.derive_legacy_item_key(&item.key),
        };
        let plain = aes_256_gcm_decrypt_signal(&key, &item.value)?;
        Ok(StorageRecord::decode(plain.as_slice())?)
    }

    pub fn encrypt_manifest(&self, manifest: &ManifestRecord) -> Result<StorageManifest> {
        let key = self.derive_manifest_key(manifest.version);
        let value = aes_256_gcm_encrypt_signal(&key, &manifest.encode_to_vec())?;
        Ok(StorageManifest {
            version: manifest.version,
            value,
        })
    }

    pub fn encrypt_item(
        &self,
        record_ikm: Option<&[u8]>,
        raw_id: Vec<u8>,
        record: &StorageRecord,
    ) -> Result<StorageItem> {
        let key = match record_ikm {
            Some(ikm) if !ikm.is_empty() => Self::derive_item_key_from_record_ikm(ikm, &raw_id),
            _ => self.derive_legacy_item_key(&raw_id),
        };
        let value = aes_256_gcm_encrypt_signal(&key, &record.encode_to_vec())?;
        Ok(StorageItem { key: raw_id, value })
    }
}

#[derive(Debug, Deserialize)]
struct StorageAuthResponse {
    username: String,
    password: String,
}

/// Fetches a Basic auth token for `storage.signal.org` over the authenticated chat WebSocket.
pub async fn fetch_storage_auth(auth_ws: &ChatConnection) -> Result<Zeroizing<String>> {
    let reply = SignalTransport::ws_request(
        auth_ws,
        Method::GET,
        "/v1/storage/auth",
        HeaderMap::new(),
        None,
        Duration::from_secs(20),
    )
    .await?
    .ensure_success("/v1/storage/auth")?;
    let creds: StorageAuthResponse = serde_json::from_slice(&reply.body)
        .map_err(|e| SignalError::Transport(format!("parse storage auth: {e}")))?;
    Ok(Zeroizing::new(format!(
        "Basic {}",
        BASE64.encode(format!("{}:{}", creds.username, creds.password))
    )))
}

/// Reads and decrypts the latest storage manifest (read-only). Returns `None` on 404.
pub async fn fetch_storage_manifest(
    transport: &SignalTransport,
    auth_header: &str,
    storage_key: &StorageKey,
) -> Result<Option<ManifestRecord>> {
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    let reply = transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::GET,
            "/v1/storage/manifest",
            headers,
            None,
            Duration::from_secs(30),
        )
        .await?;
    if reply.status == http::StatusCode::NOT_FOUND {
        return Ok(None);
    }
    let reply = reply.ensure_success("/v1/storage/manifest")?;
    let wire = StorageManifest::decode(reply.body)?;
    Ok(Some(storage_key.decrypt_manifest(&wire)?))
}

/// Reads and decrypts the requested storage record keys (read-only).
pub async fn read_storage_records(
    transport: &SignalTransport,
    auth_header: &str,
    storage_key: &StorageKey,
    record_ikm: Option<&[u8]>,
    raw_keys: Vec<Vec<u8>>,
) -> Result<Vec<StorageRecord>> {
    Ok(
        read_storage_records_with_keys(transport, auth_header, storage_key, record_ikm, raw_keys)
            .await?
            .into_iter()
            .map(|(_, rec)| rec)
            .collect(),
    )
}

/// Reads and decrypts the requested storage record keys, returning each record with its raw storage ID.
pub async fn read_storage_records_with_keys(
    transport: &SignalTransport,
    auth_header: &str,
    storage_key: &StorageKey,
    record_ikm: Option<&[u8]>,
    raw_keys: Vec<Vec<u8>>,
) -> Result<Vec<(Vec<u8>, StorageRecord)>> {
    if raw_keys.is_empty() {
        return Ok(Vec::new());
    }
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    headers.insert(
        http::header::CONTENT_TYPE,
        HeaderValue::from_static("application/x-protobuf"),
    );

    let op = ReadOperation { read_key: raw_keys };
    let reply = transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::PUT,
            "/v1/storage/read",
            headers,
            Some(Bytes::from(op.encode_to_vec())),
            Duration::from_secs(30),
        )
        .await?
        .ensure_success("/v1/storage/read")?;

    let items = StorageItems::decode(reply.body)?;
    let mut out = Vec::with_capacity(items.items.len());
    for item in items.items {
        if let Ok(rec) = storage_key.decrypt_item(record_ikm, &item) {
            out.push((item.key, rec));
        }
    }
    Ok(out)
}

/// Outcome of `PUT /v1/storage`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WriteStorageOutcome {
    Ok,
    /// HTTP 409: remote manifest version advanced; caller must re-fetch and retry.
    Conflict,
}

/// Sends a Storage Service delta [`WriteOperation`] (`PUT /v1/storage?sendRemoteManifestOnConflict=false`).
pub async fn write_storage_items(
    transport: &SignalTransport,
    auth_header: &str,
    op: &WriteOperation,
) -> Result<WriteStorageOutcome> {
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    headers.insert(
        http::header::CONTENT_TYPE,
        HeaderValue::from_static("application/x-protobuf"),
    );
    let reply = transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::PUT,
            "/v1/storage?sendRemoteManifestOnConflict=false",
            headers,
            Some(Bytes::from(op.encode_to_vec())),
            Duration::from_secs(30),
        )
        .await?;
    if reply.status == http::StatusCode::CONFLICT {
        return Ok(WriteStorageOutcome::Conflict);
    }
    reply.ensure_success("PUT /v1/storage")?;
    Ok(WriteStorageOutcome::Ok)
}

/// Builds a safe, delta-only [`WriteOperation`] that inserts or replaces a single `CallLinkRecord`
/// (Storage identifier type `7`) while preserving every other `ManifestRecord.Identifier` verbatim.
///
/// Signal's Storage Service requires rotating the 16-byte storage key on every mutation so the
/// server cannot link edits across versions.
pub fn build_call_link_write_operation(
    current: &ManifestRecord,
    self_device_id: u32,
    storage_key: &StorageKey,
    replaced_raw_key: Option<&[u8]>,
    call_link: CallLinkRecord,
) -> Result<(WriteOperation, u64)> {
    // Signal invariant (CallLinkRecordProcessor.isInvalid): deleted records MUST NOT carry adminPasskey.
    let sanitized = if call_link.deleted_at_timestamp_ms > 0 && !call_link.admin_passkey.is_empty()
    {
        CallLinkRecord {
            root_key: call_link.root_key,
            admin_passkey: Vec::new(),
            deleted_at_timestamp_ms: call_link.deleted_at_timestamp_ms,
        }
    } else {
        call_link
    };

    let mut new_raw_key = [0u8; 16];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut new_raw_key);
    let new_raw_key_vec = new_raw_key.to_vec();

    let next_version = current.version.saturating_add(1);
    let mut next_identifiers = Vec::with_capacity(current.identifiers.len() + 1);
    let mut delete_key = Vec::new();
    for id in &current.identifiers {
        if replaced_raw_key.is_some_and(|old| id.raw.as_slice() == old) {
            delete_key.push(id.raw.clone());
        } else {
            next_identifiers.push(id.clone());
        }
    }
    next_identifiers.push(manifest_record::Identifier {
        raw: new_raw_key_vec.clone(),
        r#type: manifest_record::identifier::Type::CallLink as i32,
    });

    let next_manifest = ManifestRecord {
        version: next_version,
        source_device: self_device_id,
        identifiers: next_identifiers,
        record_ikm: current.record_ikm.clone(),
    };
    let record_ikm =
        (!next_manifest.record_ikm.is_empty()).then_some(next_manifest.record_ikm.as_slice());

    let encrypted_item = storage_key.encrypt_item(
        record_ikm,
        new_raw_key_vec,
        &StorageRecord {
            record: Some(storage_record::Record::CallLink(sanitized)),
        },
    )?;
    let encrypted_manifest = storage_key.encrypt_manifest(&next_manifest)?;

    Ok((
        WriteOperation {
            manifest: Some(encrypted_manifest),
            insert_item: vec![encrypted_item],
            delete_key,
            clear_all: false,
        },
        next_version,
    ))
}

// --- Profiles ---

/// Decrypts a Base64-encoded Signal encrypted profile name using a 32-byte `ProfileKey`,
/// joining NUL-separated given and family names.
pub fn decrypt_profile_name(profile_key: &[u8; 32], encrypted_b64: &str) -> Result<Option<String>> {
    let bytes = BASE64
        .decode(encrypted_b64)
        .map_err(|_| SignalError::Crypto("invalid profile name base64"))?;
    let padded = aes_256_gcm_decrypt_signal(profile_key, &bytes)?;
    let text = std::str::from_utf8(&padded)
        .map_err(|_| SignalError::Crypto("profile name invalid utf-8"))?;
    let joined: Vec<&str> = text
        .split('\0')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    if joined.is_empty() {
        Ok(None)
    } else {
        Ok(Some(joined.join(" ")))
    }
}

#[derive(Debug, Deserialize)]
struct ProfileResponse {
    name: Option<String>,
    credential: Option<String>,
}

/// Fetches and decrypts a contact's profile display name over the authenticated chat WebSocket.
pub async fn fetch_profile_name(
    auth_ws: &ChatConnection,
    aci: Aci,
    profile_key_bytes: [u8; 32],
) -> Result<Option<String>> {
    let profile_key = ProfileKey::create(profile_key_bytes);
    let version = profile_key.get_profile_key_version(aci);
    let path = format!(
        "/v1/profile/{}/{}",
        aci.service_id_string(),
        hex::encode(version.as_ref()),
    );
    let reply = SignalTransport::ws_request(
        auth_ws,
        Method::GET,
        &path,
        HeaderMap::new(),
        None,
        Duration::from_secs(20),
    )
    .await?
    .ensure_success("/v1/profile")?;

    let resp: ProfileResponse = serde_json::from_slice(&reply.body)
        .map_err(|e| SignalError::Transport(format!("parse profile json: {e}")))?;
    match resp.name {
        Some(enc) => decrypt_profile_name(&profile_key_bytes, &enc),
        None => Ok(None),
    }
}

/// Fetches a contact's (or our own) `ExpiringProfileKeyCredential` for Groups v2 membership actions.
pub async fn fetch_profile_credential(
    auth_ws: &ChatConnection,
    aci: Aci,
    profile_key_bytes: [u8; 32],
) -> Result<ExpiringProfileKeyCredential> {
    let server_params = zk_group_server_public_params()?;
    let profile_key = ProfileKey::create(profile_key_bytes);
    let version = profile_key.get_profile_key_version(aci);

    let mut randomness = [0u8; 32];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut randomness);
    let ctx =
        server_params.create_profile_key_credential_request_context(randomness, aci, profile_key);
    let req_hex = hex::encode(zkgroup::serialize(&ctx.get_request()));

    let path = format!(
        "/v1/profile/{}/{}/{}?credentialType=expiringProfileKey",
        aci.service_id_string(),
        hex::encode(version.as_ref()),
        req_hex,
    );
    let reply = SignalTransport::ws_request(
        auth_ws,
        Method::GET,
        &path,
        HeaderMap::new(),
        None,
        Duration::from_secs(20),
    )
    .await?
    .ensure_success("/v1/profile/credential")?;

    let resp: ProfileResponse = serde_json::from_slice(&reply.body)
        .map_err(|e| SignalError::Transport(format!("parse profile credential json: {e}")))?;
    let cred_b64 = resp
        .credential
        .ok_or(SignalError::Crypto("profile response missing credential"))?;
    let cred_bytes = BASE64
        .decode(cred_b64)
        .map_err(|_| SignalError::Crypto("invalid profile credential base64"))?;
    let cred_resp: ExpiringProfileKeyCredentialResponse = zkgroup::deserialize(&cred_bytes)
        .map_err(|_| SignalError::Crypto("invalid profile credential response"))?;
    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    server_params
        .receive_expiring_profile_key_credential(
            &ctx,
            &cred_resp,
            zkgroup::Timestamp::from_epoch_seconds(now_secs),
        )
        .map_err(|_| SignalError::Crypto("failed to verify expiring profile key credential"))
}

/// Parses Signal's length-prefixed `SyncMessage.Contacts` attachment stream (`DeviceContactsReader`).
///
/// Format: repeated `(varint32 len, ContactDetails[len], raw avatar bytes[avatar.length])`.
pub fn parse_device_contacts_stream(data: &[u8]) -> Result<Vec<ContactDetails>> {
    const MAX_RECORD_LEN: usize = 1024 * 1024;
    let mut pos = 0usize;
    let mut out = Vec::new();

    while pos < data.len() {
        let mut len: u64 = 0;
        let mut shift = 0u32;
        loop {
            if pos >= data.len() || shift > 35 {
                return Err(SignalError::InvalidEnvelope("truncated contact varint"));
            }
            let b = data[pos];
            pos += 1;
            len |= ((b & 0x7F) as u64) << shift;
            if (b & 0x80) == 0 {
                break;
            }
            shift += 7;
        }
        let len = usize::try_from(len)
            .ok()
            .filter(|&n| n <= MAX_RECORD_LEN)
            .ok_or(SignalError::InvalidEnvelope(
                "contact record length out of range",
            ))?;
        if pos.saturating_add(len) > data.len() {
            return Err(SignalError::InvalidEnvelope("truncated contact record"));
        }
        let details = ContactDetails::decode(&data[pos..pos + len])?;
        pos += len;

        if let Some(avatar) = details.avatar.as_ref() {
            let av_len = avatar.length.unwrap_or(0) as usize;
            if pos.saturating_add(av_len) > data.len() {
                return Err(SignalError::InvalidEnvelope("truncated contact avatar"));
            }
            pos += av_len;
        }
        out.push(details);
    }

    Ok(out)
}

// --- Groups v2 ---

/// Decrypted group state needed by Still's `thread` and `group_member` tables.
#[derive(Debug, Clone)]
pub struct DecryptedGroupState {
    pub title: Option<String>,
    pub revision: u32,
    pub expire_timer_secs: u32,
    pub members: Vec<DecryptedGroupMember>,
    pub attributes_open_to_members: bool,
}

#[derive(Debug, Clone)]
pub struct DecryptedGroupMember {
    pub aci: Aci,
    pub profile_key: Option<[u8; 32]>,
    pub is_admin: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct GroupCredentialsResponse {
    #[serde(default)]
    credentials: Vec<GroupCredentialEntry>,
    #[serde(default)]
    call_link_auth_credentials: Vec<GroupCredentialEntry>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct GroupCredentialEntry {
    redemption_time: u64,
    credential: String,
}

/// Daily ZK auth credentials returned by `GET /v1/certificate/auth/group` (groups + call links).
#[derive(Clone, Default)]
pub struct DailyAuthCredentials {
    pub group: HashMap<u64, AuthCredentialWithPniResponse>,
    pub call_link: HashMap<u64, CallLinkAuthCredentialResponse>,
}

/// Builds the `GET /v1/certificate/auth/group` path for a 7-day redemption window starting at
/// `today_redemption_secs` (matches Signal-Android `GroupsV2ApiHelper.getCredentials`).
pub fn group_auth_credentials_path(today_redemption_secs: u64) -> String {
    let end = today_redemption_secs + 6 * 86_400;
    format!(
        "/v1/certificate/auth/group?redemptionStartSeconds={today_redemption_secs}&redemptionEndSeconds={end}&v101=true"
    )
}

/// Fetches daily ZK group + call-link auth credentials (`GET /v1/certificate/auth/group`) keyed by `redemption_time`.
pub async fn fetch_daily_auth_credentials(
    auth_ws: &ChatConnection,
    today_redemption_secs: u64,
) -> Result<DailyAuthCredentials> {
    let path = group_auth_credentials_path(today_redemption_secs);
    let reply = SignalTransport::ws_request(
        auth_ws,
        Method::GET,
        &path,
        HeaderMap::new(),
        None,
        Duration::from_secs(20),
    )
    .await?
    .ensure_success("/v1/certificate/auth/group")?;

    let parsed: GroupCredentialsResponse = serde_json::from_slice(&reply.body)
        .map_err(|e| SignalError::Transport(format!("parse group credentials: {e}")))?;
    let mut group = HashMap::new();
    for entry in parsed.credentials {
        let bytes = BASE64
            .decode(&entry.credential)
            .map_err(|_| SignalError::Crypto("invalid group credential base64"))?;
        if let Ok(cred) = AuthCredentialWithPniResponse::new(&bytes) {
            group.insert(entry.redemption_time, cred);
        }
    }
    let mut call_link = HashMap::new();
    for entry in parsed.call_link_auth_credentials {
        let bytes = BASE64
            .decode(&entry.credential)
            .map_err(|_| SignalError::Crypto("invalid call link credential base64"))?;
        if let Ok(cred) = zkgroup::deserialize::<CallLinkAuthCredentialResponse>(&bytes) {
            call_link.insert(entry.redemption_time, cred);
        }
    }
    Ok(DailyAuthCredentials { group, call_link })
}

/// Fetches daily ZK group auth credentials (`GET /v1/certificate/auth/group`) keyed by `redemption_time`.
pub async fn fetch_group_auth_credentials(
    auth_ws: &ChatConnection,
    today_redemption_secs: u64,
) -> Result<HashMap<u64, AuthCredentialWithPniResponse>> {
    Ok(fetch_daily_auth_credentials(auth_ws, today_redemption_secs)
        .await?
        .group)
}

/// Fetches a Groups v2 external membership credential token (`GET /v2/groups/token`)
/// used by RingRTC `GroupCall.setMembershipProof` and `CallManager.peekGroupCall`.
pub async fn fetch_external_group_credential(
    transport: &SignalTransport,
    auth_header: &str,
) -> Result<Vec<u8>> {
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    let reply = transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::GET,
            "/v2/groups/token",
            headers,
            None,
            Duration::from_secs(30),
        )
        .await?
        .ensure_success("/v2/groups/token")?;

    let cred = gp::ExternalGroupCredential::decode(reply.body)?;
    if cred.token.is_empty() {
        return Err(SignalError::InvalidEnvelope(
            "empty external group credential token",
        ));
    }
    Ok(cred.token.into_bytes())
}

/// Encrypts a member's `Aci` under the group's `GroupSecretParams` into a `UuidCiphertext`
/// (passed to RingRTC `GroupCall.GroupMemberInfo`).
pub fn encrypt_group_member_aci(group_master_key: [u8; 32], aci: Aci) -> Vec<u8> {
    let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(group_master_key));
    zkgroup::serialize(&params.encrypt_service_id(aci.into()))
}

/// Builds a `Basic` Authorization header for Signal's Groups v2 server using `zkgroup`.
pub fn build_groups_v2_auth_header(
    aci: Aci,
    pni: Option<Pni>,
    auth_credential_salt: Option<&[u8]>,
    redemption_time_secs: u64,
    group_params: &GroupSecretParams,
    credential_response: &AuthCredentialWithPniResponse,
) -> Result<Zeroizing<String>> {
    let server_params = zk_group_server_public_params()?;
    let mut rng = rand::rng();
    let mut randomness = [0u8; 32];
    rand::RngCore::fill_bytes(&mut rng, &mut randomness);

    let redemption_time = zkgroup::Timestamp::from_epoch_seconds(redemption_time_secs);
    let credential =
        match (pni, auth_credential_salt) {
            (Some(pni), _) => {
                credential_response
                    .clone()
                    .receive(&server_params, aci, pni, redemption_time)
            }
            (None, Some(salt)) if !salt.is_empty() => credential_response
                .clone()
                .receive_without_pni(&server_params, aci, salt, redemption_time),
            _ => {
                return Err(SignalError::Config(
                    "missing PNI and auth credential salt for group auth",
                ));
            }
        }
        .map_err(|_| SignalError::Crypto("failed to verify group auth credential"))?;
    let presentation = credential.present(&server_params, group_params, randomness);

    let username = hex::encode(zkgroup::serialize(&group_params.get_public_params()));
    let password = hex::encode(zkgroup::serialize(&presentation));
    Ok(Zeroizing::new(format!(
        "Basic {}",
        BASE64.encode(format!("{username}:{password}"))
    )))
}

/// Fetches and decrypts a Groups v2 state (`GET /v2/groups/` on `storage.signal.org`).
pub async fn fetch_group_state(
    transport: &SignalTransport,
    group_master_key: [u8; 32],
    auth_header: &str,
) -> Result<DecryptedGroupState> {
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    let reply = transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::GET,
            "/v2/groups/",
            headers,
            None,
            Duration::from_secs(30),
        )
        .await?
        .ensure_success("/v2/groups/")?;

    let group = match gp::GroupResponse::decode(reply.body.as_ref()) {
        Ok(resp) if resp.group.is_some() => resp.group.unwrap(),
        _ => Group::decode(reply.body)?,
    };
    decrypt_group_proto(group_master_key, &group)
}

/// Candidate member for Groups v2 creation or addition.
///
/// With a verified [`ExpiringProfileKeyCredential`], they are added directly as a full member;
/// without one, they are invited (`membersPendingProfileKey`).
#[derive(Clone)]
pub struct GroupCandidate {
    pub aci: Aci,
    pub credential: Option<ExpiringProfileKeyCredential>,
}

fn random_32() -> [u8; 32] {
    let mut buf = [0u8; 32];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut buf);
    buf
}

/// Encrypts a group attribute (title, timer) the way official clients do: the plaintext carries
/// a 4-byte padding-length prefix, which `encrypt_blob` alone would leave out.
fn encrypt_group_attribute(
    params: &GroupSecretParams,
    attribute: &gp::GroupAttributeBlob,
) -> Vec<u8> {
    params.encrypt_blob_with_padding(random_32(), &attribute.encode_to_vec(), 0)
}

/// Decrypts a group attribute written by an official client.
///
/// Still 0.2.0-0.2.3 wrote attributes without the padding prefix, so those are read as a fallback.
/// The two cannot be confused: an unpadded attribute starts with a protobuf tag, which as a
/// padding length always exceeds the blob.
fn decrypt_group_attribute_blob(
    params: &GroupSecretParams,
    ciphertext: &[u8],
) -> Option<gp::GroupAttributeBlob> {
    let plaintext = params
        .decrypt_blob_with_padding(ciphertext)
        .or_else(|_| params.decrypt_blob(ciphertext))
        .ok()?;
    gp::GroupAttributeBlob::decode(plaintext.as_slice()).ok()
}

fn build_member_proto(
    params: &GroupSecretParams,
    candidate: &GroupCandidate,
    role: gp::member::Role,
) -> Result<gp::Member> {
    let server_params = zk_group_server_public_params()?;
    let cred = candidate
        .credential
        .ok_or(SignalError::Crypto("member credential required"))?;
    let presentation = server_params.create_expiring_profile_key_credential_presentation(
        random_32(),
        *params,
        cred,
    );
    Ok(gp::Member {
        user_id: Vec::new(),
        role: role as i32,
        profile_key: Vec::new(),
        presentation: zkgroup::serialize(&presentation).to_vec(),
        joined_at_version: 0,
        label_emoji: Vec::new(),
        label_string: Vec::new(),
    })
}

/// Builds a new encrypted Groups v2 [`Group`] protobuf ready for `PUT /v2/groups/`.
pub fn build_new_group(
    params: &GroupSecretParams,
    title: &str,
    creator: &GroupCandidate,
    members: &[GroupCandidate],
    expire_timer_secs: u32,
) -> Result<Group> {
    let title_blob = gp::GroupAttributeBlob {
        content: Some(gp::group_attribute_blob::Content::Title(title.to_owned())),
    };
    let timer_blob = gp::GroupAttributeBlob {
        content: Some(
            gp::group_attribute_blob::Content::DisappearingMessagesDuration(expire_timer_secs),
        ),
    };

    let mut full_members = Vec::with_capacity(1 + members.len());
    let mut pending_members = Vec::new();
    full_members.push(build_member_proto(
        params,
        creator,
        gp::member::Role::Administrator,
    )?);

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let creator_enc = zkgroup::serialize(&params.encrypt_service_id(creator.aci.into())).to_vec();

    for cand in members {
        if cand.aci == creator.aci {
            continue;
        }
        if cand.credential.is_some() {
            full_members.push(build_member_proto(params, cand, gp::member::Role::Default)?);
        } else {
            let uid_ct = zkgroup::serialize(&params.encrypt_service_id(cand.aci.into())).to_vec();
            pending_members.push(gp::MemberPendingProfileKey {
                member: Some(gp::Member {
                    user_id: uid_ct,
                    role: gp::member::Role::Default as i32,
                    ..Default::default()
                }),
                added_by_user_id: creator_enc.clone(),
                timestamp: now_ms,
            });
        }
    }

    Ok(Group {
        public_key: zkgroup::serialize(&params.get_public_params()).to_vec(),
        title: encrypt_group_attribute(params, &title_blob),
        disappearing_messages_timer: encrypt_group_attribute(params, &timer_blob),
        access_control: Some(gp::AccessControl {
            attributes: gp::access_control::AccessRequired::Member as i32,
            members: gp::access_control::AccessRequired::Member as i32,
            add_from_invite_link: gp::access_control::AccessRequired::Unsatisfiable as i32,
            member_label: gp::access_control::AccessRequired::Member as i32,
        }),
        version: 0,
        members: full_members,
        members_pending_profile_key: pending_members,
        invite_link_password: random_32()[..16].to_vec(),
        ..Default::default()
    })
}

/// Builds `GroupChange.Actions` to rename a group.
pub fn build_modify_title_actions(
    params: &GroupSecretParams,
    version: u32,
    title: &str,
) -> gp::group_change::Actions {
    let blob = gp::GroupAttributeBlob {
        content: Some(gp::group_attribute_blob::Content::Title(title.to_owned())),
    };
    gp::group_change::Actions {
        version,
        modify_title: Some(gp::group_change::actions::ModifyTitleAction {
            title: encrypt_group_attribute(params, &blob),
        }),
        ..Default::default()
    }
}

/// Builds `GroupChange.Actions` to update a group's disappearing-messages timer.
pub fn build_modify_timer_actions(
    params: &GroupSecretParams,
    version: u32,
    seconds: u32,
) -> gp::group_change::Actions {
    let blob = gp::GroupAttributeBlob {
        content: Some(gp::group_attribute_blob::Content::DisappearingMessagesDuration(seconds)),
    };
    gp::group_change::Actions {
        version,
        modify_disappearing_message_timer: Some(
            gp::group_change::actions::ModifyDisappearingMessageTimerAction {
                timer: encrypt_group_attribute(params, &blob),
            },
        ),
        ..Default::default()
    }
}

/// Builds `GroupChange.Actions` to add or invite contacts to a group.
pub fn build_add_members_actions(
    params: &GroupSecretParams,
    version: u32,
    self_aci: Aci,
    candidates: &[GroupCandidate],
) -> Result<gp::group_change::Actions> {
    let self_enc = zkgroup::serialize(&params.encrypt_service_id(self_aci.into())).to_vec();
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let mut add_members = Vec::new();
    let mut add_pending = Vec::new();
    for cand in candidates {
        if cand.credential.is_some() {
            add_members.push(gp::group_change::actions::AddMemberAction {
                added: Some(build_member_proto(params, cand, gp::member::Role::Default)?),
                join_from_invite_link: false,
            });
        } else {
            let uid_ct = zkgroup::serialize(&params.encrypt_service_id(cand.aci.into())).to_vec();
            add_pending.push(
                gp::group_change::actions::AddMemberPendingProfileKeyAction {
                    added: Some(gp::MemberPendingProfileKey {
                        member: Some(gp::Member {
                            user_id: uid_ct,
                            role: gp::member::Role::Default as i32,
                            ..Default::default()
                        }),
                        added_by_user_id: self_enc.clone(),
                        timestamp: now_ms,
                    }),
                },
            );
        }
    }
    Ok(gp::group_change::Actions {
        version,
        add_members,
        add_members_pending_profile_key: add_pending,
        ..Default::default()
    })
}

/// Builds `GroupChange.Actions` to remove member(s) (including self to leave).
pub fn build_remove_members_actions(
    params: &GroupSecretParams,
    version: u32,
    acis: &[Aci],
) -> gp::group_change::Actions {
    let delete_members = acis
        .iter()
        .map(|&aci| gp::group_change::actions::DeleteMemberAction {
            deleted_user_id: zkgroup::serialize(&params.encrypt_service_id(aci.into())).to_vec(),
        })
        .collect();
    gp::group_change::Actions {
        version,
        delete_members,
        ..Default::default()
    }
}

/// Creates a new Groups v2 group on `storage.signal.org` (`PUT /v2/groups/`).
pub async fn put_new_group(
    transport: &SignalTransport,
    auth_header: &str,
    group: &Group,
) -> Result<()> {
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    headers.insert(
        http::header::CONTENT_TYPE,
        HeaderValue::from_static("application/x-protobuf"),
    );
    transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::PUT,
            "/v2/groups/",
            headers,
            Some(Bytes::from(group.encode_to_vec())),
            Duration::from_secs(30),
        )
        .await?
        .ensure_success("PUT /v2/groups/")?;
    Ok(())
}

/// Applies a Groups v2 mutation on `storage.signal.org` (`PATCH /v2/groups/`) and returns
/// the server-signed [`gp::GroupChange`] to announce to group members.
pub async fn patch_group(
    transport: &SignalTransport,
    auth_header: &str,
    actions: &gp::group_change::Actions,
) -> Result<gp::GroupChange> {
    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::AUTHORIZATION,
        HeaderValue::from_str(auth_header).map_err(|_| SignalError::Config("invalid auth"))?,
    );
    headers.insert(
        http::header::CONTENT_TYPE,
        HeaderValue::from_static("application/x-protobuf"),
    );
    let reply = transport
        .https_request(
            STORAGE_HTTP_HOST,
            Method::PATCH,
            "/v2/groups/",
            headers,
            Some(Bytes::from(actions.encode_to_vec())),
            Duration::from_secs(30),
        )
        .await?
        .ensure_success("PATCH /v2/groups/")?;

    let resp = gp::GroupChangeResponse::decode(reply.body)?;
    resp.group_change.ok_or(SignalError::InvalidEnvelope(
        "missing group_change in PATCH response",
    ))
}

/// Decrypts a Signal `Group` protobuf using the 32-byte `GroupMasterKey`.
pub fn decrypt_group_proto(
    group_master_key: [u8; 32],
    group: &Group,
) -> Result<DecryptedGroupState> {
    let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(group_master_key));

    let title = if group.title.is_empty() {
        None
    } else {
        match decrypt_group_attribute_blob(&params, &group.title) {
            Some(blob) => match blob.content {
                Some(gp::group_attribute_blob::Content::Title(t)) if !t.trim().is_empty() => {
                    Some(t)
                }
                _ => None,
            },
            None => {
                log::warn!("group title could not be decrypted");
                None
            }
        }
    };

    let expire_timer_secs = if group.disappearing_messages_timer.is_empty() {
        0
    } else {
        match decrypt_group_attribute_blob(&params, &group.disappearing_messages_timer) {
            Some(blob) => match blob.content {
                Some(gp::group_attribute_blob::Content::DisappearingMessagesDuration(d)) => d,
                _ => 0,
            },
            None => {
                log::warn!("group timer could not be decrypted");
                0
            }
        }
    };

    let mut members = Vec::with_capacity(group.members.len());
    for m in &group.members {
        let Ok(uid_ct) = zkgroup::deserialize(&m.user_id) else {
            continue;
        };
        let Ok(sid) = params.decrypt_service_id(uid_ct) else {
            continue;
        };
        let libsignal_core::ServiceId::Aci(aci) = sid else {
            continue;
        };
        let profile_key = zkgroup::deserialize(&m.profile_key)
            .ok()
            .and_then(|pk_ct| params.decrypt_profile_key(pk_ct, aci).ok())
            .map(|pk| pk.bytes);
        let is_admin = m.role == gp::member::Role::Administrator as i32;
        members.push(DecryptedGroupMember {
            aci,
            profile_key,
            is_admin,
        });
    }

    let attributes_open_to_members = group
        .access_control
        .as_ref()
        .is_some_and(|ac| ac.attributes == gp::access_control::AccessRequired::Member as i32);

    Ok(DecryptedGroupState {
        title,
        revision: group.version,
        expire_timer_secs,
        members,
        attributes_open_to_members,
    })
}

/// Computes the canonical Base64-encoded Groups v2 identifier from a 32-byte master key
/// (matches `ThreadRow.groupId` in Room v12).
pub fn group_id_b64_from_master_key(master_key: [u8; 32]) -> String {
    let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));
    BASE64.encode(params.get_group_identifier())
}

/// Current UTC day rounded down to seconds (for `GET /v1/certificate/auth/group`).
pub fn today_redemption_seconds() -> u64 {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    (secs / 86_400) * 86_400
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proto::signalservice::{ContactRecord, ManifestRecord, StorageRecord};

    #[test]
    fn storage_service_manifest_and_item_crypto_roundtrips() {
        let storage_key = StorageKey::from_master_key([0x5Au8; 32]);
        let record_ikm = [0xA5u8; 32];
        let manifest_record = ManifestRecord {
            version: 7,
            record_ikm: record_ikm.to_vec(),
            ..Default::default()
        };
        let manifest_key = storage_key.derive_manifest_key(7);
        let manifest_wire = StorageManifest {
            version: 7,
            value: aes_256_gcm_encrypt_signal(&manifest_key, &manifest_record.encode_to_vec())
                .unwrap(),
        };
        let decoded_manifest = storage_key.decrypt_manifest(&manifest_wire).unwrap();
        assert_eq!(decoded_manifest.version, 7);
        assert_eq!(decoded_manifest.record_ikm, record_ikm);

        let raw_id = vec![1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16];
        let item_key = StorageKey::derive_item_key_from_record_ikm(&record_ikm, &raw_id);
        let record = StorageRecord {
            record: Some(
                crate::proto::signalservice::storage_record::Record::Contact(ContactRecord {
                    aci: "11111111-2222-3333-4444-555555555555".into(),
                    given_name: "Ada".into(),
                    family_name: "Lovelace".into(),
                    ..Default::default()
                }),
            ),
        };
        let item_wire = StorageItem {
            key: raw_id,
            value: aes_256_gcm_encrypt_signal(&item_key, &record.encode_to_vec()).unwrap(),
        };
        let decoded_item = storage_key
            .decrypt_item(Some(&record_ikm), &item_wire)
            .unwrap();
        let Some(crate::proto::signalservice::storage_record::Record::Contact(c)) =
            decoded_item.record
        else {
            panic!("expected contact record");
        };
        assert_eq!(c.given_name, "Ada");
        assert_eq!(c.family_name, "Lovelace");
    }

    #[test]
    fn profile_name_decrypt_joins_nul_separated_names() {
        let pk = [0x33u8; 32];
        let mut padded = vec![0u8; 53];
        padded[..12].copy_from_slice(b"Grace\0Hopper");
        let enc = aes_256_gcm_encrypt_signal(&pk, &padded).unwrap();
        let name = decrypt_profile_name(&pk, &BASE64.encode(&enc)).unwrap();
        assert_eq!(name.as_deref(), Some("Grace Hopper"));
    }

    #[test]
    fn group_proto_decryption_roundtrips_title_timer_and_members() {
        let master_key = [0x77u8; 32];
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));
        let title_blob = gp::GroupAttributeBlob {
            content: Some(gp::group_attribute_blob::Content::Title("Book club".into())),
        };
        let timer_blob = gp::GroupAttributeBlob {
            content: Some(gp::group_attribute_blob::Content::DisappearingMessagesDuration(3600)),
        };
        let aci = Aci::from_uuid_bytes([0x11; 16]);
        let pk = ProfileKey::create([0x22; 32]);
        let enc_uid = params.encrypt_service_id(aci.into());
        let enc_pk = params.encrypt_profile_key(pk, aci);

        let wire = Group {
            public_key: zkgroup::serialize(&params.get_public_params()).to_vec(),
            title: params.encrypt_blob_with_padding([1u8; 32], &title_blob.encode_to_vec(), 0),
            disappearing_messages_timer: params.encrypt_blob_with_padding(
                [2u8; 32],
                &timer_blob.encode_to_vec(),
                8,
            ),
            version: 4,
            members: vec![gp::Member {
                user_id: zkgroup::serialize(&enc_uid).to_vec(),
                role: gp::member::Role::Administrator as i32,
                profile_key: zkgroup::serialize(&enc_pk).to_vec(),
                ..Default::default()
            }],
            access_control: Some(gp::AccessControl {
                attributes: gp::access_control::AccessRequired::Member as i32,
                ..Default::default()
            }),
            ..Default::default()
        };

        let dec = decrypt_group_proto(master_key, &wire).unwrap();
        assert_eq!(dec.title.as_deref(), Some("Book club"));
        assert_eq!(dec.revision, 4);
        assert_eq!(dec.expire_timer_secs, 3600);
        assert!(dec.attributes_open_to_members);
        assert_eq!(dec.members.len(), 1);
        assert_eq!(dec.members[0].aci, aci);
        assert_eq!(dec.members[0].profile_key, Some([0x22; 32]));
        assert!(dec.members[0].is_admin);
    }

    #[test]
    fn group_attributes_written_without_padding_by_older_still_are_readable() {
        let master_key = [0x78u8; 32];
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));
        let title = gp::GroupAttributeBlob {
            content: Some(gp::group_attribute_blob::Content::Title("Book club".into())),
        };
        for (secs, expected) in [(0, 0), (3600, 3600), (2_419_200, 2_419_200)] {
            let timer = gp::GroupAttributeBlob {
                content: Some(
                    gp::group_attribute_blob::Content::DisappearingMessagesDuration(secs),
                ),
            };
            let wire = Group {
                title: params.encrypt_blob([1u8; 32], &title.encode_to_vec()),
                disappearing_messages_timer: params.encrypt_blob([2u8; 32], &timer.encode_to_vec()),
                ..Default::default()
            };
            let dec = decrypt_group_proto(master_key, &wire).unwrap();
            assert_eq!(dec.title.as_deref(), Some("Book club"));
            assert_eq!(dec.expire_timer_secs, expected);
        }
    }

    #[test]
    fn group_mutation_actions_and_contacts_stream_roundtrip() {
        let master_key = [0x91u8; 32];
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(master_key));

        let title_act = build_modify_title_actions(&params, 5, "Walkers");
        assert_eq!(title_act.version, 5);
        let raw_title = params
            .decrypt_blob_with_padding(&title_act.modify_title.unwrap().title)
            .unwrap();
        let attr = gp::GroupAttributeBlob::decode(raw_title.as_slice()).unwrap();
        assert_eq!(
            attr.content,
            Some(gp::group_attribute_blob::Content::Title("Walkers".into()))
        );

        let timer_act = build_modify_timer_actions(&params, 6, 86_400);
        let raw_timer = params
            .decrypt_blob_with_padding(&timer_act.modify_disappearing_message_timer.unwrap().timer)
            .unwrap();
        let attr = gp::GroupAttributeBlob::decode(raw_timer.as_slice()).unwrap();
        assert_eq!(
            attr.content,
            Some(gp::group_attribute_blob::Content::DisappearingMessagesDuration(86_400))
        );

        let alice = Aci::from_uuid_bytes([0x44; 16]);
        let rm_act = build_remove_members_actions(&params, 7, &[alice]);
        let dec_sid = params
            .decrypt_service_id(
                zkgroup::deserialize(&rm_act.delete_members[0].deleted_user_id).unwrap(),
            )
            .unwrap();
        assert_eq!(dec_sid, libsignal_core::ServiceId::Aci(alice));

        // Length-prefixed ContactDetails stream with an inline avatar payload to skip past.
        let c1 = ContactDetails {
            aci: Some(alice.service_id_string()),
            name: Some("Alice".into()),
            number: Some("+15550001111".into()),
            avatar: Some(crate::proto::signalservice::contact_details::Avatar {
                content_type: Some("image/jpeg".into()),
                length: Some(4),
            }),
            ..Default::default()
        };
        let c2 = ContactDetails {
            aci: Some(Aci::from_uuid_bytes([0x55; 16]).service_id_string()),
            name: Some("Bob".into()),
            ..Default::default()
        };
        let mut stream = Vec::new();
        let b1 = c1.encode_to_vec();
        prost::encoding::encode_varint(b1.len() as u64, &mut stream);
        stream.extend_from_slice(&b1);
        stream.extend_from_slice(&[0xDE, 0xAD, 0xBE, 0xEF]); // 4-byte avatar
        let b2 = c2.encode_to_vec();
        prost::encoding::encode_varint(b2.len() as u64, &mut stream);
        stream.extend_from_slice(&b2);

        let parsed = parse_device_contacts_stream(&stream).unwrap();
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].name.as_deref(), Some("Alice"));
        assert_eq!(parsed[1].name.as_deref(), Some("Bob"));
    }

    #[test]
    fn group_auth_endpoint_path_and_response_schema_match_signal_server() {
        let start = 1_765_670_400u64;
        let path = group_auth_credentials_path(start);
        assert_eq!(
            path,
            format!(
                "/v1/certificate/auth/group?redemptionStartSeconds={start}&redemptionEndSeconds={}&v101=true",
                start + 6 * 86_400
            )
        );

        let server_json = serde_json::json!({
            "credentials": [
                { "credential": "AQID", "redemptionTime": start }
            ],
            "callLinkAuthCredentials": [
                { "credential": "BAUG", "redemptionTime": start }
            ],
            "pni": "11111111-2222-3333-4444-555555555555"
        });
        let parsed: GroupCredentialsResponse = serde_json::from_value(server_json).unwrap();
        assert_eq!(parsed.credentials.len(), 1);
        assert_eq!(parsed.credentials[0].redemption_time, start);
        assert_eq!(parsed.credentials[0].credential, "AQID");
        assert_eq!(parsed.call_link_auth_credentials.len(), 1);
        assert_eq!(parsed.call_link_auth_credentials[0].redemption_time, start);
        assert_eq!(parsed.call_link_auth_credentials[0].credential, "BAUG");
    }

    #[test]
    fn call_link_storage_delta_write_preserves_all_other_identifiers_verbatim() {
        let storage_key = StorageKey::from_master_key([0x66u8; 32]);
        let record_ikm = [0x99u8; 32];
        let contact_id = manifest_record::Identifier {
            raw: vec![1; 16],
            r#type: manifest_record::identifier::Type::Contact as i32,
        };
        let unknown_future_id = manifest_record::Identifier {
            raw: vec![9; 16],
            r#type: 42, // Unknown future type must survive untouched!
        };
        let old_link_id = manifest_record::Identifier {
            raw: vec![7; 16],
            r#type: manifest_record::identifier::Type::CallLink as i32,
        };
        let current = ManifestRecord {
            version: 10,
            source_device: 1,
            identifiers: vec![
                contact_id.clone(),
                unknown_future_id.clone(),
                old_link_id.clone(),
            ],
            record_ikm: record_ikm.to_vec(),
        };

        // Insert/replace with revoked CallLinkRecord (verify adminPasskey is stripped when deleted).
        let (op, next_ver) = build_call_link_write_operation(
            &current,
            2,
            &storage_key,
            Some(&old_link_id.raw),
            CallLinkRecord {
                root_key: vec![0xAA; 16],
                admin_passkey: vec![0xBB; 32],
                deleted_at_timestamp_ms: 1_700_000_000_000,
            },
        )
        .unwrap();

        assert_eq!(next_ver, 11);
        assert!(!op.clear_all);
        assert_eq!(op.delete_key, vec![old_link_id.raw.clone()]);
        assert_eq!(op.insert_item.len(), 1);

        let decoded_manifest = storage_key
            .decrypt_manifest(op.manifest.as_ref().unwrap())
            .unwrap();
        assert_eq!(decoded_manifest.version, 11);
        assert_eq!(decoded_manifest.source_device, 2);
        assert_eq!(decoded_manifest.record_ikm, record_ikm);
        assert_eq!(decoded_manifest.identifiers.len(), 3);
        assert_eq!(decoded_manifest.identifiers[0], contact_id);
        assert_eq!(decoded_manifest.identifiers[1], unknown_future_id);
        assert_eq!(
            decoded_manifest.identifiers[2].r#type,
            manifest_record::identifier::Type::CallLink as i32
        );
        assert_eq!(decoded_manifest.identifiers[2].raw, op.insert_item[0].key);
        assert_ne!(decoded_manifest.identifiers[2].raw, old_link_id.raw);

        let decoded_item = storage_key
            .decrypt_item(Some(&record_ikm), &op.insert_item[0])
            .unwrap();
        let Some(storage_record::Record::CallLink(cl)) = decoded_item.record else {
            panic!("expected call link record");
        };
        assert_eq!(cl.root_key, vec![0xAA; 16]);
        assert!(
            cl.admin_passkey.is_empty(),
            "revoked CallLinkRecord must clear admin_passkey"
        );
        assert_eq!(cl.deleted_at_timestamp_ms, 1_700_000_000_000);
    }

    #[test]
    fn group_member_aci_encryption_roundtrips_with_group_params() {
        let mk = [0x42u8; 32];
        let aci = Aci::from_uuid_bytes([0x13; 16]);
        let ct = encrypt_group_member_aci(mk, aci);
        let params = GroupSecretParams::derive_from_master_key(GroupMasterKey::new(mk));
        let dec = params
            .decrypt_service_id(zkgroup::deserialize(&ct).unwrap())
            .unwrap();
        assert_eq!(dec, libsignal_core::ServiceId::Aci(aci));
    }
}
