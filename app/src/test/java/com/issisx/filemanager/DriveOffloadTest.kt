package com.issisx.filemanager

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Main-path verification for DriveOffload and OffloadJournal using real disposable files,
 * real Android SQLite (Robolectric), and an in-process Drive v3 resumable-upload harness.
 * Note: Not a substitute for live Google OAuth / live Drive API device verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveOffloadTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var dbName: String
    private lateinit var journal: OffloadJournal
    private lateinit var transport: LocalDriveTransport

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = Files.createTempDirectory("drive-offload-test-").toFile().canonicalFile
        dbName = "drive-offload-test-${UUID.randomUUID()}.db"
        journal = OffloadJournal(context, dbName)
        transport = LocalDriveTransport()
    }

    @After
    fun tearDown() {
        DriveTransferService.clientFactory = { req, j ->
            DriveOffload(
                initialToken = req.token,
                journal = j,
                tokenRefresher = req.tokenRefresher,
                expectedAccountId = req.account.id
            )
        }
        DriveTransferService.resetForTest()
        journal.close()
        context.deleteDatabase(dbName)
        context.deleteDatabase("drive_offload.db")
        root.deleteRecursively()
    }

    private fun createFile(relativePath: String, content: ByteArray): Recovery.Item {
        val f = File(root, relativePath)
        f.parentFile?.mkdirs()
        f.writeBytes(content)
        return Recovery.Item(f, relativePath, f.length(), f.lastModified())
    }

    private fun newClient(
        token: String = transport.validToken,
        tokenRefresher: (() -> String?)? = null,
        storageAllowed: () -> Boolean = { true },
        chunkSizeBytes: Int = 256 * 1024
    ): DriveOffload = DriveOffload(
        initialToken = token,
        journal = journal,
        tokenRefresher = tokenRefresher,
        transport = transport,
        storageAllowed = storageAllowed,
        chunkSizeBytes = chunkSizeBytes,
        sleepMillis = { /* fast deterministic retries in unit tests */ },
        maxRetries = 3
    )

    @Test
    fun batchUploadVerifiesContentAndRetainsOriginals() {
        val small = createFile("docs/report.txt", "verified drive batch payload".repeat(200).toByteArray())
        val multiChunk = createFile("media/clip.bin", ByteArray(600 * 1024) { (it * 31).toByte() })
        val empty = createFile("docs/empty.txt", ByteArray(0))

        val client = newClient()
        val account = client.account()
        assertEquals("acct-1", account.id)
        assertEquals("tester@example.com", account.email)
        assertEquals(10_000_000_000L, account.quotaAvailable)

        val result = client.uploadBatch(root, account, listOf(small, multiChunk, empty))
        assertEquals(3, result.verified)
        assertEquals(0, result.failed)
        assertFalse(result.cancelled)

        // Originals must never be removed by upload.
        assertTrue(small.file.exists())
        assertTrue(multiChunk.file.exists())
        assertTrue(empty.file.exists())

        // Receipts persisted and remote content matches byte-for-byte.
        val receipts = journal.receipts(account.id)
        assertEquals(3, receipts.size)
        assertTrue(receipts.all { it.verified && !it.removed && it.status == OffloadJournal.Status.VERIFIED })
        val multiReceipt = receipts.first { it.path == multiChunk.path }
        assertArrayEquals(multiChunk.file.readBytes(), transport.storedBytes(multiReceipt.remote))
    }

    @Test
    fun interruptedBatchPersistsAndResumesFromConfirmedOffset() {
        val large = createFile("backup/archive.bin", ByteArray(700 * 1024) { (it * 17).toByte() })
        val second = createFile("backup/notes.txt", "second file in batch".toByteArray())

        val firstClient = newClient(chunkSizeBytes = 256 * 1024)
        val account = firstClient.account()
        var cancelledOnce = false

        val interrupted = firstClient.uploadBatch(
            root,
            account,
            listOf(large, second),
            object : DriveOffload.BatchListener {
                override fun onItemProgress(
                    index: Int,
                    total: Int,
                    item: Recovery.Item,
                    itemSent: Long,
                    itemTotal: Long,
                    batchSent: Long,
                    batchTotal: Long
                ) {
                    if (!cancelledOnce && index == 0 && itemSent >= 256 * 1024) {
                        cancelledOnce = true
                        firstClient.cancel()
                    }
                }
            }
        )
        assertTrue(interrupted.cancelled)
        assertEquals(0, interrupted.verified)

        // Close and reopen journal to verify persistence across restarts.
        journal.close()
        journal = OffloadJournal(context, dbName)
        val persisted = journal.allReceipts()
        assertEquals(2, persisted.size)
        val pausedLarge = persisted.first { it.path == large.path }
        val queuedSecond = persisted.first { it.path == second.path }
        assertEquals(OffloadJournal.Status.PAUSED, pausedLarge.status)
        assertTrue(pausedLarge.session.isNotEmpty())
        assertEquals(OffloadJournal.Status.QUEUED, queuedSecond.status)

        // Resume with a fresh client: should probe session and complete both files.
        val resumeClient = newClient(chunkSizeBytes = 256 * 1024)
        val resumed = resumeClient.uploadBatch(root, account, listOf(large, second))
        assertEquals(2, resumed.verified)
        assertEquals(0, resumed.failed)
        assertTrue(transport.probeRequests.get() >= 1)
        assertArrayEquals(large.file.readBytes(), transport.storedBytes(pausedLarge.remote))
    }

    @Test
    fun transientRateLimitAnd401TokenRefreshRecoverAutomatically() {
        val file = createFile("docs/retry.bin", ByteArray(300 * 1024) { (it * 7).toByte() })
        transport.failNextChunkResponses.addAll(listOf(429, 503))

        var refreshed = false
        val client = newClient(
            token = "expired-token",
            tokenRefresher = {
                refreshed = true
                transport.validToken
            },
            chunkSizeBytes = 256 * 1024
        )
        val account = client.account()
        assertTrue("Expected silent token refresh on HTTP 401", refreshed)

        val entry = client.upload(root, file, account, { _, _ -> })
        assertTrue(entry.verified)
        assertArrayEquals(file.file.readBytes(), transport.storedBytes(entry.remote))
    }

    @Test
    fun approvedLocalRemovalRequiresFreshRemoteAndLocalVerification() {
        val good = createFile("clean/good.bin", "safe to remove after verify".toByteArray())
        val tamperedLocal = createFile("clean/changed.bin", "original local content".toByteArray())
        val trashedRemote = createFile("clean/trashed.bin", "remote will be trashed".toByteArray())

        val client = newClient()
        val account = client.account()
        val batch = client.uploadBatch(root, account, listOf(good, tamperedLocal, trashedRemote))
        assertEquals(3, batch.verified)

        val goodEntry = journal.findByFile(account.id, good)!!
        val changedEntry = journal.findByFile(account.id, tamperedLocal)!!
        val trashedEntry = journal.findByFile(account.id, trashedRemote)!!

        // 1. Tampered local content must block deletion and keep local file.
        tamperedLocal.file.writeBytes("modified local content".toByteArray())
        try {
            client.removeVerified(root, account, tamperedLocal, changedEntry)
            fail("Expected modified local file to block deletion")
        } catch (_: IllegalArgumentException) {
            assertTrue(tamperedLocal.file.exists())
        }

        // 2. Trashed remote copy must block deletion, retain local file, and mark receipt unverified.
        transport.markTrashed(trashedEntry.remote)
        try {
            client.removeVerified(root, account, trashedRemote, trashedEntry)
            fail("Expected trashed remote file to block deletion")
        } catch (e: DriveOffload.DriveException) {
            assertEquals(DriveOffload.ErrorKind.REMOTE_INVALID, e.kind)
            assertTrue(trashedRemote.file.exists())
            val updated = journal.findByFile(account.id, trashedRemote)!!
            assertFalse(updated.verified)
            assertEquals(OffloadJournal.Status.FAILED, updated.status)
        }

        // 3. Re-uploading a previously trashed file allocates a fresh remote ID and succeeds.
        val reuploaded = client.upload(root, trashedRemote, account, { _, _ -> })
        assertTrue(reuploaded.verified)
        assertTrue(reuploaded.remote != trashedEntry.remote)

        // 4. Revoked storage permission must block deletion.
        val deniedClient = newClient(storageAllowed = { false })
        try {
            deniedClient.removeVerified(root, account, good, goodEntry)
            fail("Expected revoked storage permission to block deletion")
        } catch (_: IllegalStateException) {
            assertTrue(good.file.exists())
        }

        // 5. Verified remote + unchanged local + permission granted deletes local original.
        val deleted = client.removeVerified(root, account, good, goodEntry)
        assertEquals(good.path, deleted.source.path)
        assertFalse(good.file.exists())
    }

    @Test
    fun journalMigratesV1SchemaNonDestructively() {
        val v1DbName = "drive-v1-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(v1DbName)
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.version = 1
            db.execSQL(
                "CREATE TABLE transfers(account TEXT NOT NULL,path TEXT NOT NULL,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,sha TEXT NOT NULL,remote TEXT NOT NULL,session TEXT NOT NULL,verified INTEGER NOT NULL,removed INTEGER NOT NULL,PRIMARY KEY(account,path,bytes,modified,sha))"
            )
            val sha = "a".repeat(64)
            db.execSQL(
                "INSERT INTO transfers VALUES('acct-1','Download/old.zip',1024,1700000000000,'$sha','remote_v1','',1,0)"
            )
            db.execSQL(
                "INSERT INTO transfers VALUES('acct-1','Download/pending.zip',2048,1700000000000,'$sha','remote_v1_p','https://www.googleapis.com/upload/s1',0,0)"
            )
        }

        val migrated = OffloadJournal(context, v1DbName)
        try {
            val entries = migrated.allReceipts()
            assertEquals(2, entries.size)
            val verified = entries.first { it.path == "Download/old.zip" }
            val pending = entries.first { it.path == "Download/pending.zip" }
            assertEquals(OffloadJournal.Status.VERIFIED, verified.status)
            assertEquals(1024L, verified.bytesUploaded)
            assertEquals(OffloadJournal.UNKNOWN_DEST_ID, verified.destFolderId)
            assertTrue(verified.hasUnknownDestination)
            assertEquals("Unknown folder", verified.destinationSummary())
            assertEquals(OffloadJournal.Status.PAUSED, pending.status)
            assertEquals("https://www.googleapis.com/upload/s1", pending.session)
            assertEquals(OffloadJournal.UNKNOWN_DEST_ID, pending.destFolderId)
            assertTrue(pending.hasUnknownDestination)
        } finally {
            migrated.close()
            context.deleteDatabase(v1DbName)
        }
    }

    @Test
    fun httpsTransportRejectsUnexpectedHostsAndCleartext() {
        val https = DriveOffload.HttpsDriveTransport()
        try {
            https.execute("http://www.googleapis.com/drive/v3/about", "GET", "tok")
            fail("Expected HTTP endpoint to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            https.execute("https://evil.example.com/drive/v3/about", "GET", "tok")
            fail("Expected non-Google host to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun mirrorFoldersCreatesAndReusesNestedDriveFoldersWithoutDuplicates() {
        val photo1 = createFile("DCIM/Camera/img1.jpg", "photo one payload".toByteArray())
        val photo2 = createFile("DCIM/Camera/img2.jpg", "photo two payload".toByteArray())
        val dl = createFile("Download/manual.pdf", "manual pdf payload".toByteArray())
        val topLevel = createFile("notes.txt", "root level file".toByteArray())

        val client1 = newClient()
        val account = client1.account()
        val firstBatch = client1.uploadBatch(root, account, listOf(photo1, dl, topLevel), mirrorFolders = true)
        assertEquals(3, firstBatch.verified)
        assertEquals(0, firstBatch.failed)

        // Expected folder tree: root("File Manager Offloads"), "DCIM", "DCIM/Camera", "Download" = 4 folders total.
        assertEquals(4, transport.folderCount())
        val rootFolderId = transport.folderIdByPath("")!!
        val cameraFolderId = transport.folderIdByPath("DCIM/Camera")!!
        val downloadFolderId = transport.folderIdByPath("Download")!!

        assertEquals(cameraFolderId, transport.storedParent(journal.findByFile(account.id, photo1, mirrorFolders = true)!!.remote))
        assertEquals(downloadFolderId, transport.storedParent(journal.findByFile(account.id, dl, mirrorFolders = true)!!.remote))
        assertEquals(rootFolderId, transport.storedParent(journal.findByFile(account.id, topLevel, mirrorFolders = true)!!.remote))

        // A brand-new client (empty in-memory folderCache) should query Drive and reuse existing folders without creating duplicates.
        val client2 = newClient()
        val secondBatch = client2.uploadBatch(root, account, listOf(photo2), mirrorFolders = true)
        assertEquals(1, secondBatch.verified)
        assertEquals(4, transport.folderCount())
        assertEquals(cameraFolderId, transport.storedParent(journal.findByFile(account.id, photo2, mirrorFolders = true)!!.remote))
    }

    @Test
    fun mirroredRootCannotCollideWithActualRootNamedDirectory() {
        val top = createFile("top.txt", "top".toByteArray())
        val nested = createFile("__root__/nested.txt", "nested".toByteArray())
        val client = newClient()
        val account = client.account()
        assertEquals(2, client.uploadBatch(root, account, listOf(top, nested), mirrorFolders = true).verified)
        assertEquals(2, transport.folderCount())
        val rootId = transport.folderIdByPath("")!!
        val nestedId = transport.folderIdByPath("__root__")!!
        assertTrue(rootId != nestedId)
        assertEquals(rootId, transport.storedParent(journal.findByFile(account.id, top, mirrorFolders = true)!!.remote))
        assertEquals(nestedId, transport.storedParent(journal.findByFile(account.id, nested, mirrorFolders = true)!!.remote))
    }

    @Test
    fun lostFolderCreationResponseRetriesSameIdAndReusesFolder() {
        val first = createFile("nested/a.txt", "first".toByteArray())
        val second = createFile("nested/b.txt", "second".toByteArray())
        val client = newClient()
        val account = client.account()
        transport.loseNextFolderCreateResponse.set(true)
        assertEquals(1, client.uploadBatch(root, account, listOf(first), mirrorFolders = true).verified)
        assertEquals(1, transport.folderCreateConflicts.get())
        assertEquals(2, transport.folderCount())
        assertEquals(1, newClient().uploadBatch(root, account, listOf(second), mirrorFolders = true).verified)
        assertEquals(2, transport.folderCount())
        val folderId = transport.folderIdByPath("nested")!!
        assertEquals(folderId, transport.storedParent(journal.findByFile(account.id, first, mirrorFolders = true)!!.remote))
        assertEquals(folderId, transport.storedParent(journal.findByFile(account.id, second, mirrorFolders = true)!!.remote))
    }

    @Test
    fun driveTransferServiceRunsBatchAndSupportsPause() {
        val item1 = createFile("DCIM/batch_a.bin", ByteArray(300 * 1024) { (it * 13).toByte() })
        val item2 = createFile("DCIM/batch_b.bin", ByteArray(300 * 1024) { (it * 29).toByte() })
        val account = newClient().account()

        DriveTransferService.clientFactory = { req, serviceJournal ->
            DriveOffload(
                initialToken = req.token,
                journal = serviceJournal,
                tokenRefresher = req.tokenRefresher,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 128 * 1024,
                sleepMillis = {},
                maxRetries = 2
            )
        }

        val started = DriveTransferService.startBatch(
            context,
            DriveTransferService.JobRequest(
                token = transport.validToken,
                account = account,
                root = root,
                items = listOf(item1, item2),
                mirrorFolders = true
            )
        )
        assertTrue("Expected DriveTransferService.startBatch to accept job", started)
        // Starting a second batch while one is active must be rejected.
        assertFalse(
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(item1), mirrorFolders = false)
            )
        )

        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        assertNotNull("Expected foreground service start intent", startIntent)
        // Access token must never be placed in Intent extras.
        assertTrue(startIntent.extras == null || startIntent.extras!!.isEmpty)

        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertFalse("Expected background batch to finish within timeout", DriveTransferService.isRunning())
        val finalState = DriveTransferService.state
        assertNotNull(finalState.lastResult)
        assertEquals(2, finalState.lastResult!!.verified)
        assertEquals(0, finalState.lastResult!!.failed)
        assertEquals(100, finalState.batchPercent)

        // Verify pause mid-transfer cleanly cancels and leaves partial progress resumable.
        val pauseItem = createFile("DCIM/pause_me.bin", ByteArray(512 * 1024) { (it * 5).toByte() })
        val chunkLatch = CountDownLatch(1)
        transport.onChunkHook = {
            chunkLatch.countDown()
            DriveTransferService.requestPause()
        }
        assertTrue(
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(pauseItem), mirrorFolders = false)
            )
        )
        val secondIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        controller.withIntent(secondIntent).startCommand(0, 2)
        assertTrue("Expected at least one chunk before pause", chunkLatch.await(5, TimeUnit.SECONDS))

        val pauseDeadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < pauseDeadline) {
            Thread.sleep(20)
        }
        assertFalse(DriveTransferService.isRunning())
        assertTrue("Expected paused batch to report cancelled=true", DriveTransferService.state.lastResult!!.cancelled)
        assertTrue("Original file must remain untouched after pause", pauseItem.file.exists())

        transport.onChunkHook = null
        controller.destroy()
    }

    @Test
    fun refreshedTokenForDifferentOrUnverifiableAccountPausesWithoutUploading() {
        val file = createFile("docs/sensitive.bin", ByteArray(300 * 1024) { (it * 11).toByte() })
        val account = newClient().account()

        // Case A: 401 refresh returns a token belonging to a DIFFERENT Google Drive account (acct-2).
        transport.forceNextChunk401.set(true)
        val mismatchClient = DriveOffload(
            initialToken = transport.validToken,
            journal = journal,
            tokenRefresher = { transport.otherAccountToken },
            transport = transport,
            storageAllowed = { true },
            chunkSizeBytes = 128 * 1024,
            sleepMillis = {},
            maxRetries = 2,
            expectedAccountId = account.id
        )
        val mismatchResult = mismatchClient.uploadBatch(root, account, listOf(file))
        assertTrue("Expected mismatch batch to pause", mismatchResult.cancelled)
        assertEquals(0, mismatchResult.verified)
        assertEquals(0, mismatchResult.failed)
        assertEquals(1, mismatchResult.paused)
        assertNotNull(mismatchResult.blocker)
        assertEquals(0, transport.uploadCountForToken(transport.otherAccountToken))
        assertTrue("Original file must remain untouched", file.file.exists())
        val pausedEntry = journal.findByFile(account.id, file)!!
        assertEquals(OffloadJournal.Status.PAUSED, pausedEntry.status)

        // Case B: 401 refresh returns a token whose /about account identity cannot be verified.
        transport.forceNextChunk401.set(true)
        val unverifiableClient = DriveOffload(
            initialToken = transport.validToken,
            journal = journal,
            tokenRefresher = { transport.unverifiableToken },
            transport = transport,
            storageAllowed = { true },
            chunkSizeBytes = 128 * 1024,
            sleepMillis = {},
            maxRetries = 2,
            expectedAccountId = account.id
        )
        val unverifiableResult = unverifiableClient.uploadBatch(root, account, listOf(file))
        assertTrue("Expected unverifiable token refresh to pause", unverifiableResult.cancelled)
        assertEquals(0, unverifiableResult.verified)
        assertEquals(0, transport.uploadCountForToken(transport.unverifiableToken))
        assertTrue(file.file.exists())
    }

    @Test
    fun rejectedForegroundServiceStartRollsBackStateWithoutCrash() {
        val file = createFile("docs/fgs.bin", "fgs payload".toByteArray())
        val account = newClient().account()
        val rejectingApp = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException simulated")
            }
        }

        val started = DriveTransferService.startBatch(
            rejectingApp,
            DriveTransferService.JobRequest(
                token = transport.validToken,
                account = account,
                root = root,
                items = listOf(file),
                mirrorFolders = true
            )
        )
        assertFalse("Rejected foreground service launch must return false", started)
        assertFalse("Service state must not stay wedged as running", DriveTransferService.isRunning())
        assertNotNull(DriveTransferService.lastStartError)

        // Verify a subsequent valid launch succeeds (proving pendingJob was rolled back).
        DriveTransferService.clientFactory = { req, serviceJournal ->
            DriveOffload(
                initialToken = req.token,
                journal = serviceJournal,
                tokenRefresher = req.tokenRefresher,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 128 * 1024,
                sleepMillis = {},
                maxRetries = 2,
                expectedAccountId = req.account.id
            )
        }
        assertTrue(
            "Subsequent foreground launch should succeed after rollback",
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(file), mirrorFolders = false)
            )
        )
        val intent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, intent)
            .create()
            .startCommand(0, 1)
        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(1, DriveTransferService.state.lastResult!!.verified)
        controller.destroy()
    }

    @Test
    fun earlyPauseBeforeServiceStartPreventsUploadAndMarksPaused() {
        val file = createFile("DCIM/early_pause.bin", ByteArray(256 * 1024) { (it * 3).toByte() })
        val account = newClient().account()

        DriveTransferService.clientFactory = { req, serviceJournal ->
            DriveOffload(
                initialToken = req.token,
                journal = serviceJournal,
                tokenRefresher = req.tokenRefresher,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 128 * 1024,
                sleepMillis = {},
                maxRetries = 2,
                expectedAccountId = req.account.id
            )
        }

        assertTrue(
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(file), mirrorFolders = false)
            )
        )
        // Pause immediately BEFORE onStartCommand / worker thread even starts.
        DriveTransferService.requestPause()

        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertFalse(DriveTransferService.isRunning())
        val result = DriveTransferService.state.lastResult!!
        assertTrue("Early pause must cancel batch", result.cancelled)
        assertEquals(0, result.verified)
        assertEquals(0, transport.uploadCountForToken(transport.validToken))
        assertTrue("Original file must remain intact", file.file.exists())
        controller.destroy()
    }

    @Test
    fun mirrorFoldersHandlesDeepNestedLongUtf8PathsWithinDrivePropertyLimit() {
        val deepDir = "Documents/2026-Projects/Android-Backups/アーカイブ-日本語フォルダ/Very-Long-Nested-Subdirectory-Name-Exceeding-Google-Drive-124-Byte-AppProperty-Limit/Final-Export"
        assertTrue(
            "Test path must exceed Drive's 117-byte raw value ceiling",
            deepDir.toByteArray(Charsets.UTF_8).size > 150
        )
        val f1 = createFile("$deepDir/file_one.bin", "first deep payload".toByteArray())
        val f2 = createFile("$deepDir/file_two.bin", "second deep payload".toByteArray())

        val client1 = newClient()
        val account = client1.account()
        val first = client1.uploadBatch(root, account, listOf(f1), mirrorFolders = true)
        assertEquals(1, first.verified)
        assertEquals(0, first.failed)
        val countAfterFirst = transport.folderCount()
        assertEquals(7, countAfterFirst) // root + 6 nested segments

        // Cold client must look up and reuse the exact same bounded folder properties without duplicates.
        val client2 = newClient()
        val second = client2.uploadBatch(root, account, listOf(f2), mirrorFolders = true)
        assertEquals(1, second.verified)
        assertEquals(countAfterFirst, transport.folderCount())
        val deepFolderId = transport.folderIdByPath(deepDir)!!
        assertEquals(deepFolderId, transport.storedParent(journal.findByFile(account.id, f1, mirrorFolders = true)!!.remote))
        assertEquals(deepFolderId, transport.storedParent(journal.findByFile(account.id, f2, mirrorFolders = true)!!.remote))
    }

    @Test
    fun duplicateOffloadTargetsRespectsKeepOneAndExplicitSelection() {
        val keep = createFile("DCIM/keep.jpg", "same".toByteArray())
        val extra1 = createFile("Download/copy1.jpg", "same".toByteArray())
        val extra2 = createFile("Backup/copy2.jpg", "same".toByteArray())
        val members = listOf(keep, extra1, extra2)

        // Default (no manual selection): keeps copy #1, offloads only extras.
        assertEquals(listOf(extra1, extra2), RecoveryActivity.duplicateOffloadTargets(members, emptySet()))
        // After "Select extras (keep 1)": offloads only the selected extras, never the keeper.
        assertEquals(listOf(extra1, extra2), RecoveryActivity.duplicateOffloadTargets(members, setOf(extra1.path, extra2.path)))
        // Explicit user subset selection: honors exact selected items in group.
        assertEquals(listOf(extra2), RecoveryActivity.duplicateOffloadTargets(members, setOf(extra2.path, "other/unrelated.txt")))
    }

    @Test
    fun accessNotConfiguredErrorExtractsActivationUrlAndProjectId() {
        val raw403 = """
            {
              "error": {
                "code": 403,
                "message": "Google Drive API has not been used in project 987654321098 before or it is disabled. Enable it by visiting https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=987654321098 then retry.",
                "errors": [
                  {
                    "domain": "usageLimits",
                    "reason": "accessNotConfigured",
                    "message": "Google Drive API has not been used in project 987654321098 before or it is disabled."
                  }
                ],
                "status": "PERMISSION_DENIED",
                "details": [
                  {
                    "@type": "type.googleapis.com/google.rpc.Help",
                    "links": [
                      {
                        "description": "Google developers console API activation",
                        "url": "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=987654321098"
                      }
                    ]
                  },
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "SERVICE_DISABLED",
                    "domain": "googleapis.com",
                    "metadata": {
                      "consumer": "projects/987654321098",
                      "service": "drive.googleapis.com"
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        transport.customAboutResponse = DriveOffload.Response(403, raw403, null, null)
        val client = newClient()
        try {
            client.account()
            fail("Expected HTTP 403 accessNotConfigured to throw DriveException")
        } catch (e: DriveOffload.DriveException) {
            assertTrue("Expected isApiNotEnabled=true", e.isApiNotEnabled)
            assertEquals("987654321098", e.projectId)
            assertEquals(
                "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=987654321098",
                e.activationUrl
            )
        } finally {
            transport.customAboutResponse = null
        }
    }

    @Test
    fun folderBrowserListsCreatesSubfoldersAndRejectsDuplicates() {
        val client = newClient()
        val rootFolder = client.ensureDefaultOffloadRoot()
        assertEquals(DriveOffload.OFFLOAD_ROOT_FOLDER, rootFolder.name)
        assertNull(rootFolder.parentId)

        val work = client.createFolder("Work 2026", null)
        val receipts = client.createFolder("Receipts", work.id)

        val topLevel = client.listFolders(null)
        assertEquals(listOf(DriveOffload.OFFLOAD_ROOT_FOLDER, "Work 2026"), topLevel.map { it.name })

        val nested = client.listFolders(work.id)
        assertEquals(listOf(receipts), nested)

        // Duplicate name in same parent (case-insensitive) must be rejected cleanly.
        try {
            client.createFolder("receipts", work.id)
            fail("Expected duplicate folder name to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("already exists", ignoreCase = true))
        }

        // Invalid path characters must be rejected before calling the API.
        try {
            client.createFolder("bad/name", work.id)
            fail("Expected path separator in folder name to be rejected")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun persistentTransferIdentityPreventsIncorrectReceiptReuseAndSurvivesResume() {
        val bytes = ByteArray(1024 * 1024) { (it * 29).toByte() }
        val item = createFile("DCIM/Camera/trip.mp4", bytes)
        val client = newClient(chunkSizeBytes = 256 * 1024)
        val acct = client.account()
        val folderA = client.createFolder("Album A", null)
        val folderB = client.createFolder("Album B", null)

        // 1. Upload flat to Album A -> verified in Album A.
        val r1 = client.upload(
            root = root,
            item = item,
            account = acct,
            progress = { _, _ -> },
            mirrorFolders = false,
            destinationFolderId = folderA.id,
            destinationFolderName = folderA.name
        )
        assertEquals(folderA.id, transport.storedParent(r1.remote))
        assertEquals(folderA.id, r1.destFolderId)
        assertEquals(folderA.name, r1.destFolderName)
        assertFalse(r1.mirrorFolders)

        // 2. Uploading the exact same file to Album B must NOT reuse Album A's receipt!
        val r2 = client.upload(
            root = root,
            item = item,
            account = acct,
            progress = { _, _ -> },
            mirrorFolders = false,
            destinationFolderId = folderB.id,
            destinationFolderName = folderB.name
        )
        assertNotEquals("Different destination must upload a distinct remote copy", r1.remote, r2.remote)
        assertEquals(folderB.id, transport.storedParent(r2.remote))

        // 3. Uploading the same file to Album A with mirrorFolders=true must NOT reuse the flat receipt!
        val r3 = client.upload(
            root = root,
            item = item,
            account = acct,
            progress = { _, _ -> },
            mirrorFolders = true,
            destinationFolderId = folderA.id,
            destinationFolderName = folderA.name
        )
        assertNotEquals("Different mirror preference must not reuse flat receipt", r1.remote, r3.remote)
        assertNotEquals("Mirrored copy must live in subfolder under Album A", folderA.id, transport.storedParent(r3.remote))
        assertTrue(r3.mirrorFolders)

        // 4. Re-running the exact same (Album B, flat) target DOES reuse r2 cleanly without re-uploading.
        val beforeReuse = transport.uploadCountForToken(transport.validToken)
        val r2Again = client.upload(
            root = root,
            item = item,
            account = acct,
            progress = { _, _ -> },
            mirrorFolders = false,
            destinationFolderId = folderB.id,
            destinationFolderName = folderB.name
        )
        assertEquals(r2.remote, r2Again.remote)
        assertEquals(beforeReuse, transport.uploadCountForToken(transport.validToken))

        // 5. Interrupted upload to a fresh folder persists its destination & mirror preference across restart.
        val folderC = client.createFolder("Archive C", null)
        val clip = createFile("Movies/long_clip.mp4", ByteArray(800 * 1024) { (it * 13).toByte() })
        val interruptingClient = newClient(chunkSizeBytes = 256 * 1024)
        var chunks = 0
        transport.onChunkHook = {
            chunks++
            if (chunks == 1) interruptingClient.cancel()
        }
        try {
            interruptingClient.upload(
                root = root,
                item = clip,
                account = acct,
                progress = { _, _ -> },
                mirrorFolders = true,
                destinationFolderId = folderC.id,
                destinationFolderName = "Work / Archive C"
            )
            fail("Expected cancellation")
        } catch (_: InterruptedException) {
        } finally {
            transport.onChunkHook = null
        }

        // Reopen journal as after process restart and verify destination identity survived.
        journal.close()
        journal = OffloadJournal(context, dbName)
        val pending = journal.receipts("acct-1").filter { it.isPending }
        assertEquals(1, pending.size)
        val saved = pending.single()
        assertEquals(folderC.id, saved.destFolderId)
        assertEquals("Work / Archive C", saved.destFolderName)
        assertTrue(saved.mirrorFolders)
        assertTrue(saved.session.isNotBlank())

        // Resume using persisted destination fields -> completes cleanly with exact SHA-256 verification.
        val resumed = newClient(chunkSizeBytes = 256 * 1024).upload(
            root = root,
            item = clip,
            account = acct,
            progress = { _, _ -> },
            mirrorFolders = saved.mirrorFolders,
            destinationFolderId = saved.destFolderId,
            destinationFolderName = saved.destFolderName
        )
        assertEquals(OffloadJournal.Status.VERIFIED, resumed.status)
        assertEquals(folderC.id, resumed.destFolderId)
        assertEquals("Work / Archive C", resumed.destFolderName)
        assertTrue(resumed.mirrorFolders)
        assertArrayEquals(clip.file.readBytes(), transport.storedBytes(resumed.remote))
    }

    @Test
    fun journalMigratesV2SchemaToV3NonDestructively() {
        val migDbName = "offload-mig-${UUID.randomUUID()}.db"
        try {
            // Create a legacy v2 SQLite database directly with pre-existing receipts and pending rows.
            val dbPath = context.getDatabasePath(migDbName)
            dbPath.parentFile?.mkdirs()
            val rawDb = SQLiteDatabase.openOrCreateDatabase(dbPath, null)
            try {
                rawDb.execSQL(
                    """
                    CREATE TABLE transfers(
                        account TEXT NOT NULL,
                        path TEXT NOT NULL,
                        bytes INTEGER NOT NULL,
                        modified INTEGER NOT NULL,
                        sha TEXT NOT NULL,
                        remote TEXT NOT NULL,
                        session TEXT NOT NULL,
                        verified INTEGER NOT NULL,
                        removed INTEGER NOT NULL,
                        status TEXT NOT NULL DEFAULT 'PAUSED',
                        bytes_uploaded INTEGER NOT NULL DEFAULT 0,
                        last_error TEXT NOT NULL DEFAULT '',
                        attempts INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL DEFAULT 0,
                        account_email TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY(account,path,bytes,modified,sha)
                    )
                    """.trimIndent()
                )
                rawDb.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,email TEXT NOT NULL,updated_at INTEGER NOT NULL)")
                rawDb.execSQL(
                    """
                    INSERT INTO transfers
                    (account, path, bytes, modified, sha, remote, session, verified, removed, status, bytes_uploaded, last_error, attempts, updated_at, account_email)
                    VALUES
                    ('acct-1', 'Documents/legacy.pdf', 1234, 999999, '${"a".repeat(64)}', 'rem_legacy_1', '', 1, 0, 'VERIFIED', 1234, '', 1, 1700000000000, 'tester@example.com'),
                    ('acct-1', 'DCIM/pending.mp4', 5678, 888888, '', 'rem_pending_2', 'https://www.googleapis.com/upload/session/old', 0, 0, 'UPLOADING', 2048, 'Paused', 1, 1700000005000, 'tester@example.com')
                    """.trimIndent()
                )
                rawDb.version = 2
            } finally {
                rawDb.close()
            }

            // Opening via OffloadJournal triggers onUpgrade(2 -> 3) without data loss.
            val migrated = OffloadJournal(context, migDbName)
            try {
                val all = migrated.allReceipts()
                assertEquals(2, all.size)
                val verified = all.first { it.path == "Documents/legacy.pdf" }
                assertEquals(OffloadJournal.Status.VERIFIED, verified.status)
                assertEquals("rem_legacy_1", verified.remote)
                assertEquals(OffloadJournal.UNKNOWN_DEST_ID, verified.destFolderId)
                assertTrue(verified.hasUnknownDestination)
                assertEquals("Unknown folder", verified.destinationDisplayName())
                assertEquals("Unknown folder", verified.destinationSummary())
                assertEquals(false, verified.mirrorFolders)

                val pending = all.first { it.path == "DCIM/pending.mp4" }
                assertEquals(OffloadJournal.Status.UPLOADING, pending.status)
                assertEquals(2048L, pending.bytesUploaded)
                assertEquals("https://www.googleapis.com/upload/session/old", pending.session)
                assertEquals(OffloadJournal.UNKNOWN_DEST_ID, pending.destFolderId)
                assertTrue(pending.hasUnknownDestination)

                // New My Drive and folder-scoped inserts for the same file coexist with the migrated v2 receipt!
                migrated.save(
                    verified.copy(
                        remote = "rem_mydrive",
                        destFolderId = "",
                        destFolderName = "My Drive",
                        mirrorFolders = false
                    )
                )
                migrated.save(
                    verified.copy(
                        remote = "rem_new_dest",
                        destFolderId = "folder_tax_2026",
                        destFolderName = "Taxes 2026",
                        mirrorFolders = true
                    )
                )
                assertEquals(4, migrated.allReceipts().size)
            } finally {
                migrated.close()
            }
        } finally {
            context.deleteDatabase(migDbName)
        }
    }

    @Test
    fun driveDestinationStorePersistsPerAccountRecentsAndPreferences() {
        val prefs = context.getSharedPreferences("drive_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertFalse(DriveDestinationStore.mirrorFolders(context))
        assertTrue(DriveDestinationStore.promptDeleteAfterVerify(context))

        DriveDestinationStore.setMirrorFolders(context, true)
        DriveDestinationStore.setPromptDeleteAfterVerify(context, false)
        assertTrue(DriveDestinationStore.mirrorFolders(context))
        assertFalse(DriveDestinationStore.promptDeleteAfterVerify(context))

        DriveDestinationStore.recordDestination(context, "acct-1", "f1", "Taxes 2026")
        DriveDestinationStore.recordDestination(context, "acct-1", "f2", "Photos / Summer")
        DriveDestinationStore.recordDestination(context, "acct-1", "f1", "Taxes 2026")
        DriveDestinationStore.recordDestination(context, "acct-2", "f9", "Other Account Folder")

        val acct1Recents = DriveDestinationStore.recentDestinations(context, "acct-1")
        assertEquals(listOf("f1", "f2"), acct1Recents.map { it.id })
        assertEquals("f1", DriveDestinationStore.lastDestination(context, "acct-1")?.id)

        val acct2Recents = DriveDestinationStore.recentDestinations(context, "acct-2")
        assertEquals(listOf("f9"), acct2Recents.map { it.id })
    }

    @Test
    fun driveTransferServiceExposesDestinationAndPreservesTargets() {
        val item1 = createFile("Documents/a.txt", "alpha-payload".toByteArray())
        val item2 = createFile("Documents/b.txt", "beta-payload".toByteArray())
        val folderA = newClient().createFolder("Folder A", null)
        val folderB = newClient().createFolder("Folder B", null)

        DriveTransferService.clientFactory = { req, j ->
            DriveOffload(
                initialToken = req.token,
                journal = j,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 256 * 1024,
                sleepMillis = {},
                expectedAccountId = req.account.id
            )
        }

        val acct = DriveOffload.Account("acct-1", "tester@example.com")
        val started = DriveTransferService.startBatch(
            context,
            DriveTransferService.JobRequest(
                token = transport.validToken,
                account = acct,
                root = root,
                targets = listOf(
                    DriveOffload.TransferTarget(item1, folderA.id, folderA.name, mirrorFolders = false),
                    DriveOffload.TransferTarget(item2, folderB.id, folderB.name, mirrorFolders = true)
                ),
                promptDeleteAfterVerify = true
            )
        )
        assertTrue(started)
        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)
        try {
            val deadline = System.currentTimeMillis() + 10_000L
            while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertFalse(DriveTransferService.isRunning())
            val finalState = DriveTransferService.state
            assertEquals("2 Drive folders", finalState.destinationLabel)
            assertTrue(finalState.promptDeleteAfterVerify)
            assertEquals(2, finalState.lastResult!!.verified)
            assertEquals(0, finalState.lastResult!!.failed)

            val serviceJournal = OffloadJournal(context)
            try {
                val receipts = serviceJournal.allReceipts()
                assertEquals(2, receipts.size)
                val rA = receipts.first { it.path == item1.path }
                val rB = receipts.first { it.path == item2.path }
                assertEquals(folderA.id, rA.destFolderId)
                assertFalse(rA.mirrorFolders)
                assertEquals(folderB.id, rB.destFolderId)
                assertTrue(rB.mirrorFolders)
                assertEquals(folderA.id, transport.storedParent(rA.remote))
                assertNotEquals(folderB.id, transport.storedParent(rB.remote))
            } finally {
                serviceJournal.close()
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun storageToolkitValidatesMediaCategoriesFolderCreationRenameAndIndexOverview() {
        val video = createFile("DCIM/Camera/movie.MP4", "video".toByteArray())
        val archive = createFile("Download/backup.tar.gz", "archive".toByteArray())
        assertTrue(StorageToolkit.MediaCategory.VIDEO.matches(video))
        assertFalse(StorageToolkit.MediaCategory.IMAGE.matches(video))
        assertTrue(StorageToolkit.MediaCategory.ARCHIVE.matches(archive))

        // Safe folder creation + rejection of traversal/protected paths/duplicates.
        val createdRel = StorageToolkit.createFolder(root, "DCIM", "OffloadStaging")
        assertEquals("DCIM/OffloadStaging", createdRel)
        assertTrue(File(root, createdRel).isDirectory)
        try {
            StorageToolkit.createFolder(root, "DCIM", "../escape")
            fail("Expected path separator in folder name to be rejected")
        } catch (_: IllegalArgumentException) {}
        try {
            StorageToolkit.createFolder(root, "Android/data", "blocked")
            fail("Expected Android/data protected location to be rejected")
        } catch (_: IllegalArgumentException) {}

        // Safe file rename without overwrite.
        val existing = createFile("DCIM/Camera/taken.mp4", "other".toByteArray())
        try {
            StorageToolkit.renameFile(root, video, "taken.mp4")
            fail("Expected rename onto existing file to be rejected")
        } catch (_: IllegalArgumentException) {
            assertTrue(video.file.exists())
            assertTrue(existing.file.exists())
        }
        val renamed = StorageToolkit.renameFile(root, video, "vacation_2026.mp4")
        assertFalse(video.file.exists())
        assertEquals("DCIM/Camera/vacation_2026.mp4", renamed.destination!!.path)
        assertTrue(renamed.destination!!.file.exists())

        // Non-blocking IndexOverview reads SQLite stats cleanly.
        val idx = Index(context)
        try {
            val overview = StorageToolkit.readSharedIndexOverview(idx, root)
            assertEquals(0, overview.indexedFiles)
            assertFalse(overview.modelStatus.isBlank())
        } finally {
            idx.dispose()
            context.deleteDatabase("intelligence.db")
        }
    }

    @Test
    fun listFoldersPaginatesAllPagesAndCreateFolderChecksDuplicatesAcrossPages() {
        val client = newClient()
        // Seed 125 folders directly under My Drive root (exceeds 100-item pageSize so Drive returns nextPageToken).
        val expectedNames = (1..125).map { idx -> "Archive_%03d".format(idx) }
        expectedNames.forEach { name -> transport.seedFolder(name, null) }

        val listed = client.listFolders(null)
        assertEquals(125, listed.size)
        assertEquals(expectedNames, listed.map { it.name })
        assertTrue("Expected multi-page folder listing requests", transport.listPageRequests.get() >= 2)

        // Duplicate-name check must see folders beyond page 1 (item #120).
        try {
            client.createFolder("archive_120", null)
            fail("Expected duplicate folder on page 2 to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("already exists", ignoreCase = true))
        }

        // Non-duplicate folder creates cleanly and appears in paginated listing.
        val created = client.createFolder("Archive_126", null)
        assertEquals(126, client.listFolders(null).size)
        assertTrue(client.listFolders(null).any { it.id == created.id && it.name == "Archive_126" })
    }

    @Test
    fun legacyMigratedTransfersRemainUnknownAndNeverReuseOrAssumeMyDrive() {
        val migDbName = "offload-legacy-unknown-${UUID.randomUUID()}.db"
        val legacyFile = createFile("Documents/legacy_report.pdf", "legacy-pdf-payload".toByteArray())
        val pendingFile = createFile("Documents/legacy_pending.bin", "pending-legacy-payload".toByteArray())
        val legacySha = DriveOffload.hash(root, legacyFile)
        val oldFolder = newClient().createFolder("Old Custom Folder", null)
        transport.seedFile("rem_legacy_in_subfolder", legacyFile.file.name, legacyFile.file.readBytes(), oldFolder.id)

        try {
            val dbPath = context.getDatabasePath(migDbName)
            dbPath.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(dbPath, null).use { db ->
                db.execSQL(
                    """
                    CREATE TABLE transfers(
                        account TEXT NOT NULL,
                        path TEXT NOT NULL,
                        bytes INTEGER NOT NULL,
                        modified INTEGER NOT NULL,
                        sha TEXT NOT NULL,
                        remote TEXT NOT NULL,
                        session TEXT NOT NULL,
                        verified INTEGER NOT NULL,
                        removed INTEGER NOT NULL,
                        status TEXT NOT NULL DEFAULT 'PAUSED',
                        bytes_uploaded INTEGER NOT NULL DEFAULT 0,
                        last_error TEXT NOT NULL DEFAULT '',
                        attempts INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL DEFAULT 0,
                        account_email TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY(account,path,bytes,modified,sha)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,email TEXT NOT NULL,updated_at INTEGER NOT NULL)")
                db.execSQL(
                    """
                    INSERT INTO transfers
                    (account, path, bytes, modified, sha, remote, session, verified, removed, status, bytes_uploaded, last_error, attempts, updated_at, account_email)
                    VALUES
                    ('acct-1', '${legacyFile.path}', ${legacyFile.bytes}, ${legacyFile.modified}, '$legacySha', 'rem_legacy_in_subfolder', '', 1, 0, 'VERIFIED', ${legacyFile.bytes}, '', 1, 1700000000000, 'tester@example.com'),
                    ('acct-1', '${pendingFile.path}', ${pendingFile.bytes}, ${pendingFile.modified}, '', 'rem_legacy_pending', '', 0, 0, 'PAUSED', 0, 'Paused', 1, 1700000005000, 'tester@example.com')
                    """.trimIndent()
                )
                db.version = 2
            }

            val migratedJournal = OffloadJournal(context, migDbName)
            try {
                val client = DriveOffload(
                    initialToken = transport.validToken,
                    journal = migratedJournal,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
                val acct = client.account()

                // 1. Migrated rows remain unknown, never labeled My Drive.
                val legacyEntry = migratedJournal.allReceipts().first { it.path == legacyFile.path }
                assertTrue(legacyEntry.hasUnknownDestination)
                assertEquals("Unknown folder", legacyEntry.destinationSummary())

                // 2. Uploading the same file explicitly to My Drive must NOT reuse the legacy unknown-destination copy.
                val myDriveEntry = client.upload(
                    root = root,
                    item = legacyFile,
                    account = acct,
                    progress = { _, _ -> },
                    mirrorFolders = false,
                    destinationFolderId = "",
                    destinationFolderName = "My Drive"
                )
                assertNotEquals("Must not reuse legacy unknown-destination copy for My Drive", legacyEntry.remote, myDriveEntry.remote)
                assertEquals("", myDriveEntry.destFolderId)
                assertNull("Fresh upload must land directly in My Drive root", transport.storedParent(myDriveEntry.remote))

                // 3. Attempting to start/resume a sessionless legacy pending entry must refuse rather than assuming My Drive.
                val uploadsBefore = transport.uploadCountForToken(transport.validToken)
                val pendingEntry = migratedJournal.allReceipts().first { it.path == pendingFile.path }
                val batchRes = client.uploadTargets(
                    root = root,
                    account = acct,
                    targets = listOf(
                        DriveOffload.TransferTarget(
                            item = pendingFile,
                            destinationFolderId = pendingEntry.destFolderId,
                            destinationFolderName = pendingEntry.destFolderName,
                            mirrorFolders = pendingEntry.mirrorFolders
                        )
                    )
                )
                assertEquals(0, batchRes.verified)
                assertEquals(1, batchRes.failed)
                assertEquals(uploadsBefore, transport.uploadCountForToken(transport.validToken))
                assertTrue(batchRes.failures.single().message.contains("unknown", ignoreCase = true))

                // 4. Verified legacy copy can still be verified & locally removed when explicitly approved.
                val deleted = client.removeVerified(root, acct, legacyFile, legacyEntry)
                assertEquals(legacyFile.path, deleted.source.path)
                assertFalse(legacyFile.file.exists())
            } finally {
                migratedJournal.close()
            }
        } finally {
            context.deleteDatabase(migDbName)
        }
    }

    @Test
    fun uploadVerifiesActualRemoteFolderPlacementBeforeReusingCopies() {
        val item = createFile("DCIM/Camera/placement_test.jpg", ByteArray(64 * 1024) { (it * 19).toByte() })
        val client = newClient()
        val acct = client.account()
        val folderA = client.createFolder("Folder A", null)
        val folderB = client.createFolder("Folder B", null)

        // 1. Explicit folder: reuse works while file stays in Folder A, but refuses reuse after file is moved to Folder B.
        val inA1 = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = folderA.id, destinationFolderName = folderA.name)
        assertEquals(folderA.id, transport.storedParent(inA1.remote))

        val uploadsBeforeReuseA = transport.uploadCountForToken(transport.validToken)
        val inA1Reused = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = folderA.id, destinationFolderName = folderA.name)
        assertEquals(inA1.remote, inA1Reused.remote)
        assertEquals(uploadsBeforeReuseA, transport.uploadCountForToken(transport.validToken))

        // Move remote file from Folder A -> Folder B on Drive.
        transport.moveFile(inA1.remote, folderB.id)
        val inA2 = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = folderA.id, destinationFolderName = folderA.name)
        assertNotEquals("Moved remote copy must not be reused for Folder A", inA1.remote, inA2.remote)
        assertEquals(folderA.id, transport.storedParent(inA2.remote))

        // 2. My Drive root: verify placement works both when files/root succeeds AND under strict drive.file fallback (404 on files/root).
        val inRoot1 = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = "", destinationFolderName = "My Drive")
        assertNull(transport.storedParent(inRoot1.remote))

        // Move remote file out of My Drive root into Folder B.
        transport.moveFile(inRoot1.remote, folderB.id)
        transport.denyRootMetadataLookup.set(true)
        try {
            val strictClient = newClient()
            val inRoot2 = strictClient.upload(root, item, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = "", destinationFolderName = "My Drive")
            assertNotEquals("Moved root copy must not be reused for My Drive", inRoot1.remote, inRoot2.remote)
            assertNull("Replacement copy must be placed in My Drive root", transport.storedParent(inRoot2.remote))

            // When file actually remains in My Drive root, strict drive.file fallback still reuses it without re-uploading.
            val uploadsBeforeStrictReuse = transport.uploadCountForToken(transport.validToken)
            val inRoot2Reused = newClient().upload(root, item, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = "", destinationFolderName = "My Drive")
            assertEquals(inRoot2.remote, inRoot2Reused.remote)
            assertEquals(uploadsBeforeStrictReuse, transport.uploadCountForToken(transport.validToken))
        } finally {
            transport.denyRootMetadataLookup.set(false)
        }

        // 3. Mirrored subfolders: moving file out of mirrored leaf OR trashing leaf prevents stale reuse.
        val mirrored1 = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = true, destinationFolderId = folderA.id, destinationFolderName = folderA.name)
        val leafFolderId = transport.storedParent(mirrored1.remote)!!
        assertNotEquals(folderA.id, leafFolderId)

        // Move file directly into Folder A (not in DCIM/Camera subfolder anymore).
        transport.moveFile(mirrored1.remote, folderA.id)
        val mirrored2 = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = true, destinationFolderId = folderA.id, destinationFolderName = folderA.name)
        assertNotEquals("File moved out of mirrored subfolder must not be reused", mirrored1.remote, mirrored2.remote)
        assertEquals(leafFolderId, transport.storedParent(mirrored2.remote))

        // Trash the mirrored leaf folder itself; even same client instance must not reuse stale folderCache or file.
        transport.trashFolder(leafFolderId)
        val mirrored3 = client.upload(root, item, acct, { _, _ -> }, mirrorFolders = true, destinationFolderId = folderA.id, destinationFolderName = folderA.name)
        assertNotEquals("Copy in trashed mirrored folder must not be reused", mirrored2.remote, mirrored3.remote)
        assertNotEquals("Must recreate a non-trashed mirrored folder", leafFolderId, transport.storedParent(mirrored3.remote))
    }

    @Test
    fun existingDriveFolderIsListedSearchableAndReceivesVerifiedUploadUnderFullDriveScope() {
        assertEquals("https://www.googleapis.com/auth/drive", DriveOffload.SCOPE)
        val note = createFile("Documents/small_note.txt", "small test payload".toByteArray())
        val client = newClient()
        val acct = client.account()

        // Folders made outside the app show up in the app's own list; no Google picker step.
        val externalFolderId = transport.seedFolder("Tax Archive")
        val nestedParentId = transport.seedFolder("Family")
        val nestedId = transport.seedFolder("Tax Archive 2025", nestedParentId)
        transport.seedFolder("Photos")
        assertEquals(listOf("Family", "Photos", "Tax Archive"), client.listFolders(null).map { it.name })

        // Search matches any part of the name (not just the start of a word), any case, labelled by location.
        val found = client.searchFolders("  tax ARCH ")
        assertTrue(found.complete)
        assertEquals(listOf(externalFolderId, nestedId), found.folders.map { it.id })
        assertEquals("My Drive", found.folders[0].location)
        assertEquals("Family", found.folders[1].location)
        assertNull("A top-level folder has no parent below My Drive", found.folders[0].parentId)
        assertEquals(nestedParentId, found.folders[1].parentId)
        assertEquals("Middle-of-name match", listOf(externalFolderId, nestedId), client.searchFolders("chive").folders.map { it.id })
        assertEquals(listOf(nestedId), client.searchFolders("2025").folders.map { it.id })
        assertTrue(client.searchFolders("nothing like this").folders.isEmpty())
        assertTrue(client.searchFolders("   ").folders.isEmpty())
        transport.seedFolder("Bob's \\ stuff")
        client.clearFolderIndex()
        assertEquals(listOf("Bob's \\ stuff"), client.searchFolders("bob's \\").folders.map { it.name })

        // Shared folders are marked and listed after private ones with the same name.
        val teamId = transport.seedFolder("Tax Archive team", shared = true)
        val fromOtherId = transport.seedSharedWithMeFolder("Tax Archive (from accountant)")
        client.clearFolderIndex()
        val withShared = client.searchFolders("tax archive").folders
        assertEquals(listOf(externalFolderId, nestedId), withShared.take(2).map { it.id })
        assertEquals(setOf(teamId, fromOtherId), withShared.drop(2).map { it.id }.toSet())
        assertTrue(withShared.first { it.id == teamId }.visibleToOthers)
        val fromOther = withShared.first { it.id == fromOtherId }
        assertFalse(fromOther.ownedByMe)
        assertEquals("Shared with you", fromOther.location)
        assertFalse(withShared.first { it.id == externalFolderId }.visibleToOthers)
        assertTrue(client.getFolder(teamId).shared)

        // Folder lists that come back over several pages are read to the end before saying what matched.
        transport.maxPageSize = 2
        client.clearFolderIndex()
        val paged = client.searchFolders("tax archive")
        assertTrue(paged.complete)
        assertEquals(withShared.map { it.id }, paged.folders.map { it.id })
        transport.maxPageSize = Int.MAX_VALUE

        // A new folder is found right away (the cached list is dropped on create).
        client.searchFolders("fresh")
        val fresh = client.createFolder("Fresh uploads", null)
        assertEquals(listOf(fresh.id), client.searchFolders("fresh").folders.map { it.id })

        val picked = client.getFolder(externalFolderId)
        assertEquals(externalFolderId, picked.id)
        assertEquals("Tax Archive", picked.name)

        // Small file lands directly inside that exact picked folder with local original preserved.
        val res = client.uploadTargets(
            root = root,
            account = acct,
            targets = listOf(
                DriveOffload.TransferTarget(
                    item = note,
                    destinationFolderId = picked.id,
                    destinationFolderName = picked.name,
                    mirrorFolders = false
                )
            )
        )
        assertEquals(1, res.verified)
        assertEquals(0, res.failed)
        assertTrue("Local file must remain untouched after upload", note.file.exists())

        val receipt = journal.findByFile(acct.id, note, destFolderId = picked.id, mirrorFolders = false)
        assertNotNull(receipt)
        assertEquals(picked.id, receipt!!.destFolderId)
        assertEquals("Tax Archive", receipt.destFolderName)
        assertEquals(picked.id, transport.storedParent(receipt.remote))
        assertArrayEquals(note.file.readBytes(), transport.storedBytes(receipt.remote))
    }

    @Test
    fun getFolderRejectsFilesAndTrashedFoldersCleanly() {
        val item = createFile("docs/plain.txt", "not a folder".toByteArray())
        val client = newClient()
        val acct = client.account()
        val uploaded = client.upload(root, item, acct, { _, _ -> })

        try {
            client.getFolder(uploaded.remote)
            fail("Expected file ID passed to getFolder to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("folder", ignoreCase = true))
        }

        val trashedFolder = client.createFolder("Old Folder", null)
        transport.trashFolder(trashedFolder.id)
        try {
            client.getFolder(trashedFolder.id)
            fail("Expected trashed folder to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("folder", ignoreCase = true))
        }
    }

    @Test
    fun myDriveRootFallbackPreservesLeadingAndTrailingSpacesInFileName() {
        val spaced = createFile("docs/  spaced name .txt ", "spaced content".toByteArray())
        val client = newClient()
        val acct = client.account()
        val folderA = client.createFolder("Side Folder", null)

        val rootCopy = client.upload(root, spaced, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = "", destinationFolderName = "My Drive")
        assertNull(transport.storedParent(rootCopy.remote))

        transport.denyRootMetadataLookup.set(true)
        try {
            // While still in My Drive root, exact name query must preserve surrounding spaces and reuse rootCopy.
            val beforeReuse = transport.uploadCountForToken(transport.validToken)
            val reused = newClient().upload(root, spaced, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = "", destinationFolderName = "My Drive")
            assertEquals(rootCopy.remote, reused.remote)
            assertEquals(beforeReuse, transport.uploadCountForToken(transport.validToken))

            // Moving copy out of root triggers a fresh upload into My Drive root.
            transport.moveFile(rootCopy.remote, folderA.id)
            val replaced = newClient().upload(root, spaced, acct, { _, _ -> }, mirrorFolders = false, destinationFolderId = "", destinationFolderName = "My Drive")
            assertNotEquals(rootCopy.remote, replaced.remote)
            assertNull(transport.storedParent(replaced.remote))
        } finally {
            transport.denyRootMetadataLookup.set(false)
        }
    }

    /** In-process Drive v3 resumable-upload protocol harness for deterministic JVM verification. */
    internal class LocalDriveTransport : DriveOffload.DriveTransport {
        val validToken = "valid-access-token"
        val otherAccountToken = "other-account-token"
        val unverifiableToken = "unverifiable-token"
        val rootFolderId = "0AH_mydrive_root"
        private val idSeq = AtomicInteger(1)
        val probeRequests = AtomicInteger(0)
        val listPageRequests = AtomicInteger(0)
        val failNextChunkResponses = ArrayDeque<Int>()
        val forceNextChunk401 = AtomicBoolean(false)
        val denyRootMetadataLookup = AtomicBoolean(false)
        @Volatile var customAboutResponse: DriveOffload.Response? = null
        val loseNextFolderCreateResponse = AtomicBoolean(false)
        val folderCreateConflicts = AtomicInteger(0)
        @Volatile var onChunkHook: (() -> Unit)? = null
        @Volatile var onFolderCreateHook: (() -> Unit)? = null

        private data class StoredFile(
            val id: String,
            val name: String,
            val bytes: ByteArray,
            var parentId: String? = null,
            var trashed: Boolean = false
        )

        private data class StoredFolder(
            val id: String,
            val name: String,
            val fmPath: String,
            var parentId: String?,
            var trashed: Boolean = false,
            @Volatile var shared: Boolean = false,
            val ownedByMe: Boolean = true
        )

        private data class UploadSession(
            val id: String,
            val name: String,
            val totalLength: Long,
            val parentId: String?,
            val data: ByteArrayOutputStream = ByteArrayOutputStream()
        )

        private val files = ConcurrentHashMap<String, StoredFile>()
        private val folders = ConcurrentHashMap<String, StoredFolder>()
        private val sessions = ConcurrentHashMap<String, UploadSession>()
        private val uploadsByToken = ConcurrentHashMap<String, AtomicInteger>()

        override fun abortActive() = Unit

        fun storedBytes(remoteId: String): ByteArray = files.getValue(remoteId).bytes

        fun storedParent(remoteId: String): String? = files.getValue(remoteId).parentId

        fun folderCount(): Int = folders.values.count { !it.trashed }

        fun folderIdByPath(rawPath: String): String? {
            val expectedProp = DriveOffload.folderPropertyValue(rawPath)
            return folders.values.firstOrNull { !it.trashed && it.fmPath == expectedProp }?.id
        }

        fun uploadCountForToken(token: String): Int = uploadsByToken[token]?.get() ?: 0

        fun markTrashed(remoteId: String) {
            files.getValue(remoteId).trashed = true
        }

        fun moveFile(remoteId: String, newParentId: String?) {
            files.getValue(remoteId).parentId = newParentId
        }

        fun trashFolder(folderId: String) {
            folders.getValue(folderId).trashed = true
        }

        /** While set, folder metadata reads wait on it (a slow sharing lookup). */
        @Volatile var folderMetaGate: java.util.concurrent.CountDownLatch? = null
        /** Folder ids whose metadata read is refused (a failed sharing lookup). */
        val failFolderMetaIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Largest page the fake returns, whatever pageSize asks for (real Drive may return fewer too). */
        @Volatile var maxPageSize: Int = Int.MAX_VALUE

        fun seedFolder(name: String, parentId: String? = null, shared: Boolean = false, ownedByMe: Boolean = true): String {
            val id = "remote_folder_${idSeq.getAndIncrement()}"
            folders[id] = StoredFolder(id, name, "", parentId, shared = shared, ownedByMe = ownedByMe)
            return id
        }

        /** Shares or unshares a folder, as the owner might do in Drive outside the app. */
        fun setFolderShared(folderId: String, shared: Boolean) {
            folders.getValue(folderId).shared = shared
        }

        /** A folder someone else owns and shared with this account: Drive shows it with no parent. */
        fun seedSharedWithMeFolder(name: String): String {
            val id = "remote_folder_${idSeq.getAndIncrement()}"
            folders[id] = StoredFolder(id, name, "", "\u0000not-visible", shared = true, ownedByMe = false)
            return id
        }

        fun seedFile(id: String, name: String, bytes: ByteArray, parentId: String? = null) {
            files[id] = StoredFile(id, name, bytes, parentId)
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun metaJson(f: StoredFile): String = JSONObject()
            .put("id", f.id)
            .put("name", f.name)
            .put("size", f.bytes.size.toString())
            .put("sha256Checksum", sha256(f.bytes))
            .put("trashed", f.trashed)
            .put("ownedByMe", true)
            .put("parents", JSONArray().put(f.parentId ?: rootFolderId))
            .put("capabilities", JSONObject().put("canDownload", true))
            .toString()

        private fun queryParam(rawQuery: String, key: String): String? =
            rawQuery.split("&")
                .firstOrNull { it.startsWith("$key=") }
                ?.removePrefix("$key=")
                ?.let { URLDecoder.decode(it, "UTF-8") }

        override fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String>,
            body: ByteArray?,
            streamLength: Long,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)?
        ): DriveOffload.Response {
            val uri = URI(url)
            val path = uri.path.orEmpty()
            val query = uri.rawQuery.orEmpty()

            if (method == "GET" && path == "/drive/v3/about") {
                customAboutResponse?.let { return it }
                return when (token) {
                    validToken -> {
                        val json = JSONObject()
                            .put("user", JSONObject().put("permissionId", "acct-1").put("emailAddress", "tester@example.com"))
                            .put("storageQuota", JSONObject().put("limit", "15000000000").put("usage", "5000000000"))
                        DriveOffload.Response(200, json.toString(), null, null)
                    }
                    otherAccountToken -> {
                        val json = JSONObject()
                            .put("user", JSONObject().put("permissionId", "acct-2").put("emailAddress", "other@example.com"))
                            .put("storageQuota", JSONObject().put("limit", "15000000000").put("usage", "1000000000"))
                        DriveOffload.Response(200, json.toString(), null, null)
                    }
                    unverifiableToken -> {
                        DriveOffload.Response(503, """{"error":{"code":503,"message":"Service Unavailable"}}""", null, null)
                    }
                    else -> DriveOffload.Response(
                        code = 401,
                        body = """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                        location = null,
                        range = null
                    )
                }
            }

            if (token != validToken && token != otherAccountToken) {
                return DriveOffload.Response(
                    code = 401,
                    body = """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                    location = null,
                    range = null
                )
            }
            val payload = when {
                streamWriter != null -> ByteArrayOutputStream().apply {
                    streamWriter { buf, off, len -> write(buf, off, len) }
                }.toByteArray()
                body != null -> body
                else -> ByteArray(0)
            }

            return when {
                method == "GET" && path == "/drive/v3/files/generateIds" -> {
                    val id = "remote_file_${idSeq.getAndIncrement()}"
                    DriveOffload.Response(200, JSONObject().put("ids", JSONArray().put(id)).toString(), null, null)
                }
                method == "GET" && path == "/drive/v3/files/root" -> {
                    if (denyRootMetadataLookup.get()) {
                        DriveOffload.Response(404, """{"error":{"code":404,"message":"File not found: root"}}""", null, null)
                    } else {
                        DriveOffload.Response(200, JSONObject().put("id", rootFolderId).toString(), null, null)
                    }
                }
                method == "GET" && path == "/drive/v3/files" -> {
                    val decodedQ = queryParam(query, "q").orEmpty()
                    val pageSize = (queryParam(query, "pageSize")?.toIntOrNull()?.coerceAtLeast(1) ?: 100).coerceAtMost(maxPageSize)
                    val offset = queryParam(query, "pageToken")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val fieldsParam = queryParam(query, "fields").orEmpty()
                    val fmPathMatch = Regex("value='([^']*)'").find(decodedQ)?.groupValues?.get(1)
                    val parentMatch = Regex("'([^']+)' in parents").find(decodedQ)?.groupValues?.get(1)
                    val nameMatch = Regex("name='((?:\\\\.|[^'\\\\])*)'").find(decodedQ)?.groupValues?.get(1)
                        ?.replace("\\'", "'")?.replace("\\\\", "\\")
                    val nameContains = Regex("name contains '((?:\\\\.|[^'\\\\])*)'").find(decodedQ)?.groupValues?.get(1)
                        ?.replace("\\'", "'")?.replace("\\\\", "\\")
                    val foldersOnly = decodedQ.contains("mimeType='application/vnd.google-apps.folder'")
                    if (foldersOnly && fmPathMatch == null) {
                        listPageRequests.incrementAndGet()
                    }
                    val allMatched: List<JSONObject> = if (foldersOnly) {
                        folders.values.filter { f ->
                            val parentMatches = when (parentMatch) {
                                null -> true
                                "root" -> f.parentId == null || f.parentId == "root" || f.parentId == rootFolderId
                                else -> f.parentId == parentMatch
                            }
                            !f.trashed &&
                                (fmPathMatch == null || f.fmPath == fmPathMatch) &&
                                (nameMatch == null || f.name == nameMatch) &&
                                (nameContains == null || f.name.contains(nameContains, ignoreCase = true)) &&
                                parentMatches
                        }.sortedWith(compareBy<StoredFolder, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
                            .map { f ->
                                // Real Drive names a parent (the My Drive root for top-level folders) except
                                // for a folder shared with this account, whose parent it cannot see.
                                JSONObject().put("id", f.id).put("name", f.name)
                                    .put("shared", f.shared).put("ownedByMe", f.ownedByMe).apply {
                                        if (f.parentId != "\u0000not-visible") put("parents", JSONArray().put(f.parentId ?: rootFolderId))
                                    }
                            }
                    } else {
                        files.values.filter { f ->
                            val parentMatches = when (parentMatch) {
                                null -> true
                                "root" -> f.parentId == null || f.parentId == "root" || f.parentId == rootFolderId
                                else -> f.parentId == parentMatch
                            }
                            !f.trashed &&
                                (nameMatch == null || f.name == nameMatch) &&
                                parentMatches
                        }.sortedWith(compareBy<StoredFile, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
                            .map { f ->
                                JSONObject()
                                    .put("id", f.id)
                                    .put("name", f.name)
                                    .put("parents", JSONArray().put(f.parentId ?: rootFolderId))
                            }
                    }
                    val pageSlice = if (offset >= allMatched.size) emptyList() else allMatched.subList(offset, minOf(offset + pageSize, allMatched.size))
                    val arr = JSONArray()
                    pageSlice.forEach { arr.put(it) }
                    val resp = JSONObject().put("files", arr)
                    if (offset + pageSlice.size < allMatched.size && fieldsParam.contains("nextPageToken")) {
                        resp.put("nextPageToken", (offset + pageSlice.size).toString())
                    }
                    DriveOffload.Response(200, resp.toString(), null, null)
                }
                method == "POST" && path == "/drive/v3/files" -> {
                    onFolderCreateHook?.invoke()
                    val reqJson = JSONObject(payload.toString(Charsets.UTF_8))
                    val props = reqJson.optJSONObject("appProperties")
                    if (props != null) {
                        val keys = props.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = props.optString(k)
                            val totalBytes = k.toByteArray(Charsets.UTF_8).size + v.toByteArray(Charsets.UTF_8).size
                            if (totalBytes > 124) {
                                return DriveOffload.Response(
                                    400,
                                    """{"error":{"code":400,"message":"appProperties entry exceeds 124 UTF-8 bytes ($totalBytes)"}}""",
                                    null,
                                    null
                                )
                            }
                        }
                    }
                    val id = reqJson.optString("id").ifBlank { "remote_folder_${idSeq.getAndIncrement()}" }
                    if (folders.containsKey(id)) {
                        folderCreateConflicts.incrementAndGet()
                        return DriveOffload.Response(409, """{"error":{"code":409,"message":"Duplicate ID"}}""", null, null)
                    }
                    val name = reqJson.getString("name")
                    val fmPath = props?.optString("fm_path").orEmpty()
                    val parentId = reqJson.optJSONArray("parents")?.optString(0)?.takeIf { it.isNotEmpty() }
                    folders[id] = StoredFolder(id, name, fmPath, parentId)
                    if (loseNextFolderCreateResponse.compareAndSet(true, false)) throw java.io.IOException("Response lost after folder creation")
                    val resp = JSONObject().put("id", id).put("name", name)
                    if (parentId != null) resp.put("parents", JSONArray().put(parentId))
                    DriveOffload.Response(200, resp.toString(), null, null)
                }
                method == "GET" && path.startsWith("/drive/v3/files/") -> {
                    val id = path.removePrefix("/drive/v3/files/")
                    val folder = folders[id]
                    if (folder != null) {
                        folderMetaGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        if (id in failFolderMetaIds) {
                            return DriveOffload.Response(403, """{"error":{"code":403,"message":"Forbidden","errors":[{"reason":"forbidden"}]}}""", null, null)
                        }
                        val meta = JSONObject().put("id", folder.id)
                            .put("name", folder.name)
                            .put("mimeType", "application/vnd.google-apps.folder")
                            .put("trashed", folder.trashed)
                            .put("appProperties", JSONObject().put("fm_path", folder.fmPath))
                            .put("parents", JSONArray().apply { folder.parentId?.takeIf { it != "\u0000not-visible" }?.let { put(it) } })
                            .put("shared", folder.shared)
                            .put("ownedByMe", folder.ownedByMe)
                        return DriveOffload.Response(200, meta.toString(), null, null)
                    }
                    val stored = files[id]
                    if (stored == null) DriveOffload.Response(404, """{"error":{"code":404,"message":"File not found"}}""", null, null)
                    else DriveOffload.Response(200, metaJson(stored), null, null)
                }
                method == "POST" && path == "/upload/drive/v3/files" && query.contains("uploadType=resumable") -> {
                    uploadsByToken.computeIfAbsent(token) { AtomicInteger(0) }.incrementAndGet()
                    val reqJson = JSONObject(payload.toString(Charsets.UTF_8))
                    val id = reqJson.getString("id")
                    if (files.containsKey(id)) {
                        DriveOffload.Response(409, """{"error":{"code":409,"message":"Duplicate ID"}}""", null, null)
                    } else {
                        val total = headers.getValue("X-Upload-Content-Length").toLong()
                        val parentId = reqJson.optJSONArray("parents")?.optString(0)?.takeIf { it.isNotEmpty() }
                        val sessionId = "sess_${idSeq.getAndIncrement()}"
                        sessions[sessionId] = UploadSession(id, reqJson.getString("name"), total, parentId)
                        DriveOffload.Response(200, "", "https://www.googleapis.com/upload/session/$sessionId", null)
                    }
                }
                method == "PUT" && path.startsWith("/upload/session/") -> {
                    if (forceNextChunk401.compareAndSet(true, false)) {
                        return DriveOffload.Response(
                            401,
                            """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                            null,
                            null
                        )
                    }
                    uploadsByToken.computeIfAbsent(token) { AtomicInteger(0) }.incrementAndGet()
                    val sessionId = path.removePrefix("/upload/session/")
                    val session = sessions[sessionId]
                        ?: return DriveOffload.Response(404, """{"error":{"code":404,"message":"Session not found"}}""", null, null)
                    val range = headers["Content-Range"]
                    if (range != null && range.startsWith("bytes */")) {
                        probeRequests.incrementAndGet()
                        val uploaded = session.data.size()
                        val hdr = if (uploaded > 0) "bytes=0-${uploaded - 1}" else null
                        return DriveOffload.Response(308, "", null, hdr)
                    }
                    if (failNextChunkResponses.isNotEmpty()) {
                        val failCode = failNextChunkResponses.removeFirst()
                        val reason = if (failCode == 429) "rateLimitExceeded" else "backendError"
                        return DriveOffload.Response(
                            failCode,
                            """{"error":{"code":$failCode,"message":"Injected $failCode","errors":[{"reason":"$reason"}]}}""",
                            null,
                            null
                        )
                    }
                    if (session.totalLength == 0L) {
                        val stored = StoredFile(session.id, session.name, ByteArray(0), session.parentId)
                        files[session.id] = stored
                        sessions.remove(sessionId)
                        return DriveOffload.Response(200, metaJson(stored), null, null)
                    }
                    val m = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range.orEmpty())
                        ?: return DriveOffload.Response(400, """{"error":{"code":400,"message":"Bad Content-Range"}}""", null, null)
                    val start = m.groupValues[1].toLong()
                    val end = m.groupValues[2].toLong()
                    val total = m.groupValues[3].toLong()
                    if (start != session.data.size().toLong() || payload.size.toLong() != (end - start + 1)) {
                        return DriveOffload.Response(400, """{"error":{"code":400,"message":"Offset mismatch"}}""", null, null)
                    }
                    session.data.write(payload)
                    onChunkHook?.invoke()
                    if (session.data.size().toLong() == total) {
                        val stored = StoredFile(session.id, session.name, session.data.toByteArray(), session.parentId)
                        files[session.id] = stored
                        sessions.remove(sessionId)
                        DriveOffload.Response(200, metaJson(stored), null, null)
                    } else {
                        DriveOffload.Response(308, "", null, "bytes=0-${session.data.size() - 1}")
                    }
                }
                else -> DriveOffload.Response(404, """{"error":{"code":404,"message":"Unknown path $path"}}""", null, null)
            }
        }
    }
}
