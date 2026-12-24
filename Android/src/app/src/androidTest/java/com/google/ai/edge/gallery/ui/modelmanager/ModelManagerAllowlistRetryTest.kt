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

import android.content.ContextWrapper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.core.DataStore
import androidx.lifecycle.viewModelScope
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.gallery.GalleryLifecycleProvider
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.common.JsonObjAndTextContent
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.DefaultDataStoreRepository
import com.google.ai.edge.gallery.data.DownloadRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelAllowlist
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.NetworkStateProvider
import com.google.ai.edge.gallery.data.PendingDownload
import com.google.ai.edge.gallery.data.SystemPromptRepository
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.huggingface.HuggingFaceApiClient
import com.google.ai.edge.gallery.proto.BenchmarkResults
import com.google.ai.edge.gallery.proto.CutoutCollection
import com.google.ai.edge.gallery.proto.ImportedModel
import com.google.ai.edge.gallery.proto.Settings
import com.google.ai.edge.gallery.proto.Skills
import com.google.ai.edge.gallery.proto.UserData
import com.google.ai.edge.gallery.ui.common.tos.TosViewModel
import com.google.ai.edge.gallery.ui.home.HomeScreen
import com.google.ai.edge.gallery.ui.llmsingleturn.LlmSingleTurnTask
import com.google.ai.edge.gallery.ui.theme.GalleryTheme
import com.google.gson.Gson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelManagerAllowlistRetryTest {
  @get:Rule val compose = createComposeRule()

  private lateinit var directory: File
  private lateinit var viewModel: ModelManagerViewModel
  private lateinit var promptLab: LlmSingleTurnTask
  private val downloads = PendingDownloadRepository()
  private var imported = ImportedModel.newBuilder().setFileName("local.litertlm").build()
  private var connected = false
  private var fetchCalls = 0
  private var historyReads = 0
  private var onReadHistory: () -> List<String> = { emptyList() }
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val cache get() = File(directory, "model_allowlist.json")

  @Before
  fun setUp() {
    val base = context
    directory = File(base.cacheDir, "allowlist-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
    val isolatedContext = object : ContextWrapper(base) {
      override fun getFilesDir(): File = directory
      override fun getExternalFilesDir(type: String?): File = directory
    }
    promptLab = LlmSingleTurnTask(isolatedContext)
    val userData = InMemoryDataStore(UserData.getDefaultInstance())
    val defaults =
      DefaultDataStoreRepository(
        InMemoryDataStore(Settings.getDefaultInstance()),
        userData,
        InMemoryDataStore(CutoutCollection.getDefaultInstance()),
        InMemoryDataStore(BenchmarkResults.getDefaultInstance()),
        InMemoryDataStore(Skills.getDefaultInstance()),
      )
    val repository = object : DataStoreRepository by defaults {
      override fun readTextInputHistory(): List<String> {
        historyReads++
        return onReadHistory()
      }

      override fun readImportedModels() = listOf(imported)
    }
    viewModel =
      ModelManagerViewModel(
        downloadRepository = downloads,
        dataStoreRepository = repository,
        lifecycleProvider = GalleryLifecycleProvider(),
        customTasks = setOf(promptLab),
        systemPromptRepository = SystemPromptRepository(userData),
        huggingFaceApiClient = HuggingFaceApiClient(Dispatchers.IO),
        context = isolatedContext,
        downloaders = emptyMap(),
        networkStateProvider =
          object : NetworkStateProvider {
            override fun isConnected() = connected
            override fun isOnMobileData() = false
          },
      )
    viewModel.localTestAllowlistFile = File(directory, "override.json")
    viewModel.allowlistLoadingDispatcher = Dispatchers.Unconfined
    viewModel.allowlistFetcher = {
      fetchCalls++
      JsonObjAndTextContent(ModelAllowlist(models = emptyList()), """{"models":[]}""")
    }
  }

  @After
  fun tearDown() {
    viewModel.viewModelScope.cancel()
    viewModel.onCleared()
    directory.deleteRecursively()
  }

  @Test
  fun dismissDoesNotRepeatFailedReadAndRetryPublishesImportsOnce() {
    connected = true
    cache.writeText("{}")
    onReadHistory = { error("Temporary history read failure") }
    viewModel.loadModelAllowlist()
    assertEquals(AllowlistError.LOCAL, viewModel.uiState.value.allowlistError)
    assertTrue(promptLab.task.models.isEmpty())
    assertEquals("{}", cache.readText())

    showHome()
    compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
    compose.waitForIdle()
    assertNull(viewModel.uiState.value.allowlistError)
    assertFalse(viewModel.uiState.value.loadingModelAllowlist)
    assertEquals(1, historyReads)
    assertEquals(1, fetchCalls)

    onReadHistory = { listOf("restored") }
    compose.onNodeWithText(context.getString(R.string.retry)).performClick()
    compose.waitForIdle()
    assertNull(viewModel.uiState.value.allowlistError)
    assertEquals(listOf("restored"), viewModel.uiState.value.textInputHistory)
    assertEquals("local.litertlm", promptLab.task.models.single().name)
    assertEquals(2, fetchCalls)
    assertEquals("""{"models":[]}""", cache.readText())
  }

  @Test
  fun cancelKeepsRecoveryActionWithLocalTaskAndDownloadedModel() {
    runDismissalRecoveryJourney(Dismissal.CANCEL)
  }

  @Test
  fun backKeepsRecoveryActionWithLocalTaskAndDownloadedModel() {
    runDismissalRecoveryJourney(Dismissal.BACK)
  }

  @Test
  fun outsideTapKeepsRecoveryActionWithLocalTaskAndDownloadedModel() {
    runDismissalRecoveryJourney(Dismissal.OUTSIDE)
  }

  @Test
  fun storageReadErrorShowsStorageGuidanceAndRetryAfterDismissal() {
    check(cache.mkdir())
    viewModel.loadModelAllowlist()
    assertEquals(AllowlistError.STORAGE, viewModel.uiState.value.allowlistError)

    showHome()
    compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
    compose.waitForIdle()

    compose.onNodeWithText(context.getString(R.string.model_list_storage_error)).assertIsDisplayed()
    compose.onNodeWithTag("allowlist-retry").assertIsDisplayed()
    compose.onNodeWithText(context.getString(R.string.error_internet_connection)).assertDoesNotExist()
    assertEquals(1, historyReads)
    assertEquals(0, fetchCalls)
    assertTrue(promptLab.task.models.any { it.name == "local.litertlm" })

    check(cache.delete())
    connected = true
    viewModel.allowlistFetcher = {
      fetchCalls++
      val json = downloadedCatalogueJson()
      JsonObjAndTextContent(Gson().fromJson(json, ModelAllowlist::class.java), json)
    }
    compose.onNodeWithTag("allowlist-retry").performClick()
    compose.waitForIdle()
    assertNull(viewModel.uiState.value.dismissedAllowlistError)
    assertEquals(1, fetchCalls)
    assertEquals(downloadedCatalogueJson(), cache.readText())
    assertEquals(1, promptLab.task.models.count { it.name == "local.litertlm" })
  }

  @Test
  fun saveFailureShowsNonmodalWarningWithUsableCatalogue() {
    connected = true
    check(cache.mkdir())
    viewModel.allowlistFetcher = {
      fetchCalls++
      val json = downloadedCatalogueJson()
      JsonObjAndTextContent(Gson().fromJson(json, ModelAllowlist::class.java), json)
    }
    viewModel.loadModelAllowlist()
    assertEquals(AllowlistError.SAVE, viewModel.uiState.value.dismissedAllowlistError)
    assertNull(viewModel.uiState.value.allowlistError)
    assertTrue(viewModel.uiState.value.catalogueAvailable)

    showHome()
    compose.onNodeWithText(context.getString(R.string.model_list_save_error)).assertIsDisplayed()
    compose.onNodeWithTag("allowlist-retry").assertIsDisplayed()
    compose.onNodeWithText(context.getString(R.string.model_list_load_failed)).assertDoesNotExist()
    assertEquals(1, fetchCalls)
    assertTrue(promptLab.task.models.any { it.name == "demo" })
    assertTrue(cache.isDirectory)
  }

  private fun runDismissalRecoveryJourney(dismissal: Dismissal) {
    viewModel.loadModelAllowlist()
    assertEquals(AllowlistError.UNAVAILABLE, viewModel.uiState.value.allowlistError)
    assertEquals(1, historyReads)
    assertEquals(0, fetchCalls)
    assertEquals("local.litertlm", promptLab.task.models.single().name)

    showHome()
    when (dismissal) {
      Dismissal.CANCEL -> compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
      Dismissal.BACK -> pressBack()
      Dismissal.OUTSIDE -> tapOutsideDialog()
    }
    compose.waitForIdle()

    assertNull(viewModel.uiState.value.allowlistError)
    assertEquals(AllowlistError.UNAVAILABLE, viewModel.uiState.value.dismissedAllowlistError)
    assertFalse(viewModel.uiState.value.loadingModelAllowlist)
    compose.onNodeWithText(context.getString(R.string.cancel)).assertDoesNotExist()
    compose.onNodeWithText(context.getString(R.string.error_internet_connection)).assertIsDisplayed()
    compose.onNodeWithTag("allowlist-retry").assertIsDisplayed()
    assertEquals(1, historyReads)
    assertEquals(0, fetchCalls)
    assertEquals("local.litertlm", promptLab.task.models.single().name)
    viewModel.ensureModelAllowlistLoaded()
    assertEquals(1, historyReads)
    assertEquals(0, fetchCalls)

    connected = true
    val downloadedModelFile = File(directory, "demo/v1/demo.bin").apply {
      check(parentFile!!.mkdirs())
      writeBytes(ByteArray(100))
    }
    assertTrue(downloadedModelFile.isFile)
    viewModel.allowlistFetcher = {
      fetchCalls++
      null
    }
    compose.onNodeWithTag("allowlist-retry").performClick()
    compose.waitForIdle()
    assertEquals(AllowlistError.UNAVAILABLE, viewModel.uiState.value.dismissedAllowlistError)
    assertFalse(viewModel.uiState.value.loadingModelAllowlist)
    compose.onNodeWithTag("allowlist-retry").assertIsDisplayed()
    assertEquals(1, historyReads)
    assertEquals(1, fetchCalls)

    val fetchGate = CompletableDeferred<Unit>()
    viewModel.allowlistFetcher = {
      fetchCalls++
      fetchGate.await()
      val json = downloadedCatalogueJson()
      JsonObjAndTextContent(Gson().fromJson(json, ModelAllowlist::class.java), json)
    }
    compose.onNodeWithTag("allowlist-retry").performClick()
    compose.waitForIdle()
    assertTrue(viewModel.uiState.value.loadingModelAllowlist)
    compose.onNodeWithTag("allowlist-retry").assertDoesNotExist()
    viewModel.loadModelAllowlist()
    assertEquals(2, fetchCalls)
    fetchGate.complete(Unit)
    compose.waitForIdle()
    assertNull(viewModel.uiState.value.allowlistError)
    assertNull(viewModel.uiState.value.dismissedAllowlistError)
    assertEquals(2, historyReads)
    assertEquals(2, fetchCalls)
    assertEquals(downloadedCatalogueJson(), cache.readText())
    assertEquals(1, promptLab.task.models.count { it.name == "local.litertlm" })
    assertEquals("v1", viewModel.getModelByName("demo")?.downloadInfo?.version)
    assertEquals(
      ModelDownloadStatusType.SUCCEEDED,
      viewModel.uiState.value.modelDownloadStatus["demo"]?.status,
    )
    assertEquals(1, promptLab.task.models.count { it.name == "demo" })
    compose.onNodeWithTag("allowlist-retry").assertDoesNotExist()
  }

  private fun showHome() {
    val terms = TosViewModel(viewModel.dataStoreRepository).apply { acceptTos() }
    compose.setContent {
      GalleryTheme {
        HomeScreen(
          modelManagerViewModel = viewModel,
          tosViewModel = terms,
          navigateToTaskScreen = { error("Unexpected navigation") },
          onModelsClicked = { error("Unexpected navigation") },
          onNotificationsClicked = { error("Unexpected navigation") },
          enableAnimation = false,
        )
      }
    }
  }

  private fun tapOutsideDialog() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val display = instrumentation.targetContext.resources.displayMetrics
    val down = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
      val event =
        MotionEvent.obtain(
          down, SystemClock.uptimeMillis(), action, display.widthPixels / 2f, display.heightPixels / 5f, 0
        )
      try {
        instrumentation.sendPointerSync(event)
      } finally {
        event.recycle()
      }
    }
  }

  private fun downloadedCatalogueJson() =
    """{"models":[{"name":"demo","modelId":"demo/demo","modelFile":"demo.bin","commitHash":"v1","sizeInBytes":100,"description":"Demo","taskTypes":["llm_prompt_lab"]}]}"""

  private enum class Dismissal {
    CANCEL,
    BACK,
    OUTSIDE,
  }

  @Test
  fun offlineMissKeepsLocalImportsAvailableAndOverrideWinsAfterReconnect() {
    viewModel.loadModelAllowlist()
    assertEquals(AllowlistError.UNAVAILABLE, viewModel.uiState.value.allowlistError)
    assertFalse(viewModel.uiState.value.isModelListReady)
    viewModel.clearLoadModelAllowlistError()
    assertTrue(viewModel.uiState.value.isModelListReady)
    assertEquals("local.litertlm", promptLab.task.models.single().name)
    assertEquals(1, historyReads)
    assertEquals(0, fetchCalls)

    connected = true
    viewModel.localTestAllowlistFile.writeText("""{"models":[]}""")
    viewModel.loadModelAllowlist()
    assertTrue(viewModel.uiState.value.showLocalTestAllowlistDialog)
    assertEquals(1, promptLab.task.models.size)
    assertEquals(0, fetchCalls)
    assertFalse(cache.exists())
  }

  @Test
  fun offlineCacheLoadsWithoutFetchingAndRefreshReplacesPreviousEntries() {
    fun entry(name: String, version: String) =
      """{"name":"$name","modelId":"demo/$name","modelFile":"$name.bin","commitHash":"$version",
          "sizeInBytes":100,"description":"Demo","taskTypes":["llm_prompt_lab"]}"""
    File(directory, "demo/v1/demo.bin").apply {
      check(parentFile!!.mkdirs())
      writeBytes(ByteArray(100))
    }
    cache.writeText("""{"models":[${entry("demo", "v1")},${entry("removed", "v1")}]}""")
    viewModel.loadModelAllowlist()
    assertTrue(viewModel.uiState.value.isModelListReady)
    assertEquals(0, fetchCalls)
    assertEquals("v1", viewModel.getModelByName("demo")?.downloadInfo?.version)
    assertEquals(
      ModelDownloadStatusType.SUCCEEDED,
      viewModel.uiState.value.modelDownloadStatus["demo"]?.status,
    )
    assertEquals("v1", viewModel.getModelByName("removed")?.downloadInfo?.version)

    val oldModel = requireNotNull(viewModel.getModelByName("demo"))
    val oldCompletion = ModelDownloadStatus(ModelDownloadStatusType.SUCCEEDED, receivedBytes = 100)
    val removed = requireNotNull(viewModel.getModelByName("removed"))
    viewModel.setExtraDataDownloadStatus(removed, oldCompletion)
    onReadHistory = {
      viewModel.setDownloadStatus(oldModel, oldCompletion)
      emptyList()
    }
    connected = true
    viewModel.allowlistFetcher = {
      val json = """{"models":[${entry("demo", "v2")}]}"""
      JsonObjAndTextContent(Gson().fromJson(json, ModelAllowlist::class.java), json)
    }
    viewModel.loadModelAllowlist()
    assertEquals("v2", viewModel.getModelByName("demo")?.downloadInfo?.version)
    assertEquals(
      ModelDownloadStatusType.NOT_DOWNLOADED,
      viewModel.uiState.value.modelDownloadStatus["demo"]?.status,
    )
    viewModel.setDownloadStatus(oldModel, oldCompletion)
    assertEquals(
      ModelDownloadStatusType.NOT_DOWNLOADED,
      viewModel.uiState.value.modelDownloadStatus["demo"]?.status,
    )
    assertNull(viewModel.getModelByName("removed"))
    viewModel.setDownloadStatus(removed, oldCompletion)
    viewModel.setExtraDataDownloadStatus(removed, oldCompletion)
    assertNull(viewModel.uiState.value.modelDownloadStatus["removed"])
    assertNull(viewModel.uiState.value.extraDataDownloadStatus["removed"])
    assertEquals(1, promptLab.task.models.count { it.name == "local.litertlm" })
  }

  @Test
  fun offlineMissObservesImportAndSuccessfulRetryCancelsUnknownWorker() {
    imported = imported.toBuilder().setFileSize(128).setUrl("https://example.invalid/local.litertlm").build()
    downloads.pending =
      listOf(
        PendingDownload(
          workerId = UUID.randomUUID(),
          modelName = "local.litertlm",
          isExtraDataOnly = false,
          version = "_",
        ),
        PendingDownload(
          workerId = UUID.randomUUID(),
          modelName = "catalogue-model",
          isExtraDataOnly = false,
          version = "v1",
        ),
      )
    viewModel.loadModelAllowlist()
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    assertEquals("local.litertlm", promptLab.task.models.single().name)
    assertEquals(1, downloads.registrations.size)
    assertEquals(1, downloads.observationCalls)
    assertTrue(downloads.cancelled.isEmpty())
    assertEquals(
      ModelDownloadStatusType.IN_PROGRESS,
      viewModel.uiState.value.modelDownloadStatus["local.litertlm"]?.status,
    )

    viewModel.loadModelAllowlist()
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    assertEquals(1, downloads.registrations.size)
    assertEquals(1, downloads.observationCalls)
    assertTrue(downloads.cancelled.isEmpty())

    connected = true
    viewModel.loadModelAllowlist()
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()

    assertEquals(1, downloads.registrations.size)
    assertEquals(2, downloads.observationCalls)
    assertEquals(listOf("catalogue-model"), downloads.cancelled.map { it.modelName })
    assertEquals(1, promptLab.task.models.count { it.name == "local.litertlm" })
    downloads.complete()
    assertEquals(
      ModelDownloadStatusType.SUCCEEDED,
      viewModel.uiState.value.modelDownloadStatus["local.litertlm"]?.status,
    )
  }

  @Test
  fun cancellationDuringHistoryReadLeavesTasksAndCacheUntouched() {
    connected = true
    onReadHistory = {
      viewModel.viewModelScope.cancel()
      emptyList()
    }
    viewModel.loadModelAllowlist()
    assertEquals(1, historyReads)
    assertTrue(viewModel.uiState.value.loadingModelAllowlist)
    assertTrue(promptLab.task.models.isEmpty())
    assertFalse(cache.exists())
  }
}

internal class InMemoryDataStore<T>(initial: T) : DataStore<T> {
  private val state = MutableStateFlow(initial)
  override val data: Flow<T> = state

  override suspend fun updateData(transform: suspend (t: T) -> T): T {
    val updated = transform(state.value)
    state.value = updated
    return updated
  }
}

private class PendingDownloadRepository : DownloadRepository {
  var pending: List<PendingDownload> = emptyList()
  val registrations = mutableMapOf<UUID, () -> Unit>()

  fun complete() {
    registrations.values.single().invoke()
  }

  val cancelled = mutableListOf<PendingDownload>()
  var observationCalls = 0

  override fun downloadModel(
    task: Task?,
    model: Model,
    includeExtraDataFiles: Boolean,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) = error("Unexpected model download")

  override fun cancelDownloadModel(model: Model) = error("Unexpected model cancellation")

  override fun getPendingDownloads(onResult: (List<PendingDownload>) -> Unit) = onResult(pending)

  override fun observePendingDownload(
    pendingDownload: PendingDownload,
    task: Task?,
    model: Model,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) {
    observationCalls++
    registrations[pendingDownload.workerId] = {
      onStatusUpdated(
        model,
        ModelDownloadStatus(ModelDownloadStatusType.SUCCEEDED, receivedBytes = 128, totalBytes = 128),
      )
    }
    onStatusUpdated(
      model,
      ModelDownloadStatus(
        ModelDownloadStatusType.IN_PROGRESS,
        receivedBytes = 16,
        totalBytes = 128,
      ),
    )
  }

  override fun cancelPendingDownload(pendingDownload: PendingDownload) {
    cancelled.add(pendingDownload)
  }

  override fun downloadExtraDataFiles(
    task: Task?,
    model: Model,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) = error("Unexpected extra data download")

  override fun cancelDownloadExtraDataFiles(model: Model) =
    error("Unexpected extra data cancellation")
}
