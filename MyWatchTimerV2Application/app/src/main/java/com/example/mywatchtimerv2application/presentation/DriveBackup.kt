package com.example.mywatchtimerv2application.presentation

import android.util.Log
import com.example.mywatchtimerv2application.BuildConfig
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Uploads the smoke log to a fixed Google Drive folder as a single rolling
 * JSON file ("smoke-log-backup.json"), creating it on first run and
 * overwriting it afterwards. Uses the Drive REST API directly over
 * HttpURLConnection; credentials come from BuildConfig (secrets.properties).
 */
object DriveBackup {

    private const val TAG = "DriveBackup"
    private const val BACKUP_FILE_NAME = "smoke-log-backup.json"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val FILES_URL = "https://www.googleapis.com/drive/v3/files"
    private const val UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"

    /**
     * Runs the full backup on a background thread. [onResult] is invoked on
     * that background thread with null on success or an error message on
     * failure — callers must hop to the UI thread themselves.
     */
    fun upload(content: String, onResult: (String?) -> Unit) {
        Thread {
            val error = try {
                val token = fetchAccessToken()
                val existingId = findExistingBackup(token)
                if (existingId == null) {
                    createBackup(token, content)
                } else {
                    updateBackup(token, existingId, content)
                }
                null
            } catch (e: Exception) {
                Log.e(TAG, "Backup failed", e)
                e.message ?: "Backup failed"
            }
            onResult(error)
        }.start()
    }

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
            put("parents", org.json.JSONArray().put(BuildConfig.GOOGLE_DRIVE_FOLDER_ID))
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
