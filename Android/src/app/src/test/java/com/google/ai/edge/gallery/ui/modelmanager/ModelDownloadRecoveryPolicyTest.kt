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

import com.google.ai.edge.gallery.data.CategoryInfo
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDataFile
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.NetworkStateProvider
import com.google.ai.edge.gallery.data.PendingDownload
import com.google.ai.edge.gallery.data.Task
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadRecoveryPolicyTest {
  @Test
  fun incompleteCatalogueObservesImportsAndDefersUnknownWorkerDecisions() {
    val imported = model("local", version = "local-v1", imported = true)
    val catalogueModel = model("catalogue", version = "remote-v2")
    val task = task("vision", imported, catalogueModel)
    val localPending = pending("local", "local-v1")
    val cataloguePending = pending("catalogue", "remote-v2")
    val supplementaryPending = pending("speech", "speech-v1")
    val unknownPending = pending("removed", "old")

    val plan =
      planPendingDownloads(
        pendingDownloads =
          listOf(localPending, cataloguePending, supplementaryPending, unknownPending),
        tasks = listOf(task),
        supplementaryModels = listOf(model("speech", version = "speech-v1")),
        catalogueAvailable = false,
      )

    assertEquals(listOf(localPending.workerId), plan.toObserve.map { it.pendingDownload.workerId })
    assertEquals(imported, plan.toObserve.single().model)
    assertTrue(plan.staleToCancel.isEmpty())
  }

  @Test
  fun completeCatalogueCancelsUnknownAndObsoleteWorkers() {
    val current = model("catalogue", version = "v2")
    val obsolete = pending("catalogue", "v1")
    val unknown = pending("removed", "v1")
    val matching = pending("catalogue", "v2")

    val plan =
      planPendingDownloads(
        pendingDownloads = listOf(matching, obsolete, unknown),
        tasks = listOf(task("vision", current)),
        catalogueAvailable = true,
      )

    assertEquals(listOf(matching.workerId), plan.toObserve.map { it.pendingDownload.workerId })
    assertEquals(
      setOf(obsolete.workerId, unknown.workerId),
      plan.staleToCancel.map { it.workerId }.toSet(),
    )
  }

  @Test
  fun sameVersionCannotRebindAnObservedWorkerToDifferentFiles() {
    val current = model("speech", version = "v1")
    val oldFiles =
      listOf(
        current.downloadInfo.copy(downloadFileName = "old.bin"),
        current.downloadInfo.copy(
          extraDataFiles = listOf(ModelDataFile("voice", "https://example.invalid", "voice.bin", 1))
        ),
      )
    for (files in oldFiles) {
      val old = current.copy(downloadInfo = files)
      val worker = pending("speech", "v1").copy(observedModel = old)
      val plan =
        planPendingDownloads(
          pendingDownloads = listOf(worker),
          tasks = emptyList(),
          supplementaryModels = listOf(current),
          catalogueAvailable = true,
        )
      assertTrue(plan.toObserve.isEmpty())
      assertFalse(isCurrentModelRevision(old, listOf(current)))
      assertTrue(isCurrentModelRevision(current.copy(), listOf(current)))
    }
  }

  @Test
  fun speechCallbackRequiresPublishedRevisionAndRejectsRemoval() {
    val first = model("speech", version = "v1")
    val replacement = model("speech", version = "v2")

    assertTrue(isCurrentModelRevision(first, listOf(first)))
    assertFalse(isCurrentModelRevision(first, listOf(replacement)))
    assertFalse(isCurrentModelRevision(first, emptyList()))
    assertFalse(isCurrentModelRevision(first, listOf(first.copy(modelId = "replacement"))))
    assertTrue(isCurrentModelRevision(first, emptyList(), tasks = listOf(task("local", first))))
    assertTrue(isCurrentModelRevision(model("imported", version = "local", imported = true), emptyList()))
  }

  @Test
  fun networkCostPermissionFailurePreventsAutomaticResume() {
    var connectionChecks = 0
    val provider =
      object : NetworkStateProvider {
        override fun isConnected(): Boolean {
          connectionChecks++
          throw SecurityException("permission revoked")
        }

        override fun isOnMobileData(): Boolean =
          error("must not inspect cost after failed connectivity check")
      }

    assertNull(canAutoResumeDownloads(provider))
    assertEquals(1, connectionChecks)
  }

  private fun model(name: String, version: String, imported: Boolean = false) =
    Model(
      name = name,
      downloadInfo = ModelDownloadInfo(version = version, imported = imported),
    )

  private fun task(id: String, vararg models: Model) =
    Task(
      id = id,
      label = id,
      category = CategoryInfo(id = "test", labelStringRes = 0),
      description = "test",
      models = models.toMutableList(),
    )

  private fun pending(name: String, version: String) =
    PendingDownload(
      workerId = UUID.randomUUID(),
      modelName = name,
      isExtraDataOnly = false,
      version = version,
    )
}
