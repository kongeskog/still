//! Signaling, TURN relay, and identity-key bridge for RingRTC (Kotlin `Calls.kt` on Android).
//!
//! RingRTC stays native on Android (`org.signal:ringrtc-android` handles WebRTC audio,
//! AudioManager, and Ringtone), while all Signal wire crypto, identity key lookup, TURN server
//! fetching, and signaling delivery run in Rust via this bridge.

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64;
use libsignal_net::chat::ChatConnection;
use still_signal::calling::{TurnServerInfo, fetch_calling_relays};
use still_signal::cipher::parse_aci;
use still_signal::directory::encrypt_group_member_aci;
use still_signal::proto::signalservice::{CallMessage, call_message};
use still_store::account::AccountDao;
use still_store::chats::ChatDao;
use still_store::{AccountKind, StillStore};

use crate::Result;
use crate::sender::SendQueue;

/// Metadata for a Groups v2 thread participating in a group voice call.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GroupCallPeerInfo {
    pub thread_id: i64,
    pub group_id: Vec<u8>,
    pub name: String,
    pub member_count: u32,
    pub blocked: bool,
}

/// Encrypted group member entry (`UUID` + `UuidCiphertext`) passed to RingRTC `GroupCall.GroupMemberInfo`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GroupCallMemberCipher {
    pub aci: String,
    pub ciphertext: Vec<u8>,
}

/// Raw 32-byte Curve25519 identity public keys RingRTC mixes into 1:1 call encryption.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallIdentityKeys {
    pub remote_public_key_32: Vec<u8>,
    pub local_public_key_32: Vec<u8>,
}

/// Hangup reason mirroring `CallMessage.Hangup.Type` / RingRTC `HangupType`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallHangupKind {
    Normal,
    Accepted,
    Declined,
    Busy,
    NeedPermission,
}

/// Outgoing RingRTC signaling payload forwarded to Rust for Sealed/Unsealed Signal delivery.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum OutgoingCallMessage {
    Offer {
        call_id: u64,
        video: bool,
        opaque: Vec<u8>,
        destination_device_id: Option<u32>,
    },
    Answer {
        call_id: u64,
        opaque: Vec<u8>,
        destination_device_id: Option<u32>,
    },
    IceUpdates {
        call_id: u64,
        candidates: Vec<Vec<u8>>,
        destination_device_id: Option<u32>,
    },
    Hangup {
        call_id: u64,
        kind: CallHangupKind,
        device_id: u32,
        destination_device_id: Option<u32>,
    },
    Busy {
        call_id: u64,
        destination_device_id: Option<u32>,
    },
    Opaque {
        data: Vec<u8>,
        urgent: bool,
    },
}

impl OutgoingCallMessage {
    /// Converts this structured signaling event into Signal's wire `CallMessage` protobuf.
    pub fn into_proto(self) -> CallMessage {
        match self {
            Self::Offer {
                call_id,
                video,
                opaque,
                destination_device_id,
            } => CallMessage {
                offer: Some(call_message::Offer {
                    id: Some(call_id),
                    r#type: Some(if video {
                        call_message::offer::Type::OfferVideoCall as i32
                    } else {
                        call_message::offer::Type::OfferAudioCall as i32
                    }),
                    opaque: Some(opaque),
                }),
                destination_device_id,
                ..Default::default()
            },
            Self::Answer {
                call_id,
                opaque,
                destination_device_id,
            } => CallMessage {
                answer: Some(call_message::Answer {
                    id: Some(call_id),
                    opaque: Some(opaque),
                }),
                destination_device_id,
                ..Default::default()
            },
            Self::IceUpdates {
                call_id,
                candidates,
                destination_device_id,
            } => CallMessage {
                ice_update: candidates
                    .into_iter()
                    .map(|opaque| call_message::IceUpdate {
                        id: Some(call_id),
                        opaque: Some(opaque),
                    })
                    .collect(),
                destination_device_id,
                ..Default::default()
            },
            Self::Hangup {
                call_id,
                kind,
                device_id,
                destination_device_id,
            } => CallMessage {
                hangup: Some(call_message::Hangup {
                    id: Some(call_id),
                    r#type: Some(match kind {
                        CallHangupKind::Normal => call_message::hangup::Type::HangupNormal as i32,
                        CallHangupKind::Accepted => {
                            call_message::hangup::Type::HangupAccepted as i32
                        }
                        CallHangupKind::Declined => {
                            call_message::hangup::Type::HangupDeclined as i32
                        }
                        CallHangupKind::Busy => call_message::hangup::Type::HangupBusy as i32,
                        CallHangupKind::NeedPermission => {
                            call_message::hangup::Type::HangupNeedPermission as i32
                        }
                    }),
                    device_id: Some(device_id),
                }),
                destination_device_id,
                ..Default::default()
            },
            Self::Busy {
                call_id,
                destination_device_id,
            } => CallMessage {
                busy: Some(call_message::Busy { id: Some(call_id) }),
                destination_device_id,
                ..Default::default()
            },
            Self::Opaque { data, urgent } => CallMessage {
                opaque: Some(call_message::Opaque {
                    data: Some(data),
                    urgency: Some(if urgent {
                        call_message::opaque::Urgency::HandleImmediately as i32
                    } else {
                        call_message::opaque::Urgency::Droppable as i32
                    }),
                }),
                ..Default::default()
            },
        }
    }
}

/// Fetches Signal TURN/STUN calling relays over the authenticated WebSocket.
pub async fn fetch_turn_servers(auth_ws: &ChatConnection) -> Result<Vec<TurnServerInfo>> {
    Ok(fetch_calling_relays(auth_ws).await?)
}

/// Looks up the raw 32-byte Curve25519 identity keys `(theirs, ours)` required by RingRTC
/// `receivedOffer` / `receivedAnswer` (matches `Calls.kt::keys`).
pub fn peer_call_keys(store: &StillStore, remote_aci: &str) -> Result<Option<CallIdentityKeys>> {
    let remote = store
        .protocol_store(AccountKind::Aci)
        .stored_identity_key(remote_aci)?;
    let local =
        store.with_conn(|conn| AccountDao::new(conn).identity_key_pair(AccountKind::Aci))?;

    let (Some(remote_id), Some(local_pair)) = (remote, local) else {
        return Ok(None);
    };
    Ok(Some(CallIdentityKeys {
        remote_public_key_32: remote_id.public_key().public_key_bytes().to_vec(),
        local_public_key_32: local_pair.public_key().public_key_bytes().to_vec(),
    }))
}

/// Sends an outgoing RingRTC call signaling message through [`SendQueue`].
pub async fn send_call_signaling(
    sender: &SendQueue,
    auth_ws: &ChatConnection,
    unauth_ws: Option<&ChatConnection>,
    remote_aci: &str,
    message: OutgoingCallMessage,
) -> bool {
    sender
        .send_call_message(auth_ws, unauth_ws, remote_aci, message.into_proto())
        .await
}

/// Looks up Groups v2 call metadata for `thread_id`.
pub fn group_call_peer_for_thread(
    store: &StillStore,
    thread_id: i64,
) -> Result<Option<GroupCallPeerInfo>> {
    store
        .with_conn(|conn| {
            let dao = ChatDao::new(conn);
            let Some(thread) = dao.thread(thread_id)? else {
                return Ok(None);
            };
            let Some(gid_b64) = thread.group_id.as_deref() else {
                return Ok(None);
            };
            let Ok(group_id) = BASE64.decode(gid_b64) else {
                return Ok(None);
            };
            let member_count = dao.member_acis(thread_id)?.len() as u32;
            let name = thread
                .title
                .filter(|t| !t.trim().is_empty())
                .unwrap_or_else(|| "Group".to_owned());
            Ok(Some(GroupCallPeerInfo {
                thread_id,
                group_id,
                name,
                member_count,
                blocked: thread.blocked,
            }))
        })
        .map_err(Into::into)
}

/// Looks up Groups v2 call metadata for raw `group_id` bytes (used for incoming group ring updates).
pub fn group_call_peer_for_group_id(
    store: &StillStore,
    group_id: &[u8],
) -> Result<Option<GroupCallPeerInfo>> {
    let gid_b64 = BASE64.encode(group_id);
    store
        .with_conn(|conn| {
            let dao = ChatDao::new(conn);
            let Some(thread) = dao.thread_by_group(&gid_b64)? else {
                return Ok(None);
            };
            let member_count = dao.member_acis(thread.id)?.len() as u32;
            let name = thread
                .title
                .filter(|t| !t.trim().is_empty())
                .unwrap_or_else(|| "Group".to_owned());
            Ok(Some(GroupCallPeerInfo {
                thread_id: thread.id,
                group_id: group_id.to_vec(),
                name,
                member_count,
                blocked: thread.blocked,
            }))
        })
        .map_err(Into::into)
}

/// Encrypts every member's `Aci` in `thread_id` (including self) into `UuidCiphertext` entries
/// for RingRTC `GroupCall.setGroupMembers` / `CallManager.peekGroupCall`.
pub fn group_call_member_ciphers(
    store: &StillStore,
    thread_id: i64,
) -> Result<Vec<GroupCallMemberCipher>> {
    store
        .with_conn(|conn| {
            let dao = ChatDao::new(conn);
            let Some(thread) = dao.thread(thread_id)? else {
                return Ok(Vec::new());
            };
            let Some(mk) = thread
                .group_master_key
                .as_deref()
                .and_then(|b| <[u8; 32]>::try_from(b).ok())
            else {
                return Ok(Vec::new());
            };
            let mut acis = dao.member_acis(thread_id)?;
            if let Some(self_aci) = AccountDao::new(conn).aci()?
                && !acis.iter().any(|a| a.eq_ignore_ascii_case(&self_aci))
            {
                acis.push(self_aci);
            }
            let mut out = Vec::with_capacity(acis.len());
            for aci_str in acis {
                if let Some(aci) = parse_aci(Some(&aci_str), None) {
                    out.push(GroupCallMemberCipher {
                        aci: aci.service_id_string(),
                        ciphertext: encrypt_group_member_aci(mk, aci),
                    });
                }
            }
            Ok(out)
        })
        .map_err(Into::into)
}

/// Resolves human-readable display names for a list of ACI strings from the local `recipient` table.
pub fn resolve_display_names(store: &StillStore, acis: &[String]) -> Result<Vec<(String, String)>> {
    store
        .with_conn(|conn| {
            let dao = ChatDao::new(conn);
            let self_aci = AccountDao::new(conn).aci()?;
            let mut out = Vec::with_capacity(acis.len());
            for aci in acis {
                let name = if self_aci
                    .as_deref()
                    .is_some_and(|s| s.eq_ignore_ascii_case(aci))
                {
                    "You".to_owned()
                } else {
                    dao.name_of(aci)?
                        .unwrap_or_else(|| "Signal user".to_owned())
                };
                out.push((aci.clone(), name));
            }
            Ok(out)
        })
        .map_err(Into::into)
}
