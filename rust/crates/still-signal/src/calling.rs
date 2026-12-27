//! Signal calling relay (TURN/STUN) discovery, pinned SFU HTTPS proxy, and Call Link ZK auth.
//!
//! Feeds RingRTC (`PeerConnection.IceServer`, `onSendHttpRequest`, `GroupCall`, and `CallLink*`)
//! in Kotlin `Calls.kt`.

use std::time::{Duration, Instant};

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64;
use bytes::Bytes;
use hkdf::Hkdf;
use http::header::{HeaderName, HeaderValue};
use http::{HeaderMap, Method, StatusCode};
use libsignal_core::Aci;
use libsignal_net::chat::ChatConnection;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use url::{Host, Url};
use zkgroup::call_links::{
    CallLinkAuthCredentialResponse, CallLinkSecretParams, CreateCallLinkCredential,
    CreateCallLinkCredentialRequestContext, CreateCallLinkCredentialResponse,
};

use crate::env::{SFU_HOST_SUFFIX, generic_server_public_params};
use crate::transport::SignalTransport;
use crate::{Result, SignalError};

const MAX_SFU_REDIRECTS: usize = 5;
const SFU_TOTAL_TIMEOUT: Duration = Duration::from_secs(25);
const SFU_HOP_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_SFU_RESPONSE_BYTES: usize = 4 * 1024 * 1024;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TurnServerInfo {
    pub username: Option<String>,
    pub password: Option<String>,
    pub hostname: Option<String>,
    #[serde(default)]
    pub urls: Vec<String>,
    #[serde(default)]
    pub urls_with_ips: Vec<String>,
    pub ttl: Option<u64>,
}

#[derive(Debug, Deserialize)]
struct GetCallingRelaysResponse {
    #[serde(default)]
    relays: Vec<TurnServerInfo>,
}

/// Response from a proxied RingRTC SFU HTTPS request (`onSendHttpRequest`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallingHttpReply {
    pub status: u16,
    pub body: Vec<u8>,
}

/// Fetches TURN/STUN relay credentials over the authenticated chat WebSocket (`GET /v2/calling/relays`).
pub async fn fetch_calling_relays(auth_ws: &ChatConnection) -> Result<Vec<TurnServerInfo>> {
    let reply = SignalTransport::ws_request(
        auth_ws,
        Method::GET,
        "/v2/calling/relays",
        HeaderMap::new(),
        None,
        Duration::from_secs(20),
    )
    .await?
    .ensure_success("/v2/calling/relays")?;

    let parsed: GetCallingRelaysResponse = serde_json::from_slice(&reply.body)
        .map_err(|e| SignalError::Transport(format!("parse calling relays json: {e}")))?;
    Ok(parsed.relays)
}

/// Validates that `raw_url` targets an HTTPS Signal calling SFU host (`*.voip.signal.org`)
/// on the default HTTPS port with no embedded credentials.
pub fn validate_sfu_url(raw_url: &str) -> Result<Url> {
    let url = Url::parse(raw_url).map_err(|_| SignalError::Config("invalid SFU request URL"))?;
    if url.scheme() != "https" {
        return Err(SignalError::Config("SFU request must use https"));
    }
    if url.port().is_some_and(|p| p != 443) {
        return Err(SignalError::Config("SFU request port must be 443"));
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err(SignalError::Config("SFU URL must not contain credentials"));
    }
    let Some(Host::Domain(domain)) = url.host() else {
        return Err(SignalError::Config("SFU URL must use a domain host"));
    };
    let lower = domain.to_ascii_lowercase();
    let allowed = lower == "voip.signal.org"
        || (lower.ends_with(SFU_HOST_SUFFIX)
            && lower.len() > SFU_HOST_SUFFIX.len()
            && !lower.ends_with("..voip.signal.org")
            && !lower.starts_with('.'));
    if !allowed {
        return Err(SignalError::Config("SFU request host not allowed"));
    }
    Ok(url)
}

/// Validates that `root_key` is a valid Signal Call Link root key:
/// either 16 bytes (V0) or 21 bytes (V1 with `(byte[16] & 0x7f) == 1`).
pub fn validate_call_link_root_key(root_key: &[u8]) -> Result<()> {
    let valid = root_key.len() == 16 || (root_key.len() == 21 && (root_key[16] & 0x7f) == 1);
    if !valid {
        return Err(SignalError::Crypto("invalid call link root key"));
    }
    Ok(())
}

/// Executes an HTTPS request on behalf of RingRTC (`CallManager.Observer.onSendHttpRequest`)
/// over pinned BoringSSL TLS 1.3, allowing only `*.voip.signal.org` hosts and following
/// `307 Temporary Redirect` hops while preserving method, headers, and body.
pub async fn send_sfu_http_request(
    transport: &SignalTransport,
    url: &str,
    method: Method,
    headers: &[(String, String)],
    body: Option<&[u8]>,
) -> Result<CallingHttpReply> {
    if !matches!(
        method,
        Method::GET | Method::PUT | Method::POST | Method::DELETE
    ) {
        return Err(SignalError::Config("SFU HTTP method not allowed"));
    }
    let mut current_url = validate_sfu_url(url)?;

    let mut extra_headers = HeaderMap::new();
    for (name, value) in headers {
        let Ok(h_name) = HeaderName::from_bytes(name.as_bytes()) else {
            continue;
        };
        if matches!(
            h_name,
            http::header::HOST
                | http::header::USER_AGENT
                | http::header::CONTENT_LENGTH
                | http::header::TRANSFER_ENCODING
                | http::header::CONNECTION
                | http::header::TE
                | http::header::TRAILER
                | http::header::UPGRADE
        ) || h_name.as_str().eq_ignore_ascii_case("keep-alive")
            || h_name.as_str().eq_ignore_ascii_case("proxy-connection")
        {
            continue;
        }
        if let Ok(h_val) = HeaderValue::from_str(value) {
            extra_headers.append(h_name, h_val);
        }
    }

    let deadline = Instant::now() + SFU_TOTAL_TIMEOUT;
    for _ in 0..=MAX_SFU_REDIRECTS {
        let remaining = deadline
            .checked_duration_since(Instant::now())
            .filter(|d| !d.is_zero())
            .ok_or_else(|| SignalError::Transport("SFU HTTP request timed out".into()))?;
        let hop_timeout = remaining.min(SFU_HOP_TIMEOUT);

        let host = current_url
            .host_str()
            .ok_or(SignalError::Config("SFU URL missing host"))?;
        let path_and_query = match current_url.query() {
            Some(q) => format!("{}?{q}", current_url.path()),
            None => current_url.path().to_owned(),
        };
        let reply = transport
            .https_request_bounded(
                host,
                method.clone(),
                &path_and_query,
                extra_headers.clone(),
                body.map(Bytes::copy_from_slice),
                hop_timeout,
                MAX_SFU_RESPONSE_BYTES,
            )
            .await?;

        if reply.status == StatusCode::TEMPORARY_REDIRECT {
            let loc = reply
                .headers
                .get(http::header::LOCATION)
                .and_then(|v| v.to_str().ok())
                .ok_or_else(|| {
                    SignalError::Transport("SFU 307 redirect missing Location header".into())
                })?;
            let resolved = current_url
                .join(loc)
                .map_err(|_| SignalError::Transport("SFU 307 invalid Location header".into()))?;
            current_url = validate_sfu_url(resolved.as_str())?;
            continue;
        }

        return Ok(CallingHttpReply {
            status: reply.status.as_u16(),
            body: reply.body.to_vec(),
        });
    }

    Err(SignalError::Transport(
        "SFU HTTP request exceeded redirect limit".into(),
    ))
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CreateCallLinkAuthRequestBody {
    create_call_link_credential_request: String,
}

#[derive(Debug, Deserialize)]
struct CreateCallLinkAuthResponseBody {
    credential: String,
}

fn random_32() -> [u8; 32] {
    let mut buf = [0u8; 32];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut buf);
    buf
}

/// Requests and verifies a `CreateCallLinkCredential` from Signal's chat server
/// (`POST /v1/call-link/create-auth?v101=true`) for creating a new call link room.
pub async fn fetch_create_call_link_credential(
    auth_ws: &ChatConnection,
    room_id: &[u8],
    self_aci: Aci,
) -> Result<CreateCallLinkCredential> {
    let server_params = generic_server_public_params()?;
    let ctx = CreateCallLinkCredentialRequestContext::new(room_id, random_32());
    let req_bytes = zkgroup::serialize(&ctx.get_request());
    let req_body = serde_json::to_vec(&CreateCallLinkAuthRequestBody {
        create_call_link_credential_request: BASE64.encode(&req_bytes),
    })
    .map_err(|e| SignalError::Transport(format!("encode create-auth json: {e}")))?;

    let mut headers = HeaderMap::new();
    headers.insert(
        http::header::CONTENT_TYPE,
        HeaderValue::from_static("application/json"),
    );

    let reply = SignalTransport::ws_request(
        auth_ws,
        Method::POST,
        "/v1/call-link/create-auth?v101=true",
        headers,
        Some(Bytes::from(req_body)),
        Duration::from_secs(20),
    )
    .await?
    .ensure_success("/v1/call-link/create-auth")?;

    let parsed: CreateCallLinkAuthResponseBody = serde_json::from_slice(&reply.body)
        .map_err(|e| SignalError::Transport(format!("parse create-auth json: {e}")))?;
    let resp_bytes = BASE64
        .decode(&parsed.credential)
        .map_err(|_| SignalError::Crypto("invalid create call link credential base64"))?;
    let resp: CreateCallLinkCredentialResponse = zkgroup::deserialize(&resp_bytes)
        .map_err(|_| SignalError::Crypto("invalid create call link credential response"))?;

    let now = zkgroup::Timestamp::from_epoch_seconds(
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs()),
    );
    ctx.receive(resp, self_aci, &server_params, now)
        .map_err(|_| SignalError::Crypto("failed to verify create call link credential"))
}

/// Builds a serialized `CreateCallLinkCredentialPresentation` for `CallManager.createCallLink`.
pub fn present_create_call_link_credential(
    credential: &CreateCallLinkCredential,
    room_id: &[u8],
    root_key: &[u8],
    self_aci: Aci,
) -> Result<Vec<u8>> {
    validate_call_link_root_key(root_key)?;
    if room_id.len() != 32 || derive_call_link_room_id(root_key)?.as_slice() != room_id {
        return Err(SignalError::Crypto("call link room id mismatch"));
    }
    let server_params = generic_server_public_params()?;
    let link_params = CallLinkSecretParams::derive_from_root_key(root_key);
    let presentation =
        credential.present(room_id, self_aci, &server_params, &link_params, random_32());
    Ok(zkgroup::serialize(&presentation))
}

/// Verifies a daily `CallLinkAuthCredentialResponse` and builds a serialized
/// `CallLinkAuthCredentialPresentation` for reading, updating, peeking, or joining a call link.
pub fn build_call_link_auth_presentation(
    self_aci: Aci,
    redemption_time_secs: u64,
    root_key: &[u8],
    credential_response: &CallLinkAuthCredentialResponse,
) -> Result<Vec<u8>> {
    validate_call_link_root_key(root_key)?;
    let server_params = generic_server_public_params()?;
    let link_params = CallLinkSecretParams::derive_from_root_key(root_key);
    let redemption_time = zkgroup::Timestamp::from_epoch_seconds(redemption_time_secs);
    let cred = credential_response
        .clone()
        .receive(self_aci, redemption_time, &server_params)
        .map_err(|_| SignalError::Crypto("failed to verify call link auth credential"))?;
    let presentation = cred.present(
        self_aci,
        redemption_time,
        &server_params,
        &link_params,
        random_32(),
    );
    Ok(zkgroup::serialize(&presentation))
}

/// Derives serialized `CallLinkPublicParams` from a call link's root key (V0 16B or V1 21B).
pub fn derive_call_link_public_params(root_key: &[u8]) -> Result<Vec<u8>> {
    validate_call_link_root_key(root_key)?;
    let link_params = CallLinkSecretParams::derive_from_root_key(root_key);
    Ok(zkgroup::serialize(&link_params.get_public_params()))
}

/// Derives the 32-byte RingRTC room ID from a call link root key (matches RingRTC
/// `CallLinkRootKey::derive_room_id`: `HKDF-SHA256(salt=None, ikm=root_key[..16], info=b"20230501-Signal-CallLinkRootKey-RoomId")`).
pub fn derive_call_link_room_id(root_key: &[u8]) -> Result<[u8; 32]> {
    validate_call_link_root_key(root_key)?;
    let mut room_id = [0u8; 32];
    Hkdf::<Sha256>::new(
        None,
        &root_key[..CallLinkSecretParams::ROOT_KEY_MAX_BYTES_FOR_SHO],
    )
    .expand(b"20230501-Signal-CallLinkRootKey-RoomId", &mut room_id)
    .map_err(|_| SignalError::Crypto("room id hkdf failed"))?;
    Ok(room_id)
}

/// Base64-encoded RingRTC room ID matching Signal-Android `CallLinkRoomId.DatabaseSerializer`.
pub fn call_link_room_id_b64(root_key: &[u8]) -> Result<String> {
    Ok(BASE64.encode(derive_call_link_room_id(root_key)?))
}

#[cfg(test)]
mod tests {
    use super::*;
    use zkgroup::generic_server_params::{
        GenericServerSecretParams, GenericServerSecretParamsStandard,
    };

    #[test]
    fn sfu_url_allowlist_accepts_only_https_voip_signal_org() {
        assert!(validate_sfu_url("https://sfu.voip.signal.org/v1/rooms").is_ok());
        assert!(validate_sfu_url("https://us-east.sfu.voip.signal.org:443/join?a=1").is_ok());
        assert!(validate_sfu_url("https://voip.signal.org/").is_ok());

        // Reject plain HTTP, non-443 ports, credentials, suffix-spoofing, IP literals, foreign hosts.
        assert!(validate_sfu_url("http://sfu.voip.signal.org/").is_err());
        assert!(validate_sfu_url("https://sfu.voip.signal.org:8443/").is_err());
        assert!(validate_sfu_url("https://user@sfu.voip.signal.org/").is_err());
        assert!(validate_sfu_url("https://evilvoip.signal.org/").is_err());
        assert!(validate_sfu_url("https://sfu.voip.signal.org.evil.com/").is_err());
        assert!(validate_sfu_url("https://1.2.3.4/").is_err());
        assert!(validate_sfu_url("https://chat.signal.org/").is_err());
        assert!(validate_sfu_url("https://.voip.signal.org/").is_err());
    }

    #[test]
    fn call_link_auth_and_create_credential_zk_roundtrips() {
        let server_secret: GenericServerSecretParams =
            GenericServerSecretParamsStandard::generate([0x11; 32]).into();
        let server_public = server_secret.get_public_params();
        let aci = Aci::from_uuid_bytes([0x22; 16]);
        let root_key = [0x33u8; 16];
        let room_id = [0x44u8; 32];
        let day = zkgroup::Timestamp::from_epoch_seconds(1_765_670_400);

        let link_secret = CallLinkSecretParams::derive_from_root_key(&root_key);
        let link_public = link_secret.get_public_params();

        // Auth credential presentation roundtrip
        let auth_resp =
            CallLinkAuthCredentialResponse::issue_credential(aci, day, &server_secret, [0x55; 32]);
        let auth_cred = auth_resp.receive(aci, day, &server_public).unwrap();
        let auth_pres = auth_cred.present(aci, day, &server_public, &link_secret, [0x66; 32]);
        auth_pres.verify(day, &server_secret, &link_public).unwrap();
        assert_eq!(
            link_secret.decrypt_uid(auth_pres.get_user_id()).unwrap(),
            aci
        );

        // Create credential presentation roundtrip
        let ctx = CreateCallLinkCredentialRequestContext::new(&room_id, [0x77; 32]);
        let create_resp = ctx
            .get_request()
            .issue(aci, day, &server_secret, [0x88; 32]);
        let create_cred = ctx.receive(create_resp, aci, &server_public, day).unwrap();
        let create_pres =
            create_cred.present(&room_id, aci, &server_public, &link_secret, [0x99; 32]);
        create_pres
            .verify(&room_id, day, &server_secret, &link_public)
            .unwrap();
        assert_eq!(
            link_secret.decrypt_uid(create_pres.get_user_id()).unwrap(),
            aci
        );

        // Public params derivation is deterministic and non-empty
        assert_eq!(
            derive_call_link_public_params(&root_key).unwrap(),
            zkgroup::serialize(&link_public)
        );
    }

    #[test]
    fn call_link_root_key_validation_accepts_only_v0_and_v1() {
        let v0 = [0x11u8; 16];
        let mut v1 = [0x22u8; 21];
        v1[16] = 1;
        let mut v1_high_bit = [0x22u8; 21];
        v1_high_bit[16] = 0x81; // (0x81 & 0x7f) == 1
        let mut v1_bad_ver = [0x22u8; 21];
        v1_bad_ver[16] = 2;

        assert!(validate_call_link_root_key(&v0).is_ok());
        assert!(validate_call_link_root_key(&v1).is_ok());
        assert!(validate_call_link_root_key(&v1_high_bit).is_ok());
        assert!(derive_call_link_room_id(&v0).is_ok());
        assert!(derive_call_link_room_id(&v1).is_ok());

        assert!(validate_call_link_root_key(&[]).is_err());
        assert!(validate_call_link_root_key(&[0x11; 15]).is_err());
        assert!(validate_call_link_root_key(&[0x11; 17]).is_err());
        assert!(validate_call_link_root_key(&v1_bad_ver).is_err());
        assert!(validate_call_link_root_key(&[0x11; 25]).is_err());
        assert!(derive_call_link_public_params(&[0x11; 15]).is_err());
        assert!(derive_call_link_room_id(&[0x11; 17]).is_err());
    }
}
