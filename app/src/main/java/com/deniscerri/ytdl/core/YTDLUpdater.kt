package com.deniscerri.ytdl.core

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.core.RuntimeManager.getInstance
import com.deniscerri.ytdl.core.models.ExecuteException
import org.apache.commons.io.FileUtils
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Updates the yt-dlp zipapp from a GitHub release (stable by default).
 *
 * The downloaded file is only installed after its SHA-256 matches the
 * SHA2-256SUMS asset published in the same release (and the asset digest
 * GitHub reports, when present). The previous binary is kept next to the
 * new one until the installed file re-verifies, so any failure rolls back
 * to the version that was working before the update started.
 */
internal object YTDLUpdater {
    private const val TAG = "YTDLUpdater"

    private const val dlpBinaryName = "yt-dlp"
    private const val dlpSumsName = "SHA2-256SUMS"
    private const val dlpVersionKey = "dlpVersion"
    private const val dlpVersionNameKey = "dlpVersionName"
    private const val dlpSha256Key = "dlpSha256"

    private class ReleaseAsset(val name: String, val downloadUrl: String, val size: Long, val digest: String?)

    @Throws(IOException::class, ExecuteException::class)
    internal fun update(
        appContext: Context?,
        updateChannel: RuntimeManager.UpdateChannel = RuntimeManager.UpdateChannel.STABLE
    ): RuntimeManager.UpdateStatus {
        if (appContext == null) return RuntimeManager.UpdateStatus.ALREADY_UP_TO_DATE

        val jsonString = fetchTextFromUrl(updateChannel.apiUrl)
            ?: throw IOException("Failed to fetch update info")

        val json = JSONObject(jsonString)
        val newVersion = json.optString("tag_name")
        if (newVersion.isBlank()) throw ExecuteException("Update info has no version tag")
        val oldVersion = version(appContext)

        val binaryAsset = findAsset(json, dlpBinaryName)
            ?: throw ExecuteException("Release $newVersion has no $dlpBinaryName asset")
        val sumsAsset = findAsset(json, dlpSumsName)
            ?: throw ExecuteException("Release $newVersion has no $dlpSumsName asset, refusing unverified update")

        // expected hash comes from the release itself, never from the download alone
        val sums = fetchTextFromUrl(sumsAsset.downloadUrl)
            ?: throw IOException("Failed to fetch $dlpSumsName")
        val expectedSha256 = parseSums(sums, dlpBinaryName)
            ?: throw ExecuteException("$dlpSumsName has no entry for $dlpBinaryName")
        binaryAsset.digest?.let { digest ->
            val reported = digest.removePrefix("sha256:").lowercase()
            if (reported != expectedSha256) {
                throw ExecuteException("Release asset digest does not match $dlpSumsName, refusing update")
            }
        }

        val ytdlpDir = getYTDLDir(appContext)
        val binary = File(ytdlpDir, dlpBinaryName)

        if (newVersion == oldVersion && binary.exists() && sha256(binary) == expectedSha256) {
            return RuntimeManager.UpdateStatus.ALREADY_UP_TO_DATE
        }

        val downloaded = download(appContext, binaryAsset)
        try {
            if (binaryAsset.size > 0 && downloaded.length() != binaryAsset.size) {
                throw ExecuteException(
                    "Downloaded yt-dlp is ${downloaded.length()} bytes, release says ${binaryAsset.size}"
                )
            }
            val actualSha256 = sha256(downloaded)
            if (actualSha256 != expectedSha256) {
                throw ExecuteException("yt-dlp SHA-256 mismatch, refusing to install")
            }
            checkZipappHeader(downloaded)
            installWithRollback(appContext, ytdlpDir, binary, downloaded, expectedSha256)
        } finally {
            downloaded.delete()
        }

        updateSharedPrefs(appContext, newVersion, json.optString("name"), expectedSha256)
        return RuntimeManager.UpdateStatus.DONE
    }

    /**
     * Swaps [downloaded] in as the live binary. The old binary is moved aside
     * first and only dropped after the installed file hashes correctly;
     * every failure path puts it back (or restores the bundled copy when
     * there was no previous binary at all).
     */
    private fun installWithRollback(
        appContext: Context,
        ytdlpDir: File,
        binary: File,
        downloaded: File,
        expectedSha256: String
    ) {
        ytdlpDir.mkdirs()
        val staging = File(ytdlpDir, "$dlpBinaryName.new")
        val previous = File(ytdlpDir, "$dlpBinaryName.previous")
        var previousMovedAside = false
        try {
            FileUtils.copyFile(downloaded, staging)
            if (sha256(staging) != expectedSha256) {
                throw ExecuteException("Staged yt-dlp failed SHA-256 verification")
            }
            previous.delete()
            if (binary.exists()) {
                if (!binary.renameTo(previous)) {
                    throw IOException("Could not move the current yt-dlp aside")
                }
                previousMovedAside = true
            }
            if (!staging.renameTo(binary)) {
                throw IOException("Could not install the new yt-dlp")
            }
            if (sha256(binary) != expectedSha256) {
                throw ExecuteException("Installed yt-dlp failed SHA-256 verification")
            }
            previous.delete()
        } catch (e: Exception) {
            staging.delete()
            val rolledBack = when {
                previousMovedAside && previous.exists() -> {
                    binary.delete()
                    previous.renameTo(binary)
                }
                binary.exists() -> true // swap never happened, old binary untouched
                else -> runCatching {
                    getInstance().initYTDLP(appContext, ytdlpDir)
                    binary.exists()
                }.getOrDefault(false)
            }
            if (!rolledBack) {
                Log.e(TAG, "yt-dlp update failed and rollback did not restore a binary", e)
            }
            throw if (e is ExecuteException) e else ExecuteException(e)
        }
    }

    private fun findAsset(json: JSONObject, name: String): ReleaseAsset? {
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.optString("name") == name) {
                val url = asset.optString("browser_download_url")
                requireHttpsGithubUrl(url)
                return ReleaseAsset(
                    name = name,
                    downloadUrl = url,
                    size = asset.optLong("size", 0L),
                    digest = asset.optString("digest").takeIf { it.isNotBlank() }
                )
            }
        }
        return null
    }

    private fun requireHttpsGithubUrl(url: String) {
        val parsed = runCatching { URL(url) }.getOrNull()
        if (parsed == null || parsed.protocol != "https" ||
            (parsed.host != "github.com" && !parsed.host.endsWith(".githubusercontent.com"))
        ) {
            throw ExecuteException("Refusing update download from unexpected URL: $url")
        }
    }

    /** Lines look like "<sha256>  yt-dlp" (two spaces, or " *" before the name). */
    private fun parseSums(sums: String, fileName: String): String? {
        for (line in sums.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val hash = parts[0].lowercase()
            val name = parts[1].trim().removePrefix("*")
            if (name == fileName && hash.matches(Regex("[0-9a-f]{64}"))) return hash
        }
        return null
    }

    private fun checkZipappHeader(file: File) {
        val header = ByteArray(2)
        val read = file.inputStream().use { it.read(header) }
        if (read != 2 || header[0] != '#'.code.toByte() || header[1] != '!'.code.toByte()) {
            throw ExecuteException("Downloaded yt-dlp is not a zipapp (missing shebang)")
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fetchTextFromUrl(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "YTDLnis")

            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                Log.e(TAG, "Fetching $url returned ${connection.responseCode}")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching $url", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun download(appContext: Context, asset: ReleaseAsset): File {
        val file = File.createTempFile(dlpBinaryName, null, appContext.cacheDir)
        try {
            FileUtils.copyURLToFile(URL(asset.downloadUrl), file, 10000, 30000)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return file
    }

    private fun updateSharedPrefs(appContext: Context, tag: String, name: String, sha256: String) {
        PreferenceManager.getDefaultSharedPreferences(appContext).edit {
            putString(dlpVersionKey, tag)
            putString(dlpVersionNameKey, name)
            putString(dlpSha256Key, sha256)
        }
    }

    private fun getYTDLDir(appContext: Context): File {
        val baseDir = File(appContext.noBackupFilesDir, RuntimeManager.BASENAME)
        return File(baseDir, RuntimeManager.ytdlpDirName)
    }

    fun version(appContext: Context?): String? =
        appContext?.let {
            PreferenceManager.getDefaultSharedPreferences(it).getString(dlpVersionKey, "")
        } ?: ""

    fun versionName(appContext: Context?): String? =
        appContext?.let {
            PreferenceManager.getDefaultSharedPreferences(it).getString(dlpVersionNameKey, "")
        } ?: ""
}
