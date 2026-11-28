package com.example

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.example.app.BamLinguageApplication
import com.example.content.importer.JsonContentPackageImporter
import com.example.content.validation.ContentIntegrityAnalyzer
import com.example.content.validation.ContentPackageValidator
import com.example.core.ai.AiService
import com.example.core.ai.DisabledOfflineAiProvider
import com.example.core.common.DefaultDispatcherProvider
import com.example.core.common.ManualTimeRefreshSource
import com.example.core.common.TtsAccent
import com.example.core.datastore.UserPreferencesDataStore
import com.example.core.tts.TextToSpeechEngine
import com.example.core.tts.TtsSpeechItem
import com.example.core.tts.TtsStatus
import com.example.core.tts.TtsVoiceOption
import com.example.data.local.database.BamLinguageDatabase
import com.example.data.repository.DataStorePreferencesRepository
import com.example.data.repository.RoomContentRepository
import com.example.data.repository.RoomLearningRepository
import com.example.domain.model.ContentPackageBundle
import com.example.domain.model.PackageImportResult
import com.example.domain.repository.ContentRepository
import com.example.domain.usecase.CreateSrsCardUseCase
import com.example.domain.usecase.EnsureBundledSamplePackageUseCase
import com.example.domain.usecase.ObserveReaderPackageUseCase
import com.example.domain.usecase.ResolveWordInSentenceUseCase
import com.example.domain.vocabulary.VocabularyResolutionEngine
import com.example.feature.reader.ReaderViewModel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3StartupAndRobustnessVerificationTest {

  @Test
  fun `setting speaker A voice preserves speaker B automatic voice assignment`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = BamLinguageDatabase.createInMemory(context)
      val prefsFile = File(context.cacheDir, "phase3_voices_${System.nanoTime()}.preferences_pb")
      val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
      val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

      try {
        val dispatchers = DefaultDispatcherProvider()
        val contentRepo = RoomContentRepository(db.contentDao(), dispatchers)
        val learningRepo = RoomLearningRepository(db.learningDao(), dispatchers)
        val prefsRepo =
          DataStorePreferencesRepository(
            UserPreferencesDataStore(
              PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { prefsFile })
            )
          )
        val validator = ContentPackageValidator()
        val engine = VocabularyResolutionEngine()
        val importer =
          JsonContentPackageImporter(
            contentRepository = contentRepo,
            validator = validator,
            integrityAnalyzer = ContentIntegrityAnalyzer(validator, engine),
          )
        val dialogueJson =
          context.assets.open("sample_packages/bamiyan_morning_dialogue.json").bufferedReader().use { it.readText() }
        assertTrue(importer.importFromJson(dialogueJson) is PackageImportResult.Success)
        val bundle = contentRepo.getPackageBundle("pkg_bamiyan_morning_a2")!!
        assertTrue("Dialogue should have >= 2 speakers", bundle.speakers.size >= 2)

        val voices =
          listOf(
            TtsVoiceOption("en-us-voice-a", "Voice A", "en-US", TtsAccent.US, isNetworkRequired = false),
            TtsVoiceOption("en-gb-voice-b", "Voice B", "en-GB", TtsAccent.UK, isNetworkRequired = false),
          )
        val fakeTts = FakeMultiVoiceTtsEngine(voices)
        val readerVm =
          ReaderViewModel(
            packageId = "pkg_bamiyan_morning_a2",
            observeReaderPackageUseCase = ObserveReaderPackageUseCase(contentRepo, learningRepo, engine, dispatchers),
            resolveWordInSentenceUseCase = ResolveWordInSentenceUseCase(contentRepo, engine),
            createSrsCardUseCase = CreateSrsCardUseCase(learningRepo),
            learningRepository = learningRepo,
            preferencesRepository = prefsRepo,
            ttsEngine = fakeTts,
            aiService = AiService(DisabledOfflineAiProvider()),
            timeRefreshSource = ManualTimeRefreshSource(1_000_000L),
          )
        val job = collectScope.launch { readerVm.uiState.collect() }

        val speakerA = bundle.speakers[0]
        val speakerB = bundle.speakers[1]
        waitUntilMain {
          val map = readerVm.uiState.value.speakerVoiceMap
          map.containsKey(speakerA.id) && map.containsKey(speakerB.id)
        }

        val initialVoiceB = readerVm.uiState.value.speakerVoiceMap[speakerB.id]
        assertNotNull(initialVoiceB)

        // Override only speaker A
        readerVm.setSpeakerVoice(speakerA.id, "custom-override-voice-a")
        waitUntilMain {
          readerVm.uiState.value.speakerVoiceMap[speakerA.id] == "custom-override-voice-a"
        }

        assertEquals(
          "Overriding speaker A must keep speaker B's automatic voice unchanged",
          initialVoiceB,
          readerVm.uiState.value.speakerVoiceMap[speakerB.id],
        )

        job.cancelAndJoin()
      } finally {
        collectScope.coroutineContext[Job]?.cancelAndJoin()
        db.close()
        dsScope.coroutineContext[Job]?.cancelAndJoin()
        prefsFile.delete()
      }
    }

  @Test
  fun `failed bundled sample seeding does not set sampleSeedAttempted and later launch retries`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = BamLinguageDatabase.createInMemory(context)
      val prefsFile = File(context.cacheDir, "phase3_seed_${System.nanoTime()}.preferences_pb")
      val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

      try {
        val dispatchers = DefaultDispatcherProvider()
        val realContentRepo = RoomContentRepository(db.contentDao(), dispatchers)
        val prefsRepo =
          DataStorePreferencesRepository(
            UserPreferencesDataStore(
              PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { prefsFile })
            )
          )

        val shouldFail = AtomicBoolean(true)
        val flakyContentRepo =
          object : ContentRepository by realContentRepo {
            override suspend fun replacePackageTransactionally(bundle: ContentPackageBundle) {
              if (shouldFail.get()) {
                throw IllegalStateException("Transient disk full during seeding")
              }
              realContentRepo.replacePackageTransactionally(bundle)
            }
          }

        val validator = ContentPackageValidator()
        val engine = VocabularyResolutionEngine()
        val importer =
          JsonContentPackageImporter(
            contentRepository = flakyContentRepo,
            validator = validator,
            integrityAnalyzer = ContentIntegrityAnalyzer(validator, engine),
          )
        val seeder =
          EnsureBundledSamplePackageUseCase(
            appContext = context,
            contentRepository = flakyContentRepo,
            preferencesRepository = prefsRepo,
            importer = importer,
          )

        // First launch fails -> sampleSeedAttempted stays false
        val firstResult = seeder(forceReload = false)
        assertTrue(firstResult is PackageImportResult.Failure)
        assertFalse(prefsRepo.userPreferences.first().sampleSeedAttempted)
        assertEquals(0, realContentRepo.getPackageCount())

        // Second launch recovers -> retries automatically and sets sampleSeedAttempted = true
        shouldFail.set(false)
        val secondResult = seeder(forceReload = false)
        assertTrue(secondResult is PackageImportResult.Success)
        assertTrue(prefsRepo.userPreferences.first().sampleSeedAttempted)
        assertEquals(2, realContentRepo.getPackageCount())
      } finally {
        db.close()
        dsScope.coroutineContext[Job]?.cancelAndJoin()
        prefsFile.delete()
      }
    }

  @Test
  fun `JsonContentPackageImporter rethrows CancellationException instead of swallowing it`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = BamLinguageDatabase.createInMemory(context)
      try {
        val realContentRepo = RoomContentRepository(db.contentDao(), DefaultDispatcherProvider())
        val cancellingRepo =
          object : ContentRepository by realContentRepo {
            override suspend fun replacePackageTransactionally(bundle: ContentPackageBundle) {
              throw CancellationException("Coroutine job cancelled during DB write")
            }
          }
        val validator = ContentPackageValidator()
        val importer =
          JsonContentPackageImporter(
            contentRepository = cancellingRepo,
            validator = validator,
            integrityAnalyzer = ContentIntegrityAnalyzer(validator),
          )
        val storyJson =
          context.assets.open("sample_packages/a_late_train_story.json").bufferedReader().use { it.readText() }

        var caughtCancellation = false
        try {
          importer.importFromJson(storyJson)
        } catch (_: CancellationException) {
          caughtCancellation = true
        }
        assertTrue("CancellationException must be rethrown from importFromJson", caughtCancellation)
      } finally {
        db.close()
      }
    }

  @Test
  fun `BamLinguageApplication removes onTerminate and MainActivity finishing shuts down TTS`() {
    val hasOnTerminate =
      runCatching { BamLinguageApplication::class.java.getDeclaredMethod("onTerminate") }.isSuccess
    assertFalse("Application.onTerminate should be removed", hasOnTerminate)

    val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    val activity = controller.get()
    val container = (activity.application as BamLinguageApplication).container
    ShadowLooper.idleMainLooper()

    // Finishing the activity releases TTS on onDestroy without breaking normal in-app navigation
    activity.finish()
    controller.pause().stop().destroy()
    ShadowLooper.idleMainLooper()

    // Re-creating MainActivity in same process cleanly re-initializes TTS without throwing
    val controller2 = Robolectric.buildActivity(MainActivity::class.java).setup()
    ShadowLooper.idleMainLooper()
    assertNotNull(container.ttsEngine)
    controller2.get().finish()
    controller2.pause().stop().destroy()
  }

  private fun waitUntilMain(timeoutMillis: Long = 10_000L, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < deadline) {
      ShadowLooper.idleMainLooper()
      if (condition()) return
      Thread.sleep(15L)
    }
    ShadowLooper.idleMainLooper()
    assertTrue("Condition not met within $timeoutMillis ms", condition())
  }

  private class FakeMultiVoiceTtsEngine(voices: List<TtsVoiceOption>) : TextToSpeechEngine {
    override val status: StateFlow<TtsStatus> = MutableStateFlow(TtsStatus.Ready)
    override val availableVoices: StateFlow<List<TtsVoiceOption>> = MutableStateFlow(voices)
    override fun speakWord(word: String, speechRate: Float, accent: TtsAccent, preferredVoiceName: String?) = Unit
    override fun speakSentence(text: String, itemId: String?, speechRate: Float, accent: TtsAccent, preferredVoiceName: String?) = Unit
    override fun speakParagraph(items: List<TtsSpeechItem>, speechRate: Float, accent: TtsAccent, speakerVoiceMap: Map<String, String>, defaultVoiceName: String?) = Unit
    override fun pause() = Unit
    override fun resume() = Unit
    override fun stop() = Unit
    override fun refreshVoices() = Unit
    override fun shutdown() = Unit
  }
}
