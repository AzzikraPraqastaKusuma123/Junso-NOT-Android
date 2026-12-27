package id.junso.notapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/**
 * Tombol di notifikasi, tanpa membuka aplikasi:
 * - Balas: balasan dikirim ke ruang NOT itu atas nama akun yang login di HP ini.
 * - Tandai dibaca: ruang NOT ditandai dibaca di server, jadi angka belum dibaca di website ikut hilang.
 * - Tandai semua dibaca: semua kabar di lonceng CRM ditandai dibaca.
 * - Bot Grup WA: balas ke grup sebagai Admin, tandai dibaca, atau setujui grup baru.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        val roomId = intent.getLongExtra(EXTRA_ROOM_ID, 0L)
        val sessionId = intent.getLongExtra(EXTRA_SESSION_ID, 0L)
        val reply = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(NotificationHelper.KEY_REPLY_TEXT)
            ?.toString()
            ?.trim()
            .orEmpty()

        when (intent.action) {
            ACTION_READ_ROOM -> if (roomId > 0L) NotificationHelper.cancelRoom(appCtx, roomId)
            ACTION_READ_ACTIVITY -> NotificationHelper.cancelAllActivity(appCtx)
            ACTION_REPLY -> if (roomId <= 0L || reply.isEmpty()) return
            ACTION_WA_REPLY -> if (sessionId <= 0L || reply.isEmpty()) return
            ACTION_WA_READ -> if (sessionId > 0L) NotificationHelper.cancelWaGroup(appCtx, sessionId) else return
            ACTION_WA_APPROVE -> if (sessionId <= 0L) return
            else -> return
        }

        // Owner dan Karyawan: /tasks/ID. Administrator: /update-tim/rooms/ID.
        val roomPath = NotificationHelper.roomPath(appCtx, roomId)
        val pending = goAsync()
        Thread {
            try {
                when (intent.action) {
                    ACTION_READ_ROOM -> NotificationHelper.postForm("$roomPath/read", emptyMap())
                    ACTION_READ_ACTIVITY -> NotificationHelper.postForm("/activity/read", emptyMap())
                    ACTION_REPLY -> {
                        val sent = NotificationHelper.postForm(
                            "$roomPath/messages",
                            mapOf("message" to reply.take(2000), "client_key" to NotificationHelper.newClientKey())
                        )
                        if (sent) NotificationHelper.postForm("$roomPath/read", emptyMap())
                        NotificationHelper.showReplyResult(appCtx, roomId, reply, sent)
                    }
                    ACTION_WA_REPLY -> {
                        val sent = NotificationHelper.postForm("/admin/wa-groups/$sessionId/reply", mapOf("body" to reply.take(2000)))
                        if (sent) NotificationHelper.postForm("/admin/wa-groups/$sessionId/read", emptyMap())
                        NotificationHelper.showWaReplyResult(appCtx, sessionId, reply, sent)
                    }
                    ACTION_WA_READ -> NotificationHelper.postForm("/admin/wa-groups/$sessionId/read", emptyMap())
                    ACTION_WA_APPROVE -> {
                        val ok = NotificationHelper.postForm(
                            "/admin/wa-groups/$sessionId",
                            mapOf("_method" to "PATCH", "is_allowed" to "1")
                        )
                        NotificationHelper.showWaApproveResult(appCtx, sessionId, ok)
                    }
                }
            } catch (_: Throwable) {
                when (intent.action) {
                    ACTION_REPLY -> NotificationHelper.showReplyResult(appCtx, roomId, reply, false)
                    ACTION_WA_REPLY -> NotificationHelper.showWaReplyResult(appCtx, sessionId, reply, false)
                    ACTION_WA_APPROVE -> NotificationHelper.showWaApproveResult(appCtx, sessionId, false)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION_REPLY = "id.junso.notapp.action.REPLY"
        const val ACTION_READ_ROOM = "id.junso.notapp.action.READ_ROOM"
        const val ACTION_READ_ACTIVITY = "id.junso.notapp.action.READ_ACTIVITY"
        const val ACTION_WA_REPLY = "id.junso.notapp.action.WA_REPLY"
        const val ACTION_WA_READ = "id.junso.notapp.action.WA_READ"
        const val ACTION_WA_APPROVE = "id.junso.notapp.action.WA_APPROVE"
        const val EXTRA_ROOM_ID = "room_id"
        const val EXTRA_SESSION_ID = "session_id"
    }
}
