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

import com.google.ai.edge.gallery.data.ModelAllowlist
import com.google.gson.Gson
import com.google.gson.JsonParseException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Open the file directly. A failed existence probe could also mean that access was denied. */
internal fun readCachedAllowlist(
  file: File,
  read: (File) -> String = { Files.newBufferedReader(it.toPath()).use { reader -> reader.readText() } },
  onFailure: (AllowlistError) -> Unit,
): ModelAllowlist? {
  val reason =
    try {
      val list = Gson().fromJson(read(file), ModelAllowlist::class.java)
      if (list != null && list.hasModelList()) return list
      AllowlistError.MALFORMED
    } catch (_: NoSuchFileException) {
      AllowlistError.UNAVAILABLE
    } catch (_: JsonParseException) {
      AllowlistError.MALFORMED
    } catch (_: IOException) {
      AllowlistError.STORAGE
    } catch (_: SecurityException) {
      AllowlistError.STORAGE
    }
  onFailure(reason)
  return null
}

// Gson can assign null to non-null Kotlin fields and collection elements.
internal fun ModelAllowlist.hasModelList(): Boolean {
  val entries: List<*>? = models
  return entries != null && null !in entries
}

/** Only replace a known-good cache after the candidate has been prepared and written in full. */
internal suspend fun replaceAllowlist(
  file: File,
  content: String,
  move: (File, File) -> Unit = { source, target ->
    Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
  },
) {
  val pending = File.createTempFile("allowlist", ".tmp", file.parentFile)
  try {
    pending.writeText(content)
    currentCoroutineContext().ensureActive()
    move(pending, file)
  } finally {
    pending.delete()
  }
}
