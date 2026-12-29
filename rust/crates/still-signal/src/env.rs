//! Signal production service configuration, trust roots, and ZK public parameters.
//!
//! Mirrors Kotlin `SignalEnvironment.kt` (matching `libsignal v0.110.0`).

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64;
use libsignal_protocol::PublicKey;
use zkgroup::ServerPublicParams;
use zkgroup::generic_server_params::GenericServerPublicParams;

use crate::{Result, SignalError};

pub const USER_AGENT: &str = "Still/0.2.7";
pub const LIBRARIES_UPDATED: &str = "2026-12-27";

pub const CHAT_HTTP_HOST: &str = "chat.signal.org";
pub const STORAGE_HTTP_HOST: &str = "storage.signal.org";
pub const CDN0_HTTP_HOST: &str = "cdn.signal.org";
pub const CDN2_HTTP_HOST: &str = "cdn2.signal.org";
pub const CDN3_HTTP_HOST: &str = "cdn3.signal.org";
pub const SFU_URL: &str = "https://sfu.voip.signal.org";
pub const SFU_HOST_SUFFIX: &str = ".voip.signal.org";

pub const CAPTCHA_URL: &str = "https://signalcaptchas.org/registration/generate.html";

pub fn cdn_host(cdn_number: u32) -> Option<&'static str> {
    match cdn_number {
        0 => Some(CDN0_HTTP_HOST),
        2 => Some(CDN2_HTTP_HOST),
        3 => Some(CDN3_HTTP_HOST),
        _ => None,
    }
}

pub const UNIDENTIFIED_SENDER_TRUST_ROOTS_B64: &[&str] = &[
    "BXu6QIKVz5MA8gstzfOgRQGqyLqOwNKHL6INkv3IHWMF",
    "BUkY0I+9+oPgDCn4+Ac6Iu813yvqkDr/ga8DzLxFxuk6",
];

const ZK_GROUP_SERVER_PUBLIC_PARAMS_B64: &str = "AMhf5ywVwITZMsff/eCyudZx9JDmkkkbV6PInzG4p8x3VqVJSFiMvnvlEKWuRob/1eaIetR31IYeAbm0NdOuHH8Qi+Rexi1wLlpzIo1gstHWBfZzy1+qHRV5A4TqPp15YzBPm0WSggW6PbSn+F4lf57VCnHF7p8SvzAA2ZZJPYJURt8X7bbg+H3i+PEjH9DXItNEqs2sNcug37xZQDLm7X36nOoGPs54XsEGzPdEV+itQNGUFEjY6X9Uv+Acuks7NpyGvCoKxGwgKgE5XyJ+nNKlyHHOLb6N1NuHyBrZrgtY/JYJHRooo5CEqYKBqdFnmbTVGEkCvJKxLnjwKWf+fEPoWeQFj5ObDjcKMZf2Jm2Ae69x+ikU5gBXsRmoF94GXTLfN0/vLt98KDPnxwAQL9j5V1jGOY8jQl6MLxEs56cwXN0dqCnImzVH3TZT1cJ8SW1BRX6qIVxEzjsSGx3yxF3suAilPMqGRp4ffyopjMD1JXiKR2RwLKzizUe5e8XyGOy9fplzhw3jVzTRyUZTRSZKkMLWcQ/gv0E4aONNqs4P+NameAZYOD12qRkxosQQP5uux6B2nRyZ7sAV54DgFyLiRcq1FvwKw2EPQdk4HDoePrO/RNUbyNddnM/mMgj4FW65xCoT1LmjrIjsv/Ggdlx46ueczhMgtBunx1/w8k8V+l8LVZ8gAT6wkU5J+DPQalQguMg12Jzug3q4TbdHiGCmD9EunCwOmsLuLJkz6EcSYXtrlDEnAM+hicw7iergYLLlMXpfTdGxJCWJmP4zqUFeTTmsmhsjGBt7NiEB/9pFFEB3pSbf4iiUukw63Eo8Aqnf4iwob6X1QviCWuc8t0LUlT9vALgh/f2DPVOOmR0RW6bgRvc7DSF20V/omg+YBw==";

const GENERIC_SERVER_PUBLIC_PARAMS_B64: &str = "AeCO67P9mIv1yUHkdeZ9JF789GDbox61GvTqq3S4kYc1ADUWxWHQygU390tv1oRWt9WjkdZlU7mKkifF59ftjE+2ZlMmxns6I+ySiLpR8FEmfu+TGpVp3zYTjNV93obJJTyBCCsSHVETCyQRbKdCyb5TMa6LGrvcZaX0Q/VAavhuNA/m4kSiRMgSnYrUjGhVekdDnF+7xioo4wvFnxjIDh7uJQrYOWD6MloNGX7St5gbysTuQQ7i/HI38b9V8x8mKazuDSXxB//BKGZx/XHkK8cHX+QK1MPxYUVM1/CBI5oW";

/// Decodes Signal's production Sealed Sender trust root public keys.
pub fn unidentified_sender_trust_roots() -> Result<Vec<PublicKey>> {
    UNIDENTIFIED_SENDER_TRUST_ROOTS_B64
        .iter()
        .map(|b64| {
            let bytes = BASE64
                .decode(b64)
                .map_err(|_| SignalError::Config("invalid trust root base64"))?;
            Ok(PublicKey::deserialize(&bytes)?)
        })
        .collect()
}

pub fn zk_group_server_public_params() -> Result<ServerPublicParams> {
    let bytes = BASE64
        .decode(ZK_GROUP_SERVER_PUBLIC_PARAMS_B64)
        .map_err(|_| SignalError::Config("invalid zkgroup params base64"))?;
    zkgroup::deserialize(&bytes).map_err(|_| SignalError::Config("invalid zkgroup server params"))
}

pub fn generic_server_public_params() -> Result<GenericServerPublicParams> {
    let bytes = BASE64
        .decode(GENERIC_SERVER_PUBLIC_PARAMS_B64)
        .map_err(|_| SignalError::Config("invalid generic server params base64"))?;
    GenericServerPublicParams::try_from(bytes.as_slice())
        .map_err(|_| SignalError::Config("invalid generic server params"))
}

/// Serialized `EndorsementPublicKey` derived from Signal's production `ServerPublicParams`
/// (passed to RingRTC `CallManager.createCallLinkCall`).
pub fn endorsement_public_key_bytes() -> Result<Vec<u8>> {
    let params = zk_group_server_public_params()?;
    Ok(zkgroup::serialize(&params.get_endorsement_public_key()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn production_zk_and_generic_params_parse_cleanly() {
        let _zk = zk_group_server_public_params().expect("zkgroup server params");
        let _generic = generic_server_public_params().expect("generic server params");
        let endorsement = endorsement_public_key_bytes().expect("endorsement public key");
        assert!(!endorsement.is_empty());
    }

    #[test]
    fn user_agent_identifies_still_without_signal_android() {
        use libsignal_net::env::UserAgent;
        use libsignal_net::infra::AsHttpHeader as _;

        assert!(USER_AGENT.starts_with("Still/"));
        assert!(!USER_AGENT.contains("Signal-Android"));

        let (_, header_val) = UserAgent::with_libsignal_version(USER_AGENT).as_header();
        let full = header_val.to_str().expect("valid ASCII user-agent");
        assert!(full.starts_with("Still/"));
        assert!(full.contains(" libsignal/"));
        assert!(!full.contains("Signal-Android"));
    }
}
