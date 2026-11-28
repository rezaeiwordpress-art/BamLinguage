package com.example

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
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
import com.example.data.repository.RoomLearningRepository
import com.example.domain.model.ReviewQuality
import com.example.domain.model.SrsCard
import com.example.domain.model.SrsCardState
import com.example.domain.model.SrsCardType
import com.example.domain.srs.SrsScheduler
import com.example.domain.usecase.DeleteSrsCardUseCase
import com.example.domain.usecase.ReviewSrsCardUseCase
import com.example.feature.practice.PracticeViewModel
import java.io.File
import java.time.Instant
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase1SrsLogicVerificationTest {

  @Test
  fun `new cards per day quota blocks exceeding limit across multiple sessions and resets next local day`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = BamLinguageDatabase.createInMemory(context)
      val prefsFile = File(context.cacheDir, "phase1_quota_${System.nanoTime()}.preferences_pb")
      val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
      val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

      try {
        val dispatchers = DefaultDispatcherProvider()
        val learningRepo = RoomLearningRepository(db.learningDao(), dispatchers)
        val prefsRepo =
          DataStorePreferencesRepository(
            UserPreferencesDataStore(
              PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { prefsFile })
            )
          )
        prefsRepo.setNewCardsPerDay(2)
        prefsRepo.setDailyGoalCards(5)

        var nowMs = Instant.parse("2026-11-28T10:00:00Z").toEpochMilli()
        val timeSource = ManualTimeRefreshSource(initialTimeEpochMs = nowMs, clock = { nowMs })
        val scheduler = SrsScheduler()

        // Seed 5 new cards
        for (i in 1..5) {
          learningRepo.insertSrsCardIfAbsent(
            SrsCard(
              cardId = "card_$i",
              cardType = SrsCardType.WORD,
              contentId = "word:pkg:word$i:noun:sense-1",
              frontTerm = "word$i",
              backPersianMeaning = "معنی $i",
              normalizedLemma = "word$i",
              pos = "noun",
              senseId = "sense-1",
              state = SrsCardState.NEW,
              dueAtEpochMs = nowMs,
              createdAtEpochMs = nowMs + i,
            )
          )
        }

        val vm =
          PracticeViewModel(
            ttsEngine = SilentTtsEngine(),
            learningRepository = learningRepo,
            preferencesRepository = prefsRepo,
            srsScheduler = scheduler,
            reviewSrsCardUseCase = ReviewSrsCardUseCase(learningRepo, scheduler),
            deleteSrsCardUseCase = DeleteSrsCardUseCase(learningRepo),
            timeRefreshSource = timeSource,
          )
        val job = collectScope.launch { vm.uiState.collect() }

        waitUntilMain { vm.uiState.value.newQueue.size == 5 }

        // Session 1: should include only 2 new cards (newCardsPerDay = 2)
        vm.startReviewSession(includeNewCards = true)
        waitUntilMain { vm.uiState.value.session != null }
        assertEquals(2, vm.uiState.value.session!!.queue.size)

        vm.revealAnswer()
        vm.submitReview(ReviewQuality.GOOD)
        waitUntilMain { vm.uiState.value.session?.reviewedCount == 1 }

        vm.revealAnswer()
        vm.submitReview(ReviewQuality.GOOD)
        waitUntilMain { vm.uiState.value.session?.isCompleted == true }
        vm.closeSession()
        waitUntilMain { vm.uiState.value.session == null }

        // Session 2 same local day: new-card quota is exhausted -> no new session + clear Persian message
        vm.dismissFeedback()
        vm.startReviewSession(includeNewCards = true)
        waitUntilMain { vm.uiState.value.feedbackMessage != null }
        assertNull(vm.uiState.value.session)
        assertTrue(
          "Expected Persian quota-exhausted message, got: ${vm.uiState.value.feedbackMessage}",
          vm.uiState.value.feedbackMessage!!.contains("سهمیه") &&
            vm.uiState.value.feedbackMessage!!.contains("جدید"),
        )

        // Advance past local end of day -> quota resets next local day
        nowMs = SrsScheduler.endOfLocalDayEpochMs(nowMs) + 60_000L
        timeSource.notifyTimeChanged()
        vm.dismissFeedback()
        vm.startReviewSession(includeNewCards = true)
        waitUntilMain { vm.uiState.value.session != null }
        assertEquals(2, vm.uiState.value.session!!.queue.size)

        job.cancelAndJoin()
      } finally {
        collectScope.coroutineContext[Job]?.cancelAndJoin()
        db.close()
        dsScope.coroutineContext[Job]?.cancelAndJoin()
        prefsFile.delete()
      }
    }

  @Test
  fun `double tap on submitReview produces exactly one review log and advances exactly one card`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = BamLinguageDatabase.createInMemory(context)
      val prefsFile = File(context.cacheDir, "phase1_doubletap_${System.nanoTime()}.preferences_pb")
      val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
      val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

      try {
        val dispatchers = DefaultDispatcherProvider()
        val learningRepo = RoomLearningRepository(db.learningDao(), dispatchers)
        val prefsRepo =
          DataStorePreferencesRepository(
            UserPreferencesDataStore(
              PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { prefsFile })
            )
          )
        val nowMs = Instant.parse("2026-11-28T10:00:00Z").toEpochMilli()
        val timeSource = ManualTimeRefreshSource(initialTimeEpochMs = nowMs, clock = { nowMs })
        val scheduler = SrsScheduler()

        for (i in 1..3) {
          learningRepo.insertSrsCardIfAbsent(
            SrsCard(
              cardId = "dt_card_$i",
              cardType = SrsCardType.WORD,
              contentId = "word:pkg:dt$i:noun:sense-1",
              frontTerm = "dt$i",
              backPersianMeaning = "معنی $i",
              normalizedLemma = "dt$i",
              pos = "noun",
              senseId = "sense-1",
              state = SrsCardState.NEW,
              dueAtEpochMs = nowMs,
              createdAtEpochMs = nowMs + i,
            )
          )
        }

        val vm =
          PracticeViewModel(
            ttsEngine = SilentTtsEngine(),
            learningRepository = learningRepo,
            preferencesRepository = prefsRepo,
            srsScheduler = scheduler,
            reviewSrsCardUseCase = ReviewSrsCardUseCase(learningRepo, scheduler),
            deleteSrsCardUseCase = DeleteSrsCardUseCase(learningRepo),
            timeRefreshSource = timeSource,
          )
        val job = collectScope.launch { vm.uiState.collect() }

        waitUntilMain { vm.uiState.value.newQueue.size == 3 }
        vm.startReviewSession(includeNewCards = true)
        waitUntilMain { vm.uiState.value.session != null }
        vm.revealAnswer()

        // Two rapid back-to-back submitReview calls (simulating double-tap)
        vm.submitReview(ReviewQuality.GOOD)
        vm.submitReview(ReviewQuality.EASY)

        waitUntilMain { vm.uiState.value.session?.reviewedCount == 1 }
        // Give any stray coroutine a chance to run if guard had failed
        ShadowLooper.idleMainLooper()
        Thread.sleep(100L)
        ShadowLooper.idleMainLooper()

        val logs = learningRepo.observeAllReviewLogs().first()
        val session = vm.uiState.value.session
        assertNotNull(session)
        assertEquals("Expected exactly 1 review log for double-tap", 1, logs.size)
        assertEquals("Expected reviewedCount == 1", 1, session!!.reviewedCount)
        assertEquals("Expected currentIndex == 1", 1, session.currentIndex)
        assertEquals(ReviewQuality.GOOD.score, logs.first().qualityScore)

        job.cancelAndJoin()
      } finally {
        collectScope.coroutineContext[Job]?.cancelAndJoin()
        db.close()
        dsScope.coroutineContext[Job]?.cancelAndJoin()
        prefsFile.delete()
      }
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

  private class SilentTtsEngine : TextToSpeechEngine {
    override val status: StateFlow<TtsStatus> = MutableStateFlow(TtsStatus.Ready)
    override val availableVoices: StateFlow<List<TtsVoiceOption>> = MutableStateFlow(emptyList())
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
