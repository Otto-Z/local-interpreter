//! Speakers of a session (the Android app's speaker separation): display label, colour and the
//! voice embedding used to recognise the same person again within the session.
//!
//! Segments keep referring to a speaker by label (`segments.speaker_label`, which syncs); this table
//! adds what only the recording device needs, so it stays local and is not part of sync.

use core_model::{new_id, now_ms};
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};

use crate::{Result, StorageError, Store};

/// The app's default speaker colour.
pub const DEFAULT_SPEAKER_COLOR: &str = "#4fd1a5";

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Speaker {
    pub id: String,
    pub session_id: String,
    pub label: String,
    /// `#rrggbb`
    pub color: String,
    /// Voice embedding (empty when none was stored).
    pub embedding: Vec<f32>,
    pub created_at: i64,
}

/// Little-endian f32s, the layout the Android app stores (`Database.floatsToBytes`).
pub fn embedding_to_bytes(v: &[f32]) -> Vec<u8> {
    v.iter().flat_map(|f| f.to_le_bytes()).collect()
}

pub fn embedding_from_bytes(b: &[u8]) -> Vec<f32> {
    // Plain indexing (not `as_chunks`, Rust 1.88+) so older toolchains still build this crate.
    (0..b.len() / 4)
        .map(|i| f32::from_le_bytes([b[4 * i], b[4 * i + 1], b[4 * i + 2], b[4 * i + 3]]))
        .collect()
}

impl Store {
    pub fn add_speaker(
        &self,
        session_id: &str,
        label: &str,
        color: &str,
        embedding: &[f32],
    ) -> Result<Speaker> {
        let s = Speaker {
            id: new_id(),
            session_id: session_id.to_string(),
            label: label.trim().to_string(),
            color: if color.trim().is_empty() {
                DEFAULT_SPEAKER_COLOR.to_string()
            } else {
                color.trim().to_string()
            },
            embedding: embedding.to_vec(),
            created_at: now_ms(),
        };
        self.upsert_speaker(&s)?;
        Ok(s)
    }

    /// Insert or replace by id (idempotent; used by the legacy importer).
    pub fn upsert_speaker(&self, s: &Speaker) -> Result<()> {
        let conn = self.lock()?;
        let blob = (!s.embedding.is_empty()).then(|| embedding_to_bytes(&s.embedding));
        conn.execute(
            "INSERT INTO speakers(id, session_id, label, color, embedding, created_at)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(id) DO UPDATE SET
                session_id=excluded.session_id, label=excluded.label, color=excluded.color,
                embedding=excluded.embedding, created_at=excluded.created_at",
            params![s.id, s.session_id, s.label, s.color, blob, s.created_at],
        )?;
        Ok(())
    }

    /// Speakers of a session in the order they first appeared.
    pub fn list_speakers(&self, session_id: &str) -> Result<Vec<Speaker>> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare(
            "SELECT id, session_id, label, color, embedding, created_at
             FROM speakers WHERE session_id = ?1 ORDER BY created_at ASC, rowid ASC",
        )?;
        let rows = stmt.query_map([session_id], |r| {
            let blob: Option<Vec<u8>> = r.get(4)?;
            Ok(Speaker {
                id: r.get(0)?,
                session_id: r.get(1)?,
                label: r.get(2)?,
                color: r.get(3)?,
                embedding: blob.map(|b| embedding_from_bytes(&b)).unwrap_or_default(),
                created_at: r.get(5)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    /// Renames a speaker and relabels that speaker's segments in the session (those changes sync).
    pub fn rename_speaker(&self, speaker_id: &str, label: &str) -> Result<Speaker> {
        let label = label.trim();
        let mut conn = self.lock()?;
        let tx = conn.transaction()?;
        let found: Option<(String, String)> = tx
            .query_row(
                "SELECT session_id, label FROM speakers WHERE id = ?1",
                [speaker_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((session_id, old)) = found else {
            return Err(StorageError::NotFound(format!("speaker {speaker_id}")));
        };
        if old != label {
            tx.execute(
                "UPDATE speakers SET label = ?1 WHERE id = ?2",
                params![label, speaker_id],
            )?;
            // Strictly newer than the segments' last change, so the rename wins in last-writer-wins sync.
            tx.execute(
                "UPDATE segments SET speaker_label = ?1, updated_at = MAX(?2, updated_at + 1), device_id = ?3
                 WHERE session_id = ?4 AND speaker_label = ?5",
                params![label, now_ms(), self.device_id, session_id, old],
            )?;
        }
        tx.commit()?;
        drop(conn);
        self.list_speakers(&session_id)?
            .into_iter()
            .find(|s| s.id == speaker_id)
            .ok_or_else(|| StorageError::NotFound(format!("speaker {speaker_id}")))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn embeddings_round_trip_in_the_android_layout() {
        let v = [0.5f32, -1.25, 3.0e-3];
        let b = embedding_to_bytes(&v);
        assert_eq!(b.len(), 12);
        assert_eq!(&b[..4], &0.5f32.to_le_bytes());
        assert_eq!(embedding_from_bytes(&b), v);
        // A torn trailing value is dropped, like the app's `bytes.size / 4`.
        assert_eq!(embedding_from_bytes(&b[..10]), v[..2]);
    }

    #[test]
    fn rename_relabels_the_sessions_segments_and_bumps_them_for_sync() {
        let store = Store::open_in_memory("tablet").unwrap();
        let s = store.create_session(None, "mic", "en", "zh").unwrap();
        let other = store.create_session(None, "mic", "en", "zh").unwrap();
        let a = store
            .add_speaker(&s.id, "说话人 1", "", &[0.1, 0.2])
            .unwrap();
        assert_eq!(a.color, DEFAULT_SPEAKER_COLOR);
        let b = store
            .add_speaker(&s.id, "说话人 2", "#ff8800", &[])
            .unwrap();
        let mut seg = store
            .add_segment(&s.id, 0.0, 1.0, "en", "Hi", "zh", "嗨", false)
            .unwrap();
        seg.speaker_label = Some("说话人 1".into());
        store.upsert_segment(&seg).unwrap();
        let mut elsewhere = store
            .add_segment(&other.id, 0.0, 1.0, "en", "Hi", "zh", "嗨", false)
            .unwrap();
        elsewhere.speaker_label = Some("说话人 1".into());
        store.upsert_segment(&elsewhere).unwrap();
        let before = store.export_changes_since(0).unwrap();
        let seg_before = before
            .segments
            .iter()
            .find(|x| x.id == seg.id)
            .unwrap()
            .updated_at;

        let renamed = store.rename_speaker(&a.id, "王老师").unwrap();
        assert_eq!(renamed.label, "王老师");
        assert_eq!(renamed.embedding, vec![0.1, 0.2]);
        let segs = store.list_segments(&s.id).unwrap();
        assert_eq!(segs[0].speaker_label.as_deref(), Some("王老师"));
        assert!(segs[0].updated_at > seg_before);
        assert_eq!(
            store.list_segments(&other.id).unwrap()[0]
                .speaker_label
                .as_deref(),
            Some("说话人 1"),
            "other sessions keep their labels"
        );
        let labels: Vec<_> = store
            .list_speakers(&s.id)
            .unwrap()
            .into_iter()
            .map(|x| x.label)
            .collect();
        assert_eq!(labels, vec!["王老师".to_string(), "说话人 2".to_string()]);
        assert!(store.list_speakers(&s.id).unwrap()[1].embedding.is_empty());
        let _ = b;
        assert!(matches!(
            store.rename_speaker("missing", "x"),
            Err(StorageError::NotFound(_))
        ));
    }
}
