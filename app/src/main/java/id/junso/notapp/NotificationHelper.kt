package id.junso.notapp

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

object NotificationHelper {
    // Release: https://crm.junso.id. Debug "CRM Junso Lokal": website lokal di komputer.
    const val BASE_URL = BuildConfig.BASE_URL
    const val BASE_HOST = BuildConfig.BASE_HOST
    const val BASE_SCHEME = BuildConfig.BASE_SCHEME

    // Kanal versi 3: IMPORTANCE_HIGH + VISIBILITY_PUBLIC agar popup banner muncul jelas di layar HP & layar kunci.
    const val CHANNEL_ID = "junso_pesan_v3"
    const val CHANNEL_ACTIVITY = "junso_kabar_v3"
    const val CHANNEL_ALERTS = "junso_peringatan_v3"
    const val CHANNEL_WA = "junso_wa_grup_v2"
    private val LEGACY_CHANNELS = listOf(
        "junso_not_messages", "junso_activity", "junso_alerts",
        "junso_pesan_v2", "junso_kabar_v2", "junso_peringatan_v2", "junso_wa_grup_v1"
    )

    const val EXTRA_TARGET_URL = "target_url"
    const val KEY_REPLY_TEXT = "junso_reply_text"

    // Pola getar: jeda, getar, jeda, getar. Pesan seperti WA, kabar sekali, gangguan tiga kali panjang.
    private val VIBRATE_MESSAGE = longArrayOf(0, 300, 150, 300)
    private val VIBRATE_ACTIVITY = longArrayOf(0, 250, 120, 250)
    private val VIBRATE_ALERT = longArrayOf(0, 500, 200, 500, 200, 500)
    private val VIBRATE_WA = longArrayOf(0, 200, 100, 200, 100, 450)

    private const val COLOR_CRITICAL = 0xFFDC2626.toInt()
    private const val COLOR_WARNING = 0xFFD97706.toInt()

    private const val PREFS_NAME = "junso_not_prefs"
    private const val KEY_LAST_ACTIVITY_ID = "last_activity_id"
    private const val KEY_LAST_PULSE_MSG_ID = "last_pulse_msg_id"
    private const val KEY_AFTER_MSG = "feed_after_msg"
    private const val KEY_AFTER_TASK = "feed_after_task"
    private const val KEY_LAST_ALERT_ID = "last_alert_id"
    private const val KEY_WA_AFTER_MSG = "wa_after_msg"
    private const val KEY_WA_AFTER_SESSION = "wa_after_session"
    private const val KEY_PULSE_SIG = "live_pulse_sig"
    private const val KEY_MUTE_MODE = "notif_mute_mode"
    private const val KEY_ROOM_PATH = "room_path_"
    private const val KEY_ROOM_SECTION = "room_section_"

    // Mode notifikasi dari ikon suara di aplikasi: bunyi, senyap (tetap muncul tanpa suara dan getar), atau mati.
    const val MUTE_ALL = "all"
    const val MUTE_SILENT = "silent"
    const val MUTE_OFF = "off"

    // Rentang nomor notifikasi agar notifikasi ruang, aktivitas, dan cara lama tidak saling menimpa.
    private const val ROOM_ID_BASE = 1_000_000
    private const val NEW_ROOM_ID_BASE = 2_000_000
    private const val ACTIVITY_ID_BASE = 3_000_000
    private const val PULSE_ID = 4_000_000
    private const val SUMMARY_ID = 4_000_001
    private const val ACTIVITY_SUMMARY_ID = 4_000_002
    private const val ALERT_ID_BASE = 5_000_000
    private const val WA_ID_BASE = 7_000_000
    private const val GROUP_KEY = "id.junso.notapp.NOT"
    private const val GROUP_ACTIVITY = "id.junso.notapp.AKTIVITAS"
    private const val GROUP_ALERTS = "id.junso.notapp.PERINGATAN"
    private const val GROUP_WA = "id.junso.notapp.GRUPWA"
    private const val MAX_ACTIVITY_SINGLE = 5
    private const val MAX_LINES_PER_ROOM = 6

    // Warna lingkaran inisial pengirim, dipilih tetap per nama seperti foto profil di WA.
    private val AVATAR_COLORS = intArrayOf(
        0xFF2563EB.toInt(), 0xFF059669.toInt(), 0xFFD97706.toInt(), 0xFF7C3AED.toInt(),
        0xFFDB2777.toInt(), 0xFF0891B2.toInt(), 0xFF4F46E5.toInt(), 0xFF65A30D.toInt()
    )

    // Disimpan di memori proses (bukan SharedPreferences) agar crash/swipe-kill/reboot
    // tidak pernah membisukan notifikasi secara permanen.
    @Volatile
    private var inForegroundFlag: Boolean = false

    @Volatile
    private var activePageUrl: String = ""

    private val syncLock = Any()

    fun isTrustedCrmUrl(rawUrl: String?): Boolean {
        val clean = (rawUrl ?: "").trim()
        if (clean.isEmpty()) return false
        return try {
            val uri = clean.toUri()
            uri.scheme.equals(BASE_SCHEME, ignoreCase = true) &&
                uri.host.equals(BASE_HOST, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Tiga kanal agar setiap jenis notifikasi bisa diatur atau dibisukan sendiri di pengaturan HP:
     * pesan NOT, kabar tim dari lonceng CRM, dan peringatan sistem. Semuanya bergetar dan bersuara.
     */
    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (old in LEGACY_CHANNELS) {
            try {
                nm.deleteNotificationChannel(old)
            } catch (_: Throwable) {
                // Kanal lama memang belum pernah ada.
            }
        }
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audio = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        fun channel(id: String, name: String, info: String, pattern: LongArray) =
            NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
                description = info
                enableVibration(true)
                vibrationPattern = pattern
                enableLights(true)
                lightColor = Color.rgb(242, 181, 68)
                setSound(sound, audio)
                setShowBadge(true)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }

        nm.createNotificationChannel(
            channel(CHANNEL_ID, "Pesan NOT", "Pesan chat pribadi, grup, dan NOT baru untuk Anda. Bisa dibalas langsung dari notifikasi.", VIBRATE_MESSAGE)
        )
        nm.createNotificationChannel(
            channel(CHANNEL_ACTIVITY, "Kabar tim", "Semua kabar di lonceng CRM Junso: pesanan, stok, LIVE, affiliate, tugas, dan lainnya.", VIBRATE_ACTIVITY)
        )
        nm.createNotificationChannel(
            channel(CHANNEL_ALERTS, "Peringatan sistem", "Gangguan API, token toko, sinkron gagal, dan stok habis. Untuk Owner dan Administrator.", VIBRATE_ALERT)
        )
        nm.createNotificationChannel(
            channel(CHANNEL_WA, "Bot Grup WA", "Grup komunitas WhatsApp: pertanyaan yang butuh Admin, grup baru, kemungkinan spam, dan pesan gagal terkirim. Untuk Owner dan Administrator.", VIBRATE_WA)
        )
    }

    fun setForeground(foreground: Boolean) {
        inForegroundFlag = foreground
    }

    fun setActiveUrl(url: String?) {
        activePageUrl = (url ?: "").trim()
    }

    fun isInForeground(): Boolean = inForegroundFlag

    /** Kirim notifikasi uji instan agar pengguna bisa langsung melihat popup banner di layar HP. */
    fun showTestNotification(context: Context): Boolean {
        ensureChannel(context)
        if (!canNotify(context)) return false
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.junso_navy))
            .setContentTitle("Notifikasi CRM Junso aktif")
            .setContentText("Pesan NOT, Asisten Junso, dan kabar tim akan muncul di layar HP Anda.")
            .setSubText("Uji Notifikasi Layar HP")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("Pesan NOT, laporan Asisten Junso, Masalah Teknis, dan kabar tim akan langsung muncul sebagai popup di layar HP Anda.")
            )
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, PULSE_ID + 99, "$BASE_URL/tasks"))
        applyAlert(builder, VIBRATE_MESSAGE)
        try {
            NotificationManagerCompat.from(context).notify(PULSE_ID + 99, builder.build())
            return true
        } catch (_: SecurityException) {
            return false
        }
    }

    /**
     * Sinkronisasi baseline saat user aktif atau baru menutup aplikasi agar tidak memunculkan
     * notifikasi palsu untuk pesan yang baru saja dibaca/dikirim sendiri.
     */
    fun syncBaselineAsync(context: Context) {
        val appCtx = context.applicationContext
        Thread {
            try {
                checkAndNotify(appCtx, silentBaselineOnly = true)
                val cookie = currentCookie()
                if (!cookie.isNullOrBlank()) {
                    val pulse = fetchJson("$BASE_URL/live/pulse", cookie)
                    if (pulse != null) {
                        val sig = pulseSignature(pulse)
                        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                            putString(KEY_PULSE_SIG, sig)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Abaikan error jaringan latar belakang.
            }
        }.start()
    }

    /** Hapus kursor notifikasi saat akun keluar/pindah login agar sesi akun berikutnya bersih. */
    fun resetCursors(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            remove(KEY_AFTER_MSG)
            remove(KEY_AFTER_TASK)
            remove(KEY_LAST_ACTIVITY_ID)
            remove(KEY_LAST_ALERT_ID)
            remove(KEY_WA_AFTER_MSG)
            remove(KEY_WA_AFTER_SESSION)
            remove(KEY_PULSE_SIG)
            remove(KEY_LAST_PULSE_MSG_ID)
        }
    }

    private fun pulseSignature(pulse: JSONObject): String = listOf(
        pulse.optLong("latest_not_msg_id", 0L),
        pulse.optLong("latest_task_id", 0L),
        pulse.optLong("latest_activity_id", 0L),
        pulse.optLong("latest_alert_id", 0L),
        pulse.optLong("latest_wa_msg_id", 0L),
        jsonText(pulse, "latest_briefing_at")
    ).joinToString(":")

    fun muteMode(context: Context): String {
        val mode = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MUTE_MODE, MUTE_ALL)
        return if (mode == MUTE_SILENT || mode == MUTE_OFF) mode else MUTE_ALL
    }

    fun setMuteMode(context: Context, mode: String): String {
        val clean = if (mode == MUTE_SILENT || mode == MUTE_OFF) mode else MUTE_ALL
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit { putString(KEY_MUTE_MODE, clean) }
        return clean
    }

    /**
     * Alamat ruang untuk Balas dan Tandai dibaca. Owner dan Karyawan memakai /tasks/ID,
     * Administrator memakai /update-tim/rooms/ID. Hanya dua bentuk itu yang diterima.
     */
    fun roomPath(context: Context, roomId: Long): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_ROOM_PATH + roomId, null)
        return if (saved == "/update-tim/rooms/$roomId") saved else "/tasks/$roomId"
    }

    private fun roomOpenUrl(context: Context, roomId: Long): String =
        if (roomPath(context, roomId).startsWith("/update-tim/")) "$BASE_URL/update-tim?room=$roomId" else "$BASE_URL/tasks?task=$roomId"

    private fun rememberRoom(context: Context, roomId: Long, path: String, section: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            if (path == "/update-tim/rooms/$roomId") putString(KEY_ROOM_PATH + roomId, path) else remove(KEY_ROOM_PATH + roomId)
            if (section.isNotBlank()) putString(KEY_ROOM_SECTION + roomId, section.take(60))
        }
    }

    private fun roomSection(context: Context, roomId: Long): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_ROOM_SECTION + roomId, null).orEmpty()

    /**
     * Cek detak ringan /live/pulse tiap 5 detik saat layar menyala.
     * Hanya menarik detail notifikasi ketika ada pesan NOT, Asisten Junso, LIVE, aktivitas, alert, atau WA baru.
     * Mengembalikan versi APK terbaru di server (0 jika tidak terbaca) untuk pemicu auto-update seketika.
     */
    fun checkRealtimePulse(context: Context): Int {
        val cookie = currentCookie()
        if (cookie.isNullOrBlank()) return 0
        val pulse = fetchJson("$BASE_URL/live/pulse", cookie) ?: return 0
        val sig = pulseSignature(pulse)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prevSig = prefs.getString(KEY_PULSE_SIG, null)
        if (prevSig == null) {
            // Inisialisasi kursor pertama secara senyap agar tidak membanjiri notifikasi lama.
            prefs.edit { putString(KEY_PULSE_SIG, sig) }
            checkAndNotify(context, silentBaselineOnly = true)
        } else if (prevSig != sig) {
            prefs.edit { putString(KEY_PULSE_SIG, sig) }
            checkAndNotify(context, silentBaselineOnly = false)
        }
        return pulse.optInt("apk_version_code", 0)
    }

    fun checkAndNotify(context: Context, silentBaselineOnly: Boolean = false) {
        synchronized(syncLock) {
            val cookie = currentCookie()
            if (cookie.isNullOrBlank()) {
                return
            }

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Tampilkan popup banner di layar HP meskipun aplikasi sedang terbuka,
            // kecuali ruang chat yang sedang dilihat langsung di layar (dicek per item).
            val suppressNotif = silentBaselineOnly

            // 1. Pesan chat dan NOT baru, lengkap dengan pengirim dan isi pesan.
            // Penerimanya sama dengan notifikasi web NOT. Bila server belum punya alamat ini,
            // aplikasi kembali ke cara lama lewat detak pesan.
            val notifiedRooms = mutableSetOf<Long>()
            val usedNewFeed = checkMessageFeed(context, cookie, prefs, suppressNotif, notifiedRooms)

            // 2. Bot Grup WA untuk Owner dan Administrator, lengkap dengan grup, penanya, dan alasannya.
            val usedWaFeed = checkWaGroupFeed(context, cookie, prefs, suppressNotif)

            // 3. Semua kabar di lonceng CRM (/activity): pesanan, stok, LIVE, affiliate, tugas, dan lainnya.
            checkActivityFeed(context, cookie, prefs, suppressNotif, notifiedRooms, usedWaFeed)

            // 4. Peringatan sistem untuk Owner dan Administrator (/alerts/live). Karyawan tidak punya akses.
            checkSystemAlerts(context, cookie, prefs, suppressNotif)

            if (usedNewFeed) {
                return
            }

            // 4. Cara lama: detak pesan chat (/update-tim/live-pulse) khusus pesan dari orang lain.
            val pulseJson = fetchJson("$BASE_URL/update-tim/live-pulse", cookie)
            if (pulseJson != null) {
                val otherLatestMsgId = if (pulseJson.has("other_latest_msg_id")) {
                    pulseJson.optLong("other_latest_msg_id", 0L)
                } else {
                    pulseJson.optString("fingerprint", "").substringBefore(':').toLongOrNull() ?: 0L
                }
                val prevMsgId = prefs.getLong(KEY_LAST_PULSE_MSG_ID, -1L)

                if (prevMsgId < 0L) {
                    // Baseline awal pertama kali jalan
                    prefs.edit { putLong(KEY_LAST_PULSE_MSG_ID, otherLatestMsgId) }
                } else if (otherLatestMsgId > prevMsgId) {
                    prefs.edit { putLong(KEY_LAST_PULSE_MSG_ID, otherLatestMsgId) }
                    if (!suppressNotif) {
                        ensureChannel(context)
                        showNotification(
                            context = context,
                            notificationId = PULSE_ID,
                            title = "Pesan baru di NOT",
                            body = "Ada pesan chat atau catatan baru. Ketuk untuk membuka.",
                            targetUrl = "$BASE_URL/tasks",
                            subText = "Pesan NOT",
                            pattern = VIBRATE_MESSAGE
                        )
                    }
                }
            }
        }
    }

    /**
     * Alamat yang dibuka dari notifikasi atau tautan: semua halaman crm.junso.id boleh, sama seperti website.
     * Tanda mode aplikasi NOT lama (app=not dan /not-app) dibuang, agar halaman NOT tampil seperti di website.
     */
    fun normalizeTargetUrl(rawLink: String?): String {
        val clean = (rawLink ?: "").trim()
        if (clean.isEmpty() || clean.equals("null", ignoreCase = true) || clean.startsWith("#")) {
            return "$BASE_URL/"
        }

        val parsed = try {
            if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
                val u = clean.toUri()
                if (!u.host.equals(BASE_HOST, ignoreCase = true)) return "$BASE_URL/"
                u
            } else {
                (BASE_URL + (if (clean.startsWith("/")) clean else "/$clean")).toUri()
            }
        } catch (_: Throwable) {
            return "$BASE_URL/"
        }

        var path = parsed.encodedPath?.ifBlank { "/" } ?: "/"
        val params = mutableListOf<Pair<String, String>>()
        for (name in parsed.queryParameterNames) {
            if (name == "app") continue
            for (value in parsed.getQueryParameters(name)) params.add(name to value)
        }
        if (path.lowercase(Locale.ROOT).startsWith("/not-app")) {
            // /not-app?room=12 lama sama dengan ruang NOT 12.
            path = "/tasks"
            val room = params.firstOrNull { it.first == "room" }?.second
            params.removeAll { it.first == "room" }
            if (room != null && params.none { it.first == "task" }) params.add("task" to room)
        }

        val builder = BASE_URL.toUri().buildUpon().encodedPath(path)
        for ((k, v) in params) builder.appendQueryParameter(k, v)
        parsed.encodedFragment?.let { builder.encodedFragment(it) }
        return builder.build().toString()
    }

    /**
     * Ambil pesan dan NOT baru dari /not-app/notifications lalu tampilkan per ruang.
     * Mengembalikan false bila server belum punya alamat ini, agar cara lama dipakai.
     */
    private fun checkMessageFeed(
        context: Context,
        cookie: String,
        prefs: android.content.SharedPreferences,
        suppressNotif: Boolean,
        notifiedRooms: MutableSet<Long>
    ): Boolean {
        val afterMsg = prefs.getLong(KEY_AFTER_MSG, -1L)
        val afterTask = prefs.getLong(KEY_AFTER_TASK, -1L)
        val query = if (afterMsg >= 0L && afterTask >= 0L) "?after_msg=$afterMsg&after_task=$afterTask" else ""
        val json = fetchJson("$BASE_URL/not-app/notifications$query", cookie) ?: return false
        if (!json.has("after_msg")) return false

        prefs.edit {
            putLong(KEY_AFTER_MSG, json.optLong("after_msg", 0L))
            putLong(KEY_AFTER_TASK, json.optLong("after_task", 0L))
        }

        val items = json.optJSONArray("items") ?: return true
        if (suppressNotif || items.length() == 0) return true

        ensureChannel(context)
        val openRoomId = if (isInForeground()) roomIdFromUrl(activePageUrl) else null
        var postedRoomCount = 0
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val roomId = item.optLong("room_id", 0L)
            if (roomId <= 0L) continue
            notifiedRooms.add(roomId)
            // Ruang chat yang sedang dibuka langsung di layar tidak perlu popup ganda.
            if (openRoomId != null && openRoomId == roomId) continue
            postedRoomCount++
            val section = jsonText(item, "section")
            rememberRoom(context, roomId, jsonText(item, "room_path"), section)
            val targetUrl = normalizeTargetUrl(jsonText(item, "url"))
            val title = jsonText(item, "title").ifBlank { "CRM Junso" }
            val body = jsonText(item, "body").ifBlank { "Ada pesan baru di NOT." }

            if (jsonText(item, "id").startsWith("task-")) {
                // NOT atau grup baru untuk Anda: bukan pesan chat, jadi tampil sebagai kabar dengan tombol baca.
                val isGroup = title.startsWith("Grup", ignoreCase = true)
                val notificationId = NEW_ROOM_ID_BASE + (roomId % 900_000L).toInt()
                showNotification(
                    context = context,
                    notificationId = notificationId,
                    title = title,
                    body = body,
                    targetUrl = targetUrl,
                    subText = section.ifBlank { if (isGroup) "Grup baru di NOT" else "NOT baru" },
                    avatarName = title.substringAfter(" dari ", "NOT"),
                    pattern = VIBRATE_MESSAGE,
                    lockScreenText = if (isGroup) "Anda ditambahkan ke grup NOT" else "Ada NOT baru untuk Anda",
                    actions = listOf(markRoomReadAction(context, roomId, notificationId))
                )
                continue
            }

            showRoomNotification(
                context = context,
                roomId = roomId,
                title = title,
                roomTitle = jsonText(item, "room_title"),
                sender = jsonText(item, "sender"),
                body = body,
                targetUrl = targetUrl,
                canReply = item.optBoolean("can_reply", true),
                isBot = item.optBoolean("is_bot", false)
            )
        }
        if (postedRoomCount > 0) {
            showSummary(context)
        }
        return true
    }

    /**
     * Kabar baru di lonceng CRM sejak cek terakhir, dari semua modul yang boleh dilihat akun ini.
     * Seperti Gmail: nama pengirim sebagai judul, modulnya di kepala notifikasi, isi lengkap terbaca.
     * Ruang NOT yang baru dikabarkan lewat notifikasi pesan tidak dikabarkan dua kali.
     */
    private fun checkActivityFeed(
        context: Context,
        cookie: String,
        prefs: android.content.SharedPreferences,
        suppressNotif: Boolean,
        notifiedRooms: Set<Long>,
        skipWaGroupItems: Boolean = false
    ) {
        val json = fetchJson("$BASE_URL/activity?limit=30", cookie) ?: return
        val items = json.optJSONArray("items") ?: return
        if (items.length() == 0) return

        val prevId = prefs.getLong(KEY_LAST_ACTIVITY_ID, 0L)
        var maxId = prevId
        val fresh = mutableListOf<JSONObject>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L)
            if (id > maxId) maxId = id
            if (prevId > 0L && id > prevId && item.optBoolean("unread", false)) {
                fresh.add(item)
            }
        }
        if (maxId > prevId) {
            prefs.edit { putLong(KEY_LAST_ACTIVITY_ID, maxId) }
        }
        if (suppressNotif || fresh.isEmpty()) return

        // Urutkan dari yang paling lama agar urutan di HP sama dengan kejadiannya.
        val visible = fresh.sortedBy { it.optLong("id", 0L) }.filter { item ->
            val roomId = roomIdFromUrl(normalizeTargetUrl(jsonText(item, "link").ifBlank { "/" }))
            // Kabar per grup WA sudah tampil lengkap di kanal Bot Grup WA; rangkuman mingguan tetap di sini.
            val waDuplicate = skipWaGroupItems && jsonText(item, "link").contains("/admin/wa-groups?session=")
            (roomId == null || roomId !in notifiedRooms) && !waDuplicate
        }
        if (visible.isEmpty()) return

        ensureChannel(context)
        val single = visible.takeLast(MAX_ACTIVITY_SINGLE)
        for (item in single) {
            val id = item.optLong("id", System.currentTimeMillis())
            val actor = jsonText(item, "actor").ifBlank { "Tim Junso" }
            val module = jsonText(item, "module").ifBlank { "Kabar tim" }
            val message = jsonText(item, "message").ifBlank { "Ada pembaruan baru di CRM Junso." }
            val notificationId = ACTIVITY_ID_BASE + (id % 900_000L).toInt()
            showNotification(
                context = context,
                notificationId = notificationId,
                title = actor,
                body = message,
                targetUrl = normalizeTargetUrl(jsonText(item, "link").ifBlank { "/" }),
                channelId = CHANNEL_ACTIVITY,
                group = GROUP_ACTIVITY,
                subText = module,
                avatarName = actor,
                pattern = VIBRATE_ACTIVITY,
                lockScreenText = "Kabar baru: $module",
                actions = listOf(markActivityReadAction(context))
            )
        }

        // Kabar yang tidak tampil satu per satu dirangkum dalam satu notifikasi, isinya tetap terbaca.
        val older = visible.dropLast(MAX_ACTIVITY_SINGLE)
        if (older.isNotEmpty() || single.size > 1) {
            showActivitySummary(context, visible.size, visible.takeLast(7).reversed())
        }
    }

    private fun showActivitySummary(context: Context, total: Int, lines: List<JSONObject>) {
        if (!canNotify(context)) return
        val inbox = NotificationCompat.InboxStyle().setSummaryText("$total kabar baru")
        for (item in lines) {
            val actor = jsonText(item, "actor").ifBlank { "Tim Junso" }
            val module = jsonText(item, "module")
            val prefix = if (module.isNotBlank()) "$module · $actor" else actor
            inbox.addLine("$prefix: ${jsonText(item, "message")}")
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ACTIVITY)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.junso_navy))
            .setContentTitle("CRM Junso")
            .setContentText("$total kabar baru di CRM Junso")
            .setSubText("Kabar tim")
            .setStyle(inbox)
            .setNumber(total)
            .setGroup(GROUP_ACTIVITY)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, CHANNEL_ACTIVITY, "$total kabar baru di CRM Junso"))
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, ACTIVITY_SUMMARY_ID, "$BASE_URL/riwayat-aktivitas"))
            .addAction(markActivityReadAction(context))
        post(context, ACTIVITY_SUMMARY_ID, builder)
    }

    /**
     * Peringatan sistem baru: API terputus, token toko, sinkron gagal, stok habis.
     * Cek pertama hanya mencatat titik awal agar peringatan lama tidak muncul sekaligus.
     */
    private fun checkSystemAlerts(
        context: Context,
        cookie: String,
        prefs: android.content.SharedPreferences,
        suppressNotif: Boolean
    ) {
        val json = fetchJson("$BASE_URL/alerts/live", cookie) ?: return
        val alerts = json.optJSONArray("alerts") ?: return

        val prevId = prefs.getLong(KEY_LAST_ALERT_ID, -1L)
        var maxId = maxOf(prevId, 0L)
        val fresh = mutableListOf<JSONObject>()
        for (i in 0 until alerts.length()) {
            val alert = alerts.optJSONObject(i) ?: continue
            val id = alert.optLong("id", 0L)
            if (id > maxId) maxId = id
            if (prevId >= 0L && id > prevId) fresh.add(alert)
        }
        if (maxId != prevId) {
            prefs.edit { putLong(KEY_LAST_ALERT_ID, maxId) }
        }
        if (suppressNotif || fresh.isEmpty()) return

        ensureChannel(context)
        for (alert in fresh.sortedBy { it.optLong("id", 0L) }.takeLast(3)) {
            val id = alert.optLong("id", 0L)
            val critical = jsonText(alert, "severity").equals("critical", ignoreCase = true)
            val title = jsonText(alert, "title").ifBlank { "Ada gangguan sistem" }
            val hint = jsonText(alert, "action_hint")
            val message = jsonText(alert, "message")
            val body = listOf(message, hint.takeIf { it.isNotBlank() }?.let { "Langkah: $it" } ?: "")
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
                .ifBlank { title }
            val link = jsonText(alert, "action_url").ifBlank { "/" }
            showNotification(
                context = context,
                notificationId = ALERT_ID_BASE + (id % 900_000L).toInt(),
                title = (if (critical) "Gangguan penting: " else "Peringatan: ") + title,
                body = body,
                targetUrl = normalizeTargetUrl(link),
                channelId = CHANNEL_ALERTS,
                group = GROUP_ALERTS,
                subText = if (critical) "Peringatan sistem · Penting" else "Peringatan sistem",
                color = if (critical) COLOR_CRITICAL else COLOR_WARNING,
                pattern = VIBRATE_ALERT,
                category = NotificationCompat.CATEGORY_ERROR,
                lockScreenText = if (critical) "Gangguan penting di CRM Junso" else "Peringatan sistem CRM Junso"
            )
        }
    }

    // ------------------------------------------------------------ Bot Grup WA

    /**
     * Kabar Bot Grup WA untuk Owner dan Administrator: grup mana, siapa yang bertanya, isinya,
     * dan kenapa Admin perlu turun tangan. Satu notifikasi per grup, seperti grup di WA.
     * Mengembalikan true bila server punya alamat ini, supaya kabar yang sama di lonceng tidak dobel.
     */
    private fun checkWaGroupFeed(
        context: Context,
        cookie: String,
        prefs: android.content.SharedPreferences,
        suppressNotif: Boolean
    ): Boolean {
        val afterMsg = prefs.getLong(KEY_WA_AFTER_MSG, -1L)
        val afterSession = prefs.getLong(KEY_WA_AFTER_SESSION, -1L)
        val query = if (afterMsg >= 0L && afterSession >= 0L) "?after_msg=$afterMsg&after_session=$afterSession" else ""
        val json = fetchJson("$BASE_URL/admin/wa-groups/notifications$query", cookie) ?: return false
        if (!json.has("after_msg")) return false

        prefs.edit {
            putLong(KEY_WA_AFTER_MSG, json.optLong("after_msg", 0L))
            putLong(KEY_WA_AFTER_SESSION, json.optLong("after_session", 0L))
        }

        val items = json.optJSONArray("items") ?: return true
        if (suppressNotif || items.length() == 0) return true

        ensureChannel(context)
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optLong("session_id", 0L) <= 0L) continue
            showWaGroupItem(context, item)
        }
        return true
    }

    private fun waLabel(kind: String): String = when (kind) {
        "needs_admin" -> "Butuh Admin"
        "admin_chat" -> "Ditangani Admin"
        "link" -> "Kemungkinan spam"
        "new_group" -> "Grup baru"
        "send_failed" -> "Gagal terkirim"
        else -> "Kabar grup"
    }

    private fun waNotificationId(sessionId: Long): Int = WA_ID_BASE + (sessionId % 900_000L).toInt()

    private fun showWaGroupItem(context: Context, item: JSONObject) {
        if (!canNotify(context)) return
        val kind = jsonText(item, "kind")
        val sessionId = item.optLong("session_id", 0L)
        val group = jsonText(item, "group").ifBlank { "Grup WA" }
        val sender = jsonText(item, "sender").ifBlank { "Anggota" }
        val body = jsonText(item, "body")
        val approved = item.optBoolean("approved", false)
        val targetUrl = normalizeTargetUrl(jsonText(item, "url").ifBlank { "/admin/wa-groups" })
        val label = waLabel(kind)
        val notificationId = waNotificationId(sessionId)

        if (kind == "new_group" || kind == "send_failed") {
            val reason = jsonText(item, "reason")
            val text = if (kind == "send_failed") {
                listOf("Pesan: $body", reason.takeIf { it.isNotBlank() }?.let { "Alasan: $it" } ?: "")
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
            } else {
                body
            }
            val actions = mutableListOf<NotificationCompat.Action>()
            if (kind == "new_group" && !approved) actions.add(waApproveAction(context, sessionId, notificationId))
            showNotification(
                context = context,
                notificationId = notificationId,
                title = if (kind == "new_group") "Grup baru: $group" else "Gagal terkirim ke $group",
                body = text,
                targetUrl = targetUrl,
                channelId = CHANNEL_WA,
                group = GROUP_WA,
                subText = "Bot Grup WA · $label",
                avatarName = group,
                color = if (kind == "send_failed") COLOR_WARNING else null,
                pattern = VIBRATE_WA,
                lockScreenText = "Bot Grup WA: $label di $group",
                actions = actions
            )
            return
        }

        // Pertanyaan, pesan saat grup ditangani Admin, atau pesan bertautan: tampil seperti percakapan grup.
        val previous = findActiveNotification(context, notificationId)?.let {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)
        }
        val style = NotificationCompat.MessagingStyle(me)
        style.conversationTitle = group
        style.isGroupConversation = true
        previous?.messages?.takeLast(MAX_LINES_PER_ROOM - 2)?.forEach { style.addMessage(it) }
        val now = System.currentTimeMillis()
        style.addMessage(body.ifBlank { "Pesan baru" }, now, person(sender))
        val botReply = jsonText(item, "bot_reply")
        if (kind == "needs_admin" && botReply.isNotBlank()) {
            style.addMessage(botReply, now + 1, person("Bot JUNSO"))
        }

        postWaGroup(
            context = context,
            sessionId = sessionId,
            style = style,
            contentText = "$sender: ${body.ifBlank { label }}",
            label = label,
            approved = approved,
            targetUrl = targetUrl,
            alertOnce = false
        )
    }

    private fun postWaGroup(
        context: Context,
        sessionId: Long,
        style: NotificationCompat.MessagingStyle,
        contentText: String,
        label: String,
        approved: Boolean,
        targetUrl: String,
        alertOnce: Boolean
    ) {
        val notificationId = waNotificationId(sessionId)
        val group = style.conversationTitle?.toString().orEmpty().ifBlank { "Grup WA" }
        val builder = NotificationCompat.Builder(context, CHANNEL_WA)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(if (label == "Kemungkinan spam") COLOR_WARNING else ContextCompat.getColor(context, R.color.junso_navy))
            .setLargeIcon(avatar(group))
            .setContentTitle(group)
            .setContentText(contentText)
            .setSubText("Bot Grup WA · $label")
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicVersion(context, CHANNEL_WA, "Bot Grup WA: $label di $group"))
            .setGroup(GROUP_WA)
            .setOnlyAlertOnce(alertOnce)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, notificationId, targetUrl))
        if (approved) builder.addAction(waReplyAction(context, sessionId, notificationId))
        builder.addAction(waReadAction(context, sessionId, notificationId))
        applyAlert(builder, VIBRATE_WA)
        if (alertOnce) builder.setSilent(true)
        post(context, notificationId, builder)
    }

    /** Setelah membalas ke grup dari notifikasi: balasan ditambahkan ke percakapan tanpa getar lagi. */
    fun showWaReplyResult(context: Context, sessionId: Long, reply: String, sent: Boolean) {
        val notificationId = waNotificationId(sessionId)
        val targetUrl = "$BASE_URL/admin/wa-groups?session=$sessionId"
        val style = findActiveNotification(context, notificationId)?.let {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)
        }
        if (style == null) {
            if (!sent) {
                showNotification(
                    context = context,
                    notificationId = notificationId,
                    title = "Balasan ke grup belum terkirim",
                    body = "\"$reply\" gagal dikirim. Ketuk untuk membuka Bot Grup WA dan kirim ulang.",
                    targetUrl = targetUrl,
                    channelId = CHANNEL_WA,
                    group = GROUP_WA,
                    subText = "Bot Grup WA",
                    silent = true
                )
            }
            return
        }
        style.addMessage(if (sent) reply else "$reply (gagal terkirim, ketuk untuk kirim ulang)", System.currentTimeMillis(), null as Person?)
        postWaGroup(
            context = context,
            sessionId = sessionId,
            style = style,
            contentText = if (sent) "Anda: $reply" else "Balasan gagal terkirim",
            label = if (sent) "Ditangani Admin" else "Gagal terkirim",
            approved = true,
            targetUrl = targetUrl,
            alertOnce = true
        )
    }

    /** Hasil tombol Setujui grup dari notifikasi. */
    fun showWaApproveResult(context: Context, sessionId: Long, ok: Boolean) {
        showNotification(
            context = context,
            notificationId = waNotificationId(sessionId),
            title = if (ok) "Grup disetujui" else "Grup belum disetujui",
            body = if (ok) {
                "Bot sekarang boleh menjawab pertanyaan di grup ini."
            } else {
                "Persetujuan gagal dikirim. Ketuk untuk membuka Bot Grup WA dan setujui dari sana."
            },
            targetUrl = "$BASE_URL/admin/wa-groups?session=$sessionId",
            channelId = CHANNEL_WA,
            group = GROUP_WA,
            subText = "Bot Grup WA",
            silent = true
        )
    }

    fun cancelWaGroup(context: Context, sessionId: Long) {
        NotificationManagerCompat.from(context).cancel(waNotificationId(sessionId))
    }

    private fun waReplyAction(context: Context, sessionId: Long, notificationId: Int): NotificationCompat.Action {
        val input = RemoteInput.Builder(KEY_REPLY_TEXT).setLabel("Balas ke grup sebagai Admin...").build()
        val pending = actionIntent(context, NotificationActionReceiver.ACTION_WA_REPLY, notificationId, mutable = true) {
            putExtra(NotificationActionReceiver.EXTRA_SESSION_ID, sessionId)
        }
        return NotificationCompat.Action.Builder(R.drawable.ic_notification, "Balas di grup", pending)
            .addRemoteInput(input)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    private fun waReadAction(context: Context, sessionId: Long, notificationId: Int): NotificationCompat.Action {
        val pending = actionIntent(context, NotificationActionReceiver.ACTION_WA_READ, notificationId + 7, mutable = false) {
            putExtra(NotificationActionReceiver.EXTRA_SESSION_ID, sessionId)
        }
        return NotificationCompat.Action.Builder(R.drawable.ic_notification, "Tandai dibaca", pending)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    private fun waApproveAction(context: Context, sessionId: Long, notificationId: Int): NotificationCompat.Action {
        val pending = actionIntent(context, NotificationActionReceiver.ACTION_WA_APPROVE, notificationId + 9, mutable = false) {
            putExtra(NotificationActionReceiver.EXTRA_SESSION_ID, sessionId)
        }
        return NotificationCompat.Action.Builder(R.drawable.ic_notification, "Setujui grup", pending)
            .setShowsUserInterface(false)
            .build()
    }

    private fun jsonText(item: JSONObject, key: String): String {
        return if (item.isNull(key)) "" else item.optString(key, "").trim()
    }

    /** Nomor ruang NOT dari alamat seperti /tasks?app=not&task=12. */
    fun roomIdFromUrl(url: String?): Long? {
        return try {
            val uri = (url ?: "").toUri()
            val raw = uri.getQueryParameter("task")
                ?: if (uri.path.orEmpty().startsWith("/update-tim")) uri.getQueryParameter("room") else null
            raw?.toLongOrNull()?.takeIf { it > 0L }
        } catch (_: Throwable) {
            null
        }
    }

    /** Hapus notifikasi satu ruang saat ruang itu dibuka atau ditandai dibaca. */
    fun cancelRoom(context: Context, roomId: Long) {
        val nm = NotificationManagerCompat.from(context)
        nm.cancel(roomNotificationId(roomId))
        nm.cancel(NEW_ROOM_ID_BASE + (roomId % 900_000L).toInt())
        if (activeRoomNotificationCount(context) < 2) {
            nm.cancel(SUMMARY_ID)
        } else {
            showSummary(context)
        }
    }

    /** Hapus semua notifikasi Kabar tim setelah ditandai dibaca. */
    fun cancelAllActivity(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.activeNotifications
                .filter { it.id == ACTIVITY_SUMMARY_ID || it.id in ACTIVITY_ID_BASE until PULSE_ID }
                .forEach { nm.cancel(it.id) }
        } catch (_: Throwable) {
            // Tidak ada notifikasi yang perlu dihapus.
        }
    }

    private fun roomNotificationId(roomId: Long): Int = ROOM_ID_BASE + (roomId % 1_000_000L).toInt()

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun openIntent(context: Context, requestCode: Int, targetUrl: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TARGET_URL, targetUrl)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, requestCode, intent, pendingFlags)
    }

    private fun actionIntent(context: Context, action: String, requestCode: Int, mutable: Boolean, extras: Intent.() -> Unit): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            this.action = action
            extras()
        }
        val mutability = if (mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else if (mutable) {
            0
        } else {
            PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutability)
    }

    /** Tombol "Balas": ketik balasan langsung dari notifikasi, seperti WA. */
    private fun replyAction(context: Context, roomId: Long, notificationId: Int): NotificationCompat.Action {
        val input = RemoteInput.Builder(KEY_REPLY_TEXT).setLabel("Tulis balasan...").build()
        // Balasan butuh PendingIntent yang bisa diisi teks oleh sistem, jadi tidak bisa immutable.
        val pending = actionIntent(context, NotificationActionReceiver.ACTION_REPLY, notificationId, mutable = true) {
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
        }
        return NotificationCompat.Action.Builder(R.drawable.ic_notification, "Balas", pending)
            .addRemoteInput(input)
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    private fun markRoomReadAction(context: Context, roomId: Long, notificationId: Int): NotificationCompat.Action {
        val pending = actionIntent(context, NotificationActionReceiver.ACTION_READ_ROOM, notificationId + 7, mutable = false) {
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
        }
        return NotificationCompat.Action.Builder(R.drawable.ic_notification, "Tandai dibaca", pending)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    private fun markActivityReadAction(context: Context): NotificationCompat.Action {
        val pending = actionIntent(context, NotificationActionReceiver.ACTION_READ_ACTIVITY, ACTIVITY_SUMMARY_ID + 7, mutable = false) {}
        return NotificationCompat.Action.Builder(R.drawable.ic_notification, "Tandai semua dibaca", pending)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    /**
     * Versi layar kunci saat HP diatur menyembunyikan isi notifikasi: tetap jelas dari siapa atau
     * kabar apa, tanpa isi pesannya. Bila HP diatur menampilkan semua isi, notifikasi tampil lengkap.
     */
    private fun publicVersion(context: Context, channelId: String, text: String): android.app.Notification {
        return NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.junso_navy))
            .setContentTitle("CRM Junso")
            .setContentText(text)
            .build()
    }

    /** Getar, suara, dan lampu untuk popup heads-up di layar HP (Android 7 ke bawah dan Android 8+). */
    private fun applyAlert(builder: NotificationCompat.Builder, pattern: LongArray) {
        builder.setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE or NotificationCompat.DEFAULT_LIGHTS)
            .setVibrate(pattern)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            .setLights(Color.rgb(242, 181, 68), 800, 2000)
    }

    /** Lingkaran berwarna berisi inisial nama, pengganti foto profil seperti di WA dan Gmail. */
    fun avatar(name: String): Bitmap {
        val clean = name.trim().ifBlank { "CRM Junso" }
        val words = clean.split(Regex("\\s+")).filter { it.isNotBlank() && it.first().isLetterOrDigit() }
        val initials = when {
            words.size >= 2 -> "${words[0].first()}${words[1].first()}"
            words.size == 1 -> words[0].take(2)
            else -> clean.take(1)
        }.uppercase(Locale.ROOT)

        val size = 128
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        val color = AVATAR_COLORS[(clean.lowercase(Locale.ROOT).hashCode() and Int.MAX_VALUE) % AVATAR_COLORS.size]
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = if (initials.length > 1) 50f else 60f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val y = size / 2f - (text.descent() + text.ascent()) / 2f
        canvas.drawText(initials, size / 2f, y, text)
        return bitmap
    }

    private fun person(name: String): Person =
        Person.Builder().setName(name).setKey(name).setIcon(IconCompat.createWithBitmap(avatar(name))).build()

    private val me: Person by lazy { Person.Builder().setName("Anda").setKey("me").build() }

    /**
     * Satu notifikasi per ruang, seperti WA: nama ruang, foto inisial pengirim, lalu pesan-pesannya.
     * Pesan baru di ruang yang sama ditumpuk di notifikasi yang sama, paling banyak 6 pesan terakhir.
     * Ada tombol Balas dan Tandai dibaca.
     */
    private fun showRoomNotification(
        context: Context,
        roomId: Long,
        title: String,
        roomTitle: String,
        sender: String,
        body: String,
        targetUrl: String,
        canReply: Boolean = true,
        isBot: Boolean = false
    ) {
        if (!canNotify(context)) return
        val notificationId = roomNotificationId(roomId)

        // Pesan dari ruang ini yang masih tampil di HP ikut dipertahankan.
        val previous = findActiveNotification(context, notificationId)?.let {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)
        }
        val style = NotificationCompat.MessagingStyle(me)

        // Chat personal datang tanpa nama ruang; grup dan NOT tim membawa nama ruangnya.
        val isGroup = roomTitle.isNotBlank()
        if (isGroup) {
            style.conversationTitle = roomTitle
            style.isGroupConversation = true
        }
        previous?.messages?.takeLast(MAX_LINES_PER_ROOM - 1)?.forEach { style.addMessage(it) }

        val speaker = sender.ifBlank { title }
        val text = if (sender.isNotBlank() && body.startsWith("$sender: ")) body.removePrefix("$sender: ") else body
        style.addMessage(text, System.currentTimeMillis(), person(speaker))

        postRoom(
            context = context,
            roomId = roomId,
            style = style,
            contentTitle = if (isGroup) roomTitle else title,
            contentText = if (isGroup && sender.isNotBlank() && !isBot) "$sender: $text" else text,
            targetUrl = targetUrl,
            alertOnce = false,
            canReply = canReply,
            isBot = isBot
        )
    }

    private fun postRoom(
        context: Context,
        roomId: Long,
        style: NotificationCompat.MessagingStyle,
        contentTitle: String,
        contentText: String,
        targetUrl: String,
        alertOnce: Boolean,
        canReply: Boolean = true,
        isBot: Boolean = false
    ) {
        val notificationId = roomNotificationId(roomId)
        val isGroup = style.isGroupConversation
        val incoming = style.messages.count { it.person != null && it.person?.key != me.key }
        val lastSpeaker = style.messages.lastOrNull { it.person != null && it.person?.key != me.key }?.person?.name?.toString() ?: contentTitle
        val roomName = style.conversationTitle?.toString().orEmpty()
        val subTextLabel = when {
            roomSection(context, roomId).isNotBlank() -> roomSection(context, roomId)
            isBot || !canReply -> "Asisten Junso · Otomatis"
            isGroup -> "Grup NOT"
            else -> "Chat pribadi NOT"
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.junso_navy))
            .setLargeIcon(avatar(if (isGroup) roomName.ifBlank { contentTitle } else lastSpeaker))
            .setContentTitle(contentTitle)
            .setContentText(contentText)
            .setSubText(subTextLabel)
            .setStyle(style)
            .setNumber(incoming)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(
                publicVersion(
                    context,
                    CHANNEL_ID,
                    if (isGroup) "Pesan baru di $roomName ($subTextLabel)" else "Pesan baru dari $lastSpeaker ($subTextLabel)"
                )
            )
            .setGroup(GROUP_KEY)
            .setOnlyAlertOnce(alertOnce)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, notificationId, targetUrl))
        if (canReply) {
            builder.addAction(replyAction(context, roomId, notificationId))
        }
        builder.addAction(markRoomReadAction(context, roomId, notificationId))
        applyAlert(builder, VIBRATE_MESSAGE)
        if (alertOnce) builder.setSilent(true)
        post(context, notificationId, builder)
    }

    /**
     * Setelah balasan dikirim dari notifikasi: balasan Anda ditambahkan ke percakapan tanpa getar lagi.
     * Bila gagal, notifikasi memberi tahu supaya balasan tidak hilang diam-diam.
     */
    fun showReplyResult(context: Context, roomId: Long, reply: String, sent: Boolean) {
        val notificationId = roomNotificationId(roomId)
        val existing = findActiveNotification(context, notificationId)
        val style = existing?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
        val targetUrl = roomOpenUrl(context, roomId)

        if (style == null) {
            if (!sent) {
                showNotification(
                    context = context,
                    notificationId = notificationId,
                    title = "Balasan belum terkirim",
                    body = "\"$reply\" gagal dikirim. Ketuk untuk membuka chat dan kirim ulang.",
                    targetUrl = targetUrl,
                    subText = "Pesan NOT",
                    silent = true
                )
            }
            return
        }

        val message = if (sent) reply else "$reply (gagal terkirim, ketuk untuk kirim ulang)"
        style.addMessage(message, System.currentTimeMillis(), null as Person?)
        val title = if (style.isGroupConversation) {
            style.conversationTitle?.toString().orEmpty().ifBlank { "Chat NOT" }
        } else {
            style.messages.lastOrNull { it.person != null && it.person?.key != me.key }?.person?.name?.toString() ?: "Chat NOT"
        }
        postRoom(
            context = context,
            roomId = roomId,
            style = style,
            contentTitle = title,
            contentText = if (sent) "Anda: $reply" else "Balasan gagal terkirim",
            targetUrl = targetUrl,
            alertOnce = true
        )
    }

    /** Ringkasan grup: beberapa ruang sekaligus terkumpul di bawah satu nama CRM Junso, isinya terbaca. */
    private fun showSummary(context: Context) {
        if (!canNotify(context)) return
        val active = activeRoomNotifications(context)
        val count = active.size
        if (count < 2) return
        val inbox = NotificationCompat.InboxStyle().setSummaryText("$count percakapan")
        for (notification in active.take(6)) {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            val last = style?.messages?.lastOrNull() ?: continue
            val who = last.person?.name?.toString() ?: "Anda"
            val where = style.conversationTitle?.toString()
            inbox.addLine(if (where.isNullOrBlank()) "$who: ${last.text}" else "$where · $who: ${last.text}")
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.junso_navy))
            .setContentTitle("CRM Junso")
            .setContentText("Pesan baru di $count percakapan")
            .setSubText("Pesan NOT")
            .setStyle(inbox)
            .setNumber(count)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, CHANNEL_ID, "Pesan baru di $count percakapan"))
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, SUMMARY_ID, "$BASE_URL/tasks"))
        post(context, SUMMARY_ID, builder)
    }

    private fun findActiveNotification(context: Context, notificationId: Int): android.app.Notification? {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.activeNotifications.firstOrNull { it.id == notificationId }?.notification
        } catch (_: Throwable) {
            null
        }
    }

    private fun activeRoomNotifications(context: Context): List<android.app.Notification> {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.activeNotifications
                .filter { it.id in ROOM_ID_BASE until NEW_ROOM_ID_BASE }
                .sortedByDescending { it.postTime }
                .map { it.notification }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun activeRoomNotificationCount(context: Context): Int = activeRoomNotifications(context).size

    private fun showNotification(
        context: Context,
        notificationId: Int,
        title: String,
        body: String,
        targetUrl: String,
        channelId: String = CHANNEL_ID,
        group: String = GROUP_KEY,
        subText: String? = null,
        avatarName: String? = null,
        color: Int? = null,
        pattern: LongArray = VIBRATE_MESSAGE,
        category: String? = null,
        silent: Boolean = false,
        lockScreenText: String = "Ada kabar baru di CRM Junso",
        actions: List<NotificationCompat.Action> = emptyList()
    ) {
        if (!canNotify(context)) return

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(color ?: ContextCompat.getColor(context, R.color.junso_navy))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicVersion(context, channelId, lockScreenText))
            .setGroup(group)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, notificationId, targetUrl))
        subText?.let { builder.setSubText(it) }
        avatarName?.let { builder.setLargeIcon(avatar(it)) }
        category?.let { builder.setCategory(it) }
        actions.forEach { builder.addAction(it) }
        applyAlert(builder, pattern)
        if (silent) builder.setSilent(true)
        post(context, notificationId, builder)
    }

    private fun post(context: Context, notificationId: Int, builder: NotificationCompat.Builder) {
        if (!canNotify(context)) return
        when (muteMode(context)) {
            MUTE_OFF -> return
            MUTE_SILENT -> builder.setSilent(true)
        }
        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (_: SecurityException) {
            // Izin notifikasi dicabut di tengah jalan.
        }
    }

    private fun currentCookie(): String? = try {
        CookieManager.getInstance().getCookie(BASE_URL)
    } catch (_: Throwable) {
        null
    }

    /**
     * Kirim formulir ke CRM memakai sesi login aplikasi, untuk tombol Balas dan Tandai dibaca.
     * Token keamanan diambil dari cookie XSRF-TOKEN, cara yang sama seperti website.
     * Mengembalikan true bila server menerimanya.
     */
    fun postForm(path: String, fields: Map<String, String>): Boolean {
        val cookie = currentCookie()
        if (cookie.isNullOrBlank()) return false
        val xsrf = cookie.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("XSRF-TOKEN=") }
            ?.substringAfter('=')
            ?.let { URLDecoder.decode(it, "UTF-8") }
            ?: return false

        val form = fields.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$BASE_URL$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                setRequestProperty("Cookie", cookie)
                setRequestProperty("X-XSRF-TOKEN", xsrf)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Requested-With", "XMLHttpRequest")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("Referer", "$BASE_URL/tasks")
                setRequestProperty("User-Agent", "JunsoNotAndroid/${BuildConfig.VERSION_NAME}")
            }
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            saveResponseCookies(conn)
            // Tandai dibaca membalas dengan alihan ke halaman sebelumnya; itu juga berarti berhasil.
            code in 200..299 || code == HttpURLConnection.HTTP_MOVED_TEMP || code == HttpURLConnection.HTTP_SEE_OTHER
        } catch (_: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    fun newClientKey(): String = "hp-" + UUID.randomUUID().toString()

    /**
     * Simpan cookie balasan server ke penyimpanan cookie aplikasi.
     * Tanpa ini, setelah sesi 2 jam habis setiap cek latar belakang masuk ulang lewat "ingat saya"
     * dan membuat satu sesi baru di server setiap kali. Dengan ini satu HP cukup memakai satu sesi.
     */
    private fun saveResponseCookies(conn: HttpURLConnection) {
        try {
            val manager = CookieManager.getInstance()
            var saved = false
            for ((name, values) in conn.headerFields) {
                if (name == null || !name.equals("Set-Cookie", ignoreCase = true)) continue
                for (value in values) {
                    if (value.isNotBlank()) {
                        manager.setCookie(BASE_URL, value)
                        saved = true
                    }
                }
            }
            if (saved) manager.flush()
        } catch (_: Throwable) {
            // Gagal menyimpan cookie tidak boleh menghentikan cek notifikasi.
        }
    }

    internal fun fetchJson(urlString: String, cookie: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = false
                setRequestProperty("Cookie", cookie)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Requested-With", "XMLHttpRequest")
                setRequestProperty("User-Agent", "JunsoNotAndroid/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }
            saveResponseCookies(conn)
            val text = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            JSONObject(text)
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
