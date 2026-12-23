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
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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

  @Test
  fun timeoutReadsCacheBeforeBlockedRequestOrDisconnectReturns() = runBlocking {
    val blocked = BlockedRequest()
    try {
      val result =
        loadRemoteOrCachedAllowlist(
          isConnected = true,
          fetch = { fetchWithDeadline(1.seconds, executor = workers, fetch = blocked::fetch) },
          readCache = { cached },
          saveCache = { error("A timed-out request must not save") },
        )
      assertTrue(blocked.started.isCompleted)
      assertFalse(blocked.finished.isCompleted)
      assertSame(cached, result)
      withTimeout(2.seconds) { blocked.disconnectStarted.await() }
    } finally {
      blocked.release()
    }
  }

  @Test
  fun lateSuccessCannotOverwriteRetry() = checkRetryWins(failAfterRelease = false)

  @Test
  fun lateFailureCannotInvalidateRetry() = checkRetryWins(failAfterRelease = true)

  private fun checkRetryWins(failAfterRelease: Boolean) = runBlocking {
    val blocked = BlockedRequest(failAfterRelease)
    val saved = mutableListOf<String>()
    suspend fun load(fetch: suspend () -> JsonObjAndTextContent<ModelAllowlist>?) =
      loadRemoteOrCachedAllowlist(true, fetch, readCache = { null }, saveCache = { saved.add(it) })

    try {
      assertNull(
        load { fetchWithDeadline(1.seconds, executor = workers, fetch = blocked::fetch) }
      )
      assertTrue(blocked.started.isCompleted)
      assertSame(remote, load { fetchWithDeadline { response } })
      assertFalse(blocked.finished.isCompleted)
    } finally {
      blocked.release()
    }
    joinWorkers()
    assertEquals(listOf(response.textContent), saved)
  }

  @OptIn(ExperimentalTime::class)
  @Test
  fun responseAtDeadlineCannotBeatADelayedTimer() = runBlocking {
    val clock = TestTimeSource()
    assertNull(
      fetchWithDeadline(timeSource = clock) {
        clock += 5.seconds
        response
      }
    )
    assertSame(response, fetchWithDeadline(timeSource = clock) { response })
  }

  @Test
  fun cancellationDoesNotReadCacheOrWaitForNetworkCleanup() = runBlocking {
    val blocked = BlockedRequest()
    val job = launch {
      loadRemoteOrCachedAllowlist(
        isConnected = true,
        fetch = { fetchWithDeadline(executor = workers, fetch = blocked::fetch) },
        readCache = { error("A cancelled request must not read the cache") },
        saveCache = { error("A cancelled request must not save") },
      )
      error("A cancelled load must not publish")
    }
    try {
      withTimeout(2.seconds) {
        blocked.started.await()
        job.cancelAndJoin()
        blocked.disconnectStarted.await()
      }
    } finally {
      blocked.release()
    }
  }

  @Test
  fun repeatedStallsDoNotQueueMoreRequestsAndCapacityRecovers() = runBlocking {
    val stalls = List(2) { BlockedRequest() }
    try {
      for (blocked in stalls) {
        val job = launch { fetchWithDeadline(executor = workers, fetch = blocked::fetch) }
        withTimeout(2.seconds) {
          blocked.started.await()
          job.cancelAndJoin()
        }
      }
      withTimeout(2.seconds) {
        repeat(20) { assertNull(fetchWithDeadline { error("No free request slot") }) }
      }
    } finally {
      stalls.forEach { it.release() }
    }
    joinWorkers()
    assertSame(response, fetchWithDeadline { response })
  }

  @Test
  fun unavailableExecutorDoesNotLeakRequestSlots() = runBlocking {
    val unavailable = Executor { throw RejectedExecutionException() }
    repeat(3) { assertNull(fetchWithDeadline(executor = unavailable) { response }) }
    assertSame(response, fetchWithDeadline { response })
  }

  private val workers = Executors.newFixedThreadPool(2)

  @After
  fun joinWorkers() {
    workers.shutdown()
    assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS))
  }

  private inner class BlockedRequest(private val failAfterRelease: Boolean = false) :
    HttpURLConnection(URL("https://example.invalid")) {
    val started = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    val disconnectStarted = CompletableDeferred<Unit>()
    private val gate = CountDownLatch(1)

    fun fetch(onConnection: (HttpURLConnection) -> Unit): JsonObjAndTextContent<ModelAllowlist> {
      onConnection(this)
      started.complete(Unit)
      val released = gate.await(5, TimeUnit.SECONDS)
      finished.complete(Unit)
      check(released)
      if (failAfterRelease) error("Late network failure")
      return JsonObjAndTextContent(cached, "late")
    }

    override fun disconnect() {
      disconnectStarted.complete(Unit)
      gate.await(5, TimeUnit.SECONDS)
    }

    fun release() = gate.countDown()

    override fun connect() = error("No real connection expected")

    override fun usingProxy() = false
  }
}
