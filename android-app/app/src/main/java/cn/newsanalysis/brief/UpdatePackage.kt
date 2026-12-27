package cn.newsanalysis.brief

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal data class AppRelease(
    val code: Int, val name: String, val minimum: Int, val size: Long,
    val sha: String, val path: String, val changes: String
) {
    val required get() = BuildConfig.VERSION_CODE < minimum
}

internal fun parseRelease(raw: String): AppRelease {
    val json = JSONObject(raw)
    val notes = json.getJSONArray("changelog")
    return AppRelease(json.getInt("versionCode"), json.getString("versionName"),
        json.getInt("minSupportedVersion"), json.getLong("fileSize"), json.getString("sha256"),
        json.getString("downloadUrl"), (0 until notes.length()).joinToString("\n") {
            "• " + notes.getString(it)
        }).also {
        require(it.minimum in 1..it.code && it.size in 1..268435456L)
        require(it.name.length in 1..64 && it.sha.matches(Regex("[a-f0-9]{64}")))
        require(it.path.matches(Regex("/api/v1/app/[a-zA-Z0-9_-]+[.]apk")))
    }
}

private fun connection(path: String) =
    (URL(BuildConfig.API_BASE + path).openConnection() as HttpURLConnection).apply {
        require(url.protocol == "https")
        instanceFollowRedirects = false
        connectTimeout = 10000
        readTimeout = 20000
        useCaches = false
        setRequestProperty("Accept-Encoding", "identity")
    }

internal fun fetchRelease(): String {
    val conn = connection("/api/v1/app/version")
    try {
        check(conn.responseCode == 200)
        return conn.inputStream.bufferedReader().use { reader ->
            val buffer = CharArray(4096)
            buildString {
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    require(length + count <= 32768)
                    append(buffer, 0, count)
                }
            }
        }
    } finally {
        conn.disconnect()
    }
}

internal fun resumeOffset(status: Int, range: String?, offset: Long, size: Long): Long {
    if (status == 200) return 0
    check(status == 206 && range == "bytes $offset-${size - 1}/$size")
    return offset
}

internal fun validDigest(file: File, release: AppRelease): Boolean {
    if (file.length() != release.size) return false
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) } == release.sha
}

@Suppress("DEPRECATION")
private fun matchesInstalled(context: Context, apk: File, release: AppRelease): Boolean {
    val pm = context.packageManager
    val flags = PackageManager.GET_SIGNATURES
    val current = pm.getPackageInfo(context.packageName, flags)
    val next = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
    val signatures = current.signatures ?: return false
    return next.packageName == current.packageName && next.versionCode == release.code &&
        next.versionName == release.name && next.versionCode > current.versionCode &&
        signatures.isNotEmpty() && signatures.toSet() == next.signatures?.toSet()
}

internal class InvalidPackage : Exception()

internal suspend fun preparePackage(context: Context, release: AppRelease, progress: (Int) -> Unit): File {
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val apk = File(dir, release.sha + ".apk")
    dir.listFiles()?.filter { it != apk }?.forEach { it.delete() }
    if (apk.length() > release.size) check(apk.delete())
    if (apk.length() < release.size) {
        val conn = connection(release.path)
        try {
            val offset = apk.length()
            if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
            var bytes = resumeOffset(conn.responseCode, conn.getHeaderField("Content-Range"), offset, release.size)
            conn.inputStream.use { input ->
                java.io.FileOutputStream(apk, bytes > 0).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        bytes += n
                        check(bytes <= release.size)
                        out.write(buf, 0, n)
                        progress((bytes * 100 / release.size).toInt())
                    }
                }
            }
            check(bytes == release.size)
        } finally {
            conn.disconnect()
        }
    }
    currentCoroutineContext().ensureActive()
    if (!validDigest(apk, release) || !matchesInstalled(context, apk, release)) {
        apk.delete()
        throw InvalidPackage()
    }
    return apk
}
