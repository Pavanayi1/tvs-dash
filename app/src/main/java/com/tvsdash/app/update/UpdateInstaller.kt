package com.tvsdash.app.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads an update APK and hands it to the system installer. */
object UpdateInstaller {

    /**
     * Download the release APK into the cache dir, reporting 0..1 progress.
     * Returns the file, or null on any failure (no-network, bad response, IO).
     */
    suspend fun download(
        context: Context,
        update: UpdateChecker.Update,
        onProgress: (Float) -> Unit = {},
    ): File? = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { if (it.name.endsWith(".apk")) it.delete() }
            val out = File(dir, "tvs-dash-${update.versionCode}.apk")
            val c = (URL(update.apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "tvs-dash-app")
            }
            if (c.responseCode != 200) { c.disconnect(); return@withContext null }
            val total = if (update.sizeBytes > 0) update.sizeBytes else c.contentLengthLong.toLong()
            c.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024); var done = 0L; var n: Int
                    while (input.read(buf).also { n = it } >= 0) {
                        output.write(buf, 0, n); done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            c.disconnect()
            out
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Launch the system package installer on a downloaded APK. The user still
     * confirms in the installer, and must have "install unknown apps" allowed
     * for this app — fully silent install isn't possible without root.
     */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
