/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.app.Application
import android.content.BroadcastReceiver
import android.content.pm.ApplicationInfo
import android.util.Log
import org.tsuyomi.core.network.SourceReadTrace
import androidx.annotation.VisibleForTesting
import androidx.room.Room
import androidx.work.WorkManager
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tsuyomi.core.database.MIGRATION_1_2
import org.tsuyomi.core.database.MIGRATION_2_3
import org.tsuyomi.core.database.MIGRATION_3_4
import org.tsuyomi.core.database.MIGRATION_4_5
import org.tsuyomi.core.database.MIGRATION_5_6
import org.tsuyomi.core.database.MIGRATION_6_7
import org.tsuyomi.core.database.MIGRATION_7_8
import org.tsuyomi.core.database.MIGRATION_8_9
import org.tsuyomi.core.database.MIGRATION_9_10
import org.tsuyomi.core.database.MIGRATION_10_11
import org.tsuyomi.core.database.MIGRATION_11_12
import org.tsuyomi.core.database.MIGRATION_12_13
import org.tsuyomi.core.database.MIGRATION_13_14
import org.tsuyomi.core.database.MIGRATION_14_15
import org.tsuyomi.core.database.MIGRATION_15_16
import org.tsuyomi.core.database.MIGRATION_16_17
import org.tsuyomi.core.database.MIGRATION_17_18
import org.tsuyomi.core.database.MIGRATION_18_19
import org.tsuyomi.core.database.MIGRATION_19_20
import org.tsuyomi.core.database.MIGRATION_20_21
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.RoomTransferRepository
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.core.preferences.DataStoreDisplayPreferencesRepository
import org.tsuyomi.core.display.DisplayController
import org.tsuyomi.core.display.LocalDeviceClassifier
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.shared.librarydomain.UpdateAccess
import org.tsuyomi.shared.librarydomain.UpdateSessionLease
import org.tsuyomi.core.preferences.InterfacePreferencesResetter
import org.tsuyomi.core.preferences.LibraryPreferencesRepository
import org.tsuyomi.core.preferences.PortableReaderPreferencesRepository
import org.tsuyomi.core.preferences.createAppPreferencesDataStore

class TsuyomiApplication : Application() {
    internal val extensionMutationMutex = kotlinx.coroutines.sync.Mutex()
    internal val sourceCredentials by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        org.tsuyomi.core.security.SourceCredentialStore(this)
    }
    internal val verifiedBrowserIdleSlot by lazy {
        org.tsuyomi.core.webview.VerifiedBrowserGetTransport.IdleBrowserSlot()
    }
    @set:VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal var sourceSearchProviderFactory: ((SourceInstallController) -> SourceSearchSessionProvider)? = null
    internal val officialRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OfficialRepositoryConfiguration.createClient(this)
    }
    internal val repositorySubscriptions by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        org.tsuyomi.source.extensionmanager.RepositorySubscriptionRegistry(
            java.io.File(noBackupFilesDir, "repository-subscriptions"),
        )
    }
    internal val packageTrust by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        org.tsuyomi.source.extensionmanager.PackageTrustRegistry(
            java.io.File(noBackupFilesDir, "package-trust"),
        )
    }

    val preferencesDataStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        createAppPreferencesDataStore(applicationContext)
    }
    val displayController: DisplayController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DisplayController(
            repository = DataStoreDisplayPreferencesRepository(preferencesDataStore),
            classifier = LocalDeviceClassifier(),
        )
    }

    private val database: TsuyomiDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Room.databaseBuilder(applicationContext, TsuyomiDatabase::class.java, "tsuyomi.db")
            .addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
                MIGRATION_13_14,
                MIGRATION_14_15,
                MIGRATION_15_16,
                MIGRATION_16_17,
                MIGRATION_17_18,
                MIGRATION_18_19,
                MIGRATION_19_20,
                MIGRATION_20_21,
            )
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    // Both SDK and native accepted writes lose live ownership on process death; never replay.
                    db.execSQL("UPDATE remote_library_reconciliation SET state='UNRESOLVED',revision=revision+1 WHERE state='IN_FLIGHT'")
                    db.execSQL("UPDATE remote_library_reconciliation SET state='CANCELLED',revision=revision+1 WHERE state='PENDING_USER_ACTION'")
                }
            })
            .build()
    }
    @get:VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val databaseForTesting: TsuyomiDatabase
        get() = database
    val libraryRepository: RoomLibraryRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        RoomLibraryRepository(database)
    }
    val transferRepository: RoomTransferRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        RoomTransferRepository(database)
    }
    internal val localPublications by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LocalPublicationManager(this)
    }
    val libraryPreferencesRepository: LibraryPreferencesRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LibraryPreferencesRepository(preferencesDataStore)
    }
    val readerPreferencesRepository: PortableReaderPreferencesRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PortableReaderPreferencesRepository(preferencesDataStore)
    }
    internal val transferCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TransferCoordinator(this, transferRepository, readerPreferencesRepository)
    }
    val interfacePreferencesResetter: InterfacePreferencesResetter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        InterfacePreferencesResetter(preferencesDataStore)
    }
    private val updateRuntime: UpdateRuntime by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        UpdateRuntime(applicationContext, database, libraryRepository)
    }
    val updateCoordinator: UpdateCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        updateRuntime.coordinator
    }
    val updateScheduler: UpdateScheduler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        updateRuntime.scheduler
    }
    internal val updateAccess: UpdateAccess get() = updateRuntime.access
    internal suspend fun updateReadAuthority(sourceId: String) = updateAccess.current(sourceId)?.read

    internal suspend fun publishSmartUpdateProjection(
        isCurrent: suspend () -> Boolean,
        publish: (Boolean) -> Unit,
    ) = SourceGatewayFactory.withSourcePublication(this) {
        val revision = updateAccess.publish {
            if (isCurrent()) sourceCredentials.handoverChanges.value else null
        }
        // Release the asynchronous credential permit before dispatching Main; a synchronous
        // browser writer there may already be waiting for the same permit.
        withContext(Dispatchers.Main.immediate) {
            val operation = currentCoroutineContext()
            SourceGatewayFactory.withSourceCredentialPublication(this@TsuyomiApplication) {
                operation.ensureActive()
                publish(revision != null && revision == sourceCredentials.handoverChanges.value)
            }
        }
    }

    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val importRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        // The isolated parser owns descriptors only, never app storage, sessions or background work.
        val parserProcess = "$packageName:publication_parser"
        val processName = Application.getProcessName()
        if (processName == parserProcess || processName.startsWith("$parserProcess:")) return
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            SourceReadTrace.installDebugSink { event ->
                Log.d("TsuyomiReadTrace", "op=${event.operationId} read=${event.readId} req=${event.requestId} " +
                    "operation=${event.operation} stage=${event.stage} outcome=${event.outcome} reason=${event.reason} " +
                    "elapsed_us=${event.elapsedUs} first_stage=${event.firstStage} first_reason=${event.firstReason} " +
                    "first_req=${event.firstRequestId} status=${event.status} bytes=${event.bytes} reads=${event.reads} " +
                    "count=${event.count} owned=${event.owned} open=${event.open} dropped=${event.droppedEvents} " +
                    "host=${event.host} protocol=${event.protocol} reused=${event.reusedConnection} " +
                    "exception=${event.exceptionClass} frames=${event.frames.joinToString(",")}")
            }
        }
        transferCoordinator.startRecovery(importRecoveryScope)
        updateScope.launch { updateRuntime.restore() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        org.tsuyomi.core.media.api.CoverRepositoryFactory.trimMemory(level)
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        org.tsuyomi.core.media.api.CoverRepositoryFactory.evictAllMemory()
    }


    internal fun cancelUpdatesFromNotification(
        expectedSessionId: String,
        expectedOwnerToken: String,
        expectedLeaseExpiresAt: Long,
        workId: UUID,
        pendingResult: BroadcastReceiver.PendingResult,
    ) {
        updateScope.launch {
            try {
                val lease = UpdateSessionLease(
                    id = expectedSessionId,
                    ownerToken = expectedOwnerToken,
                    expiresAt = expectedLeaseExpiresAt,
                )
                if (updateCoordinator.cancel(lease)) {
                    WorkManager.getInstance(applicationContext).cancelWorkById(workId)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
