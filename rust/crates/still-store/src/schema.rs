//! Exact SQLite schema matching Still's Room v12 database
//! (`signal-bridge/schemas/com.kongeskog.still.bridge.db.StillDatabase/12.json`).
//!
//! Opening a freshly created encrypted database creates all 17 tables + indices and sets
//! `PRAGMA user_version = 12`. Opening an existing v12 database (e.g., migrated from Room
//! on the Kompakt) preserves every row and never drops or recreates tables.

use rusqlite::Connection;

use crate::{Result, StoreError};

/// Current schema version (v12 Room base + v13 additive `call_link` table).
pub const SCHEMA_VERSION: i32 = 13;

/// Previous schema version supported for non-destructive automatic upgrade.
pub const SCHEMA_VERSION_V12: i32 = 12;

/// Room's v12 schema identity hash (kept intact so migrated Room DBs remain compatible).
pub const ROOM_V12_IDENTITY_HASH: &str = "3ec5b61c9e77d1e87a3572228d4a950e";

const CREATE_V12_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS `key_value` (
    `key` TEXT NOT NULL,
    `value` TEXT NOT NULL,
    PRIMARY KEY(`key`)
);

CREATE TABLE IF NOT EXISTS `identity` (
    `account` INTEGER NOT NULL,
    `address` TEXT NOT NULL,
    `identityKey` BLOB NOT NULL,
    `addedAt` INTEGER NOT NULL,
    `trust` INTEGER NOT NULL,
    PRIMARY KEY(`account`, `address`)
);

CREATE TABLE IF NOT EXISTS `session` (
    `account` INTEGER NOT NULL,
    `address` TEXT NOT NULL,
    `deviceId` INTEGER NOT NULL,
    `record` BLOB NOT NULL,
    PRIMARY KEY(`account`, `address`, `deviceId`)
);

CREATE TABLE IF NOT EXISTS `prekey` (
    `account` INTEGER NOT NULL,
    `id` INTEGER NOT NULL,
    `record` BLOB NOT NULL,
    `staleAt` INTEGER,
    PRIMARY KEY(`account`, `id`)
);

CREATE TABLE IF NOT EXISTS `signed_prekey` (
    `account` INTEGER NOT NULL,
    `id` INTEGER NOT NULL,
    `record` BLOB NOT NULL,
    `timestamp` INTEGER NOT NULL,
    PRIMARY KEY(`account`, `id`)
);

CREATE TABLE IF NOT EXISTS `kyber_prekey` (
    `account` INTEGER NOT NULL,
    `id` INTEGER NOT NULL,
    `record` BLOB NOT NULL,
    `timestamp` INTEGER NOT NULL,
    `lastResort` INTEGER NOT NULL,
    `staleAt` INTEGER,
    PRIMARY KEY(`account`, `id`)
);

CREATE TABLE IF NOT EXISTS `sender_key` (
    `address` TEXT NOT NULL,
    `deviceId` INTEGER NOT NULL,
    `distributionId` TEXT NOT NULL,
    `record` BLOB NOT NULL,
    `createdAt` INTEGER NOT NULL,
    PRIMARY KEY(`address`, `deviceId`, `distributionId`)
);

CREATE TABLE IF NOT EXISTS `sender_key_shared` (
    `distributionId` TEXT NOT NULL,
    `address` TEXT NOT NULL,
    `deviceId` INTEGER NOT NULL,
    PRIMARY KEY(`distributionId`, `address`, `deviceId`)
);

CREATE TABLE IF NOT EXISTS `kyber_used` (
    `account` INTEGER NOT NULL,
    `kyberId` INTEGER NOT NULL,
    `signedPreKeyId` INTEGER NOT NULL,
    `baseKey` BLOB NOT NULL,
    PRIMARY KEY(`account`, `kyberId`, `signedPreKeyId`, `baseKey`)
);

CREATE TABLE IF NOT EXISTS `envelope_cache` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `envelope` BLOB NOT NULL,
    `serverDeliveredTimestamp` INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS `recipient` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `aci` TEXT,
    `pni` TEXT,
    `e164` TEXT,
    `name` TEXT,
    `profileKey` BLOB,
    `profileName` TEXT,
    `profileFetchedAt` INTEGER NOT NULL,
    `expireTimerVersion` INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS `index_recipient_aci` ON `recipient` (`aci`);

CREATE TABLE IF NOT EXISTS `thread` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `recipientId` INTEGER,
    `groupId` TEXT,
    `groupMasterKey` BLOB,
    `title` TEXT,
    `lastMessageAt` INTEGER NOT NULL,
    `snippet` TEXT,
    `unread` INTEGER NOT NULL,
    `expireTimer` INTEGER NOT NULL,
    `groupRevision` INTEGER NOT NULL,
    `canEdit` INTEGER NOT NULL,
    `muted` INTEGER NOT NULL,
    `pinned` INTEGER NOT NULL,
    `blocked` INTEGER NOT NULL,
    `archived` INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS `index_thread_recipientId` ON `thread` (`recipientId`);
CREATE UNIQUE INDEX IF NOT EXISTS `index_thread_groupId` ON `thread` (`groupId`);

CREATE TABLE IF NOT EXISTS `message` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `threadId` INTEGER NOT NULL,
    `senderId` INTEGER,
    `sentAt` INTEGER NOT NULL,
    `receivedAt` INTEGER NOT NULL,
    `body` TEXT,
    `attachmentCount` INTEGER NOT NULL,
    `status` INTEGER NOT NULL,
    `expiresIn` INTEGER NOT NULL,
    `expireStartedAt` INTEGER,
    `unread` INTEGER NOT NULL,
    `quoteText` TEXT,
    `quoteAuthorId` INTEGER,
    `edited` INTEGER NOT NULL,
    `quoteSentAt` INTEGER,
    `kind` INTEGER NOT NULL,
    `revisionAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_message_threadId_sentAt` ON `message` (`threadId`, `sentAt`);
CREATE INDEX IF NOT EXISTS `index_message_sentAt` ON `message` (`sentAt`);

CREATE TABLE IF NOT EXISTS `group_member` (
    `threadId` INTEGER NOT NULL,
    `recipientId` INTEGER NOT NULL,
    PRIMARY KEY(`threadId`, `recipientId`)
);

CREATE TABLE IF NOT EXISTS `reaction` (
    `messageId` INTEGER NOT NULL,
    `reactorId` INTEGER NOT NULL,
    `emoji` TEXT NOT NULL,
    PRIMARY KEY(`messageId`, `reactorId`)
);

CREATE TABLE IF NOT EXISTS `attachment` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `messageId` INTEGER NOT NULL,
    `pointer` BLOB,
    `contentType` TEXT NOT NULL,
    `fileName` TEXT,
    `size` INTEGER NOT NULL,
    `voiceNote` INTEGER NOT NULL,
    `localPath` TEXT
);
CREATE INDEX IF NOT EXISTS `index_attachment_messageId` ON `attachment` (`messageId`);

CREATE TABLE IF NOT EXISTS `send_log` (
    `recipientAci` TEXT NOT NULL,
    `sentAt` INTEGER NOT NULL,
    `content` BLOB NOT NULL,
    `groupId` BLOB,
    `createdAt` INTEGER NOT NULL,
    PRIMARY KEY(`recipientAci`, `sentAt`)
);

CREATE TABLE IF NOT EXISTS room_master_table (
    id INTEGER PRIMARY KEY,
    identity_hash TEXT
);
"#;

const CREATE_V13_CALL_LINK_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS `call_link` (
    `roomId` TEXT NOT NULL PRIMARY KEY,
    `rootKey` BLOB NOT NULL,
    `adminPasskey` BLOB,
    `name` TEXT NOT NULL DEFAULT '',
    `requireApproval` INTEGER NOT NULL DEFAULT 1,
    `revoked` INTEGER NOT NULL DEFAULT 0,
    `createdAt` INTEGER NOT NULL
);
"#;

/// Tables added after v12: conversations marked unread, and pins, flags, and call link
/// changes made here that the account does not know yet. Creating them needs no version
/// change, so an older Still can still open the database.
const CREATE_ADDED_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS `pending_pin` (
    `threadId` INTEGER PRIMARY KEY NOT NULL,
    `pinned` INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS `marked_unread` (
    `threadId` INTEGER PRIMARY KEY NOT NULL
);

CREATE TABLE IF NOT EXISTS `pending_flag` (
    `threadId` INTEGER NOT NULL,
    `flag` INTEGER NOT NULL,
    `value` INTEGER NOT NULL,
    PRIMARY KEY(`threadId`, `flag`)
);

CREATE TABLE IF NOT EXISTS `pending_call_link` (
    `roomId` TEXT PRIMARY KEY NOT NULL,
    `deletedAtMs` INTEGER NOT NULL
);
"#;

/// All 17 application tables present in Still Room schema v12.
pub const V12_TABLES: &[&str] = &[
    "key_value",
    "identity",
    "session",
    "prekey",
    "signed_prekey",
    "kyber_prekey",
    "sender_key",
    "sender_key_shared",
    "kyber_used",
    "envelope_cache",
    "recipient",
    "thread",
    "message",
    "group_member",
    "reaction",
    "attachment",
    "send_log",
];

/// Initializes a brand-new database at v13, upgrades an existing v12 database additively
/// (creating `call_link` without touching any v12 table), or validates an existing v13 database.
///
/// Refuses to silently touch an unrecognized older (1..11) or newer (>13) schema version
/// so an unmigrated production database can never be corrupted.
pub fn ensure_schema(conn: &Connection) -> Result<()> {
    let current: i32 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    match current {
        0 => {
            let tx = conn.unchecked_transaction()?;
            tx.execute_batch(CREATE_V12_SQL)?;
            tx.execute_batch(CREATE_V13_CALL_LINK_SQL)?;
            tx.execute(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, ?1)",
                [ROOM_V12_IDENTITY_HASH],
            )?;
            tx.execute_batch(&format!("PRAGMA user_version = {SCHEMA_VERSION};"))?;
            tx.commit()?;
        }
        SCHEMA_VERSION_V12 => {
            let tx = conn.unchecked_transaction()?;
            verify_tables_exist(&tx, SCHEMA_VERSION_V12, V12_TABLES)?;
            tx.execute_batch(CREATE_V13_CALL_LINK_SQL)?;
            tx.execute_batch(&format!("PRAGMA user_version = {SCHEMA_VERSION};"))?;
            tx.commit()?;
        }
        SCHEMA_VERSION => {
            verify_tables_exist(conn, SCHEMA_VERSION, V12_TABLES)?;
            verify_tables_exist(conn, SCHEMA_VERSION, &["call_link"])?;
        }
        other => {
            return Err(StoreError::Schema(format!(
                "unsupported database schema version {other} (expected 0, {SCHEMA_VERSION_V12}, or {SCHEMA_VERSION})"
            )));
        }
    }
    conn.execute_batch(CREATE_ADDED_SQL)?;
    Ok(())
}

fn verify_tables_exist(conn: &Connection, version: i32, tables: &[&str]) -> Result<()> {
    for table in tables {
        let exists: i64 = conn.query_row(
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?1",
            [table],
            |r| r.get(0),
        )?;
        if exists == 0 {
            return Err(StoreError::Schema(format!(
                "schema v{version} database is missing table `{table}`"
            )));
        }
    }
    Ok(())
}

/// Initializes a legacy Room v12 schema (for migration testing only).
#[cfg(test)]
pub(crate) fn init_legacy_v12_schema_for_test(conn: &Connection) -> Result<()> {
    conn.execute_batch(CREATE_V12_SQL)?;
    conn.execute(
        "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, ?1)",
        [ROOM_V12_IDENTITY_HASH],
    )?;
    conn.execute_batch(&format!("PRAGMA user_version = {SCHEMA_VERSION_V12};"))?;
    Ok(())
}
