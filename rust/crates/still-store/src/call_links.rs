//! Local persistence for Signal Call Links (`call_link` table, schema v13).

use std::fmt;

use rusqlite::{Connection, OptionalExtension, params};

use crate::{Result, StoreError};

/// Returns true iff `root_key` is a valid Signal Call Link root key:
/// either 16 bytes (V0) or 21 bytes (V1 with `(byte[16] & 0x7f) == 1`).
pub fn is_valid_call_link_root_key(root_key: &[u8]) -> bool {
    root_key.len() == 16 || (root_key.len() == 21 && (root_key[16] & 0x7f) == 1)
}

#[derive(Clone, PartialEq, Eq)]
pub struct CallLinkRow {
    pub room_id: String,
    pub root_key: Vec<u8>,
    pub admin_passkey: Option<Vec<u8>>,
    pub name: String,
    pub require_approval: bool,
    pub revoked: bool,
    pub created_at: i64,
}

impl fmt::Debug for CallLinkRow {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CallLinkRow")
            .field("room_id", &self.room_id)
            .field("root_key_len", &self.root_key.len())
            .field("has_admin_passkey", &self.admin_passkey.is_some())
            .field("name_len", &self.name.len())
            .field("require_approval", &self.require_approval)
            .field("revoked", &self.revoked)
            .field("created_at", &self.created_at)
            .finish()
    }
}

pub struct CallLinkDao<'a> {
    conn: &'a Connection,
}

impl<'a> CallLinkDao<'a> {
    pub fn new(conn: &'a Connection) -> Self {
        Self { conn }
    }

    /// Inserts or replaces a call link record with full local/SFU metadata.
    /// Never downgrades a V1 (21B) root key to V0 (16B), preserves existing `adminPasskey`
    /// when active and `row.admin_passkey` is `None`, and never restores `adminPasskey`
    /// onto an already-revoked link.
    pub fn upsert(&self, row: &CallLinkRow) -> Result<()> {
        if !is_valid_call_link_root_key(&row.root_key) {
            return Err(StoreError::InvalidData(format!(
                "invalid call link root key length ({} bytes)",
                row.root_key.len()
            )));
        }
        let admin = if row.revoked {
            None
        } else {
            row.admin_passkey.as_deref().filter(|b| !b.is_empty())
        };
        self.conn.execute(
            "INSERT INTO call_link (roomId, rootKey, adminPasskey, name, requireApproval, revoked, createdAt)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(roomId) DO UPDATE SET
               rootKey = CASE
                 WHEN length(excluded.rootKey) >= length(call_link.rootKey) THEN excluded.rootKey
                 ELSE call_link.rootKey
               END,
               adminPasskey = CASE
                 WHEN call_link.revoked = 1 OR excluded.revoked = 1 THEN NULL
                 WHEN excluded.adminPasskey IS NOT NULL THEN excluded.adminPasskey
                 ELSE call_link.adminPasskey
               END,
               name = excluded.name,
               requireApproval = excluded.requireApproval,
               revoked = MAX(call_link.revoked, excluded.revoked)",
            params![
                row.room_id,
                row.root_key,
                admin,
                row.name,
                i32::from(row.require_approval),
                i32::from(row.revoked),
                row.created_at,
            ],
        )?;
        Ok(())
    }

    /// Merges a `CallLinkRecord` received from Signal's Storage Service or `SyncMessage.CallLinkUpdate`
    /// without overwriting locally cached SFU metadata (`name`, `requireApproval`) and without
    /// resurrecting `adminPasskey` on a revoked link or downgrading V1 -> V0 root keys.
    pub fn upsert_from_sync(
        &self,
        room_id: &str,
        root_key: &[u8],
        admin_passkey: Option<&[u8]>,
        revoked: bool,
        created_at: i64,
    ) -> Result<()> {
        if !is_valid_call_link_root_key(root_key) {
            return Err(StoreError::InvalidData(format!(
                "invalid synced call link root key length ({} bytes)",
                root_key.len()
            )));
        }
        let admin = if revoked {
            None
        } else {
            admin_passkey.filter(|b| !b.is_empty())
        };
        self.conn.execute(
            "INSERT INTO call_link (roomId, rootKey, adminPasskey, name, requireApproval, revoked, createdAt)
             VALUES (?1, ?2, ?3, '', 1, ?4, ?5)
             ON CONFLICT(roomId) DO UPDATE SET
               rootKey = CASE
                 WHEN length(excluded.rootKey) >= length(call_link.rootKey) THEN excluded.rootKey
                 ELSE call_link.rootKey
               END,
               adminPasskey = CASE
                 WHEN call_link.revoked = 1 OR excluded.revoked = 1 THEN NULL
                 WHEN excluded.adminPasskey IS NOT NULL THEN excluded.adminPasskey
                 ELSE call_link.adminPasskey
               END,
               revoked = MAX(call_link.revoked, excluded.revoked)",
            params![room_id, root_key, admin, i32::from(revoked), created_at],
        )?;
        Ok(())
    }

    /// Updates SFU-fetched state (`name`, `requireApproval`, `revoked`) for an existing link.
    pub fn update_state(
        &self,
        room_id: &str,
        name: &str,
        require_approval: bool,
        revoked: bool,
    ) -> Result<()> {
        self.conn.execute(
            "UPDATE call_link
             SET name = ?2,
                 requireApproval = ?3,
                 revoked = MAX(revoked, ?4),
                 adminPasskey = CASE WHEN revoked = 1 OR ?4 = 1 THEN NULL ELSE adminPasskey END
             WHERE roomId = ?1",
            params![
                room_id,
                name,
                i32::from(require_approval),
                i32::from(revoked)
            ],
        )?;
        Ok(())
    }

    pub fn list_active(&self) -> Result<Vec<CallLinkRow>> {
        let mut stmt = self.conn.prepare(
            "SELECT roomId, rootKey, adminPasskey, name, requireApproval, revoked, createdAt
             FROM call_link
             WHERE revoked = 0
             ORDER BY createdAt DESC",
        )?;
        let rows = stmt.query_map([], map_row)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn get_by_room_id(&self, room_id: &str) -> Result<Option<CallLinkRow>> {
        Ok(self
            .conn
            .query_row(
                "SELECT roomId, rootKey, adminPasskey, name, requireApproval, revoked, createdAt
                 FROM call_link
                 WHERE roomId = ?1",
                [room_id],
                map_row,
            )
            .optional()?)
    }

    pub fn mark_revoked(&self, room_id: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE call_link SET revoked = 1, adminPasskey = NULL WHERE roomId = ?1",
            [room_id],
        )?;
        Ok(())
    }

    pub fn delete(&self, room_id: &str) -> Result<()> {
        self.conn
            .execute("DELETE FROM call_link WHERE roomId = ?1", [room_id])?;
        Ok(())
    }

    /// Queues a call link creation/update (`deleted_at_ms == 0`) or revocation tombstone
    /// (`deleted_at_ms > 0`) to be written to Signal's Storage Service. A pending deletion
    /// is never overwritten by a stale upsert.
    pub fn add_pending_sync(&self, room_id: &str, deleted_at_ms: i64) -> Result<()> {
        self.conn.execute(
            "INSERT INTO pending_call_link (roomId, deletedAtMs) VALUES (?1, ?2)
             ON CONFLICT(roomId) DO UPDATE SET
               deletedAtMs = CASE
                 WHEN pending_call_link.deletedAtMs > 0 THEN pending_call_link.deletedAtMs
                 ELSE excluded.deletedAtMs
               END",
            params![room_id, deleted_at_ms.max(0)],
        )?;
        Ok(())
    }

    /// Returns queued `(roomId, deletedAtMs)` Storage Service sync entries.
    pub fn pending_syncs(&self) -> Result<Vec<(String, i64)>> {
        let mut stmt = self
            .conn
            .prepare("SELECT roomId, deletedAtMs FROM pending_call_link ORDER BY roomId")?;
        let rows = stmt
            .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    /// Removes a queued call link sync entry unless its `deletedAtMs` state changed in the meantime.
    pub fn remove_pending_sync(&self, room_id: &str, deleted_at_ms: i64) -> Result<()> {
        self.conn.execute(
            "DELETE FROM pending_call_link WHERE roomId = ?1 AND deletedAtMs = ?2",
            params![room_id, deleted_at_ms],
        )?;
        Ok(())
    }
}

fn map_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<CallLinkRow> {
    Ok(CallLinkRow {
        room_id: r.get(0)?,
        root_key: r.get(1)?,
        admin_passkey: r.get(2)?,
        name: r.get(3)?,
        require_approval: r.get::<_, i32>(4)? != 0,
        revoked: r.get::<_, i32>(5)? != 0,
        created_at: r.get(6)?,
    })
}
