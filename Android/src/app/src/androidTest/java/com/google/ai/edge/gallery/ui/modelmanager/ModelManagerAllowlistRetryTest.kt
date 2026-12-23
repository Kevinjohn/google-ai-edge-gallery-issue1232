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
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.core.DataStore
import androidx.lifecycle.viewModelScope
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
  private var connected = false
  private var fetchCalls = 0
  private var historyReads = 0
  private var onReadHistory: () -> List<String> = { emptyList() }
  private val cache get() = File(directory, "model_allowlist.json")

  @Before
  fun setUp() {
    val base = InstrumentationRegistry.getInstrumentation().targetContext
    directory = File(base.cacheDir, "allowlist-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
    val context = object : ContextWrapper(base) {
      override fun getFilesDir(): File = directory
      override fun getExternalFilesDir(type: String?): File = directory
    }
    promptLab = LlmSingleTurnTask(context)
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

      override fun readImportedModels() =
        listOf(ImportedModel.newBuilder().setFileName("local.litertlm").build())
    }
    viewModel =
      ModelManagerViewModel(
        downloadRepository = EmptyDownloadRepository,
        dataStoreRepository = repository,
        lifecycleProvider = GalleryLifecycleProvider(),
        customTasks = setOf(promptLab),
        systemPromptRepository = SystemPromptRepository(userData),
        huggingFaceApiClient = HuggingFaceApiClient(Dispatchers.IO),
        context = context,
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
      JsonObjAndTextContent(ModelAllowlist(), """{"models":[]}""")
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
    val context = InstrumentationRegistry.getInstrumentation().targetContext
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

private class InMemoryDataStore<T>(initial: T) : DataStore<T> {
  private val state = MutableStateFlow(initial)
  override val data: Flow<T> = state

  override suspend fun updateData(transform: suspend (t: T) -> T): T {
    val updated = transform(state.value)
    state.value = updated
    return updated
  }
}

private object EmptyDownloadRepository : DownloadRepository {
  override fun downloadModel(
    task: Task?,
    model: Model,
    includeExtraDataFiles: Boolean,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) = error("Unexpected model download")

  override fun cancelDownloadModel(model: Model) = error("Unexpected model download cancellation")

  override fun getPendingDownloads(onResult: (List<PendingDownload>) -> Unit) = onResult(emptyList())

  override fun observePendingDownload(
    pendingDownload: PendingDownload,
    task: Task?,
    model: Model,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) = error("Unexpected pending download observation")

  override fun cancelPendingDownload(pendingDownload: PendingDownload) =
    error("Unexpected pending download cancellation")

  override fun downloadExtraDataFiles(
    task: Task?,
    model: Model,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) = error("Unexpected extra data download")

  override fun cancelDownloadExtraDataFiles(model: Model) =
    error("Unexpected extra data cancellation")
}
