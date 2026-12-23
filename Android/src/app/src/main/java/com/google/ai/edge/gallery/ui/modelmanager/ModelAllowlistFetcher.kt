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

import android.util.Log
import com.google.ai.edge.gallery.common.JsonObjAndTextContent
import com.google.ai.edge.gallery.common.getJsonResponse
import com.google.ai.edge.gallery.data.ModelAllowlist
import java.net.HttpURLConnection
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

private val refreshTimeout = 5.seconds
private val io = Dispatchers.IO.asExecutor()
private val allowlistRequests = AllowlistRequests(io, io)

internal suspend fun fetchModelAllowlist(url: String): JsonObjAndTextContent<ModelAllowlist>? =
  allowlistRequests.fetchModelAllowlist(url)

internal class AllowlistRequests(
  private val executor: Executor,
  private val disconnectExecutor: Executor,
) {
  private val requests = Semaphore(2)
  private val disconnects = Semaphore(2)

  suspend fun fetchModelAllowlist(url: String): JsonObjAndTextContent<ModelAllowlist>? =
    fetchWithDeadline { onConnection ->
      getJsonResponse<ModelAllowlist>(url, refreshTimeout.inWholeMilliseconds.toInt(), onConnection)
    }

  /** Bound the caller's wait across capacity, network I/O, and parsing. */
  suspend fun fetchWithDeadline(
    timeout: Duration = refreshTimeout,
    timeSource: TimeSource = TimeSource.Monotonic,
    fetch: ((HttpURLConnection) -> Unit) -> JsonObjAndTextContent<ModelAllowlist>?,
  ): JsonObjAndTextContent<ModelAllowlist>? {
    val deadline = timeSource.markNow() + timeout
    val response =
      withTimeoutOrNull(timeout) {
        requests.acquire()
        suspendCancellableCoroutine<JsonObjAndTextContent<ModelAllowlist>?> { result ->
          if (!result.isActive || deadline.hasPassedNow()) {
            requests.release()
            result.resume(null)
            return@suspendCancellableCoroutine
          }
          // A child coroutine would make the caller wait for blocking I/O after timeout.
          try {
            requests.executeAcquired(executor) {
              if (!result.isActive || deadline.hasPassedNow()) {
                result.resume(null)
                return@executeAcquired
              }
              val response =
                try {
                  fetch { connection ->
                    result.context.ensureActive()
                    result.invokeOnCancellation { disconnectAsync(connection) }
                    result.context.ensureActive()
                  }
                } catch (e: Exception) {
                  if (deadline.hasPassedNow()) result.resume(null) else result.resumeWithException(e)
                  return@executeAcquired
                }
              result.resume(response)
            }
          } catch (_: RejectedExecutionException) {
            result.resume(null)
          }
        }
      }
    // The timer may run late. A response at or beyond the deadline cannot win.
    return if (deadline.hasPassedNow()) null else response
  }

  /** Best effort only. The request worker also closes the connection in its own finally block. */
  private fun disconnectAsync(connection: HttpURLConnection) {
    // Android may block in disconnect(). Keep it off the timeout or UI thread.
    if (!disconnects.tryAcquire()) return
    try {
      disconnects.executeAcquired(disconnectExecutor) {
        try {
          connection.disconnect()
        } catch (e: RuntimeException) {
          Log.w("AGAllowlistFetcher", "Failed to disconnect cancelled catalogue request", e)
        }
      }
    } catch (e: RuntimeException) {
      Log.w("AGAllowlistFetcher", "Could not schedule cancelled catalogue disconnect", e)
    }
  }
}

private fun Semaphore.executeAcquired(executor: Executor, block: () -> Unit) {
  // An executor can run inline and propagate a failure from the worker to execute().
  val released = AtomicBoolean()
  fun releaseOnce() {
    if (released.compareAndSet(false, true)) release()
  }
  try {
    executor.execute {
      try {
        block()
      } finally {
        releaseOnce()
      }
    }
  } catch (failure: Throwable) {
    releaseOnce()
    throw failure
  }
}
