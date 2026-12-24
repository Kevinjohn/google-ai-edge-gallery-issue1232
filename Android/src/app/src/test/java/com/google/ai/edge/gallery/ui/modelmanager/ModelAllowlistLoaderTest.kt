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
import com.google.ai.edge.gallery.common.getJsonResponse
import com.google.ai.edge.gallery.data.ModelAllowlist
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.gson.Gson
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ModelAllowlistLoaderTest {
  private val cached = ModelAllowlist(models = emptyList(), flags = mapOf("cached" to true))
  private val remote = ModelAllowlist(models = emptyList(), flags = mapOf("remote" to true))
  private val response = JsonObjAndTextContent(remote, """{"models":[],"flags":{"remote":true}}""")

  @Test
  fun offlineStartupReadsCacheWithoutOpeningAConnection() = runBlocking {
    val result =
      loadRemoteOrCachedAllowlist(
        isConnected = false,
        fetch = { error("Offline startup must not wait for a request") },
        readCache = { cached },
        onRemote = { error("Offline startup must preserve the cache") },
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
        onRemote = { saved = it },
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
        onRemote = { saved = it },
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
        onRemote = { error("A failed response must not replace the cache") },
      )
    assertSame(cached, result)
  }

  @Test
  fun invalidRemoteArraysCannotDisplaceAGoodCache() = runBlocking {
    for (json in invalidLists) {
      val invalid = Gson().fromJson(json, ModelAllowlist::class.java)
      val result =
        loadRemoteOrCachedAllowlist(
          isConnected = true,
          fetch = { JsonObjAndTextContent(invalid, json) },
          readCache = { cached },
          onRemote = { error("Invalid model list must not be saved") },
        )
      assertSame(cached, result)
    }
  }

  private val invalidLists =
    listOf(
      "{}",
      """{"error":"unavailable"}""",
      """{"flags":{"enabled":true}}""",
      """{"models":null}""",
      """{"models":[null]}""",
    )

  @Test
  fun cacheDistinguishesAbsenceBadContentAndStorageErrors() {
    val directory = Files.createTempDirectory("allowlist").toFile()
    val file = directory.resolve("model_allowlist.json")
    try {
      val failures = mutableListOf<AllowlistError>()
      fun expectFailure(reason: AllowlistError) {
        assertNull(readCachedAllowlist(file) { failures.add(it) })
        assertEquals(listOf(reason), failures)
        failures.clear()
      }
      expectFailure(AllowlistError.UNAVAILABLE)
      check(file.mkdir())
      expectFailure(AllowlistError.STORAGE)
      check(file.delete())
      for (json in invalidLists + listOf("not json", """{"models":{}}""", """{"models":[""")) {
        file.writeText(json)
        expectFailure(AllowlistError.MALFORMED)
        file.writeText(response.textContent)
        assertEquals(remote, readCachedAllowlist(file) { fail("Unexpected failure: $it") })
      }
      assertNull(readCachedAllowlist(file, { throw SecurityException() }) { failures.add(it) })
      assertEquals(listOf(AllowlistError.STORAGE), failures)
      for (error in listOf(CancellationException(), IllegalStateException())) {
        val thrown = assertThrows(error.javaClass) {
          readCachedAllowlist(file, { throw error }) { fail("Unexpected failure: $it") }
        }
        assertSame(error, thrown)
      }
    } finally {
      directory.deleteRecursively()
    }
  }

  @Test
  fun versionedCatalogueWithTrailingCommaRemainsReadable() {
    val file = File("../../../model_allowlists/1_0_25.json")
    val catalogue = readCachedAllowlist(file) { fail("Cannot read ${file.absolutePath}: $it") }
    assertTrue(catalogue?.models.orEmpty().any { it.name == "EmbeddingGemma-2" })
  }

  @Test
  fun failedMoveLeavesLastGoodOfflineCopyAndNoStagingFile() = runBlocking {
    val directory = Files.createTempDirectory("allowlist").toFile()
    val file = directory.resolve("model_allowlist.json")
    try {
      val previous = """{"models":[],"flags":{"cached":true}}  """
      file.writeText(previous)
      val failure = IOException("Storage unavailable")
      try {
        replaceAllowlist(file, response.textContent) { pending, target ->
          assertEquals(file, target)
          assertEquals(directory, pending.parentFile)
          assertEquals(response.textContent, pending.readText())
          throw failure
        }
        fail("The failed move must reach the caller")
      } catch (e: IOException) {
        assertSame(failure, e)
      }
      assertEquals(previous, file.readText())
      assertEquals(listOf(file), directory.listFiles()!!.toList())
      val result =
        loadRemoteOrCachedAllowlist(
          isConnected = false,
          fetch = { error("Offline startup must not fetch") },
          readCache = { readCachedAllowlist(file) { fail("Unexpected failure: $it") } },
          onRemote = { error("Offline startup must not save") },
        )
      assertEquals(cached, result)
    } finally {
      directory.deleteRecursively()
    }
  }

  @Test
  fun invalidHttpSuccessPreservesCacheAndAllowsExplicitEmptyReplacement() = runBlocking {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val directory = Files.createTempDirectory("allowlist").toFile()
    val file = directory.resolve("model_allowlist.json")
    val previous = """{"models":[],"flags":{"cached":true}}  """
    val bodies = invalidLists + response.textContent
    server.createContext("/allowlist") { exchange ->
      exchange.use {
        val bytes = bodies[exchange.requestURI.query.toInt()].toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
      }
    }
    server.start()
    try {
      suspend fun load(index: Int): ModelAllowlist? {
        var candidate: String? = null
        val list =
          loadRemoteOrCachedAllowlist(
            isConnected = true,
            fetch = { requests.fetchModelAllowlist("http://127.0.0.1:${server.address.port}/allowlist?$index") },
            readCache = { readCachedAllowlist(file) { fail("Unexpected failure: $it") } },
            onRemote = { candidate = it },
          )
        candidate?.let { replaceAllowlist(file, it) }
        return list
      }
      for (index in invalidLists.indices) {
        file.writeText(previous)
        assertEquals(cached, load(index))
        assertEquals(previous, file.readText())
        assertEquals(remote, load(bodies.lastIndex))
        assertEquals(response.textContent, file.readText())
      }
    } finally {
      server.stop(0)
      directory.deleteRecursively()
    }
  }

  @Test
  fun cancelledReplacementPreservesPreviousFileAndRemovesStagingFile() = runBlocking {
    val directory = Files.createTempDirectory("allowlist").toFile()
    try {
      val file = directory.resolve("model_allowlist.json")
      file.writeText("previous")
      val job = launch {
        cancel()
        replaceAllowlist(file, "cancelled")
      }
      job.join()
      assertTrue(job.isCancelled)
      assertEquals("previous", file.readText())
      assertEquals(listOf(file), directory.listFiles()!!.toList())
      replaceAllowlist(file, "next")
      assertEquals("next", file.readText())
    } finally {
      directory.deleteRecursively()
    }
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
        onRemote = { saved = true },
      )
      returned = true
    }
    job.join()
    assertTrue(job.isCancelled)
    assertFalse(saved)
    assertFalse(returned)
  }

  @Test
  fun preparationPreservesConcurrentCompletionWithoutRestoringRemovedModels() {
    val partial = ModelDownloadStatus(ModelDownloadStatusType.PARTIALLY_DOWNLOADED)
    val complete = ModelDownloadStatus(ModelDownloadStatusType.SUCCEEDED)
    val before = mapOf("finished" to partial, "unchanged" to partial)
    val current = before + mapOf("finished" to complete, "removed" to complete)
    val prepared = mapOf("finished" to partial, "unchanged" to complete)
    assertEquals(
      mapOf("finished" to complete, "unchanged" to complete),
      prepared.withUpdatesSince(before, current, prepared.keys),
    )
  }

  @Test
  fun firstExtraDataCompletionOnlyAppliesToUnchangedFiles() {
    val complete = ModelDownloadStatus(ModelDownloadStatusType.SUCCEEDED)
    val current = mapOf("same" to complete, "replaced" to complete)
    val empty = emptyMap<String, ModelDownloadStatus>()
    assertEquals(mapOf("same" to complete), empty.withUpdatesSince(empty, current, setOf("same")))
  }

  @Test
  fun loadErrorStopsSpinnerAndLeavesReadyStateAlone() {
    val loading = ModelManagerUiState(emptyList(), emptyMap(), emptyMap())
    val failed = loading.withAllowlistLoadError()
    assertFalse(failed.loadingModelAllowlist)
    assertEquals(AllowlistError.LOCAL, failed.allowlistError)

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
          fetch = { requests.fetchWithDeadline(1.seconds, fetch = blocked::fetch) },
          readCache = { cached },
          onRemote = { error("A timed-out request must not save") },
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
      loadRemoteOrCachedAllowlist(true, fetch, readCache = { null }, onRemote = { saved.add(it) })

    try {
      assertNull(
        load { requests.fetchWithDeadline(1.seconds, fetch = blocked::fetch) }
      )
      assertTrue(blocked.started.isCompleted)
      assertSame(remote, load { requests.fetchWithDeadline { response } })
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
      requests.fetchWithDeadline(timeSource = clock) {
        clock += 5.seconds
        response
      }
    )
    assertSame(response, requests.fetchWithDeadline(timeSource = clock) { response })
  }

  @Test
  fun cancellationDoesNotReadCacheOrWaitForNetworkCleanup() = runBlocking {
    val blocked = BlockedRequest()
    val job = launch {
      loadRemoteOrCachedAllowlist(
        isConnected = true,
        fetch = { requests.fetchWithDeadline(fetch = blocked::fetch) },
        readCache = { error("A cancelled request must not read the cache") },
        onRemote = { error("A cancelled request must not save") },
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
  fun retryWaitsForCapacityAndUsesItWhenAWorkerExits() = runBlocking {
    val stalls = List(2) { BlockedRequest() }
    try {
      for (blocked in stalls) {
        val job = launch { requests.fetchWithDeadline(fetch = blocked::fetch) }
        withTimeout(3.seconds) {
          blocked.started.await()
          job.cancelAndJoin()
        }
      }
      val attempted = AtomicBoolean()
      val cancelledRetry = launch(start = CoroutineStart.UNDISPATCHED) {
        requests.fetchWithDeadline { response.also { attempted.set(true) } }
      }
      assertFalse(cancelledRetry.isCompleted)
      cancelledRetry.cancelAndJoin()

      assertNull(requests.fetchWithDeadline(100.milliseconds) { error("No free request slot") })
      val retry = async(start = CoroutineStart.UNDISPATCHED) {
        requests.fetchWithDeadline { response }
      }
      assertFalse(retry.isCompleted)
      stalls.first().release()
      assertSame(response, withTimeout(3.seconds) { retry.await() })
      assertFalse(stalls.last().finished.isCompleted)
      assertFalse(attempted.get())
    } finally {
      stalls.forEach { it.release() }
    }
  }

  @Test
  fun unavailableExecutorDoesNotLeakRequestSlots() = runBlocking {
    var submissions = 0
    val unavailable = Executor { command ->
      when (submissions++) {
        0 -> throw RejectedExecutionException()
        1 -> throw IllegalStateException("Executor failure")
        else -> command.run()
      }
    }
    val requests = AllowlistRequests(unavailable, disconnects)
    assertNull(requests.fetchWithDeadline { response })
    try {
      requests.fetchWithDeadline { response }
      fail("Unexpected submission failure must reach the caller")
    } catch (e: IllegalStateException) {
      assertEquals("Executor failure", e.message)
    }
    assertSame(response, requests.fetchWithDeadline { response })
  }

  @Test
  fun cancelledRequestBeforeWorkerStartsDoesNotOpenAConnection() = runBlocking {
    var attempted = false
    val submitted = CompletableDeferred<Runnable>()
    val requests = AllowlistRequests(Executor { submitted.complete(it) }, disconnects)
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
      requests.fetchWithDeadline { response.also { attempted = true } }
    }
    val worker = withTimeout(3.seconds) { submitted.await() }
    job.cancelAndJoin()
    worker.run()
    assertFalse(attempted)
  }

  @Test
  fun jsonRequestPropagatesCancellationBeforeConnecting() {
    val cancelled = CancellationException("Cancelled before opening the connection")
    try {
      getJsonResponse<ModelAllowlist>("http://127.0.0.1:0/allowlist") { throw cancelled }
      fail("Cancellation must reach the caller")
    } catch (e: CancellationException) {
      assertSame(cancelled, e)
    }
  }

  @Test
  fun loopbackRetryReadsAndParsesResponseWhileCancelledRequestStillWaits() = runBlocking {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val serverWorkers = Executors.newFixedThreadPool(2)
    val stalledRequest = CompletableDeferred<Unit>()
    val releaseResponse = CountDownLatch(1)
    server.executor = serverWorkers
    server.createContext("/allowlist") { exchange ->
      try {
        if (exchange.requestURI.query == "stall") {
          stalledRequest.complete(Unit)
          check(releaseResponse.await(5, TimeUnit.SECONDS))
        }
        val body = response.textContent.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      } finally {
        exchange.close()
      }
    }
    server.start()
    val url = "http://127.0.0.1:${server.address.port}/allowlist"
    try {
      val stalled = launch { requests.fetchModelAllowlist("$url?stall") }
      withTimeout(3.seconds) {
        stalledRequest.await()
        stalled.cancelAndJoin()
        val result = requests.fetchModelAllowlist(url)
        assertEquals(remote.flags, result?.jsonObj?.flags)
        assertEquals(response.textContent, result?.textContent)
      }
    } finally {
      releaseResponse.countDown()
      server.stop(0)
      serverWorkers.shutdown()
      assertTrue(serverWorkers.awaitTermination(3, TimeUnit.SECONDS))
    }
  }

  private val workers = Executors.newFixedThreadPool(2)
  private val disconnects = Executors.newFixedThreadPool(2)
  private val requests = AllowlistRequests(workers, disconnects)

  @After
  fun joinWorkers() {
    workers.shutdown()
    disconnects.shutdown()
    assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS))
    assertTrue(disconnects.awaitTermination(3, TimeUnit.SECONDS))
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
