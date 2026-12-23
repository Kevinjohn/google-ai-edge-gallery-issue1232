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
import java.util.concurrent.Semaphore
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private val refreshTimeout = 5.seconds
private val io = Dispatchers.IO.asExecutor()
private val requests = Semaphore(2)
private val disconnects = Semaphore(2)

internal suspend fun fetchModelAllowlist(url: String): JsonObjAndTextContent<ModelAllowlist>? =
  fetchWithDeadline { onConnection ->
    getJsonResponse<ModelAllowlist>(url, refreshTimeout.inWholeMilliseconds.toInt(), onConnection)
  }

/**
 * HttpURLConnection can spend its connect timeout on each address. Bound the caller's wait across
 * the entire request, including parsing. The worker never owns the cache or the loading state.
 */
internal suspend fun fetchWithDeadline(
  timeout: Duration = refreshTimeout,
  timeSource: TimeSource = TimeSource.Monotonic,
  executor: Executor = io,
  fetch: ((HttpURLConnection) -> Unit) -> JsonObjAndTextContent<ModelAllowlist>?,
): JsonObjAndTextContent<ModelAllowlist>? {
  val deadline = timeSource.markNow() + timeout
  return withTimeoutOrNull(timeout) {
    suspendCancellableCoroutine { result ->
      // A child coroutine would keep the caller waiting for the blocking call after timeout.
      val started =
        requests.tryExecute(executor) {
          if (!result.isActive) return@tryExecute
          val response = runCatching {
            if (deadline.hasPassedNow()) return@runCatching null
            fetch { connection ->
              result.invokeOnCancellation { disconnectAsync(connection) }
              result.context.ensureActive()
            }
          }
          // The timer may itself run late. A response at or beyond the deadline cannot win.
          if (deadline.hasPassedNow()) result.resume(null) else result.resumeWith(response)
        }
      if (!started) result.resume(null)
    }
  }
}

/** Best effort only. The worker also closes the connection in its own finally block. */
private fun disconnectAsync(connection: HttpURLConnection) {
  // Android may block in disconnect(). Never do this on the timeout or UI thread.
  disconnects.tryExecute(io) {
    try {
      connection.disconnect()
    } catch (e: RuntimeException) {
      Log.w("AGModelManagerViewModel", "Failed to disconnect cancelled catalogue request", e)
    }
  }
}

/** Allow a retry while one call unwinds. If both slots are stuck, use disk without queueing. */
private fun Semaphore.tryExecute(executor: Executor, block: () -> Unit): Boolean {
  if (!tryAcquire()) return false
  try {
    executor.execute {
      try {
        block()
      } finally {
        release()
      }
    }
  } catch (_: RejectedExecutionException) {
    release()
    return false
  }
  return true
}
