/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

internal data class UpdateItemCount(val state: String, val count: Int)

@Dao
internal interface UpdateDao {
    @Insert
    suspend fun insertSession(entity: UpdateSessionEntity)

    @Update
    suspend fun updateSession(entity: UpdateSessionEntity)

    @Insert
    suspend fun insertSessionItems(entities: List<UpdateSessionItemEntity>)

    @Update
    suspend fun updateItem(entity: UpdateSessionItemEntity)

    @Query("SELECT * FROM update_sessions WHERE session_id = :id")
    suspend fun session(id: String): UpdateSessionEntity?

    @Query("SELECT * FROM update_sessions WHERE state IN ('RUNNING', 'QUEUED') ORDER BY started_at_millis, rowid")
    suspend fun openSessions(): List<UpdateSessionEntity>

    @Query("SELECT * FROM update_sessions WHERE state <> 'LEGACY_UNOWNED' ORDER BY CASE WHEN state IN ('RUNNING', 'QUEUED') THEN 0 ELSE 1 END, COALESCE(finished_at_millis, started_at_millis) DESC, rowid DESC LIMIT :limit OFFSET :offset")
    suspend fun reportSessions(limit: Int, offset: Int): List<UpdateSessionEntity>

    @Query("UPDATE update_sessions SET state = 'QUEUED', lease_expires_at_millis = NULL, lease_owner_token = NULL WHERE state = 'RUNNING' AND (lease_expires_at_millis IS NULL OR lease_expires_at_millis <= :now)")
    suspend fun queueExpiredSessions(now: Long)

    @Query("SELECT * FROM update_session_items WHERE session_id = :sessionId ORDER BY state, source_id, remote_book_id")
    suspend fun sessionItems(sessionId: String): List<UpdateSessionItemEntity>

    @Query("SELECT state, COUNT(*) AS count FROM update_session_items WHERE session_id = :sessionId GROUP BY state")
    suspend fun sessionItemCounts(sessionId: String): List<UpdateItemCount>

    @Query("SELECT EXISTS(SELECT 1 FROM update_session_items WHERE session_id = :sessionId AND source_id = :sourceId AND result_scope = :scope AND read_generation = :generation AND (reason = 'source-rate-limited' OR reason LIKE 'source-rate-limited.%' OR reason = 'source-rate-limited-skipped'))")
    suspend fun sourceRateLimited(sessionId: String, sourceId: String, scope: String, generation: String): Boolean

    @Query("SELECT * FROM update_session_items WHERE session_id = :sessionId AND state = 'PENDING' ORDER BY source_id, remote_book_id LIMIT :limit")
    suspend fun pendingItems(sessionId: String, limit: Int): List<UpdateSessionItemEntity>

    @Query("SELECT * FROM update_session_items WHERE session_id = :sessionId AND source_id = :sourceId AND remote_book_id = :remoteBookId AND state = 'PENDING'")
    suspend fun pendingItem(sessionId: String, sourceId: String, remoteBookId: String): UpdateSessionItemEntity?

    @Query("UPDATE update_session_items SET state = 'CANCELLED', reason = 'cancelled' WHERE session_id = :sessionId AND state = 'PENDING'")
    suspend fun cancelPendingItems(sessionId: String)

    @Query("SELECT COUNT(*) FROM update_book_exclusions WHERE source_id = :sourceId AND remote_book_id = :remoteBookId")
    suspend fun bookExclusionCount(sourceId: String, remoteBookId: String): Int

    @Query("SELECT COUNT(*) FROM update_source_exclusions WHERE source_id = :sourceId")
    suspend fun sourceExclusionCount(sourceId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM library_entries le JOIN books b USING(identity_key) WHERE b.origin = 'remote' AND le.source_id = :sourceId AND le.remote_book_id = :remoteBookId AND le.local_pin = 1)")
    suspend fun isLocallyPinned(sourceId: String, remoteBookId: String): Boolean

    @Query("SELECT * FROM update_baselines WHERE source_id = :sourceId AND remote_book_id = :remoteBookId AND result_scope = :scope")
    suspend fun baseline(sourceId: String, remoteBookId: String, scope: String): UpdateBaselineEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBaseline(entity: UpdateBaselineEntity)

    @Query("SELECT * FROM unresolved_updates WHERE source_id = :sourceId AND remote_book_id = :remoteBookId AND result_scope = :scope")
    suspend fun unresolved(sourceId: String, remoteBookId: String, scope: String): UnresolvedUpdateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUnresolved(entity: UnresolvedUpdateEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUnresolved(entity: UnresolvedUpdateEntity): Long

    @Query("DELETE FROM unresolved_updates WHERE source_id = :sourceId AND remote_book_id = :remoteBookId AND result_scope = :scope AND anchor = :anchor AND revision = :revision")
    suspend fun deleteUnresolved(sourceId: String, remoteBookId: String, scope: String, anchor: String, revision: Long): Int

    @Query("SELECT chapter_id FROM completed_chapters WHERE source_id = :sourceId AND remote_book_id = :remoteBookId")
    suspend fun completedChapterIds(sourceId: String, remoteBookId: String): List<String>

    @Query("SELECT * FROM update_policy WHERE id = 'default'")
    suspend fun policy(): UpdatePolicyEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPolicy(entity: UpdatePolicyEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBookExclusion(entity: UpdateBookExclusionEntity)

    @Query("DELETE FROM update_book_exclusions WHERE source_id = :sourceId AND remote_book_id = :remoteBookId")
    suspend fun deleteBookExclusion(sourceId: String, remoteBookId: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSourceExclusion(entity: UpdateSourceExclusionEntity)

    @Query("DELETE FROM update_source_exclusions WHERE source_id = :sourceId")
    suspend fun deleteSourceExclusion(sourceId: String)

    @Insert
    suspend fun insertUndo(entity: UpdateUndoEntity)

    @Query("SELECT * FROM update_ignore_undos WHERE token_id = :tokenId AND result_scope <> 'LEGACY_UNOWNED'")
    suspend fun undo(tokenId: String): UpdateUndoEntity?

    @Query("DELETE FROM update_ignore_undos WHERE token_id = :tokenId")
    suspend fun deleteUndo(tokenId: String)

    @Query("DELETE FROM update_ignore_undos WHERE source_id = :sourceId AND remote_book_id = :remoteBookId AND result_scope = :scope")
    suspend fun deleteScopedUndos(sourceId: String, remoteBookId: String, scope: String)

    @Query("DELETE FROM update_ignore_undos WHERE expires_at_millis <= :now AND result_scope <> 'LEGACY_UNOWNED'")
    suspend fun deleteExpiredUndos(now: Long)

    @Query("SELECT * FROM unresolved_updates WHERE result_scope <> 'LEGACY_UNOWNED' ORDER BY detected_at_millis DESC, source_id, remote_book_id")
    suspend fun unresolvedUpdates(): List<UnresolvedUpdateEntity>

    @Query("SELECT * FROM update_book_exclusions ORDER BY source_id, remote_book_id")
    suspend fun bookExclusions(): List<UpdateBookExclusionEntity>

    @Query("SELECT * FROM update_source_exclusions ORDER BY source_id")
    suspend fun sourceExclusions(): List<UpdateSourceExclusionEntity>
}
