/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.MIGRATION_17_18
import org.tsuyomi.core.database.MIGRATION_18_19
import org.tsuyomi.core.database.MIGRATION_19_20
import org.tsuyomi.core.database.MIGRATION_20_21
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.librarydomain.ProgressWriteResult
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument

@RunWith(AndroidJUnit4::class)
class ReaderProgressMigrationInstrumentedTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        requireNotNull(TsuyomiDatabase::class.java.canonicalName),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migratedRoom17ProgressRestoresInReaderAndSurvivesCaptureAndReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "reader-progress-room17-${UUID.randomUUID()}"
        val book = BookIdentity.Remote("fixture.reader", "retained")
        val document = ReaderDocument(
            identity = DocumentIdentity(book, "chapter"),
            title = "Chapter",
            blocks = listOf(ReaderBlock.Paragraph("p-1", "First paragraph"), ReaderBlock.Paragraph("p-3", "0123456789")),
        )
        fun openDatabase() = Room.databaseBuilder(context, TsuyomiDatabase::class.java, databaseName)
            .addMigrations(MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21)
            .build()
        try {
            helper.createDatabase(databaseName, 17).use { db ->
                val identity = arrayOf(book.storageKey, book.sourceId, book.remoteBookId)
                db.execSQL(
                    "INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Existing',10,0,20,0)",
                    identity,
                )
                db.execSQL(
                    "INSERT INTO reading_progress(identity_key,source_id,remote_book_id,content_id,block_id,character_offset,updated_at_epoch_second,updated_at_nano) VALUES (?,?,?,'chapter','p-3',7,30,0)",
                    identity,
                )
            }

            val migrated = openDatabase()
            val observed = try {
                val library = RoomLibraryRepository(migrated)
                val retained = requireNotNull(library.progress(book))
                val reader = ReaderDocumentSession(document, retained.locator, ReaderPresentation.SCROLL)
                assertEquals(1, reader.position.blockIndex)
                assertEquals(7, reader.position.characterOffset)
                assertEquals(LocatorPrecision.DEGRADED, reader.position.precision)
                ReadingProgress(book, reader.capture(Instant.ofEpochSecond(31))).also {
                    assertEquals(ProgressWriteResult.APPLIED, library.saveProgress(it))
                }
            } finally { migrated.close() }

            val reopened = openDatabase()
            try {
                val retained = requireNotNull(RoomLibraryRepository(reopened).progress(book))
                assertEquals(observed, retained)
                val position = ReaderDocumentSession(document, retained.locator, ReaderPresentation.PAGED).position
                assertEquals(1, position.blockIndex)
                assertEquals(7, position.characterOffset)
                assertEquals(LocatorPrecision.DEGRADED, position.precision)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(databaseName) }
    }
}
