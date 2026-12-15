package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.data.AppDatabase
import com.example.data.BookImporter
import com.example.data.LibraryRepository
import com.example.data.RoomModelRecordStore
import com.example.contracts.ModelStorageGateway
import com.example.domain.ArchiveType
import com.example.domain.BenchmarkCorpus
import com.example.domain.EngineType
import com.example.domain.ModelInstallRecord
import com.example.domain.ModelInstallStatus
import com.example.domain.ModelSpec
import com.example.models.ModelCatalog
import com.example.models.ModelDownloadWorker
import com.example.models.ModelRepository
import com.example.models.ModelStorageManager
import com.example.tts.TtsEngineManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelStorageAndDatabaseTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var storageManager: ModelStorageManager
    private var testWorkManagerInitialized = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storageManager = ModelStorageManager(context)
        storageManager.deleteModelFiles("piper-fr-siwis-medium")
    }

    @After
    fun tearDown() {
        if (testWorkManagerInitialized) {
            WorkManagerTestInitHelper.closeWorkDatabase()
            testWorkManagerInitialized = false
        }
        storageManager.deleteModelFiles("piper-fr-siwis-medium")
        db.close()
    }

    @Test
    fun `storage manager verifies sha256 extracts zip and cleans up part file`() = runTest {
        val partFile = storageManager.getTempPartFile("test-zip-model")
        ZipOutputStream(FileOutputStream(partFile)).use { zos ->
            zos.putNextEntry(ZipEntry("nested/phontab"))
            zos.write("PHONTAB_DATA".toByteArray())
            zos.closeEntry()
        }

        val sha = storageManager.computeSha256(partFile)
        val spec = ModelSpec(
            id = "espeak-ng-data",
            displayName = "Test eSpeak Zip",
            language = "fr-FR",
            voiceId = "phonemizer",
            voiceDescriptionAr = "اختبار",
            format = "ZIP",
            engineType = EngineType.PIPER_SHERPA_ONNX,
            version = "1.0",
            downloadUrl = "https://example.com/espeak.zip",
            expectedSizeBytes = partFile.length(),
            sha256 = sha,
            archiveType = ArchiveType.ZIP,
            requiresEspeakData = false,
            licenseName = "GPL-3.0+",
            ownerName = "Test",
            sourceUrl = "https://example.com",
            commercialAllowed = false,
            attributionNotes = ""
        )

        val result = storageManager.installVerifiedPackage(spec, partFile)
        assertTrue(result.isSuccess)
        val installedDir = result.getOrThrow()
        assertTrue(File(installedDir, "phontab").exists())
        assertFalse(partFile.exists())
        assertTrue(storageManager.verifyInstalledPackage(spec))

        // Cleanup
        assertTrue(storageManager.deleteModelFiles(spec.id))
        assertFalse(storageManager.verifyInstalledPackage(spec))
    }

    @Test
    fun `storage manager rejects corrupted sha256 package`() = runTest {
        val badFile = File(storageManager.tempDownloadsRoot, "corrupt.litertlm")
        badFile.writeBytes(ByteArray(128) { 42 })

        val spec = ModelSpec(
            id = "bad-kokoro",
            displayName = "Bad Kokoro",
            language = "fr-FR",
            voiceId = "ff_siwis",
            voiceDescriptionAr = "",
            format = "litertlm",
            engineType = EngineType.KOKORO_LITERT,
            version = "1.0",
            downloadUrl = "https://example.com/model.litertlm",
            expectedSizeBytes = badFile.length(),
            sha256 = "0".repeat(64),
            archiveType = ArchiveType.SINGLE_LITERTLM,
            requiresEspeakData = false,
            licenseName = "Apache-2.0",
            ownerName = "Test",
            sourceUrl = "https://example.com",
            commercialAllowed = true,
            attributionNotes = ""
        )

        val result = storageManager.installVerifiedPackage(spec, badFile)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("SHA-256") == true)
        assertFalse("Corrupted .part file must be deleted automatically to avoid retry loops", badFile.exists())
    }

    @Test
    fun `storage manager deletes temp file on size mismatch and differentiates archive peak bytes`() = runTest {
        val wrongSizeFile = File(storageManager.tempDownloadsRoot, "wrong_size.litertlm")
        wrongSizeFile.writeBytes(ByteArray(64) { 7 })

        val spec = ModelCatalog.findById("kokoro-82m-gpu-fp16")!!
        val result = storageManager.installVerifiedPackage(spec, wrongSizeFile)
        assertTrue(result.isFailure)
        assertFalse("Size-mismatched .part file must be deleted", wrongSizeFile.exists())

        val kokoroPeak = storageManager.requiredPeakBytes(spec, includeEspeakDependency = false)
        val kokoroResumedPeak = storageManager.requiredPeakBytes(
            spec,
            includeEspeakDependency = false,
            alreadyDownloadedBytes = spec.expectedSizeBytes / 2L
        )
        val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val piperPeak = storageManager.requiredPeakBytes(piperSpec, includeEspeakDependency = true)

        // Worst-case copy fallback reserves remaining download + full copy size + 100 MB safety margin
        assertTrue(kokoroPeak >= spec.expectedSizeBytes * 2L)
        assertTrue(kokoroResumedPeak < kokoroPeak)
        assertTrue(piperPeak > piperSpec.expectedSizeBytes * 2L)
    }

    @Test
    fun `content range header validation strictly enforces offset end and total bytes`() {
        val total = 309_517_248L
        assertTrue(
            ModelDownloadWorker.isValidContentRangeHeader(
                header = "bytes 1000-${total - 1}/$total",
                expectedStart = 1000L,
                expectedTotalBytes = total
            )
        )
        assertTrue(
            ModelDownloadWorker.isValidContentRangeHeader(
                header = "bytes 1000-${total - 1}/*",
                expectedStart = 1000L,
                expectedTotalBytes = total
            )
        )
        // Wrong start offset
        assertFalse(
            ModelDownloadWorker.isValidContentRangeHeader(
                header = "bytes 0-${total - 1}/$total",
                expectedStart = 1000L,
                expectedTotalBytes = total
            )
        )
        // Truncated range end offset
        assertFalse(
            ModelDownloadWorker.isValidContentRangeHeader(
                header = "bytes 1000-${total - 2}/$total",
                expectedStart = 1000L,
                expectedTotalBytes = total
            )
        )
        // Mismatched total length
        assertFalse(
            ModelDownloadWorker.isValidContentRangeHeader(
                header = "bytes 1000-${total - 1}/${total + 5}",
                expectedStart = 1000L,
                expectedTotalBytes = total
            )
        )
        // Malformed / missing headers
        assertFalse(ModelDownloadWorker.isValidContentRangeHeader(null, 1000L, total))
        assertFalse(ModelDownloadWorker.isValidContentRangeHeader("items 1000-2000/2001", 1000L, 2001L))
    }

    @Test
    @Config(sdk = [24])
    fun `api 24 install writes and verifies integrity manifest without java nio paths`() = runTest {
        val part = storageManager.getTempPartFile("api24-model")
        ZipOutputStream(FileOutputStream(part)).use { zip ->
            zip.putNextEntry(ZipEntry("nested/phontab"))
            zip.write("api24".toByteArray())
            zip.closeEntry()
        }
        val base = ModelCatalog.espeakNgDataSpec
        val spec = base.copy(
            expectedSizeBytes = part.length(),
            sha256 = storageManager.computeSha256(part),
            requiresEspeakData = false
        )
        val installed = storageManager.installVerifiedPackage(spec, part).getOrThrow()
        assertTrue(File(installed, ModelStorageManager.INTEGRITY_MANIFEST_FILE).isFile)
        assertTrue(storageManager.verifyInstalledPackage(spec, verifyIntegrity = true))

        File(installed, ModelStorageManager.INTEGRITY_MANIFEST_FILE).appendText(
            "file|../outside|1|${"0".repeat(64)}\n"
        )
        assertFalse("Manifest paths must not escape the model root", storageManager.verifyInstalledPackage(spec, true))
        storageManager.deleteModelFiles(spec.id)
    }

    @Test
    fun `deferred model commit rolls back on engine rejection and finalizes on confirmation`() = runTest {
        val base = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val modelId = base.id

        fun createPackage(file: File, tokenText: String): ModelSpec {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("model.onnx"))
                zip.write(ByteArray(1_050_000) { 7 })
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("tokens.txt"))
                zip.write(tokenText.toByteArray())
                zip.closeEntry()
            }
            return base.copy(
                id = modelId,
                expectedSizeBytes = file.length(),
                sha256 = storageManager.computeSha256(file),
                archiveType = ArchiveType.ZIP,
                requiresEspeakData = false
            )
        }

        val oldPart = File(storageManager.tempDownloadsRoot, "deferred-old.zip")
        val oldSpec = createPackage(oldPart, "old-token-set")
        val oldDir = storageManager.installVerifiedPackage(oldSpec, oldPart).getOrThrow()
        assertEquals("old-token-set", File(oldDir, "tokens.txt").readText())

        val rejectedPart = File(storageManager.tempDownloadsRoot, "deferred-rejected.zip")
        val rejectedSpec = createPackage(rejectedPart, "rejected-token-set")
        val rejectedDir = storageManager.installVerifiedPackage(
            rejectedSpec,
            rejectedPart,
            deferCommitConfirmation = true
        ).getOrThrow()
        assertEquals("rejected-token-set", File(rejectedDir, "tokens.txt").readText())
        assertTrue(File(context.cacheDir, "backup_$modelId").isDirectory)
        assertTrue(File(context.cacheDir, "commit_$modelId").isFile)

        assertTrue(storageManager.rollbackInstalledPackage(modelId))
        assertTrue(storageManager.verifyInstalledPackage(oldSpec, verifyIntegrity = true))
        assertEquals("old-token-set", File(oldDir, "tokens.txt").readText())

        val acceptedPart = File(storageManager.tempDownloadsRoot, "deferred-accepted.zip")
        val acceptedSpec = createPackage(acceptedPart, "accepted-token-set")
        val acceptedDir = storageManager.installVerifiedPackage(
            acceptedSpec,
            acceptedPart,
            deferCommitConfirmation = true
        ).getOrThrow()
        storageManager.confirmInstalledPackage(acceptedSpec).getOrThrow()
        assertTrue(storageManager.verifyInstalledPackage(acceptedSpec, verifyIntegrity = true))
        assertEquals("accepted-token-set", File(acceptedDir, "tokens.txt").readText())
        assertFalse(File(context.cacheDir, "backup_$modelId").exists())
        assertFalse(File(context.cacheDir, "commit_$modelId").exists())
        storageManager.deleteModelFiles(modelId)
    }

    @Test
    fun `failed replacement preserves old model and startup restores orphan backup`() = runTest {
        val base = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val modelId = base.id
        fun writeZip(file: File, includeOnnx: Boolean) {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                if (includeOnnx) {
                    zip.putNextEntry(ZipEntry("model.onnx"))
                    zip.write(ByteArray(1_050_000) { 1 })
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("tokens.txt"))
                zip.write("old 1\n".toByteArray())
                zip.closeEntry()
            }
        }
        val oldPart = storageManager.getTempPartFile("atomic-old")
        writeZip(oldPart, includeOnnx = true)
        val oldSpec = base.copy(
            id = modelId,
            expectedSizeBytes = oldPart.length(),
            sha256 = storageManager.computeSha256(oldPart),
            archiveType = ArchiveType.ZIP,
            requiresEspeakData = false
        )
        val oldDir = storageManager.installVerifiedPackage(oldSpec, oldPart).getOrThrow()
        val oldBytes = File(oldDir, "model.onnx").readBytes()

        val badPart = storageManager.getTempPartFile("atomic-bad")
        writeZip(badPart, includeOnnx = false)
        val badSpec = oldSpec.copy(
            expectedSizeBytes = badPart.length(),
            sha256 = storageManager.computeSha256(badPart)
        )
        assertTrue(storageManager.installVerifiedPackage(badSpec, badPart).isFailure)
        assertTrue(storageManager.verifyInstalledPackage(oldSpec, verifyIntegrity = true))
        assertTrue(oldBytes.contentEquals(File(oldDir, "model.onnx").readBytes()))

        val backup = File(context.cacheDir, "backup_$modelId")
        oldDir.copyRecursively(backup, overwrite = true)
        oldDir.deleteRecursively()
        // Simulate interruption after the prepared marker and a partial new final directory.
        File(context.cacheDir, "commit_$modelId").writeText("prepared")
        oldDir.mkdirs()
        File(oldDir, "partial.bin").writeText("incomplete")
        File(context.cacheDir, "staging_$modelId").mkdirs()
        storageManager.recoverPendingInstalls()
        assertTrue(storageManager.verifyInstalledPackage(oldSpec, verifyIntegrity = true))
        assertFalse(backup.exists())
        storageManager.deleteModelFiles(modelId)
    }

    @Test
    fun `startup restores verified backup when interrupted backup copy left partial final directory`() = runTest {
        val specBase = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val modelId = specBase.id
        storageManager.deleteModelFiles(modelId)
        val backup = File(context.cacheDir, "backup_$modelId")
        val marker = File(context.cacheDir, "commit_$modelId")
        val staging = File(context.cacheDir, "staging_$modelId")
        backup.deleteRecursively()
        marker.delete()
        staging.deleteRecursively()

        val part = storageManager.getTempPartFile("interrupted-backup")
        ZipOutputStream(FileOutputStream(part)).use { zip ->
            zip.putNextEntry(ZipEntry("model.onnx"))
            zip.write(ByteArray(1_050_000) { 3 })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("tokens.txt"))
            zip.write("verified-old-model".toByteArray())
            zip.closeEntry()
        }
        val spec = specBase.copy(
            expectedSizeBytes = part.length(),
            sha256 = storageManager.computeSha256(part),
            archiveType = ArchiveType.ZIP,
            requiresEspeakData = false
        )
        val installed = storageManager.installVerifiedPackage(spec, part).getOrThrow()
        installed.copyRecursively(backup, overwrite = true)
        installed.deleteRecursively()
        installed.mkdirs()
        File(installed, "partial.bin").writeText("interrupted copy")
        marker.writeText("backing_up", Charsets.UTF_8)

        storageManager.recoverPendingInstalls()

        assertTrue("Recovery must restore the integrity-verified backup", storageManager.verifyInstalledPackage(spec, true))
        assertEquals("verified-old-model", File(storageManager.getInstalledModelDir(modelId), "tokens.txt").readText())
        assertFalse(backup.exists())
        assertFalse(marker.exists())
        storageManager.deleteModelFiles(modelId)
    }

    @Test
    fun `rollback preserves candidate and backup when prior installation fails integrity verification`() = runTest {
        val base = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val modelId = base.id

        fun createPackage(file: File, tokenText: String): ModelSpec {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("model.onnx"))
                zip.write(ByteArray(1_050_000) { 9 })
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("tokens.txt"))
                zip.write(tokenText.toByteArray())
                zip.closeEntry()
            }
            return base.copy(
                id = modelId,
                expectedSizeBytes = file.length(),
                sha256 = storageManager.computeSha256(file),
                archiveType = ArchiveType.ZIP,
                requiresEspeakData = false
            )
        }

        val oldPart = File(storageManager.tempDownloadsRoot, "corrupt-backup-old.zip")
        val oldSpec = createPackage(oldPart, "old-verified")
        storageManager.installVerifiedPackage(oldSpec, oldPart).getOrThrow()

        val newPart = File(storageManager.tempDownloadsRoot, "corrupt-backup-new.zip")
        val newSpec = createPackage(newPart, "new-candidate")
        val newDir = storageManager.installVerifiedPackage(
            newSpec,
            newPart,
            deferCommitConfirmation = true
        ).getOrThrow()
        val backupDir = File(context.cacheDir, "backup_$modelId")
        File(backupDir, "tokens.txt").writeText("tampered-backup")

        assertFalse("Rollback must refuse an unverified backup", storageManager.rollbackInstalledPackage(modelId))
        assertEquals("new-candidate", File(newDir, "tokens.txt").readText())
        assertTrue("The unverified backup must be preserved for manual/recovery handling", backupDir.isDirectory)
        assertTrue(File(context.cacheDir, "commit_$modelId").isFile)
        storageManager.deleteModelFiles(modelId)
    }

    @Test
    fun `startup preserves verified original when transaction marker was torn before backup move`() = runTest {
        val base = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val modelId = base.id
        val part = storageManager.getTempPartFile("torn-marker-fixture")
        ZipOutputStream(FileOutputStream(part)).use { zip ->
            zip.putNextEntry(ZipEntry("model.onnx"))
            zip.write(ByteArray(1_050_000) { 5 })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("tokens.txt"))
            zip.write("original-installation".toByteArray())
            zip.closeEntry()
        }
        val spec = base.copy(
            id = modelId,
            expectedSizeBytes = part.length(),
            sha256 = storageManager.computeSha256(part),
            archiveType = ArchiveType.ZIP,
            requiresEspeakData = false
        )
        val installed = storageManager.installVerifiedPackage(spec, part).getOrThrow()
        File(context.cacheDir, "commit_$modelId").writeText("backing_")
        File(context.cacheDir, "staging_$modelId").mkdirs()

        storageManager.recoverPendingInstalls()

        assertTrue("A verified original must survive an incomplete marker write", storageManager.verifyInstalledPackage(spec, true))
        assertEquals("original-installation", File(installed, "tokens.txt").readText())
        assertFalse(File(context.cacheDir, "commit_$modelId").exists())
        storageManager.deleteModelFiles(modelId)
    }

    @Test
    fun `parallel Piper dependency installs are serialized by shared eSpeak lock`() = runTest {
        var active = 0
        var maximumActive = 0
        coroutineScope {
            (1..8).map {
                async {
                    storageManager.withSharedEspeakInstallLock {
                        active++
                        maximumActive = maxOf(maximumActive, active)
                        delay(5)
                        active--
                    }
                }
            }.awaitAll()
        }
        assertEquals(1, maximumActive)
    }

    @Test
    fun `library repository seeds starter books and supports search and vocabulary`() = runTest {
        val repo = LibraryRepository(
            bookDao = db.bookDao(),
            vocabularyDao = db.vocabularyDao(),
            bookImporter = BookImporter(context)
        )
        repo.seedStarterBooksIfEmpty()

        val books = repo.observeAllBooks().first()
        assertEquals(BenchmarkCorpus.starterBooks.size, books.size)

        val frenchBook = books.first { it.sourceLanguage == "fr" }
        val englishBook = books.first { it.sourceLanguage == "en" }
        val chapters = repo.observeChapters(frenchBook.id).first()
        assertFalse(chapters.isEmpty())

        val searchHits = repo.searchInBook(frenchBook.id, "Bonjour")
        assertFalse(searchHits.isEmpty())

        val enHits = repo.searchInBook(englishBook.id, "Reading")
        assertFalse(enHits.isEmpty())

        repo.saveVocabulary(
            frenchTerm = "bonjour",
            arabicTranslation = "صباح الخير",
            contextSentence = "Bonjour tout le monde.",
            bookTitle = frenchBook.title
        )
        val vocab = repo.observeVocabulary("bonjour").first()
        assertEquals(1, vocab.size)
        assertEquals("صباح الخير", vocab.first().arabicTranslation)
    }

    @Test
    fun `model repository protects active model from deletion`() = runTest {
        val ttsManager = TtsEngineManager(context, storageManager, ModelCatalog)
        val modelRepo = ModelRepository(
            context = context,
            modelRecordStore = RoomModelRecordStore(db.modelRecordDao()),
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            verifiers = listOf(ttsManager)
        )
        val res = modelRepo.deleteInstalledModel(
            modelId = "kokoro-82m-gpu-fp16",
            activeModelId = "kokoro-82m-gpu-fp16"
        )
        assertTrue(res.isFailure)
    }

    @Test
    fun `model repository protects runtime model when selected model differs`() = runTest {
        val runtimeModelId = "kokoro-82m-gpu-fp16"
        val modelRepo = ModelRepository(
            context = context,
            modelRecordStore = RoomModelRecordStore(db.modelRecordDao()),
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            isModelActiveInRuntime = { it == runtimeModelId }
        )

        val result = modelRepo.deleteInstalledModel(
            modelId = runtimeModelId,
            activeModelId = "piper-fr-siwis-medium"
        )

        assertTrue("An active runtime model must remain protected even after selection changes", result.isFailure)
    }

    @Test
    fun `model repository protects Kokoro CPU fallback payload while another Kokoro model is active`() = runTest {
        val runtimeModelId = "kokoro-82m-gpu-fp16"
        val cpuFallbackId = "kokoro-82m-cpu-fp16"
        val modelRepo = ModelRepository(
            context = context,
            modelRecordStore = RoomModelRecordStore(db.modelRecordDao()),
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            isModelActiveInRuntime = { it == runtimeModelId }
        )

        val result = modelRepo.deleteInstalledModel(
            modelId = cpuFallbackId,
            activeModelId = "piper-fr-siwis-medium"
        )

        assertTrue("The installed CPU fallback payload may still be consumed by the active Kokoro runtime", result.isFailure)
    }

    @Test
    fun `model deletion awaits unique work cancellation and retains metadata on filesystem failure`() = runTest {
        val modelId = "piper-fr-siwis-medium"
        val workName = "model_dl_$modelId"
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        testWorkManagerInitialized = true
        val workManager = WorkManager.getInstance(context)
        val delayedRequest = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setInputData(Data.Builder().putString(ModelDownloadWorker.KEY_MODEL_ID, modelId).build())
            .setInitialDelay(1, TimeUnit.DAYS)
            .build()
        workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, delayedRequest).result.get()

        val recordStore = RoomModelRecordStore(db.modelRecordDao())
        recordStore.upsert(
            ModelInstallRecord(
                modelId = modelId,
                status = ModelInstallStatus.INSTALLED.name,
                installedDirPath = storageManager.getInstalledModelDir(modelId).absolutePath
            )
        )
        var cancellationObservedBeforeStorageDeletion = false
        val failingStorage = object : ModelStorageGateway by storageManager {
            override fun deleteModelFiles(modelId: String): Boolean {
                cancellationObservedBeforeStorageDeletion = workManager
                    .getWorkInfosForUniqueWork(workName)
                    .get()
                    .all { it.state == WorkInfo.State.CANCELLED }
                return false
            }
        }
        val modelRepo = ModelRepository(
            context = context,
            modelRecordStore = recordStore,
            storageManager = failingStorage,
            modelCatalog = ModelCatalog
        )

        val result = modelRepo.deleteInstalledModel(modelId, activeModelId = "kokoro-82m-gpu-fp16")

        assertTrue("A filesystem deletion failure must be returned to the caller", result.isFailure)
        assertTrue("Filesystem work must not start until unique work cancellation has taken effect", cancellationObservedBeforeStorageDeletion)
        assertEquals(ModelInstallStatus.INSTALLED.name, recordStore.getRecord(modelId)?.status)
    }
}
