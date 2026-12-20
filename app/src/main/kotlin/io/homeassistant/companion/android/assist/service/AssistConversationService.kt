package io.homeassistant.companion.android.assist.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.homeassistant.companion.android.R
import io.homeassistant.companion.android.common.R as commonR
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * User-visible lifetime for an explicitly invoked voice conversation. Never
 * launched by a background timer, receiver, or a retry. The OS grants or denies
 * microphone foreground-service access; the activity owns audio capture.
 */
class AssistConversationService : Service() {

    enum class Status { STARTING, RUNNING, STOP_REQUESTED }
    data class Session(val token: String, val status: Status)

    private val handler = Handler(Looper.getMainLooper())
    private var token: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedToken = intent?.getStringExtra(EXTRA_TOKEN)
        if (intent?.action == ACTION_STOP) {
            if (requestedToken != null && token == requestedToken) {
                mutableSession.value = Session(requestedToken, Status.STOP_REQUESTED)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val request = mutableSession.value
        if (requestedToken == null || request == null || request.token != requestedToken) {
            stopSelf()
            return START_NOT_STICKY
        }
        token = requestedToken
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.bt_conversation_title),
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            }
            val stopIntent = Intent(this, AssistConversationService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_TOKEN, requestedToken)
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(commonR.drawable.ic_stat_ic_notification)
                .setContentTitle(getString(R.string.bt_conversation_title))
                .setContentText(getString(R.string.bt_conversation_running))
                .setOngoing(true)
                .addAction(
                    0,
                    getString(R.string.bt_conversation_stop),
                    PendingIntent.getService(
                        this, 0, stopIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
                .build()
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                },
            )
            if (request.status == Status.STOP_REQUESTED) {
                stopSelf()
            } else {
                mutableSession.value = Session(requestedToken, Status.RUNNING)
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({ stopSelf() }, MAX_SESSION_MS)
            }
        } catch (e: RuntimeException) {
            Timber.w(e, "Assist foreground microphone session not permitted")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (mutableSession.value?.token == token) mutableSession.value = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "assist_bt_conversation"
        private const val NOTIFICATION_ID = 9002
        private const val EXTRA_TOKEN = "session_token"
        private const val ACTION_STOP = "io.homeassistant.companion.android.STOP_BT_CONVERSATION"
        private const val MAX_SESSION_MS = 180_000L
        private val mutableSession = MutableStateFlow<Session?>(null)
        val session = mutableSession.asStateFlow()

        fun request(context: Context, token: String): Boolean {
            val current = mutableSession.value
            if (current != null) return current.token == token && current.status != Status.STOP_REQUESTED
            mutableSession.value = Session(token, Status.STARTING)
            return try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AssistConversationService::class.java).putExtra(EXTRA_TOKEN, token),
                )
                true
            } catch (e: RuntimeException) {
                Timber.w(e, "Assist cannot start foreground microphone service")
                mutableSession.value = null
                false
            }
        }

        fun isRequested(token: String): Boolean =
            mutableSession.value?.let { it.token == token && it.status != Status.STOP_REQUESTED } == true

        fun stop(context: Context, token: String) {
            val current = mutableSession.value ?: return
            if (current.token != token) return
            // A pending foreground start must promote itself before stopping.
            mutableSession.value = current.copy(status = Status.STOP_REQUESTED)
            if (current.status == Status.RUNNING) {
                context.stopService(Intent(context, AssistConversationService::class.java))
            }
        }
    }
}
