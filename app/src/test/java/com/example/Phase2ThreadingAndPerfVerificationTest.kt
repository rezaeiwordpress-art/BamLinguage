package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.content.importer.JsonContentPackageImporter
import com.example.content.validation.ContentIntegrityAnalyzer
import com.example.content.validation.ContentPackageValidator
import com.example.core.common.DefaultDispatcherProvider
import com.example.core.common.DispatcherProvider
import com.example.data.local.database.BamLinguageDatabase
import com.example.data.repository.RoomContentRepository
import com.example.data.repository.RoomLearningRepository
import com.example.domain.model.ContentPackageBundle
import com.example.domain.model.GlossaryEntry
import com.example.domain.model.PackageImportResult
import com.example.domain.repository.ContentRepository
import com.example.domain.usecase.ObserveReaderPackageUseCase
import com.example.domain.usecase.ResolveWordInSentenceUseCase
import com.example.domain.vocabulary.VocabularyResolutionEngine
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase2ThreadingAndPerfVerificationTest {

  @Test
  fun `ObserveReaderPackageUseCase builds snapshots on default dispatcher and skips unchanged 30s ticks`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val db = BamLinguageDatabase.createInMemory(context)
    val defaultExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-default-worker") }
    val defaultDispatcher = defaultExecutor.asCoroutineDispatcher()
    val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io-worker") }
    val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    try {
      runBlocking<Unit> {
        val testDispatchers =
          object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Main
            override val io: CoroutineDispatcher = ioDispatcher
            override val default: CoroutineDispatcher = defaultDispatcher
          }
        val contentRepo = RoomContentRepository(db.contentDao(), testDispatchers)
        val learningRepo = RoomLearningRepository(db.learningDao(), testDispatchers)
        val validator = ContentPackageValidator()
        val baseEngine = VocabularyResolutionEngine()
        val importer =
          JsonContentPackageImporter(
            contentRepository = contentRepo,
            validator = validator,
            integrityAnalyzer = ContentIntegrityAnalyzer(validator, baseEngine),
          )
        val storyJson =
          context.assets.open("sample_packages/a_late_train_story.json").bufferedReader().use { it.readText() }
        assertTrue(importer.importFromJson(storyJson) is PackageImportResult.Success)

        val buildThreads = mutableListOf<String>()
        val buildCount = AtomicInteger(0)
        val recordingEngine =
          object : VocabularyResolutionEngine() {
            override fun buildIndex(entries: List<GlossaryEntry>): GlossaryLookupIndex {
              buildThreads += Thread.currentThread().name
              buildCount.incrementAndGet()
              return super.buildIndex(entries)
            }
          }

        val observeUseCase =
          ObserveReaderPackageUseCase(
            contentRepository = contentRepo,
            learningRepository = learningRepo,
            engine = recordingEngine,
            dispatchers = testDispatchers,
          )

        val tickFlow = MutableStateFlow(1_000_000L)
        val emitted = mutableListOf<com.example.domain.usecase.ReaderPackageSnapshot?>()
        val collectDone = MutableSharedFlow<Unit>(replay = 1)
        val collectJob =
          launch(Dispatchers.Default) {
            observeUseCase("story-b1-0001", tickFlow).collect { snap ->
              if (snap != null) {
                emitted += snap
                collectDone.tryEmit(Unit)
              }
            }
          }

        // Wait for initial snapshot emission
        collectDone.first()
        assertEquals(1, buildCount.get())
        assertTrue(
          "Snapshot building must run on test-default-worker, was $buildThreads",
          buildThreads.all { it.startsWith("test-default-worker") },
        )

        // Emit three 30-second ticks with no due-state changes -> snapshot must NOT rebuild
        tickFlow.value = 1_030_000L
        tickFlow.value = 1_060_000L
        tickFlow.value = 1_090_000L
        kotlinx.coroutines.delay(150L)

        assertEquals("30s ticks with no changes must not rebuild snapshot", 1, buildCount.get())
        assertEquals(1, emitted.size)

        collectJob.cancelAndJoin()
      }
    } finally {
      db.close()
      defaultExecutor.shutdownNow()
      ioExecutor.shutdownNow()
    }
  }

  @Test
  fun `ResolveWordInSentenceUseCase skips global DB for local words and uses targeted lookup fallback`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = BamLinguageDatabase.createInMemory(context)
      try {
        val dispatchers = DefaultDispatcherProvider()
        val realContentRepo = RoomContentRepository(db.contentDao(), dispatchers)
        val validator = ContentPackageValidator()
        val engine = VocabularyResolutionEngine()
        val importer =
          JsonContentPackageImporter(
            contentRepository = realContentRepo,
            validator = validator,
            integrityAnalyzer = ContentIntegrityAnalyzer(validator, engine),
          )

        val storyJson =
          context.assets.open("sample_packages/a_late_train_story.json").bufferedReader().use { it.readText() }
        val dialogueJson =
          context.assets.open("sample_packages/bamiyan_morning_dialogue.json").bufferedReader().use { it.readText() }
        assertTrue(importer.importFromJson(storyJson) is PackageImportResult.Success)
        assertTrue(importer.importFromJson(dialogueJson) is PackageImportResult.Success)

        val getAllCalls = AtomicInteger(0)
        val targetedCalls = AtomicInteger(0)
        val trackingRepo =
          object : ContentRepository by realContentRepo {
            override suspend fun getAllGlossaryEntries(): List<GlossaryEntry> {
              getAllCalls.incrementAndGet()
              return realContentRepo.getAllGlossaryEntries()
            }

            override suspend fun findGlossaryEntriesForTerms(terms: List<String>): List<GlossaryEntry> {
              targetedCalls.incrementAndGet()
              return realContentRepo.findGlossaryEntriesForTerms(terms)
            }
          }

        val resolveUseCase = ResolveWordInSentenceUseCase(trackingRepo, engine)
        val storyBundle = realContentRepo.getPackageBundle("story-b1-0001")!!

        // 1. Word present in package glossary -> 0 global queries
        val firstSentence = storyBundle.sentences.first()
        val missedOffset = firstSentence.englishText.indexOf("missed")
        val localHit = resolveUseCase(firstSentence, missedOffset, storyBundle)
        assertNotNull(localHit?.primaryMatch)
        assertEquals("miss", localHit!!.primaryMatch!!.entry.lemma)
        assertEquals("Local glossary word tap must never query global getAllGlossaryEntries", 0, getAllCalls.get())
        assertEquals("Local glossary word tap must not even need fallback query", 0, targetedCalls.get())

        // 2. Same sample sentence resolved with empty local glossary -> targeted fallback matches "miss" identically
        val bundleWithoutLocalGlossary =
          ContentPackageBundle(
            contentPackage = storyBundle.contentPackage,
            speakers = storyBundle.speakers,
            sentences = storyBundle.sentences,
            glossaryEntries = emptyList(),
            wordOccurrences = emptyList(),
            questions = storyBundle.questions,
          )
        val fallbackHit = resolveUseCase(firstSentence, missedOffset, bundleWithoutLocalGlossary)
        assertEquals("getAllGlossaryEntries must never be called on word tap", 0, getAllCalls.get())
        assertEquals("Targeted fallback query should run once", 1, targetedCalls.get())
        assertNotNull(fallbackHit?.primaryMatch)
        assertEquals(localHit.primaryMatch!!.entry.lemma, fallbackHit!!.primaryMatch!!.entry.lemma)
        assertEquals(
          localHit.primaryMatch!!.recommendedSense?.meaningFa,
          fallbackHit.primaryMatch!!.recommendedSense?.meaningFa,
        )
      } finally {
        db.close()
      }
    }
}
