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

package com.google.ai.edge.gallery.ui.navigation

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.ai.edge.gallery.data.CategoryInfo
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.ui.modelmanager.AllowlistError
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PendingGalleryLinkTest {
  @get:Rule val compose = createComposeRule()

  private val link = Uri.parse("com.google.ai.edge.gallery://model/decision_lab/EmbeddingGemma-2")
  private val pending = PendingGalleryLink()
  private var accepted by mutableStateOf(false)
  private var state by mutableStateOf(ModelManagerUiState(emptyList(), emptyMap(), emptyMap()))
  private lateinit var controller: NavHostController

  private fun showGraph() {
    pending.onLaunch(link)
    compose.setContent {
      controller = rememberNavController()
      NavHost(navController = controller, startDestination = "homepage") {
        composable("homepage") {}
        composable("route_model/{taskId}/{modelName}") {}
        composable("model_manager") {}
      }
      GalleryLinkEffect(controller, pending, accepted, state) { state.tasks.flatMap { it.models } }
    }
    compose.waitForIdle()
  }

  private fun loaded(localOnly: Boolean = false): ModelManagerUiState {
    val model =
      if (localOnly) Model(name = "local", downloadInfo = ModelDownloadInfo(imported = true))
      else Model(name = "EmbeddingGemma-2")
    val task =
      Task(
        id = "decision_lab",
        label = "Decision Lab",
        category = CategoryInfo(id = "test"),
        description = "",
        models = mutableListOf(model),
      )
    return state.copy(
      tasks = listOf(task),
      loadingModelAllowlist = false,
      allowlistError = null,
      catalogueAvailable = !localOnly,
    )
  }

  private fun assertHome() {
    compose.runOnIdle { assertEquals("homepage", controller.currentDestination?.route) }
  }

  private fun assertTaskAndBack(model: String) {
    compose.runOnIdle {
      val entry = requireNotNull(controller.currentBackStackEntry)
      assertEquals("decision_lab", entry.arguments?.getString("taskId"))
      assertEquals(model, entry.arguments?.getString("modelName"))
      assertNull(pending.uri)
      assertTrue(controller.popBackStack())
    }
    assertHome()
    compose.runOnIdle {
      pending.onLaunch(link)
      state = state.copy(loadingModelAllowlist = true)
    }
    compose.runOnIdle { state = loaded() }
    assertHome()
  }

  @Test
  fun freshLaunchRequiresAcceptanceBeforeNavigation() {
    state = loaded()
    showGraph()
    assertHome()
    assertEquals(link, pending.uri)
    compose.runOnIdle { accepted = true }
    assertTaskAndBack("EmbeddingGemma-2")
  }

  @Test
  fun offlineLinkSurvivesDismissalAndRecreationUntilRetry() {
    state = loaded(localOnly = true).copy(allowlistError = AllowlistError.UNAVAILABLE)
    showGraph()
    compose.runOnIdle { accepted = true }
    assertHome()
    compose.runOnIdle { state = loaded(localOnly = true) }
    assertHome()
    assertEquals(link, pending.uri)
    compose.runOnIdle {
      state = state.copy(loadingModelAllowlist = true)
      pending.onLaunch(null)
    }
    assertHome()
    compose.runOnIdle { state = loaded() }
    assertTaskAndBack("EmbeddingGemma-2")
  }

  @Test
  fun warmLinkToLocalImportSupersedesLaunchWhileLoading() {
    accepted = true
    showGraph()
    compose.runOnIdle {
      pending.uri = Uri.parse("com.google.ai.edge.gallery://model/decision_lab/local")
      pending.onLaunch(link)
      state = loaded(localOnly = true)
    }
    assertTaskAndBack("local")
  }

  @Test
  fun unknownModelIsOnlyRejectedAfterCompleteLoad() {
    accepted = true
    showGraph()
    val missing = Uri.parse("com.google.ai.edge.gallery://model/decision_lab/missing")
    compose.runOnIdle {
      pending.uri = missing
      state = loaded(localOnly = true)
    }
    assertHome()
    assertEquals(missing, pending.uri)
    compose.runOnIdle { state = loaded() }
    assertHome()
    assertNull(pending.uri)
  }
}
