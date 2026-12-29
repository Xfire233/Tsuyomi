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
import androidx.room.Upsert
import org.tsuyomi.core.database.LEGACY_UNOWNED_MIRROR_OWNER
import org.tsuyomi.core.database.ProtectedSourceObservationEntity

private const val QUERYABLE_MIRROR_OWNER =
    "trim(durable_owner) <> '' AND durable_owner <> '$LEGACY_UNOWNED_MIRROR_OWNER' " +
        "AND durable_owner NOT GLOB '$LEGACY_UNOWNED_MIRROR_OWNER:*'"
private const val EXACT_MIRROR_OWNER = "source_id = :sourceId AND durable_owner = :durableOwner AND $QUERYABLE_MIRROR_OWNER"
private const val OBSERVATION_PREFIX = "substr(kind, 1, length(:prefix)) = :prefix"
private const val ACTIVE_RECONCILIATION = "state IN ('PENDING_USER_ACTION','IN_FLIGHT','UNRESOLVED')"

internal data class LibraryBookRow(
    @androidx.room.Embedded val book: BookEntity,
    val pinned: Boolean?,
    val entrySecond: Long?,
    val entryNano: Int?,
    val rating: Int?,
    val readLater: Boolean?,
    val available: Boolean?,
)

internal data class CollectionCountRow(val collectionId: String, val memberCount: Int)

internal data class MirrorGroupCount(val targetId: String?, val memberCount: Int)

internal data class BookIdentityRow(
    @androidx.room.ColumnInfo(name = "identity_key") val identityKey: String,
    @androidx.room.ColumnInfo(name = "origin") val origin: String,
    @androidx.room.ColumnInfo(name = "source_id") val sourceId: String?,
    @androidx.room.ColumnInfo(name = "remote_book_id") val remoteBookId: String?,
)

/** A durable Reader visit, or a legacy semantic-progress fallback when [explicitVisit] is false. */
internal data class ReaderHistoryRow(
    @androidx.room.ColumnInfo(name = "identity_key") val identityKey: String,
    @androidx.room.ColumnInfo(name = "visited_at_epoch_second") val visitedAtEpochSecond: Long,
    @androidx.room.ColumnInfo(name = "visited_at_nano") val visitedAtNano: Int,
    @androidx.room.ColumnInfo(name = "explicit_visit") val explicitVisit: Boolean,
)

@Dao
internal interface LibraryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertImportIsolation(rows: List<ImportIsolationEntity>)

    @Query("DELETE FROM import_isolation WHERE session_id = :sessionId")
    suspend fun releaseImportIsolation(sessionId: String)

    @Query("UPDATE import_sessions SET preference_patch_json = :patch WHERE id = :sessionId AND plan_digest = :digest AND status = 'PREPARED'")
    suspend fun updatePreparedImportPatch(sessionId: String, digest: String, patch: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProtectedObservation(entity: org.tsuyomi.core.database.ProtectedSourceObservationEntity)

    @Query("SELECT * FROM protected_source_observations WHERE $EXACT_MIRROR_OWNER AND kind = :kind")
    suspend fun protectedObservation(sourceId: String, durableOwner: String, kind: String): org.tsuyomi.core.database.ProtectedSourceObservationEntity?

    @Query("SELECT * FROM protected_source_observations WHERE $EXACT_MIRROR_OWNER AND $OBSERVATION_PREFIX ORDER BY kind")
    suspend fun protectedObservationsWithPrefix(sourceId: String, durableOwner: String, prefix: String): List<org.tsuyomi.core.database.ProtectedSourceObservationEntity>

    @Query("DELETE FROM protected_source_observations WHERE $EXACT_MIRROR_OWNER AND kind = :kind")
    suspend fun deleteProtectedObservation(sourceId: String, durableOwner: String, kind: String)

    @Query("DELETE FROM protected_source_observations WHERE $EXACT_MIRROR_OWNER AND $OBSERVATION_PREFIX")
    suspend fun deleteProtectedObservationPrefix(sourceId: String, durableOwner: String, prefix: String)

    @Query("DELETE FROM protected_source_observations WHERE $EXACT_MIRROR_OWNER")
    suspend fun deleteProtectedObservations(sourceId: String, durableOwner: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBook(entity: BookEntity): Long


    @Query("SELECT books.identity_key FROM books INNER JOIN library_entries USING(identity_key) WHERE library_entries.local_pin = 1 ORDER BY library_entries.display_order, library_entries.added_at_epoch_second DESC, books.title COLLATE NOCASE, books.identity_key")
    suspend fun libraryKeys(): List<String>

    @Query("SELECT DISTINCT b.source_id FROM library_entries le JOIN books b USING(identity_key) WHERE le.local_pin = 1 AND b.origin = 'remote' AND b.source_id IS NOT NULL")
    suspend fun pinnedSourceIds(): List<String>

    @Query("SELECT books.identity_key FROM books INNER JOIN library_entries USING(identity_key) WHERE library_entries.read_later = 1 ORDER BY library_entries.display_order, library_entries.added_at_epoch_second DESC, books.title COLLATE NOCASE, books.identity_key")
    suspend fun readLaterKeys(): List<String>

    @Query("""
        SELECT b.*, le.local_pin AS pinned, le.added_at_epoch_second AS entrySecond,
               le.added_at_nano AS entryNano, le.rating, le.read_later AS readLater, sa.available
        FROM books b LEFT JOIN library_entries le USING(identity_key)
        LEFT JOIN source_availability sa ON sa.source_id = b.source_id
        WHERE b.identity_key IN (:keys)
    """)
    suspend fun libraryRows(keys: List<String>): List<LibraryBookRow>

    @Query("SELECT * FROM reading_progress WHERE identity_key IN (:keys)")
    suspend fun progressRows(keys: List<String>): List<ReadingProgressEntity>

    @Query("SELECT * FROM local_book_tags WHERE identity_key IN (:keys) ORDER BY identity_key, normalized_tag")
    suspend fun tagRows(keys: List<String>): List<LocalBookTagEntity>

    @Query("SELECT * FROM books ORDER BY identity_key")
    suspend fun allBooks(): List<BookEntity>

    @Query("SELECT * FROM library_entries ORDER BY identity_key")
    suspend fun allLibraryEntries(): List<LibraryEntryEntity>

    @Query("SELECT * FROM books WHERE origin = 'local' ORDER BY identity_key")
    suspend fun localPublicationBooks(): List<BookEntity>


    @Query("SELECT * FROM collections ORDER BY parent_collection_id, display_order, collection_id")
    suspend fun allCollections(): List<CollectionEntity>

    @Query("SELECT b.identity_key, b.origin, b.source_id, b.remote_book_id FROM manual_collection_memberships m INNER JOIN library_entries le USING(identity_key) INNER JOIN books b USING(identity_key) WHERE m.collection_id = :collectionId AND le.local_pin = 1 ORDER BY m.display_order, b.identity_key")
    suspend fun manualCollectionIdentities(collectionId: String): List<BookIdentityRow>

    @Query("""
        SELECT c.collection_id AS collectionId, COUNT(le.identity_key) AS memberCount
        FROM collections c
        LEFT JOIN manual_collection_memberships m ON m.collection_id = c.collection_id
        LEFT JOIN library_entries le ON le.identity_key = m.identity_key AND le.local_pin = 1
        WHERE c.kind = 'MANUAL' GROUP BY c.collection_id
    """)
    suspend fun manualCollectionCounts(): List<CollectionCountRow>

    @Query("SELECT m.collection_id FROM manual_collection_memberships m INNER JOIN library_entries le USING(identity_key) WHERE m.identity_key = :identityKey AND le.local_pin = 1 ORDER BY m.collection_id")
    suspend fun manualCollectionIdsByIdentity(identityKey: String): List<String>

    @Query("SELECT * FROM manual_collection_memberships ORDER BY collection_id, display_order, identity_key")
    suspend fun allManualMemberships(): List<ManualCollectionMembershipEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLibraryEntry(entity: LibraryEntryEntity): Long


    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocalTags(entities: List<LocalBookTagEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSourceAvailability(entity: SourceAvailabilityEntity)

    @Query("SELECT * FROM source_availability WHERE source_id = :sourceId")
    suspend fun sourceAvailability(sourceId: String): SourceAvailabilityEntity?

    @Query("DELETE FROM source_availability WHERE source_id = :sourceId")
    suspend fun deleteSourceAvailability(sourceId: String)

    @Query("UPDATE source_availability SET available = 0, generation = generation + 1 WHERE available = 1 AND source_id NOT IN (:installedSourceIds)")
    suspend fun markMissingSourcesUnavailable(installedSourceIds: List<String>): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSourceRemotePolicy(entity: SourceRemotePolicyEntity)

    @Query("SELECT * FROM source_remote_policy WHERE source_id = :sourceId")
    suspend fun sourceRemotePolicy(sourceId: String): SourceRemotePolicyEntity?

    @Query("DELETE FROM source_remote_policy WHERE source_id = :sourceId")
    suspend fun deleteSourceRemotePolicy(sourceId: String)

    @Query("UPDATE source_remote_policy SET source_enabled = :enabled, source_enabled_revision = source_enabled_revision + 1 WHERE source_id = :sourceId AND source_enabled != :enabled")
    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean): Int

    @Query("UPDATE source_remote_policy SET favorites_pull_enabled = :enabled, favorites_pull_revision = favorites_pull_revision + 1 WHERE source_id = :sourceId AND favorites_pull_enabled != :enabled")
    suspend fun setFavoritesPullEnabled(sourceId: String, enabled: Boolean): Int


    // REPLACE would delete the binding and cascade to its targets and members.
    @Upsert
    suspend fun upsertRemoteMirrorBinding(entity: RemoteMirrorBindingEntity)

    @Query("SELECT * FROM remote_mirror_bindings WHERE $EXACT_MIRROR_OWNER")
    suspend fun remoteMirrorBinding(sourceId: String, durableOwner: String): RemoteMirrorBindingEntity?

    // Structural identity only: no owner, membership, freshness, or alignment escapes this projection.
    @Query("SELECT source_id, MIN(display_name) AS display_name FROM remote_mirror_bindings WHERE $QUERYABLE_MIRROR_OWNER GROUP BY source_id ORDER BY source_id")
    suspend fun remoteMirrorSourceRoots(): List<RemoteMirrorSourceRootRow>

    @Query("DELETE FROM remote_mirror_bindings WHERE $EXACT_MIRROR_OWNER")
    suspend fun deleteRemoteMirrorBinding(sourceId: String, durableOwner: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRemoteMirrorTargets(entities: List<RemoteMirrorTargetEntity>)

    @Query("UPDATE remote_mirror_targets SET frozen = 1 WHERE $EXACT_MIRROR_OWNER")
    suspend fun freezeRemoteMirrorTargets(sourceId: String, durableOwner: String)

    @Query("SELECT * FROM remote_mirror_targets WHERE $EXACT_MIRROR_OWNER ORDER BY frozen, target_id")
    suspend fun remoteMirrorTargets(sourceId: String, durableOwner: String): List<RemoteMirrorTargetEntity>

    @Query("DELETE FROM remote_mirror_targets WHERE $EXACT_MIRROR_OWNER")
    suspend fun deleteRemoteMirrorTargets(sourceId: String, durableOwner: String)

    @Query("DELETE FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER")
    suspend fun deleteRemoteMirrorItems(sourceId: String, durableOwner: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRemoteMirrorItems(entities: List<RemoteMirrorItemEntity>)

    @Query("SELECT * FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER")
    suspend fun remoteMirrorItems(sourceId: String, durableOwner: String): List<RemoteMirrorItemEntity>

    @Query("SELECT * FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER AND remote_book_id = :remoteBookId")
    suspend fun remoteMirrorItem(sourceId: String, durableOwner: String, remoteBookId: String): RemoteMirrorItemEntity?

    @Query("""
        SELECT b.*, i.target_id AS mirror_target_id, i.first_observed_at_epoch_second FROM books b
        INNER JOIN remote_mirror_items i ON i.source_id = b.source_id AND i.remote_book_id = b.remote_book_id
        WHERE b.origin = 'remote' AND i.source_id = :sourceId AND i.durable_owner = :durableOwner
            AND $QUERYABLE_MIRROR_OWNER
        ORDER BY b.title COLLATE NOCASE, b.remote_book_id
    """)
    suspend fun remoteMirrorBooks(sourceId: String, durableOwner: String): List<RemoteMirrorBookRow>

    @Query("""
        SELECT source_id, durable_owner, kind, package_sha256, effective_grant, credential_hmac,
               credential_revision, owner_generation, account_id, '' AS normalized_json, observed_at_epoch_milli
        FROM protected_source_observations WHERE $EXACT_MIRROR_OWNER AND kind = :kind
    """)
    suspend fun mirrorEvidence(sourceId: String, durableOwner: String, kind: String): ProtectedSourceObservationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER)")
    suspend fun hasMirrorItems(sourceId: String, durableOwner: String): Boolean

    @Query("SELECT target_id AS targetId, COUNT(*) AS memberCount FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER GROUP BY target_id")
    suspend fun mirrorGroupCounts(sourceId: String, durableOwner: String): List<MirrorGroupCount>

    @Query("""
        SELECT b.* FROM remote_mirror_items i JOIN books b ON b.source_id=i.source_id AND b.remote_book_id=i.remote_book_id
        JOIN remote_mirror_bindings r ON r.source_id=i.source_id AND r.durable_owner=i.durable_owner
        WHERE i.source_id=:sourceId AND i.durable_owner=:durableOwner AND r.frozen=0 AND b.origin='remote'
          AND i.remote_book_id IN (:ids)
    """)
    suspend fun mirrorUpdateBooks(sourceId: String, durableOwner: String, ids: List<String>): List<BookEntity>

    @Query("UPDATE remote_mirror_items SET target_id = :targetId, updated_at_epoch_second = :updatedAt WHERE $EXACT_MIRROR_OWNER AND remote_book_id = :remoteBookId")
    suspend fun updateRemoteMirrorBookTarget(sourceId: String, durableOwner: String, remoteBookId: String, targetId: String?, updatedAt: Long): Int

    @Query("DELETE FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER AND remote_book_id = :remoteBookId")
    suspend fun deleteRemoteMirrorBook(sourceId: String, durableOwner: String, remoteBookId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER AND remote_book_id = :remoteBookId)")
    suspend fun remoteMirrorContains(sourceId: String, durableOwner: String, remoteBookId: String): Boolean

    @Query("SELECT COUNT(*) FROM remote_mirror_items WHERE $EXACT_MIRROR_OWNER AND target_id = :targetId")
    suspend fun remoteMirrorTargetCount(sourceId: String, durableOwner: String, targetId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertReconciliation(entity: RemoteLibraryReconciliationEntity)

    @Query("SELECT * FROM remote_library_reconciliation WHERE source_id = :sourceId AND remote_book_id = :remoteBookId AND durable_owner IS :owner AND $ACTIVE_RECONCILIATION ORDER BY rowid DESC LIMIT 1")
    suspend fun activeReconciliation(sourceId: String, remoteBookId: String, owner: String? = null): RemoteLibraryReconciliationEntity?

    @Query("""
        SELECT * FROM remote_library_reconciliation WHERE rowid IN (
            SELECT COALESCE(MAX(CASE WHEN $ACTIVE_RECONCILIATION THEN rowid END), MAX(rowid))
            FROM remote_library_reconciliation
            WHERE source_id = :sourceId AND durable_owner = :durableOwner AND remote_book_id IN (:ids)
            GROUP BY remote_book_id
        )
    """)
    suspend fun bookReconciliations(sourceId: String, ids: List<String>, durableOwner: String): List<RemoteLibraryReconciliationEntity>

    @Query("UPDATE remote_library_reconciliation SET state = :nextState, revision = revision + 1, updated_at_epoch_second = :updatedAt, diagnostic_id = :diagnosticId WHERE id = :id AND durable_owner IS :owner AND revision = :revision AND state = :expectedState")
    suspend fun transitionReconciliation(id: String, expectedState: String, nextState: String, updatedAt: Long, diagnosticId: String?, owner: String?, revision: Long): Int

    @Query("SELECT * FROM remote_library_reconciliation WHERE id = :id")
    suspend fun reconciliation(id: String): RemoteLibraryReconciliationEntity?

    @Query("SELECT * FROM remote_library_reconciliation WHERE source_id = :sourceId AND durable_owner = :owner ORDER BY rowid")
    suspend fun reconciliationsForOwner(sourceId: String, owner: String): List<RemoteLibraryReconciliationEntity>

    @Query("UPDATE remote_library_reconciliation SET durable_owner = :destination, state = :nextState, revision = revision + 1, diagnostic_id = :diagnosticId WHERE id = :id AND source_id = :sourceId AND durable_owner = :owner AND state = :state AND revision = :revision")
    suspend fun moveRetiredReconciliation(id: String, sourceId: String, owner: String, state: String, revision: Long,
        destination: String, nextState: String, diagnosticId: String?): Int

    @Query("SELECT * FROM remote_library_reconciliation WHERE source_id = :sourceId AND durable_owner IS :owner AND state = 'UNRESOLVED'")
    suspend fun unresolvedReconciliationsForSource(sourceId: String, owner: String? = null): List<RemoteLibraryReconciliationEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCollection(entity: CollectionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCollectionIfAbsent(entity: CollectionEntity): Long

    @Query("SELECT * FROM collections WHERE collection_id = :collectionId")
    suspend fun collection(collectionId: String): CollectionEntity?

    @Query("SELECT parent_collection_id FROM collections WHERE collection_id = :collectionId")
    suspend fun parentCollectionId(collectionId: String): String?

    @Query(
        """
        UPDATE collections
        SET parent_collection_id = :parentCollectionId,
            display_order = :displayOrder
        WHERE collection_id = :collectionId
        """,
    )
    suspend fun updateCollectionPresentation(
        collectionId: String,
        parentCollectionId: String?,
        displayOrder: Long,
    ): Int
    @Query("SELECT * FROM collections WHERE parent_collection_id IS :parentCollectionId ORDER BY display_order, collection_id")
    suspend fun collectionSiblings(parentCollectionId: String?): List<CollectionEntity>

    @Query("UPDATE collections SET parent_collection_id = :parentCollectionId WHERE parent_collection_id = :collectionId")
    suspend fun reparentChildren(collectionId: String, parentCollectionId: String?): Int

    @Query("UPDATE collections SET display_order = :displayOrder WHERE collection_id = :collectionId")
    suspend fun updateCollectionDisplayOrder(collectionId: String, displayOrder: Long): Int
    @Query("UPDATE collections SET title = :title, updated_at_epoch_second = :updatedAtEpochSecond, updated_at_nano = :updatedAtNano WHERE collection_id = :collectionId")
    suspend fun renameCollection(collectionId: String, title: String, updatedAtEpochSecond: Long, updatedAtNano: Int): Int

    @Query("DELETE FROM collections WHERE collection_id = :collectionId")
    suspend fun deleteCollection(collectionId: String): Int



    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertManualMembership(entity: ManualCollectionMembershipEntity): Long

    @Query("SELECT * FROM smart_rules WHERE collection_id = :collectionId")
    suspend fun smartRule(collectionId: String): SmartRuleEntity?

    @Query("SELECT * FROM smart_rules WHERE collection_id IN (:ids)")
    suspend fun smartRules(ids: List<String>): List<SmartRuleEntity>


    @Query("SELECT * FROM manual_collection_memberships WHERE collection_id = :collectionId ORDER BY display_order, identity_key")
    suspend fun manualMemberships(collectionId: String): List<ManualCollectionMembershipEntity>

    @Query("SELECT COALESCE(MAX(display_order), -1) + 1 FROM manual_collection_memberships WHERE collection_id = :collectionId")
    suspend fun nextManualMembershipOrder(collectionId: String): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSmartRule(entity: SmartRuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSubscriptionDraft(entity: SubscriptionDraftEntity)
    @Query("SELECT * FROM subscription_drafts WHERE collection_id = :collectionId")
    suspend fun subscriptionDraft(collectionId: String): SubscriptionDraftEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSearchHistory(entity: SearchHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBrowsingHistory(entity: BrowsingHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertImportSession(entity: ImportSessionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImportWarnings(entities: List<ImportWarningEntity>)

    @Query("SELECT * FROM import_sessions WHERE status IN ('PREPARED','ROOM_APPLIED','PREFERENCES_APPLIED','ABORTED_CLEANUP_PENDING') ORDER BY started_at_epoch_second LIMIT 1")
    suspend fun pendingImportSession(): ImportSessionEntity?

    @Query("SELECT * FROM import_sessions WHERE id = :id")
    suspend fun importSession(id: String): ImportSessionEntity?

    @Query("SELECT * FROM import_sessions ORDER BY started_at_epoch_second DESC LIMIT 1")
    suspend fun latestImportSession(): ImportSessionEntity?

    @Query("SELECT * FROM import_warnings WHERE session_id = :sessionId ORDER BY ordinal")
    suspend fun importWarnings(sessionId: String): List<ImportWarningEntity>

    @Query("UPDATE import_sessions SET status = :nextStatus, completed_at_epoch_second = :completedAt, summary_json = COALESCE(:summaryJson, summary_json) WHERE id = :id AND plan_digest = :digest AND status = :expectedStatus")
    suspend fun transitionImportSession(id: String, digest: String, expectedStatus: String, nextStatus: String, completedAt: Long?, summaryJson: String?): Int

    @Update
    suspend fun replaceProgress(entity: ReadingProgressEntity): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProgressIfAbsent(entity: ReadingProgressEntity): Long

    @Query("SELECT h.* FROM reader_history h JOIN books b USING(identity_key) WHERE h.identity_key IN (:keys) AND b.source_id IS h.source_id AND b.remote_book_id IS h.remote_book_id")
    suspend fun changedVisits(keys: List<String>): List<ReaderHistoryEntity>


    /**
     * Explicit Reader visits win. Existing semantic progress is an honest pre-history fallback;
     * it is validated at the domain boundary before projection.
     */
    @Query(
        """
        SELECT h.identity_key,
            h.last_visited_at_epoch_second AS visited_at_epoch_second,
            h.last_visited_at_nano AS visited_at_nano,
            1 AS explicit_visit
        FROM reader_history h JOIN books b ON b.identity_key = h.identity_key
            AND b.source_id IS h.source_id AND b.remote_book_id IS h.remote_book_id
        UNION ALL
        SELECT p.identity_key,
            p.updated_at_epoch_second AS visited_at_epoch_second,
            p.updated_at_nano AS visited_at_nano,
            0 AS explicit_visit
        FROM reading_progress p
        WHERE NOT EXISTS (SELECT 1 FROM reader_history h WHERE h.identity_key = p.identity_key)
        ORDER BY visited_at_epoch_second DESC, visited_at_nano DESC, identity_key
        """,
    )
    suspend fun readerHistoryRows(): List<ReaderHistoryRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCompletedChapter(entity: CompletedChapterEntity): Long


    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReaderBookmark(entity: ReaderBookmarkEntity): Long


    @Query("SELECT DISTINCT b.identity_key, b.origin, b.source_id, b.remote_book_id FROM reader_bookmarks r JOIN books b USING(identity_key)")
    suspend fun readerBookmarkIdentities(): List<BookIdentityRow>
    @Query("SELECT * FROM books WHERE identity_key = :identityKey")
    suspend fun bookByIdentityKey(identityKey: String): BookEntity?

    @Query("UPDATE books SET title = :title, authors_json = :authorsJson, author_sort_key = :authorSortKey, cover_url = :coverUrl, cover_purpose = :coverPurpose, canonical_url = :canonicalUrl, status = :status, remote_tags_json = :remoteTagsJson, source_update_key = NULL, has_unread_update = 0, metadata_updated_at_epoch_second = :metadataUpdatedAtEpochSecond, metadata_updated_at_nano = :metadataUpdatedAtNano, local_format = :localFormat, local_original_sha256 = :localOriginalSha256, local_original_size_bytes = :localOriginalSizeBytes, local_original_available = :localOriginalAvailable, local_txt_options_json = :localTxtOptionsJson, local_cover_resource_id = :localCoverResourceId WHERE identity_key = :identityKey")
    suspend fun updateBookByIdentityKey(identityKey: String, title: String, authorsJson: String, authorSortKey: ByteArray?, coverUrl: String?, coverPurpose: String, canonicalUrl: String?, status: String?, remoteTagsJson: String, metadataUpdatedAtEpochSecond: Long, metadataUpdatedAtNano: Int, localFormat: String?, localOriginalSha256: String?, localOriginalSizeBytes: Long?, localOriginalAvailable: Boolean?, localTxtOptionsJson: String?, localCoverResourceId: String?): Int

    @Query("UPDATE books SET local_original_available = :available WHERE identity_key = :identityKey AND origin = 'local'")
    suspend fun setLocalOriginalAvailable(identityKey: String, available: Boolean): Int

    @Query("UPDATE books SET local_cover_resource_id = :resourceId WHERE identity_key = :identityKey AND origin = 'local' AND local_format = :format AND local_original_available = 1 AND local_original_sha256 = :originalSha256 AND local_original_size_bytes = :originalSizeBytes AND local_cover_resource_id IS :expectedResourceId")
    suspend fun compareAndSetLocalCoverResourceId(identityKey: String, format: String, originalSha256: String, originalSizeBytes: Long, expectedResourceId: String?, resourceId: String): Int

    @Query("DELETE FROM books WHERE identity_key = :identityKey AND origin = 'local'")
    suspend fun deleteLocalPublicationBook(identityKey: String): Int

    @Query("SELECT * FROM library_entries WHERE identity_key = :identityKey")
    suspend fun libraryEntryByIdentityKey(identityKey: String): LibraryEntryEntity?

    @Query("UPDATE library_entries SET local_pin = 1 WHERE identity_key = :identityKey AND local_pin = 0")
    suspend fun pinLibraryEntryByIdentityKey(identityKey: String): Int

    @Query("UPDATE library_entries SET local_pin = 0 WHERE identity_key = :identityKey AND local_pin = 1")
    suspend fun unpinLibraryEntryByIdentityKey(identityKey: String): Int

    @Query("UPDATE library_entries SET rating = :rating WHERE identity_key = :identityKey")
    suspend fun updateRatingByIdentityKey(identityKey: String, rating: Int?): Int

    @Query("UPDATE library_entries SET read_later = :readLater WHERE identity_key = :identityKey")
    suspend fun updateReadLaterByIdentityKey(identityKey: String, readLater: Boolean): Int

    @Query("UPDATE library_entries SET display_order = :displayOrder WHERE identity_key = :identityKey")
    suspend fun updateLibraryDisplayOrderByIdentityKey(identityKey: String, displayOrder: Int): Int

    @Query("SELECT * FROM local_book_tags WHERE identity_key = :identityKey ORDER BY normalized_tag")
    suspend fun localTagsByIdentityKey(identityKey: String): List<LocalBookTagEntity>

    @Query("DELETE FROM local_book_tags WHERE identity_key = :identityKey")
    suspend fun deleteLocalTagsByIdentityKey(identityKey: String)

    @Query("DELETE FROM manual_collection_memberships WHERE identity_key = :identityKey")
    suspend fun deleteManualMembershipsByIdentityKey(identityKey: String): Int

    @Query("DELETE FROM manual_collection_memberships WHERE collection_id = :collectionId AND identity_key = :identityKey")
    suspend fun deleteManualMembershipByIdentityKey(collectionId: String, identityKey: String): Int

    @Query("UPDATE manual_collection_memberships SET display_order = :displayOrder WHERE collection_id = :collectionId AND identity_key = :identityKey")
    suspend fun updateManualMembershipOrderByIdentityKey(collectionId: String, identityKey: String, displayOrder: Long): Int

    @Query("SELECT * FROM reading_progress WHERE identity_key = :identityKey")
    suspend fun progressByIdentityKey(identityKey: String): ReadingProgressEntity?

    @Query("UPDATE reading_progress SET content_id = :contentId, revision = :revision, block_id = :blockId, text_anchor_digest = :textAnchorDigest, character_offset = :characterOffset, chapter_progress = :chapterProgress, book_progress = :bookProgress, updated_at_epoch_second = :updatedAtEpochSecond, updated_at_nano = :updatedAtNano WHERE identity_key = :identityKey AND (updated_at_epoch_second < :updatedAtEpochSecond OR (updated_at_epoch_second = :updatedAtEpochSecond AND updated_at_nano < :updatedAtNano))")
    suspend fun updateProgressIfNewerByIdentityKey(identityKey: String, contentId: String, revision: String?, blockId: String?, textAnchorDigest: String?, characterOffset: Int?, chapterProgress: Double?, bookProgress: Double?, updatedAtEpochSecond: Long, updatedAtNano: Int): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReaderHistoryIfAbsentByIdentityKey(entity: ReaderHistoryEntity): Long

    @Query("SELECT * FROM reader_history WHERE identity_key = :identityKey")
    suspend fun readerHistoryByIdentityKey(identityKey: String): ReaderHistoryEntity?

    @Query("UPDATE reader_history SET last_visited_at_epoch_second = :visitedAtEpochSecond, last_visited_at_nano = :visitedAtNano WHERE identity_key = :identityKey AND (last_visited_at_epoch_second < :visitedAtEpochSecond OR (last_visited_at_epoch_second = :visitedAtEpochSecond AND last_visited_at_nano < :visitedAtNano))")
    suspend fun updateReaderHistoryIfNewerByIdentityKey(identityKey: String, visitedAtEpochSecond: Long, visitedAtNano: Int): Int

    @Query("SELECT chapter_id FROM completed_chapters WHERE identity_key = :identityKey ORDER BY completed_at_epoch_second, completed_at_nano, chapter_id")
    suspend fun completedChapterIdsByIdentityKey(identityKey: String): List<String>

    @Query("DELETE FROM reader_bookmarks WHERE identity_key = :identityKey")
    suspend fun deleteReaderBookmarksByIdentityKey(identityKey: String): Int

    @Query("DELETE FROM reader_bookmarks WHERE identity_key = :identityKey AND bookmark_position_key = :positionKey")
    suspend fun deleteReaderBookmarkByIdentityKey(identityKey: String, positionKey: String): Int

    @Query("SELECT * FROM reader_bookmarks WHERE identity_key = :identityKey ORDER BY bookmark_position_key LIMIT :limit")
    suspend fun firstBookmarkPageByIdentityKey(identityKey: String, limit: Int): List<ReaderBookmarkEntity>

    @Query("SELECT COUNT(*) FROM reader_bookmarks WHERE identity_key = :identityKey")
    suspend fun readerBookmarkCountByIdentityKey(identityKey: String): Int

    @Query("SELECT * FROM reader_bookmarks WHERE identity_key = :identityKey AND bookmark_position_key > :afterPositionKey ORDER BY bookmark_position_key LIMIT :limit")
    suspend fun bookmarkPageAfterByIdentityKey(identityKey: String, afterPositionKey: String, limit: Int): List<ReaderBookmarkEntity>

}
