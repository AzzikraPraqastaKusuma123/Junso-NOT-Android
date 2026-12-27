package id.junso.notapp

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.webkit.CookieManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Update otomatis aplikasi CRM Junso tanpa Play Store.
 * Admin mengunggah APK di Kontrol Sistem; aplikasi mengecek /app/android/latest,
 * menawarkan pembaruan, mengunduh APK dengan sesi login, mencocokkan sidik jari SHA-256,
 * lalu membuka layar pemasangan Android. Android sendiri menolak APK yang tanda tangannya berbeda.
 */
object AppUpdater {
    const val EXTRA_SHOW_UPDATE = "show_update"

    private const val PREFS = "junso_update_prefs"
    private const val KEY_LAST_FOREGROUND_CHECK = "last_foreground_check"
    private const val KEY_LAST_BACKGROUND_CHECK = "last_background_check"
    private const val KEY_NOTIFIED_CODE = "notified_version_code"
    private const val KEY_DISMISSED_CODE = "dismissed_version_code"
    private const val KEY_DISMISSED_AT = "dismissed_at"

    private const val FOREGROUND_INTERVAL_MS = 5 * 60 * 1000L
    private const val BACKGROUND_INTERVAL_MS = 60 * 60 * 1000L
    private const val REMIND_AGAIN_MS = 24 * 60 * 60 * 1000L
    private const val NOTIFICATION_ID = 6_000_000
    private const val APK_MIME = "application/vnd.android.package-archive"

    data class Release(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val size: Long,
        val sha256: String,
        val downloadUrl: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var dialogOpen = false

    @Volatile
    private var pendingInstall: File? = null

    /** Versi terbaru di server bila lebih baru dari aplikasi yang terpasang. */
    private fun fetchNewer(): Release? {
        val cookie = try {
            CookieManager.getInstance().getCookie(NotificationHelper.BASE_URL)
        } catch (_: Throwable) {
            null
        }
        if (cookie.isNullOrBlank()) return null

        val url = "${NotificationHelper.BASE_URL}/app/android/latest?package=${BuildConfig.APPLICATION_ID}"
        val json = NotificationHelper.fetchJson(url, cookie) ?: return null
        if (!json.optBoolean("available", false)) return null

        val code = json.optInt("version_code", 0)
        val downloadUrl = json.optString("download_url", "")
        if (code <= BuildConfig.VERSION_CODE || !NotificationHelper.isTrustedCrmUrl(downloadUrl)) return null

        return Release(
            versionCode = code,
            versionName = json.optString("version_name", code.toString()),
            notes = if (json.isNull("notes")) "" else json.optString("notes", "").trim(),
            size = json.optLong("size", 0L),
            sha256 = json.optString("sha256", "").lowercase(),
            downloadUrl = downloadUrl
        )
    }

    /** Dipanggil dari cek latar belakang: kabarkan versi baru lewat notifikasi, sekali per versi. */
    fun checkInBackground(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_BACKGROUND_CHECK, 0L) < BACKGROUND_INTERVAL_MS) return
        prefs.edit { putLong(KEY_LAST_BACKGROUND_CHECK, now) }

        val release = fetchNewer() ?: return
        if (prefs.getInt(KEY_NOTIFIED_CODE, 0) >= release.versionCode) return
        prefs.edit { putInt(KEY_NOTIFIED_CODE, release.versionCode) }

        NotificationHelper.ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_SHOW_UPDATE, true)
        }
        val pending = android.app.PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val body = buildString {
            append("Ketuk untuk memasang CRM Junso versi ${release.versionName}.")
            if (release.notes.isNotBlank()) append("\n\n").append(release.notes)
        }
        val builder = NotificationCompat.Builder(context, NotificationHelper.CHANNEL_ACTIVITY)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.junso_navy))
            .setContentTitle("Versi baru CRM Junso tersedia")
            .setContentText("Ketuk untuk memasang versi ${release.versionName}.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pending)
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            // Izin notifikasi tidak ada.
        }
    }

    /**
     * Dipanggil saat aplikasi tampil. Melanjutkan pemasangan yang menunggu izin,
     * lalu mengecek versi baru paling sering sekali sejam, atau langsung bila dibuka dari notifikasi.
     */
    fun onResume(
        activity: Activity,
        forced: Boolean,
        bypassInterval: Boolean = false,
        manualCheck: Boolean = false
    ) {
        pendingInstall?.let { file ->
            if (canInstall(activity)) {
                pendingInstall = null
                launchInstaller(activity, file)
                return
            }
        }

        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!forced && !bypassInterval && now - prefs.getLong(KEY_LAST_FOREGROUND_CHECK, 0L) < FOREGROUND_INTERVAL_MS) return
        prefs.edit { putLong(KEY_LAST_FOREGROUND_CHECK, now) }

        Thread {
            val release = try {
                fetchNewer()
            } catch (_: Throwable) {
                null
            }
            if (release == null) {
                if (manualCheck) {
                    mainHandler.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            Toast.makeText(
                                activity,
                                "Aplikasi CRM Junso sudah versi terbaru (${BuildConfig.VERSION_NAME}).",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                return@Thread
            }
            val dismissedCode = prefs.getInt(KEY_DISMISSED_CODE, 0)
            val dismissedAt = prefs.getLong(KEY_DISMISSED_AT, 0L)
            val snoozed = dismissedCode == release.versionCode && System.currentTimeMillis() - dismissedAt < REMIND_AGAIN_MS
            if (snoozed && !forced) return@Thread
            mainHandler.post { showOffer(activity, release) }
        }.start()
    }

    private fun showOffer(activity: Activity, release: Release) {
        if (activity.isFinishing || activity.isDestroyed || dialogOpen) return
        dialogOpen = true
        val sizeText = if (release.size > 0) String.format(java.util.Locale.ROOT, " (%.1f MB)", release.size / 1024f / 1024f) else ""
        val message = buildString {
            append("Versi ${release.versionName}$sizeText siap dipasang. Anda sekarang memakai versi ${BuildConfig.VERSION_NAME}.")
            if (release.notes.isNotBlank()) append("\n\nYang baru:\n").append(release.notes)
            append("\n\nData dan login Anda tetap tersimpan.")
        }
        AlertDialog.Builder(activity)
            .setTitle("Versi baru CRM Junso")
            .setMessage(message)
            .setPositiveButton("Pasang sekarang") { _, _ -> download(activity, release) }
            .setNegativeButton("Nanti") { _, _ ->
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                    putInt(KEY_DISMISSED_CODE, release.versionCode)
                    putLong(KEY_DISMISSED_AT, System.currentTimeMillis())
                }
            }
            .setOnDismissListener { dialogOpen = false }
            .show()
    }

    private fun download(activity: Activity, release: Release) {
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = release.size <= 0
            max = 100
        }
        val label = TextView(activity).apply {
            text = "Mengunduh versi ${release.versionName}..."
            setPadding(0, 0, 0, 24)
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(64, 40, 64, 16)
            addView(label)
            addView(progress)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Memperbarui CRM Junso")
            .setView(box)
            .setCancelable(false)
            .show()

        Thread {
            val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val target = File(dir, "crm-junso-${release.versionCode}.apk")
            val error = try {
                fetchApk(release, target) { percent ->
                    mainHandler.post {
                        progress.isIndeterminate = false
                        progress.progress = percent
                        label.text = "Mengunduh versi ${release.versionName}... $percent%"
                    }
                }
                if (release.sha256.isNotBlank() && sha256(target) != release.sha256) {
                    target.delete()
                    "File unduhan rusak atau tidak cocok. Coba lagi."
                } else {
                    null
                }
            } catch (_: Throwable) {
                target.delete()
                "Gagal mengunduh versi baru. Periksa internet lalu coba lagi."
            }

            mainHandler.post {
                try {
                    dialog.dismiss()
                } catch (_: Throwable) {
                    // Layar sudah tertutup.
                }
                if (error != null) {
                    Toast.makeText(activity, error, Toast.LENGTH_LONG).show()
                } else if (!activity.isFinishing) {
                    install(activity, target)
                }
            }
        }.start()
    }

    private fun fetchApk(release: Release, target: File, onProgress: (Int) -> Unit) {
        val cookie = CookieManager.getInstance().getCookie(NotificationHelper.BASE_URL).orEmpty()
        var currentUrl = release.downloadUrl
        var redirects = 0
        while (true) {
            if (!NotificationHelper.isTrustedCrmUrl(currentUrl)) {
                throw SecurityException("Untrusted APK redirect URL")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Cookie", cookie)
                setRequestProperty("User-Agent", "JunsoNotAndroid/${BuildConfig.VERSION_NAME}")
            }
            try {
                val code = conn.responseCode
                if (code in 301..303 || code == 307 || code == 308) {
                    val location = conn.getHeaderField("Location").orEmpty()
                    if (location.isBlank() || redirects >= 3) {
                        throw IllegalStateException("Redirect limit exceeded")
                    }
                    val resolved = URL(URL(currentUrl), location).toString()
                    if (!NotificationHelper.isTrustedCrmUrl(resolved)) {
                        throw SecurityException("Untrusted APK redirect target")
                    }
                    currentUrl = resolved
                    redirects += 1
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP $code")
                }
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.size
                conn.inputStream.use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPercent = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            if (total > 0) {
                                val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent)
                                }
                            }
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun canInstall(activity: Activity): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()
    }

    private fun install(activity: Activity, file: File) {
        if (canInstall(activity)) {
            launchInstaller(activity, file)
            return
        }
        // Android 8 ke atas: aplikasi perlu izin "Instal aplikasi tidak dikenal" sekali saja.
        pendingInstall = file
        AlertDialog.Builder(activity)
            .setTitle("Izinkan pemasangan")
            .setMessage("Supaya CRM Junso bisa memperbarui dirinya sendiri, aktifkan \"Izinkan dari sumber ini\" di layar berikutnya, lalu kembali ke aplikasi.")
            .setPositiveButton("Buka pengaturan") { _, _ ->
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${activity.packageName}".toUri())
                    )
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(activity, "Buka Pengaturan HP, lalu izinkan CRM Junso memasang aplikasi.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Batal") { _, _ -> pendingInstall = null }
            .show()
    }

    private fun launchInstaller(activity: Activity, file: File) {
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "Layar pemasangan Android tidak bisa dibuka.", Toast.LENGTH_LONG).show()
        }
    }
}
