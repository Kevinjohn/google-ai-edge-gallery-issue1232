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

import com.google.ai.edge.gallery.common.JsonObjAndTextContent
import com.google.ai.edge.gallery.data.ModelAllowlist
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelAllowlistLoaderTest {
  private val cached = ModelAllowlist(flags = mapOf("cached" to true))
  private val remote = ModelAllowlist(flags = mapOf("remote" to true))
  private val response = JsonObjAndTextContent(remote, """{"flags":{"remote":true}}""")

  @Test
  fun offlineStartupReadsCacheWithoutOpeningAConnection() = runBlocking {
    val result =
      loadRemoteOrCachedAllowlist(
        isConnected = false,
        fetch = { error("Offline startup must not wait for a request") },
        readCache = { cached },
        saveCache = { error("Offline startup must preserve the cache") },
      )
    assertSame(cached, result)
  }

  @Test
  fun offlineCacheMissAllowsRetryAfterReconnect() = runBlocking {
    var connected = false
    var saved: String? = null
    suspend fun load() =
      loadRemoteOrCachedAllowlist(
        isConnected = connected,
        fetch = { response },
        readCache = { null },
        saveCache = { saved = it },
      )

    assertNull(load())
    assertNull(saved)
    connected = true
    assertSame(remote, load())
    assertEquals(response.textContent, saved)
  }

  @Test
  fun successfulRefreshUsesRemoteListEvenWithACache() = runBlocking {
    var saved: String? = null
    val result =
      loadRemoteOrCachedAllowlist(
        isConnected = true,
        fetch = { response },
        readCache = { error("A successful refresh does not need the cached list") },
        saveCache = { saved = it },
      )
    assertSame(remote, result)
    assertEquals(response.textContent, saved)
  }

  @Test
  fun failedRequestFallsBackWithoutOverwritingCache() = runBlocking {
    var attempted = false
    val result =
      loadRemoteOrCachedAllowlist(
        isConnected = true,
        fetch = {
          attempted = true
          null
        },
        readCache = {
          check(attempted)
          cached
        },
        saveCache = { error("A failed response must not replace the cache") },
      )
    assertSame(cached, result)
  }

  @Test
  fun cancelledRequestDoesNotPublishOrSaveALateResponse() = runBlocking {
    var saved = false
    var returned = false
    val job = launch {
      loadRemoteOrCachedAllowlist(
        isConnected = true,
        fetch = {
          cancel()
          response
        },
        readCache = { error("A cancelled request must stop before reading the cache") },
        saveCache = { saved = true },
      )
      returned = true
    }
    job.join()
    assertTrue(job.isCancelled)
    assertFalse(saved)
    assertFalse(returned)
  }

  @Test
  fun loadErrorStopsSpinnerAndLeavesReadyStateAlone() {
    val loading = ModelManagerUiState(emptyList(), emptyMap(), emptyMap())
    val failed = loading.withAllowlistLoadError()
    assertFalse(failed.loadingModelAllowlist)
    assertTrue(failed.loadingModelAllowlistError.isNotEmpty())

    val ready = loading.copy(loadingModelAllowlist = false)
    assertSame(ready, ready.withAllowlistLoadError())
  }
}
