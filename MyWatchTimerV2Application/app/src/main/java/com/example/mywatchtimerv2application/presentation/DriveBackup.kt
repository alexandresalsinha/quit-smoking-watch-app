package com.example.mywatchtimerv2application.presentation

import android.util.Log
import com.example.mywatchtimerv2application.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * Merge-syncs the smoke log with a single rolling JSON file
 * ("smoke-log-backup.json") in a fixed Google Drive folder, shared with the
 * phone app. File shape:
 * {"exportedAt": <ISO timestamp>, "entries": [{id, type, createdAt}],
 *  "deletedIds": [id], "timer": {"endsAt": <epoch ms>, "updatedAt": <epoch ms>},
 *  "prices": {"cigarette": <€>, "cbd": <€>, "weed": <€>, "polen": <€>,
 *             "updatedAt": <epoch ms>}}.
 *
 * Sync is a union merge keyed by entry id, with tombstones ("deletedIds") so
 * deletions propagate instead of being resurrected by the next merge. Because
 * every device keeps its full local copy and re-merges on each sync, a write
 * lost to a concurrent upload from the other device reappears on the next
 * sync — conflicts self-heal instead of destroying data.
 *
 * Uses the Drive REST API directly over HttpURLConnection; credentials come
 * from BuildConfig (secrets.properties).
 */
object DriveBackup {

    private const val TAG = "DriveBackup"
    private const val BACKUP_FILE_NAME = "smoke-log-backup.json"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val FILES_URL = "https://www.googleapis.com/drive/v3/files"
    private const val UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"

    /**
     * Runs the full merge sync on a background thread: downloads the Drive
     * file, unions its entries with [localEntries] by id, unions tombstones
     * with [localDeletedIds], merges the shared timer with [localTimer] and
     * the shared prices with [localPrices] (last writer wins, by updatedAt),
     * uploads the merged result (skipped when Drive already matches it), and
     * invokes [onResult] on that background thread with (mergedEntries,
     * mergedDeletedIds, mergedTimer, mergedPrices, null) on success or
     * (null, null, null, null, errorMessage) on failure — callers must hop
     * to the UI thread themselves.
     */
    fun sync(
        localEntries: JSONArray,
        localDeletedIds: JSONArray,
        localTimer: JSONObject?,
        localPrices: JSONObject?,
        onResult: (JSONArray?, JSONArray?, JSONObject?, JSONObject?, String?) -> Unit
    ) {
        Thread {
            try {
                val token = fetchAccessToken()
                val fileId = findExistingBackup(token)
                val remote = if (fileId == null) JSONObject() else downloadPayload(token, fileId)
                val remoteEntries = remote.optJSONArray("entries") ?: JSONArray()
                val remoteDeleted = remote.optJSONArray("deletedIds") ?: JSONArray()
                val remoteTimer = remote.optJSONObject("timer")
                val remotePrices = remote.optJSONObject("prices")

                val deletedIds = unionIds(remoteDeleted, localDeletedIds)
                val entries = mergeEntries(remoteEntries, localEntries, deletedIds)
                val timer = mergeTimer(remoteTimer, localTimer)
                val prices = mergePrices(remotePrices, localPrices)

                val unchanged = fileId != null &&
                    entries.toString() == remoteEntries.toString() &&
                    deletedIds.toString() == remoteDeleted.toString() &&
                    (timer?.toString() ?: "") == (remoteTimer?.toString() ?: "") &&
                    (prices?.toString() ?: "") == (remotePrices?.toString() ?: "")
                if (!unchanged) {
                    val payload = JSONObject().apply {
                        put("exportedAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                        put("entries", entries)
                        put("deletedIds", deletedIds)
                        if (timer != null) put("timer", timer)
                        if (prices != null) put("prices", prices)
                    }
                    if (fileId == null) {
                        createBackup(token, payload.toString())
                    } else {
                        updateBackup(token, fileId, payload.toString())
                    }
                }
                onResult(entries, deletedIds, timer, prices, null)
            } catch (e: Exception) {
                Log.e(TAG, "Sync failed", e)
                onResult(null, null, null, null, e.message ?: "Sync failed")
            }
        }.start()
    }

    /**
     * Last-writer-wins merge of the shared timer state, by updatedAt.
     * Ties keep [a] (pass the remote timer first so stable state causes
     * no re-upload).
     */
    fun mergeTimer(a: JSONObject?, b: JSONObject?): JSONObject? {
        if (a == null) return b
        if (b == null) return a
        return if (a.optLong("updatedAt") >= b.optLong("updatedAt")) a else b
    }

    /**
     * Last-writer-wins merge of the shared prices, by updatedAt — same
     * semantics as [mergeTimer] (pass the remote prices first).
     */
    fun mergePrices(a: JSONObject?, b: JSONObject?): JSONObject? = mergeTimer(a, b)

    /**
     * Deletes the rolling backup file from Drive on a background thread.
     * No-op success if the file doesn't exist. [onResult] is invoked on the
     * background thread with null on success or an error message on failure.
     */
    fun delete(onResult: (String?) -> Unit) {
        Thread {
            val error = try {
                val token = fetchAccessToken()
                val existingId = findExistingBackup(token)
                if (existingId != null) {
                    request("DELETE", "$FILES_URL/$existingId", token, null, null)
                }
                null
            } catch (e: Exception) {
                Log.e(TAG, "Delete failed", e)
                e.message ?: "Delete failed"
            }
            onResult(error)
        }.start()
    }

    /** Union of two id arrays, preserving first-seen order. */
    fun unionIds(a: JSONArray, b: JSONArray): JSONArray {
        val seen = LinkedHashSet<String>()
        for (array in listOf(a, b)) {
            for (i in 0 until array.length()) {
                val id = array.optString(i)
                if (id.isNotEmpty()) seen.add(id)
            }
        }
        val result = JSONArray()
        seen.forEach { result.put(it) }
        return result
    }

    /**
     * Union of two entry arrays keyed by entry id (falling back to
     * type+createdAt for id-less entries), excluding tombstoned ids,
     * sorted chronologically by createdAt.
     */
    fun mergeEntries(a: JSONArray, b: JSONArray, deletedIds: JSONArray): JSONArray {
        val deleted = HashSet<String>()
        for (i in 0 until deletedIds.length()) {
            deletedIds.optString(i).takeIf { it.isNotEmpty() }?.let { deleted.add(it) }
        }
        val byKey = LinkedHashMap<String, JSONObject>()
        for (array in listOf(a, b)) {
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i) ?: continue
                val id = entry.optString("id")
                if (deleted.contains(id)) continue
                val key = if (id.isNotEmpty()) id else entry.optString("type") + "|" + entry.optString("createdAt")
                if (!byKey.containsKey(key)) byKey[key] = entry
            }
        }
        val sorted = byKey.values.sortedBy { entry ->
            try {
                OffsetDateTime.parse(entry.optString("createdAt")).toInstant()
            } catch (e: Exception) {
                Instant.EPOCH
            }
        }
        val result = JSONArray()
        sorted.forEach { result.put(it) }
        return result
    }

    private fun downloadPayload(token: String, fileId: String): JSONObject {
        val response = request("GET", "$FILES_URL/$fileId?alt=media", token, null, null)
        if (response.isBlank()) return JSONObject()
        return try {
            JSONObject(response)
        } catch (e: Exception) {
            Log.e(TAG, "Malformed remote file, treating as empty", e)
            JSONObject()
        }
    }

    private fun fetchAccessToken(): String {
        val body = "client_id=" + URLEncoder.encode(BuildConfig.GOOGLE_CLIENT_ID, "UTF-8") +
            "&client_secret=" + URLEncoder.encode(BuildConfig.GOOGLE_CLIENT_SECRET, "UTF-8") +
            "&refresh_token=" + URLEncoder.encode(BuildConfig.GOOGLE_REFRESH_TOKEN, "UTF-8") +
            "&grant_type=refresh_token"
        val response = request("POST", TOKEN_URL, null, "application/x-www-form-urlencoded", body.toByteArray())
        return JSONObject(response).getString("access_token")
    }

    // Returns the file id of a previous backup in the target folder, or null.
    private fun findExistingBackup(token: String): String? {
        val query = "name='$BACKUP_FILE_NAME' and '${BuildConfig.GOOGLE_DRIVE_FOLDER_ID}' in parents and trashed=false"
        val url = "$FILES_URL?q=" + URLEncoder.encode(query, "UTF-8") + "&fields=files(id)&pageSize=1"
        val response = request("GET", url, token, null, null)
        val files = JSONObject(response).getJSONArray("files")
        return if (files.length() > 0) files.getJSONObject(0).getString("id") else null
    }

    private fun createBackup(token: String, content: String) {
        val boundary = "drive-backup-boundary"
        val metadata = JSONObject().apply {
            put("name", BACKUP_FILE_NAME)
            put("parents", JSONArray().put(BuildConfig.GOOGLE_DRIVE_FOLDER_ID))
            put("mimeType", "application/json")
        }
        val body = buildString {
            append("--$boundary\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadata.toString())
            append("\r\n--$boundary\r\n")
            append("Content-Type: application/json\r\n\r\n")
            append(content)
            append("\r\n--$boundary--")
        }
        request(
            "POST", "$UPLOAD_URL?uploadType=multipart&fields=id", token,
            "multipart/related; boundary=$boundary", body.toByteArray()
        )
    }

    private fun updateBackup(token: String, fileId: String, content: String) {
        // HttpURLConnection has no PATCH; Google APIs accept the override header.
        request(
            "POST", "$UPLOAD_URL/$fileId?uploadType=media&fields=id", token,
            "application/json", content.toByteArray(), patchOverride = true
        )
    }

    private fun request(
        method: String,
        url: String,
        token: String?,
        contentType: String?,
        body: ByteArray?,
        patchOverride: Boolean = false
    ): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            if (patchOverride) connection.setRequestProperty("X-HTTP-Method-Override", "PATCH")
            if (body != null) {
                connection.doOutput = true
                if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use(BufferedReader::readText) ?: ""
            if (code !in 200..299) {
                throw Exception("HTTP $code: ${response.take(200)}")
            }
            return response
        } finally {
            connection.disconnect()
        }
    }
}
