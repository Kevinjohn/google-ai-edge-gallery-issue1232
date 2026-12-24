/*
 * Copyright 2026 Kevinjohn Gallagher
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.ui.modelmanager

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.gallery.data.AsrProfile
import com.google.ai.edge.gallery.data.DefaultDataStoreRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDataFile
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.ModelType
import com.google.ai.edge.gallery.data.TtsProfile
import com.google.ai.edge.gallery.data.supplementary.SpeechAvailability
import com.google.ai.edge.gallery.data.supplementary.SpeechModelGate
import com.google.ai.edge.gallery.data.supplementary.SpeechModelState
import com.google.ai.edge.gallery.data.supplementary.SupplementarySpeechModelRepository
import com.google.ai.edge.gallery.proto.BenchmarkResults
import com.google.ai.edge.gallery.proto.CutoutCollection
import com.google.ai.edge.gallery.proto.Settings
import com.google.ai.edge.gallery.proto.Skills
import com.google.ai.edge.gallery.proto.UserData
import com.google.ai.edge.gallery.services.asr.AsrEngineType
import com.google.ai.edge.gallery.services.asr.AsrService
import com.google.ai.edge.gallery.services.asr.AsrServiceProvider
import com.google.ai.edge.gallery.services.asr.AsrSettingsRepository
import com.google.ai.edge.gallery.services.tts.TtsEngineType
import com.google.ai.edge.gallery.services.tts.TtsService
import com.google.ai.edge.gallery.services.tts.TtsServiceProvider
import javax.inject.Provider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SupplementarySpeechModelRevisionTest {
  @Test
  fun changedSupplementaryFilesDiscardAnInFlightCompletionForAsrAndTts() {
    forEachSpeechRole { fixture ->
      fixture.startCompletion()
      val original = fixture.model.downloadInfo.extraDataFiles.single()
      val replacement =
        fixture.model.copy(
          downloadInfo = fixture.model.downloadInfo.copy(
            extraDataFiles = listOf(original.copy(url = "https://example.com/new-data")),
          ),
        )
      fixture.repository.registerModels(listOf(replacement))
      fixture.dispatcher.runQueued()

      assertEquals(fixture.downloadable, fixture.repository.getModelState(replacement.name))
      fixture.finishCompletion()

      assertEquals(fixture.downloadable, fixture.repository.getModelState(replacement.name))
      assertEquals(listOf(fixture.model, fixture.model, replacement), fixture.gateCalls)
    }
  }

  @Test
  fun removalDiscardsAnInFlightCompletionForAsrAndTts() {
    forEachSpeechRole { fixture ->
      fixture.startCompletion()
      fixture.repository.registerModels(emptyList())
      fixture.finishCompletion()
      fixture.repository.refreshOnResume()
      fixture.dispatcher.runQueued()

      assertNull(fixture.repository.getModelState(fixture.model.name))
      assertEquals(listOf(fixture.model, fixture.model), fixture.gateCalls)
    }
  }

  @Test
  fun removalDiscardsAQueuedCompletionForAsrAndTts() {
    forEachSpeechRole { fixture ->
      fixture.repository.onModelDownloadCompleted(fixture.model.name)
      fixture.repository.registerModels(emptyList())
      fixture.finishCompletion()

      assertNull(fixture.repository.getModelState(fixture.model.name))
      assertEquals(listOf(fixture.model), fixture.gateCalls)
    }
  }

  @Test
  fun unchangedFilesRetainOneInFlightCompletionForAsrAndTts() {
    forEachSpeechRole { fixture ->
      fixture.startCompletion()
      fixture.repository.registerModels(listOf(fixture.model.copy(displayName = "Updated label")))
      fixture.dispatcher.runQueued()
      assertFalse(fixture.completion.isCompleted)
      fixture.finishCompletion()

      assertEquals(fixture.ready, fixture.repository.getModelState(fixture.model.name))
      assertEquals(listOf(fixture.model, fixture.model), fixture.gateCalls)
    }
  }

  @Test
  fun changedFilesInvalidateCachedAvailabilityForAsrAndTts() {
    forEachSpeechRole { fixture ->
      fixture.startCompletion()
      fixture.finishCompletion()
      assertEquals(fixture.ready, fixture.repository.getModelState(fixture.model.name))

      val replacement = fixture.model.copy(
        downloadInfo = fixture.model.downloadInfo.copy(downloadFileName = "replacement.bin"),
      )
      fixture.repository.registerModels(listOf(replacement))
      fixture.dispatcher.runQueued()

      assertEquals(fixture.downloadable, fixture.repository.getModelState(replacement.name))
      assertEquals(listOf(fixture.model, fixture.model, replacement), fixture.gateCalls)
    }
  }

  @Test
  fun removedModelCannotPublishHeldLanguageProbe() {
    forEachSpeechRole { fixture ->
      if (fixture.model.ttsProfile != null) {
        fixture.scope.async {
          fixture.repository.refreshLanguagePacks(fixture.model, listOf("en-US"))
        }
        fixture.dispatcher.runQueued()
        assertEquals(1, fixture.languageProbes)
        fixture.repository.registerModels(emptyList())
        fixture.languageAnswer.complete(SpeechAvailability.Available)
        fixture.dispatcher.runQueued()

        assertNull(fixture.repository.getLanguageState(fixture.model.name, "en-US"))
        assertNull(fixture.repository.getModelState(fixture.model.name))
      }
    }
  }

  private fun forEachSpeechRole(check: (Fixture) -> Unit) {
    val downloadInfo =
      ModelDownloadInfo(
        downloadFileName = "model.bin",
        version = "1",
        extraDataFiles =
          listOf(ModelDataFile("assets", "https://example.com/data", "data.bin", 50L)),
      )
    val models =
      listOf(
        Model(
          "asr",
          downloadInfo = downloadInfo,
          asrProfile = AsrProfile(),
          declaredModelType = ModelType.ASR,
        ),
        Model("tts", ttsProfile = TtsProfile(engineModelId = "test"), downloadInfo = downloadInfo),
      )
    for (model in models) {
      val fixture = Fixture(model)
      try {
        check(fixture)
      } finally {
        fixture.scope.cancel()
        fixture.dispatcher.runQueued()
      }
    }
  }

  private class Fixture(val model: Model) {
    val dispatcher = QueuedDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val completion = CompletableDeferred<SpeechModelState>()
    val downloadable = SpeechModelState.Downloadable(totalBytes = 50L)
    val ready = SpeechModelState.Ready()
    val gateCalls = mutableListOf<Model>()
    var languageProbes = 0
      private set
    val languageAnswer = CompletableDeferred<SpeechAvailability>()
    private val ttsService =
      object : TtsService by DummyPlatformTtsService {
        override val servedModelIds = DummyPlatformTtsService.servedModelIds + "test"

        override suspend fun checkLanguageAvailability(
          modelId: String,
          languageCode: String,
        ): SpeechAvailability {
          languageProbes++
          return languageAnswer.await()
        }
      }
    private val gate =
      object : SpeechModelGate {
        override suspend fun checkGate(model: Model): SpeechModelState {
          gateCalls.add(model)
          return if (gateCalls.size == 2) completion.await() else downloadable
        }
      }
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings =
      AsrSettingsRepository(
        dataStoreRepository =
          DefaultDataStoreRepository(
            InMemoryDataStore(Settings.getDefaultInstance()),
            InMemoryDataStore(UserData.getDefaultInstance()),
            InMemoryDataStore(CutoutCollection.getDefaultInstance()),
            InMemoryDataStore(BenchmarkResults.getDefaultInstance()),
            InMemoryDataStore(Skills.getDefaultInstance()),
          ),
        scope = scope,
      )

    val repository =
      SupplementarySpeechModelRepository(
        context = context,
        ioDispatcher = dispatcher,
        gates = mapOf(model.name to gate),
        ttsServiceProvider =
          TtsServiceProvider(mapOf(TtsEngineType.ANDROID_NATIVE to ttsService)),
        asrServiceProvider =
          AsrServiceProvider(
            engineProviders =
              mapOf(
                AsrEngineType.SYSTEM_DEFAULT to Provider<AsrService> { error("Unexpected ASR engine") }
              ),
            asrSettingsRepository = settings,
          ),
        repositoryScope = scope,
      )

    init {
      repository.registerModels(listOf(model))
      dispatcher.runQueued()
      assertEquals(downloadable, repository.getModelState(model.name))
    }

    fun startCompletion() {
      repository.onModelDownloadCompleted(model.name)
      dispatcher.runQueued()
      assertEquals(listOf(model, model), gateCalls)
    }

    fun finishCompletion() {
      completion.complete(ready)
      dispatcher.runQueued()
    }
  }

  private class QueuedDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
      tasks.addLast(block)
    }

    fun runQueued() {
      while (tasks.isNotEmpty()) {
        tasks.removeFirst().run()
      }
    }
  }
}
