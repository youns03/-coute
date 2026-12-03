package com.example

import android.content.Context
import android.media.AudioTrack
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioPlaybackController
import com.example.audio.AudioTrackHandle
import com.example.audio.AudioTrackHandleFactory
import com.example.audio.DiskAudioCacheGateway
import com.example.contracts.DeviceHardwareProbe
import com.example.contracts.TtsEngine
import com.example.data.AppDatabase
import com.example.data.BookEntity
import com.example.data.ChapterEntity
import com.example.data.RoomPlaybackPersistenceGateway
import com.example.data.SentenceEntity
import com.example.data.SettingsRepository
import com.example.domain.AcceleratorMode
import com.example.domain.DeviceHardwareInfo
import com.example.domain.EngineType
import com.example.domain.ModelSpec
import com.example.domain.PlaybackStatus
import com.example.domain.ReadingTrackingState
import com.example.domain.SpeedControlMode
import com.example.domain.TtsStreamChunk
import com.example.domain.TtsSynthesisResult
import com.example.domain.WordTimingSource
import com.example.domain.WordTimestampRange
import com.example.models.ModelCatalog
import com.example.models.ModelStorageManager
import com.example.tts.TtsEngineManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingTrackingSyncTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var storageManager: ModelStorageManager
    private lateinit var settingsRepository: SettingsRepository

    private val capableHardwareProbe = object : DeviceHardwareProbe {
        override fun getDeviceHardwareInfo() = DeviceHardwareInfo(
            deviceModel = "Test Pixel",
            primaryAbi = "arm64-v8a",
            supportedAbis = listOf("arm64-v8a"),
            is64BitSupported = true,
            totalRamMb = 6144L,
            availableRamMb = 3072L,
            androidVersion = "15",
            sdkInt = 35
        )

        override fun getProcessPssMb(): Float = 120f
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storageManager = ModelStorageManager(context)
        settingsRepository = SettingsRepository(context)
    }

    @After
    fun tearDown() {
        storageManager.audioCacheRoot.deleteRecursively()
        db.close()
    }

    @Test
    fun `kokoro native timestamps track monotonically across short and long paragraphs and reset on end`(): Unit = runBlocking {
        insertChapter(
            bookId = "sync_kokoro_book",
            lang = "fr",
            texts = listOf(
                0 to "Bonjour tout le monde.",
                0 to "Le 12/05/2026 est deux fois plus calme.",
                1 to "Maintenant un deuxième paragraphe complet."
            )
        )
        settingsRepository.setActiveModelId("kokoro-82m-cpu-fp16")
        settingsRepository.setPlaybackSpeed(1.0f)

        val controller = createController(
            verifiedModelId = "kokoro-82m-cpu-fp16",
            emitWordTimestamps = true,
            sampleRate = 24_000,
            totalFramesPerSentence = 12_000,
            delayPerWriteMs = 2L
        )

        val observedTrackings = CopyOnWriteArrayList<ReadingTrackingState>()
        controller.playChapterFrom("sync_kokoro_book", "Book", 0, "Ch 1", 0, "fr")

        withTimeout(10_000) {
            controller.state.first { st ->
                observedTrackings.add(st.tracking)
                assertFalse("Unexpected playback error: ${st.errorMessage}", st.status == PlaybackStatus.ERROR)
                st.status == PlaybackStatus.IDLE && observedTrackings.any { it.activeSentenceIndex == 2 }
            }
        }

        val sentence1Events = observedTrackings.filter {
            it.activeSentenceIndex == 1 && it.activeWordStartChar >= 0
        }
        assertTrue("Expected native word highlights in sentence 1", sentence1Events.isNotEmpty())
        assertTrue(sentence1Events.all { it.timingSource == WordTimingSource.ENGINE_NATIVE })
        assertTrue(sentence1Events.all { it.sessionStartSentenceIndex == 0 })

        val reachedProgression = sentence1Events.map { it.reachedWordEndCharInSentence }
        for (i in 1 until reachedProgression.size) {
            assertTrue(reachedProgression[i] >= reachedProgression[i - 1])
        }

        assertTrue(observedTrackings.any { it.activeParagraphIndex == 1 && it.activeSentenceIndex == 2 })
        assertEquals(ReadingTrackingState(), controller.state.value.tracking)
    }

    @Test
    fun `piper without native timestamps uses honest prosodic fallback timeline`(): Unit = runBlocking {
        insertChapter(
            bookId = "sync_piper_book",
            lang = "fr",
            texts = listOf(
                0 to "Silence, écoute attentivement cette phrase."
            )
        )
        settingsRepository.setActiveModelId("piper-fr-siwis-medium")
        settingsRepository.setPlaybackSpeed(1.0f)

        val controller = createController(
            verifiedModelId = "piper-fr-siwis-medium",
            emitWordTimestamps = false,
            sampleRate = 22_050,
            totalFramesPerSentence = 11_025,
            delayPerWriteMs = 2L
        )

        val observed = CopyOnWriteArrayList<ReadingTrackingState>()
        controller.playChapterFrom("sync_piper_book", "Piper Book", 0, "Ch 1", 0, "fr")

        withTimeout(10_000) {
            controller.state.first { st ->
                observed.add(st.tracking)
                assertFalse("Unexpected playback error: ${st.errorMessage}", st.status == PlaybackStatus.ERROR)
                st.status == PlaybackStatus.IDLE && observed.any { it.reachedWordEndCharInSentence > 0 }
            }
        }

        val activeEvents = observed.filter { it.activeWordStartChar >= 0 }
        assertTrue("Prosodic fallback should highlight multiple words progressively", activeEvents.size >= 2)
        assertTrue(activeEvents.all { it.timingSource == WordTimingSource.PROSODIC_FALLBACK })
        assertTrue(
            "Fallback should advance reachedWordEndChar toward the end of the sentence",
            activeEvents.maxOf { it.reachedWordEndCharInSentence } >= "Silence, écoute".length
        )
    }

    @Test
    fun `multiple pause and resume cycles preserve frozen cumulative highlight frontier`(): Unit = runBlocking {
        insertChapter(
            bookId = "pause_resume_book",
            lang = "en",
            texts = listOf(
                0 to "First gentle morning light fills the quiet study room today.",
                1 to "Second calm paragraph follows softly."
            )
        )
        settingsRepository.setActiveModelId("kokoro-82m-cpu-fp16")
        settingsRepository.setPlaybackSpeed(0.92f)

        val reachedThirdWrite = CompletableDeferred<Unit>()
        val controller = createController(
            verifiedModelId = "kokoro-82m-cpu-fp16",
            emitWordTimestamps = true,
            sampleRate = 24_000,
            totalFramesPerSentence = 24_000,
            delayPerWriteMs = 4L,
            onWriteCallback = { writeCount ->
                if (writeCount >= 12 && !reachedThirdWrite.isCompleted) {
                    reachedThirdWrite.complete(Unit)
                }
            }
        )

        controller.playChapterFrom("pause_resume_book", "Pause Book", 0, "Ch 1", 0, "en")
        withTimeout(5_000) { reachedThirdWrite.await() }

        controller.pause()
        val pausedState1 = withTimeout(3_000) {
            controller.state.first { it.status == PlaybackStatus.PAUSED }
        }
        val frozenReached1 = pausedState1.tracking.reachedWordEndCharInSentence
        assertFalse(pausedState1.tracking.isActivelySpeaking)
        assertTrue("Expected non-zero cumulative frontier frozen on pause", frozenReached1 > 0)

        controller.resume()
        val resumed1 = withTimeout(5_000) {
            controller.state.first {
                it.status == PlaybackStatus.PLAYING &&
                    it.tracking.isActivelySpeaking &&
                    it.tracking.reachedWordEndCharInSentence >= frozenReached1
            }
        }
        assertTrue(resumed1.tracking.reachedWordEndCharInSentence >= frozenReached1)

        withTimeout(5_000) {
            controller.state.first { it.tracking.reachedWordEndCharInSentence > frozenReached1 || it.sentenceIndex > 0 }
        }
        controller.pause()
        val pausedState2 = withTimeout(3_000) {
            controller.state.first { it.status == PlaybackStatus.PAUSED }
        }
        assertFalse(pausedState2.tracking.isActivelySpeaking)
        assertTrue(pausedState2.tracking.reachedWordEndCharInSentence >= frozenReached1 || pausedState2.sentenceIndex > 0)

        controller.resume()
        withTimeout(10_000) {
            controller.state.first { it.status == PlaybackStatus.IDLE }
        }
        assertEquals(ReadingTrackingState(), controller.state.value.tracking)
    }

    @Test
    fun `backward navigation resets session anchor and stop clears highlights immediately`(): Unit = runBlocking {
        insertChapter(
            bookId = "seek_reset_book",
            lang = "en",
            texts = listOf(
                0 to "Sentence zero begins here.",
                0 to "Sentence one continues here.",
                1 to "Sentence two starts paragraph two cleanly."
            )
        )
        settingsRepository.setActiveModelId("kokoro-82m-cpu-fp16")

        val sentenceTwoEntered = CompletableDeferred<Unit>()
        val controller = createController(
            verifiedModelId = "kokoro-82m-cpu-fp16",
            emitWordTimestamps = true,
            sampleRate = 24_000,
            totalFramesPerSentence = 16_000,
            delayPerWriteMs = 3L
        )

        controller.playChapterFrom("seek_reset_book", "Seek Book", 0, "Ch 1", 2, "en")
        withTimeout(5_000) {
            controller.state.first {
                assertFalse("Unexpected error: ${it.errorMessage}", it.status == PlaybackStatus.ERROR)
                if (it.sentenceIndex == 2 && it.tracking.reachedWordEndCharInSentence > 0) {
                    sentenceTwoEntered.complete(Unit)
                    true
                } else {
                    false
                }
            }
        }
        sentenceTwoEntered.await()

        controller.previousSentence()
        val afterPrev = withTimeout(5_000) {
            controller.state.first { it.sentenceIndex == 1 && it.tracking.sessionStartSentenceIndex == 1 }
        }
        assertEquals(1, afterPrev.tracking.activeSentenceIndex)
        assertEquals(1, afterPrev.tracking.sessionStartSentenceIndex)

        controller.stop()
        val stopped = withTimeout(3_000) {
            controller.state.first { it.status == PlaybackStatus.IDLE }
        }
        assertEquals(ReadingTrackingState(), stopped.tracking)
    }

    @Test
    fun `fast speed 1_75x tracks words monotonically across both speed control modes`(): Unit = runBlocking {
        insertChapter(
            bookId = "fast_speed_book",
            lang = "en",
            texts = listOf(
                0 to "Rapid reading remains steady through every single word here."
            )
        )
        settingsRepository.setActiveModelId("kokoro-82m-cpu-fp16")
        settingsRepository.setPlaybackSpeed(1.75f)

        for (mode in listOf(SpeedControlMode.AUDIO_TRACK_TIME_STRETCH, SpeedControlMode.MODEL_SYNTHESIS_RATE)) {
            settingsRepository.setSpeedControlMode(mode)
            storageManager.audioCacheRoot.deleteRecursively()

            val controller = createController(
                verifiedModelId = "kokoro-82m-cpu-fp16",
                emitWordTimestamps = true,
                sampleRate = 24_000,
                totalFramesPerSentence = 12_000,
                delayPerWriteMs = 2L
            )
            val snapshots = CopyOnWriteArrayList<ReadingTrackingState>()
            controller.playChapterFrom("fast_speed_book", "Fast Book", 0, "Ch 1", 0, "en")

            withTimeout(8_000) {
                controller.state.first { st ->
                    snapshots.add(st.tracking)
                    assertFalse("Unexpected error: ${st.errorMessage}", st.status == PlaybackStatus.ERROR)
                    st.status == PlaybackStatus.IDLE && snapshots.any { it.activeWordStartChar >= 0 }
                }
            }

            val wordStarts = snapshots.mapNotNull { st ->
                st.activeWordStartChar.takeIf { it >= 0 }
            }
            assertTrue("Expected tracked word highlights for mode=$mode", wordStarts.size >= 3)
            for (i in 1 until wordStarts.size) {
                assertTrue("Monotonic word progression failed in mode=$mode", wordStarts[i] >= wordStarts[i - 1])
            }
        }
    }

    private suspend fun insertChapter(bookId: String, lang: String, texts: List<Pair<Int, String>>) {
        val entities = texts.mapIndexed { idx, (paraIdx, text) ->
            SentenceEntity(
                bookId = bookId,
                chapterIndex = 0,
                sentenceIndex = idx,
                paragraphIndex = paraIdx,
                originalText = text,
                spokenText = text
            )
        }
        db.bookDao().insertFullBook(
            book = BookEntity(
                id = bookId,
                title = bookId,
                author = "Author",
                sourceType = "TXT",
                sourceLanguage = lang,
                totalChapters = 1,
                totalSentences = entities.size
            ),
            chapters = listOf(ChapterEntity(bookId = bookId, chapterIndex = 0, title = "Ch 1", sentenceCount = entities.size)),
            sentences = entities
        )
    }

    private fun createController(
        verifiedModelId: String,
        emitWordTimestamps: Boolean,
        sampleRate: Int,
        totalFramesPerSentence: Int,
        delayPerWriteMs: Long,
        onWriteCallback: (Int) -> Unit = {}
    ): AudioPlaybackController {
        val wordRegex = Regex("""[\p{L}\p{N}]+(?:['’\-][\p{L}\p{N}]+)*""")

        val fakeEngineManager = TtsEngineManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            engineFactory = { spec ->
                object : TtsEngine {
                    override val engineType: EngineType = spec.engineType
                    override val modelId: String = spec.id
                    override val sampleRateHz: Int = sampleRate
                    override var isLoaded: Boolean = false
                    override val activeAccelerator: String = "CPU Test"
                    override val fellBackToCpu: Boolean = false
                    override val fallbackReason: String? = null

                    override suspend fun initialize(spec: ModelSpec, modelDir: File, acceleratorMode: AcceleratorMode): Result<Long> {
                        isLoaded = true
                        return Result.success(1L)
                    }

                    override suspend fun synthesize(spokenText: String, voiceId: String, speed: Float, locale: String): Result<TtsSynthesisResult> {
                        val durSec = totalFramesPerSentence.toFloat() / sampleRate.toFloat()
                        val timestamps = if (emitWordTimestamps) buildMockTimestamps(wordRegex, spokenText, durSec) else emptyList()
                        return Result.success(
                            TtsSynthesisResult(
                                samples = FloatArray(totalFramesPerSentence) { 0.05f },
                                sampleRateHz = sampleRate,
                                wordTimestamps = timestamps,
                                synthesisTimeMs = 4L,
                                usedAccelerator = "CPU Test",
                                fellBackToCpu = false,
                                fallbackReason = null
                            )
                        )
                    }

                    override fun synthesizeStream(spokenText: String, voiceId: String, speed: Float, locale: String): Flow<TtsStreamChunk> = flow {
                        val durSec = totalFramesPerSentence.toFloat() / sampleRate.toFloat()
                        val timestamps = if (emitWordTimestamps) buildMockTimestamps(wordRegex, spokenText, durSec) else emptyList()
                        val half = totalFramesPerSentence / 2
                        val splitAt = (timestamps.size / 2).coerceAtLeast(1).coerceAtMost(timestamps.size)
                        emit(
                            TtsStreamChunk(
                                samples = FloatArray(half) { 0.05f },
                                sampleRateHz = sampleRate,
                                wordTimestamps = timestamps.take(splitAt),
                                isFinal = false
                            )
                        )
                        emit(
                            TtsStreamChunk(
                                samples = FloatArray(totalFramesPerSentence - half) { 0.05f },
                                sampleRateHz = sampleRate,
                                wordTimestamps = timestamps.drop(splitAt),
                                isFinal = true
                            )
                        )
                    }

                    override fun cancel() {}
                    override fun release() { isLoaded = false }
                }
            },
            packageVerifier = { spec -> spec.id == verifiedModelId },
            hardwareProbe = capableHardwareProbe
        )

        var totalWrites = 0
        val fakeTrackFactory = AudioTrackHandleFactory { _ ->
            val handle = object : AudioTrackHandle {
                override val isInitialized: Boolean = true
                override var playState: Int = AudioTrack.PLAYSTATE_STOPPED
                override var playbackHeadPosition: Int = 0
                override fun play() { playState = AudioTrack.PLAYSTATE_PLAYING }
                override fun pause() { playState = AudioTrack.PLAYSTATE_PAUSED }
                override fun flush() { playbackHeadPosition = 0 }
                override fun stop() { playState = AudioTrack.PLAYSTATE_STOPPED }
                override fun release() { playState = AudioTrack.PLAYSTATE_STOPPED }
                override fun setSpeed(speed: Float) {}
                override fun writeFloat(data: FloatArray, offset: Int, count: Int): Int {
                    if (delayPerWriteMs > 0L) Thread.sleep(delayPerWriteMs)
                    playbackHeadPosition += count
                    totalWrites++
                    onWriteCallback(totalWrites)
                    return count
                }
                override fun writePcm16(data: ShortArray, offset: Int, count: Int): Int {
                    if (delayPerWriteMs > 0L) Thread.sleep(delayPerWriteMs)
                    playbackHeadPosition += count
                    totalWrites++
                    onWriteCallback(totalWrites)
                    return count
                }
            }
            handle to false
        }

        return AudioPlaybackController(
            context = context,
            persistenceGateway = RoomPlaybackPersistenceGateway(db.bookDao()),
            settingsGateway = settingsRepository,
            audioCacheGateway = DiskAudioCacheGateway { storageManager.audioCacheRoot },
            ttsRuntimeGateway = fakeEngineManager,
            trackFactory = fakeTrackFactory,
            playbackDispatcher = Dispatchers.Default
        )
    }

    private fun buildMockTimestamps(
        regex: Regex,
        spokenText: String,
        totalDurationSec: Float
    ): List<WordTimestampRange> {
        val matches = regex.findAll(spokenText).toList()
        if (matches.isEmpty()) return emptyList()
        val slot = totalDurationSec / matches.size.toFloat()
        return matches.mapIndexed { idx, m ->
            val start = idx * slot
            val end = ((idx + 1) * slot - 0.01f).coerceAtLeast(start + 0.01f)
            WordTimestampRange(
                word = m.value,
                startChar = m.range.first,
                endChar = m.range.last + 1,
                startSec = start,
                endSec = end
            )
        }
    }
}
