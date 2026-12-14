//! Pinning and unpinning conversations in Signal's Storage Service.
//!
//! The order of steps and the checks before a write follow Molly and Signal-Android
//! (`StorageSyncJob`, `StorageSyncValidations`). Those clients rebuild the whole account record
//! from their own settings. Still does not know most of these settings, so it replaces nothing
//! but the list of pins and copies every other byte of the record and of the manifest.

use std::collections::HashSet;
use std::future::Future;
use std::time::Duration;

use bytes::Bytes;
use http::{HeaderMap, HeaderValue, Method, StatusCode};
use libsignal_core::{Aci, ServiceId};
use prost::Message as _;
use prost::encoding::{DecodeContext, WireType, decode_key, decode_varint, skip_field};

use crate::cipher::parse_aci;
use crate::directory::{StorageKey, aes_256_gcm_decrypt_signal, aes_256_gcm_encrypt_signal};
use crate::env::STORAGE_HTTP_HOST;
use crate::proto::signalservice::account_record::{
    PinnedConversation,
    pinned_conversation::{Contact, Identifier},
};
use crate::proto::signalservice::{
    AccountRecord, ManifestRecord, ReadOperation, StorageItem, StorageItems, StorageManifest,
    StorageRecord, WriteOperation, manifest_record, storage_record,
};
use crate::transport::SignalTransport;
use crate::{Result, SignalError};

const MAX_ATTEMPTS: usize = 3;
const RAW_ID_LEN: usize = 16;

// Field numbers in `StorageService.proto`.
const MANIFEST_VERSION: u32 = 1;
const MANIFEST_IDENTIFIERS: u32 = 2;
const MANIFEST_SOURCE_DEVICE: u32 = 3;
const RECORD_ACCOUNT: u32 = 4;
const ACCOUNT_PINS: u32 = 14;

const TYPE_ACCOUNT: i32 = manifest_record::identifier::Type::Account as i32;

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

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PinOutcome {
    /// The account already has these pins.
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
        let account_id = account_id(&decoded)?;

        let items = remote
            .read(ReadOperation {
                read_key: vec![account_id.clone()],
            })
            .await?;
        let [item] = items.items.as_slice() else {
            return Err(SignalError::Verification("account record missing"));
        };
        if item.key != account_id {
            return Err(SignalError::Verification("account record has another id"));
        }
        let record = aes_256_gcm_decrypt_signal(
            &StorageKey::derive_item_key_from_record_ikm(&decoded.record_ikm, &account_id),
            &item.value,
        )?;

        let Some(new_record) = with_pins(&record, changes)? else {
            return Ok(PinOutcome::Unchanged);
        };
        let mut new_id = vec![0u8; RAW_ID_LEN];
        rand::RngCore::fill_bytes(&mut rand::rng(), &mut new_id);
        let version = wire.version + 1;
        let new_manifest = next_manifest(&manifest, version, device_id, &account_id, &new_id)?;
        validate(&manifest, &new_manifest, &account_id, &new_id)?;

        let operation = WriteOperation {
            manifest: Some(StorageManifest {
                version,
                value: aes_256_gcm_encrypt_signal(
                    &storage_key.derive_manifest_key(version),
                    &new_manifest,
                )?,
            }),
            insert_item: vec![StorageItem {
                value: aes_256_gcm_encrypt_signal(
                    &StorageKey::derive_item_key_from_record_ikm(&decoded.record_ikm, &new_id),
                    &new_record,
                )?,
                key: new_id,
            }],
            delete_key: vec![account_id],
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

/// The manifest for the next version, with the account record under its new id.
fn next_manifest(
    manifest: &[u8],
    version: u64,
    device_id: u32,
    old_id: &[u8],
    new_id: &[u8],
) -> Result<Vec<u8>> {
    let mut next = Vec::with_capacity(manifest.len() + 8);
    prost::encoding::uint64::encode(MANIFEST_VERSION, &version, &mut next);
    prost::encoding::uint32::encode(MANIFEST_SOURCE_DEVICE, &device_id, &mut next);
    for (number, field) in fields(manifest)? {
        match number {
            MANIFEST_VERSION | MANIFEST_SOURCE_DEVICE => {}
            MANIFEST_IDENTIFIERS
                if manifest_record::Identifier::decode(payload(field)?)?.raw == old_id =>
            {
                let id = manifest_record::Identifier {
                    raw: new_id.to_vec(),
                    r#type: TYPE_ACCOUNT,
                };
                put_bytes(MANIFEST_IDENTIFIERS, &id.encode_to_vec(), &mut next);
            }
            _ => next.extend_from_slice(field),
        }
    }
    Ok(next)
}

/// The checks of `StorageSyncValidations` that apply to replacing one record.
fn validate(old: &[u8], new: &[u8], old_id: &[u8], new_id: &[u8]) -> Result<()> {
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
    let replaced = expected.remove(&(old_id.to_vec(), TYPE_ACCOUNT))
        && expected.insert((new_id.to_vec(), TYPE_ACCOUNT));

    let valid = replaced
        && new.version == old.version + 1
        && new.record_ikm == old.record_ikm
        && raw_ids.len() == new.identifiers.len()
        && ids(&new) == expected
        && account_id(&new)? == new_id;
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

    #[test]
    fn a_manifest_that_lost_or_repeats_a_record_is_refused() {
        let server = Server::new(&[], &IKM);
        let old = server.manifest_bytes();
        let new_id = [0xBB; 16];
        let good = next_manifest(&old, 42, 2, &ACCOUNT_ID, &new_id).unwrap();
        assert!(validate(&old, &good, &ACCOUNT_ID, &new_id).is_ok());

        let broken = |edit: fn(&mut ManifestRecord)| {
            let mut m = ManifestRecord::decode(good.as_slice()).unwrap();
            edit(&mut m);
            validate(&old, &m.encode_to_vec(), &ACCOUNT_ID, &new_id)
        };
        assert!(broken(|_| {}).is_ok());
        assert!(broken(|m| m.version += 1).is_err());
        assert!(broken(|m| m.record_ikm = vec![1; 32]).is_err());
        assert!(broken(|m| drop(m.identifiers.remove(0))).is_err());
        assert!(broken(|m| m.identifiers.push(m.identifiers[0].clone())).is_err());
        assert!(broken(|m| { m.identifiers.retain(|id| id.r#type != TYPE_ACCOUNT) }).is_err());
    }
}
