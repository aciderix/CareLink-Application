package com.example.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.example.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseUpdate(
    val version: String,
    val apkUrl: String?,
    val apkName: String,
    val sizeBytes: Long,
    val sha256Url: String?,
    val releaseNotes: String,
    val releaseUrl: String
)

sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(val checkedAtMs: Long) : AppUpdateUiState
    data class Available(val release: ReleaseUpdate) : AppUpdateUiState
    data class Downloading(val release: ReleaseUpdate, val progress: Float, val downloadedBytes: Long, val totalBytes: Long) : AppUpdateUiState
    data class ReadyToInstall(val release: ReleaseUpdate, val apkFile: File) : AppUpdateUiState
    data class Error(val message: String, val release: ReleaseUpdate? = null) : AppUpdateUiState
}

object AppUpdater {
    const val REPO_OWNER = "aciderix"
    const val REPO_NAME = "CareLink-Application"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"
    private const val MAX_APK_BYTES = 150L * 1024L * 1024L
    private const val MAX_JSON_BYTES = 512 * 1024

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V")

    /**
     * Compares semantic version strings such as "2.4.5" and "2.4.4" (ignoring optional leading 'v').
     * Returns > 0 if [remote] is newer than [local], 0 if equal, < 0 if older.
     */
    fun compareVersions(remote: String, local: String): Int {
        val rNorm = normalizeVersion(remote)
        val lNorm = normalizeVersion(local)
        val rCore = rNorm.substringBefore('-').substringBefore('+')
        val lCore = lNorm.substringBefore('-').substringBefore('+')
        val rParts = rCore.split('.').map { it.toIntOrNull() ?: 0 }
        val lParts = lCore.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val a = rParts.getOrElse(i) { 0 }
            val b = lParts.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        val rPre = rNorm.contains('-')
        val lPre = lNorm.contains('-')
        return when {
            !rPre && lPre -> 1
            rPre && !lPre -> -1
            else -> 0
        }
    }

    fun isAllowedDownloadUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val url = runCatching { URL(rawUrl) }.getOrNull() ?: return false
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        val host = url.host.lowercase()
        return host == "github.com" ||
            host.endsWith(".github.com") ||
            host == "githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    internal fun extractSha256(content: String): String? =
        Regex("\\b([a-fA-F0-9]{64})\\b").find(content)?.groupValues?.get(1)?.lowercase()

    fun parseRelease(jsonText: String, currentVersion: String = BuildConfig.VERSION_NAME): ReleaseUpdate? {
        val j = JSONObject(jsonText)
        if (j.optBoolean("draft", false) || j.optBoolean("prerelease", false)) return null
        val rawTag = j.optString("tag_name").ifBlank { j.optString("name") }
        if (rawTag.isBlank()) return null
        val version = normalizeVersion(rawTag)
        if (compareVersions(version, currentVersion) <= 0) return null

        val assets = j.optJSONArray("assets")
        var apkUrl: String? = null
        var apkName = "CareLink-$version.apk"
        var apkSize = 0L
        val shaAssets = mutableListOf<Pair<String, String>>()

        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!isAllowedDownloadUrl(url)) continue
                when {
                    name.endsWith(".apk", ignoreCase = true) -> {
                        if (apkUrl == null || name.contains("CareLink", ignoreCase = true)) {
                            apkUrl = url
                            apkName = sanitizeFileName(name)
                            apkSize = asset.optLong("size", 0L).coerceAtLeast(0L)
                        }
                    }
                    name.endsWith(".sha256", ignoreCase = true) -> {
                        shaAssets.add(name to url)
                    }
                }
            }
        }

        val sha256Url = shaAssets.firstOrNull { (name, _) ->
            name.equals("$apkName.sha256", ignoreCase = true)
        }?.second ?: shaAssets.firstOrNull()?.second

        val htmlUrl = j.optString("html_url").takeIf { isAllowedDownloadUrl(it) } ?: RELEASES_PAGE_URL
        val notes = j.optString("body").trim().take(600)
        return ReleaseUpdate(
            version = version,
            apkUrl = apkUrl,
            apkName = apkName,
            sizeBytes = apkSize,
            sha256Url = sha256Url,
            releaseNotes = notes,
            releaseUrl = htmlUrl
        )
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "CareLink-update.apk" }

    sealed interface CheckOutcome {
        data class UpdateFound(val release: ReleaseUpdate) : CheckOutcome
        data object UpToDate : CheckOutcome
        data class Failed(val message: String) : CheckOutcome
    }

    fun checkLatestRelease(currentVersion: String = BuildConfig.VERSION_NAME): CheckOutcome {
        return try {
            val connection = openGitHubConnection(LATEST_RELEASE_API, accept = "application/vnd.github+json")
            try {
                val code = connection.responseCode
                when {
                    code == HttpURLConnection.HTTP_NOT_FOUND -> CheckOutcome.UpToDate
                    code == 403 || code == 429 -> CheckOutcome.Failed("Limite GitHub atteinte. Réessayez dans quelques minutes.")
                    code !in 200..299 -> CheckOutcome.Failed("Serveur GitHub indisponible (HTTP $code).")
                    else -> {
                        val body = connection.inputStream.bufferedReader().use { reader ->
                            val sb = StringBuilder()
                            val buf = CharArray(4096)
                            var total = 0
                            while (true) {
                                val read = reader.read(buf)
                                if (read <= 0) break
                                total += read
                                if (total > MAX_JSON_BYTES) throw IOException("Réponse GitHub trop volumineuse")
                                sb.append(buf, 0, read)
                            }
                            sb.toString()
                        }
                        val release = parseRelease(body, currentVersion)
                        if (release != null) CheckOutcome.UpdateFound(release) else CheckOutcome.UpToDate
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            CheckOutcome.Failed("Impossible de joindre GitHub. Vérifiez la connexion Internet.")
        }
    }

    fun downloadAndVerifyApk(
        context: Context,
        release: ReleaseUpdate,
        onProgress: (progress: Float, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val url = release.apkUrl ?: throw IllegalStateException("Aucun fichier APK attaché à cette version sur GitHub.")
        require(isAllowedDownloadUrl(url)) { "Source de téléchargement non autorisée." }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

        val safeName = sanitizeFileName(release.apkName)
        val partFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        val expectedSha = release.sha256Url?.let { fetchSha256(it) }

        val connection = openGitHubConnection(url, accept = "application/octet-stream")
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("Échec du téléchargement (HTTP $code).")
            val contentLength = connection.contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
            if (contentLength > MAX_APK_BYTES) throw SecurityException("Fichier APK trop volumineux.")

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReported = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        downloaded += read
                        if (downloaded > MAX_APK_BYTES) throw SecurityException("Téléchargement interrompu : taille maximale dépassée.")
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        if (downloaded - lastReported >= 64 * 1024 || downloaded == contentLength) {
                            lastReported = downloaded
                            val progress = if (contentLength > 0) (downloaded.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f) else 0f
                            onProgress(progress, downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            if (expectedSha != null) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    runCatching { partFile.delete() }
                    throw SecurityException("Empreinte SHA-256 invalide : le fichier téléchargé est corrompu.")
                }
            }

            verifyApkPackageAndSignature(context, partFile)
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) throw IOException("Impossible d’enregistrer l’APK vérifié.")
            onProgress(1f, downloaded, if (contentLength > 0) contentLength else downloaded)
            return finalFile
        } catch (e: Exception) {
            runCatching { partFile.delete() }
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchSha256(shaUrl: String): String? {
        if (!isAllowedDownloadUrl(shaUrl)) return null
        val conn = openGitHubConnection(shaUrl, accept = "text/plain")
        return try {
            if (conn.responseCode !in 200..299) null
            else extractSha256(conn.inputStream.bufferedReader().use { it.readText().take(4096) })
        } finally {
            conn.disconnect()
        }
    }

    private fun openGitHubConnection(startUrl: String, accept: String): HttpURLConnection {
        var current = startUrl
        repeat(6) {
            require(isAllowedDownloadUrl(current)) { "Redirection vers un domaine non autorisé." }
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 5000
                readTimeout = 10000
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "CareLink-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirection invalide.")
                current = URL(URL(current), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Trop de redirections réseau.")
    }

    private fun verifyApkPackageAndSignature(context: Context, apkFile: File) {
        val pm = context.packageManager
        val archiveInfo = getArchiveInfo(pm, apkFile)
            ?: throw SecurityException("Fichier APK invalide ou illisible.")
        if (archiveInfo.packageName != context.packageName) {
            throw SecurityException("L’APK téléchargé ne correspond pas à cette application (${archiveInfo.packageName}).")
        }
        val installedInfo = getInstalledInfo(pm, context.packageName)
        if (installedInfo != null) {
            if (PackageInfoCompat.getLongVersionCode(archiveInfo) < PackageInfoCompat.getLongVersionCode(installedInfo)) {
                throw SecurityException("La version téléchargée est plus ancienne que la version installée.")
            }
            val installedCerts = signingFingerprints(installedInfo)
            val archiveCerts = signingFingerprints(archiveInfo)
            if (installedCerts.isNotEmpty() && archiveCerts.intersect(installedCerts).isEmpty()) {
                throw SecurityException("Signature différente de l’application installée : mise à jour refusée pour préserver les appairages.")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getArchiveInfo(pm: PackageManager, apkFile: File): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledInfo(pm: PackageManager, packageName: String): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
            } else if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun signingFingerprints(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            val signingInfo = info.signingInfo
            if (signingInfo == null) emptyArray()
            else if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
            else signingInfo.signingCertificateHistory
        } else {
            info.signatures ?: emptyArray()
        }
        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun canInstallPackages(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) context.packageManager.canRequestPackageInstalls() else true

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
