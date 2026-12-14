//! Link-and-sync message history backup archive crypto & varint frame reader.
//!
//! Exact Rust equivalent of `HistoryArchive` + `Proto` in Kotlin `HistoryImport.kt` and
//! `libsignal-message-backup/src/key.rs`:
//! - HKDF-SHA256 derivation of `(hmac_key, aes_key)` from `(ephemeral_key, aci)`
//! - Constant-time trailing HMAC-SHA256 verification
//! - AES-256-CBC decryption + gzip decompression (pure Rust `flate2`)
//! - Lightweight generic protobuf wire reader (`RawProto`) for backup `Frame` records.

use std::collections::HashMap;
use std::io::{Cursor, Read, Write};
use std::path::Path;

use aes::Aes256;
use aes::cipher::{BlockCipherEncrypt as _, KeyInit as _};
use flate2::Compression;
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use hkdf::Hkdf;
use hmac::{Hmac, Mac as _};
use libsignal_account_keys::BackupKey;
use libsignal_core::Aci;
use libsignal_message_backup::BackupReader;
use libsignal_message_backup::backup::Purpose;
use libsignal_message_backup::frame::FileReaderFactory;
use libsignal_message_backup::key::MessageBackupKey;
use libsignal_message_backup::padding::{MIN_INTERVAL_BYTES, flush_interval, padding_size};
use prost::Message as _;
use sha2::Sha256;
use signal_crypto::{aes_256_cbc_decrypt, aes_256_cbc_encrypt};
use subtle::ConstantTimeEq as _;
use zeroize::Zeroizing;

use crate::proto::backup::{BackupInfo, Frame, frame::Item as FrameItem};
use crate::{Result, SignalError};

type HmacSha256 = Hmac<Sha256>;

const IV_LEN: usize = 16;
const MAC_LEN: usize = 32;
const MAX_FRAME_BYTES: usize = 25 * 1024 * 1024;
const BACKUP_ENC_DST: &[u8] = b"20241007_SIGNAL_BACKUP_ENCRYPT_MESSAGE_BACKUP:";

/// Owned zeroizing byte buffer usable with [`std::io::Cursor`].
pub struct ZeroizingBytes(Zeroizing<Vec<u8>>);

impl AsRef<[u8]> for ZeroizingBytes {
    fn as_ref(&self) -> &[u8] {
        self.0.as_slice()
    }
}

/// Streaming gunzip reader over an HMAC-verified, AES-256-CBC-decrypted Signal backup archive.
pub type VerifiedBackupReader = GzDecoder<Cursor<ZeroizingBytes>>;

/// Derived `(hmac_key, aes_key)` for a link-and-sync message backup archive.
pub struct BackupArchiveSecrets {
    pub hmac_key: Zeroizing<[u8; 32]>,
    pub aes_key: Zeroizing<[u8; 32]>,
}

/// Derives `(hmac_key, aes_key)` matching Signal's `MessageBackupKey::derive(&BackupKey(key), &id, None)`.
pub fn derive_history_backup_secrets(ephemeral_key: [u8; 32], aci: Aci) -> BackupArchiveSecrets {
    let backup_key = BackupKey::<1>(ephemeral_key);
    let backup_id = backup_key.derive_backup_id(&aci);

    let mut full = Zeroizing::new([0u8; 64]);
    let mut info = Vec::with_capacity(BACKUP_ENC_DST.len() + backup_id.0.len());
    info.extend_from_slice(BACKUP_ENC_DST);
    info.extend_from_slice(&backup_id.0);

    Hkdf::<Sha256>::new(None, &backup_key.0)
        .expand(&info, &mut *full)
        .expect("64 bytes valid");

    let mut hmac_key = Zeroizing::new([0u8; 32]);
    let mut aes_key = Zeroizing::new([0u8; 32]);
    hmac_key.copy_from_slice(&full[..32]);
    aes_key.copy_from_slice(&full[32..64]);
    BackupArchiveSecrets { hmac_key, aes_key }
}

/// Verifies trailing HMAC-SHA256 and AES-256-CBC decrypts a Signal backup archive, returning a
/// streaming gzip reader over varint-length-prefixed protobuf frames.
///
/// Uses single-member [`GzDecoder`], which stops cleanly at the gzip trailer and ignores any
/// trailing zero padding appended by Signal's `PaddedGzipOutputStream`.
pub fn open_verified_backup_reader(
    archive: &[u8],
    secrets: &BackupArchiveSecrets,
) -> Result<VerifiedBackupReader> {
    if archive.len() < IV_LEN + MAC_LEN {
        return Err(SignalError::Crypto("backup archive too short"));
    }
    let body_end = archive.len() - MAC_LEN;
    let body = &archive[..body_end];
    let their_mac = &archive[body_end..];

    let mut mac = HmacSha256::new_from_slice(&*secrets.hmac_key).expect("valid key");
    mac.update(body);
    let expected_mac = mac.finalize().into_bytes();
    if their_mac.ct_eq(expected_mac.as_slice()).unwrap_u8() != 1 {
        return Err(SignalError::Crypto("backup archive HMAC check failed"));
    }

    let iv: [u8; IV_LEN] = body[..IV_LEN].try_into().expect("16 bytes");
    let ct = &body[IV_LEN..];
    let gzipped = Zeroizing::new(
        aes_256_cbc_decrypt(ct, &*secrets.aes_key, &iv)
            .map_err(|_| SignalError::Crypto("backup archive AES-CBC decrypt failed"))?,
    );

    Ok(GzDecoder::new(Cursor::new(ZeroizingBytes(gzipped))))
}

/// Verifies trailing HMAC-SHA256, AES-256-CBC decrypts, and gunzips a Signal backup archive
/// into a stream of varint-length-prefixed protobuf records.
pub fn verify_and_decompress_backup(
    archive: &[u8],
    secrets: &BackupArchiveSecrets,
) -> Result<Zeroizing<Vec<u8>>> {
    let mut decoder = open_verified_backup_reader(archive, secrets)?;
    let mut plain = Zeroizing::new(Vec::new());
    decoder
        .read_to_end(&mut plain)
        .map_err(|_| SignalError::Crypto("backup archive gzip decode failed"))?;
    Ok(plain)
}

/// Encrypts a sequence of raw protobuf frames into Signal's backup archive format (for tests).
pub fn encrypt_backup_frames(
    frames: &[Vec<u8>],
    secrets: &BackupArchiveSecrets,
) -> Result<Vec<u8>> {
    let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
    for frame in frames {
        write_varint(&mut encoder, frame.len() as u64)
            .map_err(|_| SignalError::Crypto("write backup varint failed"))?;
        encoder
            .write_all(frame)
            .map_err(|_| SignalError::Crypto("write backup frame failed"))?;
    }
    let gzipped = encoder
        .finish()
        .map_err(|_| SignalError::Crypto("finish backup gzip failed"))?;

    let mut iv = [0u8; IV_LEN];
    rand::RngCore::fill_bytes(&mut rand::rng(), &mut iv);
    let ct = aes_256_cbc_encrypt(&gzipped, &*secrets.aes_key, &iv)
        .map_err(|_| SignalError::Crypto("backup AES-CBC encrypt failed"))?;

    let mut out = Vec::with_capacity(IV_LEN + ct.len() + MAC_LEN);
    out.extend_from_slice(&iv);
    out.extend_from_slice(&ct);

    let mut mac = HmacSha256::new_from_slice(&*secrets.hmac_key).expect("valid key");
    mac.update(&out);
    out.extend_from_slice(&mac.finalize().into_bytes());
    Ok(out)
}

/// Streaming AES-256-CBC + HMAC-SHA256 writer producing `IV (16) || CT || HMAC (32)`.
struct StreamingCbcHmacWriter<W: Write> {
    inner: W,
    cipher: Aes256,
    mac: HmacSha256,
    prev_block: [u8; IV_LEN],
    pending: [u8; IV_LEN],
    pending_len: usize,
    plaintext_bytes_written: u64,
    ciphertext_bytes_written: u64,
}

impl<W: Write> StreamingCbcHmacWriter<W> {
    fn new(mut inner: W, secrets: &BackupArchiveSecrets) -> std::io::Result<Self> {
        let mut iv = [0u8; IV_LEN];
        rand::RngCore::fill_bytes(&mut rand::rng(), &mut iv);
        inner.write_all(&iv)?;

        let mut mac = HmacSha256::new_from_slice(&*secrets.hmac_key).expect("valid key");
        mac.update(&iv);
        let cipher = Aes256::new_from_slice(&*secrets.aes_key).expect("valid key");

        Ok(Self {
            inner,
            cipher,
            mac,
            prev_block: iv,
            pending: [0u8; IV_LEN],
            pending_len: 0,
            plaintext_bytes_written: 0,
            ciphertext_bytes_written: IV_LEN as u64,
        })
    }

    fn encrypt_block(&mut self, block_bytes: &[u8; IV_LEN]) -> std::io::Result<()> {
        let mut block = aes::Block::from(*block_bytes);
        for (b, prev) in block.iter_mut().zip(self.prev_block.iter()) {
            *b ^= *prev;
        }
        self.cipher.encrypt_block(&mut block);
        let encrypted: [u8; IV_LEN] = block.into();
        self.prev_block = encrypted;
        self.mac.update(&encrypted);
        self.inner.write_all(&encrypted)?;
        self.ciphertext_bytes_written += IV_LEN as u64;
        Ok(())
    }

    fn finish(mut self) -> std::io::Result<u64> {
        let pad = (IV_LEN - self.pending_len) as u8;
        for b in &mut self.pending[self.pending_len..] {
            *b = pad;
        }
        let final_block = self.pending;
        self.encrypt_block(&final_block)?;

        let tag = self.mac.finalize().into_bytes();
        self.inner.write_all(&tag)?;
        self.inner.flush()?;
        Ok(self.ciphertext_bytes_written + MAC_LEN as u64)
    }
}

impl<W: Write> Write for StreamingCbcHmacWriter<W> {
    fn write(&mut self, mut buf: &[u8]) -> std::io::Result<usize> {
        let total = buf.len();
        self.plaintext_bytes_written += total as u64;

        if self.pending_len > 0 {
            let take = (IV_LEN - self.pending_len).min(buf.len());
            self.pending[self.pending_len..self.pending_len + take].copy_from_slice(&buf[..take]);
            self.pending_len += take;
            buf = &buf[take..];
            if self.pending_len == IV_LEN {
                let block = self.pending;
                self.pending_len = 0;
                self.encrypt_block(&block)?;
            }
        }

        while buf.len() >= IV_LEN {
            let block: [u8; IV_LEN] = buf[..IV_LEN].try_into().expect("16 bytes");
            self.encrypt_block(&block)?;
            buf = &buf[IV_LEN..];
        }

        if !buf.is_empty() {
            self.pending[..buf.len()].copy_from_slice(buf);
            self.pending_len = buf.len();
        }

        Ok(total)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.inner.flush()
    }
}

/// Streaming Signal Link-and-Sync backup archive writer (`BackupInfo` + `Frame`s).
///
/// Mirrors Signal-Android's `EncryptedBackupWriter.createForLocalOrLinking` +
/// `PaddedGzipOutputStream`: varint-length-prefixed protobuf frames -> DEFLATE block-flushed
/// gzip stream -> randomized trailing zero padding (`>= 64 KiB`) -> AES-256-CBC -> HMAC-SHA256.
pub struct BackupArchiveWriter<W: Write> {
    encoder: GzEncoder<StreamingCbcHmacWriter<W>>,
    in_chat_item_region: bool,
    region_uncompressed_bytes: u64,
    current_block_uncompressed_bytes: u64,
    max_chat_block_bytes: u64,
}

impl<W: Write> BackupArchiveWriter<W> {
    pub fn new(writer: W, secrets: &BackupArchiveSecrets) -> Result<Self> {
        let crypto_writer = StreamingCbcHmacWriter::new(writer, secrets)
            .map_err(|e| SignalError::Transport(format!("init backup writer: {e}")))?;
        let encoder = GzEncoder::new(crypto_writer, Compression::default());
        Ok(Self {
            encoder,
            in_chat_item_region: false,
            region_uncompressed_bytes: 0,
            current_block_uncompressed_bytes: 0,
            max_chat_block_bytes: MIN_INTERVAL_BYTES,
        })
    }

    fn write_record_bytes(&mut self, bytes: &[u8]) -> Result<u64> {
        let mut len_buf = [0u8; 10];
        let mut cursor = Cursor::new(&mut len_buf[..]);
        write_varint(&mut cursor, bytes.len() as u64)
            .map_err(|e| SignalError::Transport(format!("write backup varint: {e}")))?;
        let header_len = cursor.position() as usize;
        self.encoder
            .write_all(&len_buf[..header_len])
            .and_then(|()| self.encoder.write_all(bytes))
            .map_err(|e| SignalError::Transport(format!("write backup record: {e}")))?;
        Ok((header_len + bytes.len()) as u64)
    }

    fn flush_deflate_block(&mut self) -> Result<()> {
        self.encoder
            .flush()
            .map_err(|e| SignalError::Transport(format!("flush backup block: {e}")))?;
        if self.in_chat_item_region {
            self.max_chat_block_bytes = self
                .max_chat_block_bytes
                .max(self.current_block_uncompressed_bytes);
        }
        self.current_block_uncompressed_bytes = 0;
        Ok(())
    }

    /// Writes the leading `BackupInfo` header and terminates its DEFLATE block.
    pub fn write_backup_info(&mut self, info: &BackupInfo) -> Result<()> {
        let encoded = info.encode_to_vec();
        self.write_record_bytes(&encoded)?;
        self.flush_deflate_block()
    }

    /// Writes a single `Frame`, ending DEFLATE blocks around `AccountData`/`Recipient`
    /// and periodically during the `ChatItem` region.
    pub fn write_frame(&mut self, frame: &Frame) -> Result<()> {
        let is_chat_item = matches!(frame.item, Some(FrameItem::ChatItem(_)));
        let is_isolated_header = matches!(
            frame.item,
            Some(FrameItem::Account(_) | FrameItem::Recipient(_))
        );

        if is_chat_item && !self.in_chat_item_region {
            self.flush_deflate_block()?;
            self.in_chat_item_region = true;
            self.region_uncompressed_bytes = 0;
            self.current_block_uncompressed_bytes = 0;
        }

        let encoded = frame.encode_to_vec();
        let written = self.write_record_bytes(&encoded)?;

        if self.in_chat_item_region {
            self.region_uncompressed_bytes += written;
            self.current_block_uncompressed_bytes += written;
            let interval = flush_interval(self.region_uncompressed_bytes, None);
            if self.current_block_uncompressed_bytes >= interval {
                self.flush_deflate_block()?;
            }
        } else if is_isolated_header {
            self.flush_deflate_block()?;
        }

        Ok(())
    }

    /// Finalizes gzip, appends Signal's randomized zero padding, finalizes AES-256-CBC + HMAC-SHA256,
    /// and returns total encrypted bytes written.
    pub fn finish(mut self) -> Result<u64> {
        if self.in_chat_item_region {
            self.max_chat_block_bytes = self
                .max_chat_block_bytes
                .max(self.current_block_uncompressed_bytes);
        }
        let mut crypto_writer = self
            .encoder
            .finish()
            .map_err(|e| SignalError::Transport(format!("finish backup gzip: {e}")))?;

        let compressed_len = crypto_writer.plaintext_bytes_written;
        let pad_len = padding_size(self.max_chat_block_bytes, compressed_len, &mut rand::rng());
        const ZERO_CHUNK: [u8; 8192] = [0u8; 8192];
        let mut remaining = pad_len;
        while remaining > 0 {
            let chunk = (remaining as usize).min(ZERO_CHUNK.len());
            crypto_writer
                .write_all(&ZERO_CHUNK[..chunk])
                .map_err(|e| SignalError::Transport(format!("write backup padding: {e}")))?;
            remaining -= chunk as u64;
        }

        crypto_writer
            .finish()
            .map_err(|e| SignalError::Transport(format!("finish backup encryption: {e}")))
    }
}

/// Validates an encrypted Link-and-Sync backup archive file using Signal's official
/// `libsignal-message-backup` validator (`Purpose::DeviceTransfer`).
pub async fn validate_backup_archive_file(
    path: &Path,
    ephemeral_key: [u8; 32],
    aci: Aci,
) -> Result<()> {
    let backup_key = BackupKey::<1>(ephemeral_key);
    let backup_id = backup_key.derive_backup_id(&aci);
    let key = MessageBackupKey::derive(&backup_key, &backup_id, None);
    let factory = FileReaderFactory { path };

    let reader = BackupReader::new_encrypted_compressed(&key, factory, Purpose::DeviceTransfer)
        .await
        .map_err(|e| {
            SignalError::Transport(format!("backup header/hmac validation failed: {e}"))
        })?;
    let read_result = reader.validate_all().await;
    if !read_result.found_unknown_fields.is_empty() {
        return Err(SignalError::Transport(format!(
            "backup validation found {} unknown field(s): {}",
            read_result.found_unknown_fields.len(),
            read_result.found_unknown_fields[0]
        )));
    }
    read_result
        .result
        .map_err(|e| SignalError::Transport(format!("backup validation failed: {e}")))
}

fn write_varint(w: &mut impl std::io::Write, mut v: u64) -> std::io::Result<()> {
    loop {
        let mut byte = (v & 0x7f) as u8;
        v >>= 7;
        if v != 0 {
            byte |= 0x80;
        }
        w.write_all(&[byte])?;
        if v == 0 {
            return Ok(());
        }
    }
}

/// Reads the next varint-length-prefixed frame from a decompressed backup stream.
pub fn read_next_backup_frame<R: Read>(reader: &mut R) -> Result<Option<Vec<u8>>> {
    let mut len: usize = 0;
    let mut shift: u32 = 0;
    let mut byte = [0u8; 1];
    loop {
        let n = reader
            .read(&mut byte)
            .map_err(|_| SignalError::Crypto("backup stream io error"))?;
        if n == 0 {
            return if shift == 0 {
                Ok(None)
            } else {
                Err(SignalError::Crypto("unexpected EOF in backup varint"))
            };
        }
        let b = byte[0];
        if shift >= 28 {
            return Err(SignalError::Crypto("backup frame length overflow"));
        }
        len |= ((b & 0x7f) as usize) << shift;
        if b & 0x80 == 0 {
            break;
        }
        shift += 7;
    }
    if len > MAX_FRAME_BYTES {
        return Err(SignalError::Crypto("backup frame exceeds maximum size"));
    }
    let mut buf = vec![0u8; len];
    reader
        .read_exact(&mut buf)
        .map_err(|_| SignalError::Crypto("truncated backup frame"))?;
    Ok(Some(buf))
}

/// Minimal schema-less protobuf wire reader (exact Rust port of `Proto` in `HistoryImport.kt`).
#[derive(Debug, Clone)]
pub struct RawProto {
    fields: HashMap<u32, Vec<WireVal>>,
}

#[derive(Debug, Clone)]
enum WireVal {
    Varint(u64),
    Bytes(Vec<u8>),
    Fixed,
}

impl RawProto {
    pub fn parse(bytes: &[u8]) -> Result<Self> {
        let mut fields: HashMap<u32, Vec<WireVal>> = HashMap::new();
        let mut at = 0usize;

        let read_varint = |at: &mut usize| -> Result<u64> {
            let mut result = 0u64;
            let mut shift = 0u32;
            loop {
                if *at >= bytes.len() || shift >= 64 {
                    return Err(SignalError::Crypto("truncated protobuf varint"));
                }
                let b = bytes[*at];
                *at += 1;
                result |= ((b & 0x7f) as u64) << shift;
                if b & 0x80 == 0 {
                    return Ok(result);
                }
                shift += 7;
            }
        };

        while at < bytes.len() {
            let tag = read_varint(&mut at)?;
            let number = (tag >> 3) as u32;
            let wire_type = (tag & 7) as u8;
            let val = match wire_type {
                0 => WireVal::Varint(read_varint(&mut at)?),
                1 => {
                    if at + 8 > bytes.len() {
                        return Err(SignalError::Crypto("truncated fixed64"));
                    }
                    at += 8;
                    WireVal::Fixed
                }
                2 => {
                    let len = read_varint(&mut at)? as usize;
                    if at.checked_add(len).is_none_or(|end| end > bytes.len()) {
                        return Err(SignalError::Crypto("truncated length-delimited field"));
                    }
                    let slice = bytes[at..at + len].to_vec();
                    at += len;
                    WireVal::Bytes(slice)
                }
                5 => {
                    if at + 4 > bytes.len() {
                        return Err(SignalError::Crypto("truncated fixed32"));
                    }
                    at += 4;
                    WireVal::Fixed
                }
                _ => return Err(SignalError::Crypto("unsupported protobuf wire type")),
            };
            fields.entry(number).or_default().push(val);
        }

        Ok(Self { fields })
    }

    pub fn has(&self, field: u32) -> bool {
        self.fields.contains_key(&field)
    }

    pub fn u64(&self, field: u32) -> Option<u64> {
        self.fields.get(&field)?.last().and_then(|v| match v {
            WireVal::Varint(n) => Some(*n),
            _ => None,
        })
    }

    pub fn i64(&self, field: u32) -> Option<i64> {
        self.u64(field).map(|v| v as i64)
    }

    pub fn bytes(&self, field: u32) -> Option<&[u8]> {
        self.fields.get(&field)?.last().and_then(|v| match v {
            WireVal::Bytes(b) => Some(b.as_slice()),
            _ => None,
        })
    }

    pub fn string(&self, field: u32) -> Option<String> {
        let b = self.bytes(field)?;
        std::str::from_utf8(b).ok().map(ToOwned::to_owned)
    }

    pub fn message(&self, field: u32) -> Option<RawProto> {
        let b = self.bytes(field)?;
        RawProto::parse(b).ok()
    }

    pub fn messages(&self, field: u32) -> Vec<RawProto> {
        self.fields
            .get(&field)
            .map(|vals| {
                vals.iter()
                    .filter_map(|v| match v {
                        WireVal::Bytes(b) => RawProto::parse(b).ok(),
                        _ => None,
                    })
                    .collect()
            })
            .unwrap_or_default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn backup_archive_crypto_and_raw_proto_roundtrip() {
        let aci = Aci::from_uuid_bytes([0x42; 16]);
        let secrets = derive_history_backup_secrets([0x7A; 32], aci);

        // Simple protobuf: field 1 varint = 123, field 2 string = "hello"
        let frame1 = vec![0x08, 123, 0x12, 5, b'h', b'e', b'l', b'l', b'o'];
        let frame2 = vec![0x08, 42];
        let encrypted = encrypt_backup_frames(&[frame1.clone(), frame2.clone()], &secrets).unwrap();

        let plain = verify_and_decompress_backup(&encrypted, &secrets).unwrap();
        let mut cursor = Cursor::new(plain.as_slice());
        let f1 = read_next_backup_frame(&mut cursor).unwrap().unwrap();
        let f2 = read_next_backup_frame(&mut cursor).unwrap().unwrap();
        assert!(read_next_backup_frame(&mut cursor).unwrap().is_none());
        assert_eq!(f1, frame1);
        assert_eq!(f2, frame2);

        let parsed = RawProto::parse(&f1).unwrap();
        assert_eq!(parsed.u64(1), Some(123));
        assert_eq!(parsed.string(2).as_deref(), Some("hello"));

        // Tampering rejected by HMAC check.
        let mut tampered = encrypted;
        tampered[20] ^= 0x80;
        assert!(verify_and_decompress_backup(&tampered, &secrets).is_err());
    }

    #[test]
    fn padded_full_flush_backup_archive_streams_cleanly() {
        use flate2::Compression;
        use flate2::write::GzEncoder;
        use std::io::Write as _;

        let aci = Aci::from_uuid_bytes([0x55; 16]);
        let secrets = derive_history_backup_secrets([0x3C; 32], aci);
        let frame1 = vec![0x08, 1];
        let frame2 = vec![0x08, 2, 0x12, 4, b't', b'e', b's', b't'];
        let frame3 = vec![0x08, 3, 0x12, 2, b'o', b'k'];

        // Mimic Signal-Android PaddedGzipOutputStream: flushed blocks + trailing zero padding.
        let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
        for frame in [&frame1, &frame2, &frame3] {
            write_varint(&mut encoder, frame.len() as u64).unwrap();
            encoder.write_all(frame).unwrap();
            encoder.flush().unwrap();
        }
        let mut gzipped = encoder.finish().unwrap();
        gzipped.extend_from_slice(&[0u8; 4096]);

        let iv = [0xABu8; IV_LEN];
        let ct = aes_256_cbc_encrypt(&gzipped, &*secrets.aes_key, &iv).unwrap();
        let mut archive = Vec::with_capacity(IV_LEN + ct.len() + MAC_LEN);
        archive.extend_from_slice(&iv);
        archive.extend_from_slice(&ct);
        let mut mac = HmacSha256::new_from_slice(&*secrets.hmac_key).unwrap();
        mac.update(&archive);
        archive.extend_from_slice(&mac.finalize().into_bytes());

        let mut reader = open_verified_backup_reader(&archive, &secrets).unwrap();
        assert_eq!(read_next_backup_frame(&mut reader).unwrap(), Some(frame1));
        assert_eq!(read_next_backup_frame(&mut reader).unwrap(), Some(frame2));
        assert_eq!(read_next_backup_frame(&mut reader).unwrap(), Some(frame3));
        assert_eq!(read_next_backup_frame(&mut reader).unwrap(), None);
    }

    #[test]
    fn matches_libsignal_message_backup_key_test_vector() {
        // Known vector from libsignal/rust/message-backup/src/key.rs (`message_backup_key_legacy`).
        let aep: libsignal_account_keys::AccountEntropyPool =
            "dtjs858asj6tv0jzsqrsmj0ubp335pisj98e9ssnss8myoc08drhtcktyawvx45l"
                .parse()
                .unwrap();
        let backup_key = BackupKey::derive_from_account_entropy_pool(&aep);
        let aci_bytes: [u8; 16] = hex::decode("659aa5f4a28dfcc11ea1b997537a3d95")
            .unwrap()
            .try_into()
            .unwrap();
        let aci = Aci::from_uuid_bytes(aci_bytes);

        let secrets = derive_history_backup_secrets(backup_key.0, aci);
        assert_eq!(
            hex::encode(*secrets.hmac_key),
            "f425e22a607c529717e1e1b29f9fe139f9d1c7e7d01e371c7753c544a3026649"
        );
        assert_eq!(
            hex::encode(*secrets.aes_key),
            "e143f4ad5668d8bfed2f88562f0693f53bda2c0e55c9d71730f30e24695fd6df"
        );
    }

    #[tokio::test]
    async fn streaming_writer_passes_official_libsignal_message_backup_validator() {
        use crate::proto::backup::{
            AccountData, BackupInfo, Frame, Recipient, Self_, account_data, frame, recipient,
        };

        let aci = Aci::from_uuid_bytes([0x24; 16]);
        let ephemeral_key = [0x99u8; 32];
        let secrets = derive_history_backup_secrets(ephemeral_key, aci);

        let mut suffix = [0u8; 8];
        rand::RngCore::fill_bytes(&mut rand::rng(), &mut suffix);
        let path = std::env::temp_dir().join(format!(
            "still_backup_writer_test_{}.bin",
            hex::encode(suffix)
        ));
        let file = std::fs::File::create(&path).unwrap();
        let mut writer = BackupArchiveWriter::new(file, &secrets).unwrap();

        writer
            .write_backup_info(&BackupInfo {
                version: 1,
                backup_time_ms: 1_760_000_000_000,
                media_root_backup_key: vec![0x33u8; 32],
                current_app_version: "Still/0.2.4".into(),
                first_app_version: "Still/0.2.4".into(),
                debug_info: Vec::new(),
            })
            .unwrap();

        writer
            .write_frame(&Frame {
                item: Some(frame::Item::Account(AccountData {
                    profile_key: vec![0x11u8; 32],
                    given_name: "Alice".into(),
                    account_settings: Some(account_data::AccountSettings {
                        read_receipts: true,
                        phone_number_sharing_mode: account_data::PhoneNumberSharingMode::Nobody
                            as i32,
                        default_sent_media_quality: account_data::SentMediaQuality::Standard as i32,
                        app_theme: account_data::AppTheme::System as i32,
                        calls_use_less_data_setting: account_data::CallsUseLessDataSetting::Never
                            as i32,
                        unread_badge_type:
                            account_data::account_settings::UnreadBadgeType::UnreadMessages as i32,
                        ..Default::default()
                    }),
                    ..Default::default()
                })),
            })
            .unwrap();

        writer
            .write_frame(&Frame {
                item: Some(frame::Item::Recipient(Recipient {
                    id: 1,
                    destination: Some(recipient::Destination::Self_(Self_::default())),
                })),
            })
            .unwrap();

        let total_bytes = writer.finish().unwrap();
        assert!(
            total_bytes >= 64 * 1024,
            "expected >= 64 KiB padded archive"
        );

        // Must pass Signal's official libsignal-message-backup validator!
        validate_backup_archive_file(&path, ephemeral_key, aci)
            .await
            .expect("valid archive must pass official libsignal validator");

        // Must also round-trip through Still's own reader cleanly.
        let raw = std::fs::read(&path).unwrap();
        let mut reader = open_verified_backup_reader(&raw, &secrets).unwrap();
        assert!(read_next_backup_frame(&mut reader).unwrap().is_some()); // BackupInfo
        assert!(read_next_backup_frame(&mut reader).unwrap().is_some()); // AccountData
        assert!(read_next_backup_frame(&mut reader).unwrap().is_some()); // Self Recipient
        assert!(read_next_backup_frame(&mut reader).unwrap().is_none());

        let _ = std::fs::remove_file(&path);
    }
}
