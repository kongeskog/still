package com.kongeskog.still.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File

/**
 * Keeps the process, and with it the socket to Signal, alive in the background. There is
 * no push service on this phone, so an open connection is the only way to hear of a message.
 */
class ConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.createChannels(this)
        startForeground(Notifier.CONNECTION_ID, Notifier.connection(this, getString(R.string.connecting)))
        val client = SignalClient.get(this)
        registerNetworkWatcher(client)
        scope.launch {
            val linked = try {
                client.load()
            } catch (t: Throwable) {
                Log.e("StillService", "Could not open Still store: ${t.javaClass.simpleName}")
                false
            }
            if (!linked) {
                stopSelf()
                return@launch
            }
            // One update per state change; during a call, promote the foreground notification
            // to CallStyle.forOngoingCall (required on Android 12+ for ongoing call controls).
            combine(client.connection, client.call) { conn, call -> conn to call }
                .distinctUntilChanged { a, b ->
                    a.first == b.first &&
                        a.second.phase == b.second.phase &&
                        a.second.name == b.second.name &&
                        a.second.connectedAt == b.second.connectedAt
                }
                .collect { (conn, call) ->
                    updateForegroundNotification(conn, call)
                }
        }
    }

    private fun updateForegroundNotification(conn: String, call: CallState) {
        val activeCall = call.phase != CallPhase.Idle && call.phase != CallPhase.Incoming
        if (activeCall) {
            Notifier.cancelCall(this)
            try {
                startForeground(Notifier.CONNECTION_ID, Notifier.ongoingCall(this, call))
            } catch (t: Throwable) {
                Log.w("StillService", "Could not promote ongoing call notification: ${t.javaClass.simpleName}")
                getSystemService(NotificationManager::class.java).notify(Notifier.CONNECTION_ID, Notifier.connection(this, SignalClient.get(this).connectionText(conn)))
            }
        } else {
            val notif = Notifier.connection(this, SignalClient.get(this).connectionText(conn))
            try {
                startForeground(Notifier.CONNECTION_ID, notif)
            } catch (_: Throwable) {
                getSystemService(NotificationManager::class.java).notify(Notifier.CONNECTION_ID, notif)
            }
        }
    }

    private fun registerNetworkWatcher(client: SignalClient) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var seenFirst = false
            override fun onAvailable(network: Network) {
                if (seenFirst) client.notifyNetworkChanged() else seenFirst = true
            }
            override fun onLost(network: Network) {
                client.notifyNetworkChanged()
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (t: Throwable) {
            Log.w("StillService", "Could not register network callback: ${t.javaClass.simpleName}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Called again when a call is answered from the screen: only a service put in the
        // foreground while the app is visible may keep the microphone once the screen is off.
        val client = SignalClient.get(this)
        updateForegroundNotification(client.connection.value, client.call.value)
        return START_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        runCatching { File(cacheDir, "open").deleteRecursively() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** Safe to call repeatedly. On Android 12 it must be called from the foreground or from boot. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ConnectionService::class.java))
            } catch (e: Exception) {
                Log.w("StillService", "Could not start the connection service: ${e.javaClass.simpleName}")
            }
        }
    }
}

/** Restarts the connection after a reboot or an app update. Starting does nothing if no account is linked. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        ConnectionService.start(context)
    }
}

/** Handles Hang Up / Decline actions tapped on Still's call notifications. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_HANG_UP, ACTION_DECLINE -> SignalClient.get(context).endCall()
        }
    }

    companion object {
        const val ACTION_HANG_UP = "com.kongeskog.still.action.HANG_UP"
        const val ACTION_DECLINE = "com.kongeskog.still.action.DECLINE"
    }
}

internal object Notifier {
    const val CONNECTION_ID = 1
    private const val CONNECTION_CHANNEL = "connection"
    private const val MESSAGE_CHANNEL = "messages"
    private const val ONGOING_CALL_CHANNEL = "ongoing_calls"
    const val EXTRA_THREAD = "thread"
    const val EXTRA_SHOW_CALL = "show_call"
    const val EXTRA_ANSWER_CALL = "answer_call"
    /** Thread notifications use the thread id, offset past the fixed ids. */
    private const val THREAD_ID_BASE = 1000
    private const val REQ_SHOW_CALL = 2001
    private const val REQ_ANSWER_CALL = 2002
    private const val REQ_HANG_UP = 2003
    private const val REQ_DECLINE = 2004

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CONNECTION_CHANNEL, context.getString(R.string.channel_connection), NotificationManager.IMPORTANCE_MIN).apply {
                description = context.getString(R.string.channel_connection_description)
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(NotificationChannel(MESSAGE_CHANNEL, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(
            NotificationChannel(ONGOING_CALL_CHANNEL, context.getString(R.string.channel_ongoing_calls), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    }

    fun connection(context: Context, state: String): Notification =
        Notification.Builder(context, CONNECTION_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_still)
            .setContentTitle("Still")
            .setContentText(state)
            .setOngoing(true)
            .setContentIntent(open(context, null))
            .build()

    /**
     * MessagingStyle, so the lock-screen line from the Signal Lock app can read the
     * conversation title and message the same way it reads Signal's.
     */
    fun message(context: Context, threadId: Long, title: String, sender: String, isGroup: Boolean, body: String, time: Long) {
        createChannels(context)
        val person = Person.Builder().setName(sender).build()
        val style = Notification.MessagingStyle(Person.Builder().setName(context.getString(R.string.label_you)).build())
            .setGroupConversation(isGroup)
            .addMessage(body, time, person)
        if (isGroup) style.setConversationTitle(title)
        val notification = Notification.Builder(context, MESSAGE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_still)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setWhen(time)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open(context, threadId))
            .build()
        context.getSystemService(NotificationManager::class.java).notify(THREAD_ID_BASE + threadId.toInt(), notification)
    }

    private const val CALL_CHANNEL = "calls"
    private const val CALL_ID = 2

    /** Rings through the lock screen: the notification opens the call screen full-screen. */
    fun incomingCall(context: Context, threadId: Long, name: String, isGroup: Boolean = false) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CALL_CHANNEL, context.getString(R.string.channel_calls), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        val fullScreen = openCall(context, answer = false)
        val answerIntent = openCall(context, answer = true)
        val declineIntent = callAction(context, CallActionReceiver.ACTION_DECLINE, REQ_DECLINE)
        val caller = Person.Builder().setName(name.ifBlank { "Signal" }).setImportant(true).build()
        val incomingText = context.getString(if (isGroup) R.string.incoming_group_call else R.string.incoming_call)
        val builder = Notification.Builder(context, CALL_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_still)
            .setContentTitle(name)
            .setContentText(incomingText)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(fullScreen)
            .setFullScreenIntent(fullScreen, true)
        if (answerIntent != null) {
            builder.setStyle(Notification.CallStyle.forIncomingCall(caller, declineIntent, answerIntent))
        }
        manager.notify(CALL_ID, builder.build())
    }

    /** Ongoing CallStyle notification attached to [ConnectionService] while a voice call runs. */
    fun ongoingCall(context: Context, call: CallState): Notification {
        createChannels(context)
        val caller = Person.Builder().setName(call.name.ifBlank { "Signal" }).setImportant(true).build()
        val hangUpIntent = callAction(context, CallActionReceiver.ACTION_HANG_UP, REQ_HANG_UP)
        val statusText = when (call.phase) {
            CallPhase.Calling -> context.getString(R.string.call_calling)
            CallPhase.Ringing -> context.getString(R.string.call_ringing)
            CallPhase.Connecting -> context.getString(R.string.call_connecting)
            CallPhase.WaitingApproval -> context.getString(R.string.call_waiting_approval)
            else -> context.getString(R.string.ongoing_call)
        }
        val builder = Notification.Builder(context, ONGOING_CALL_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_still)
            .setContentTitle(call.name.ifBlank { "Signal" })
            .setContentText(statusText)
            .setCategory(Notification.CATEGORY_CALL)
            .setStyle(Notification.CallStyle.forOngoingCall(caller, hangUpIntent))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openCall(context, answer = false))
        val connectedAt = call.connectedAt
        if (connectedAt != null) {
            builder.setWhen(connectedAt).setShowWhen(true).setUsesChronometer(true)
        }
        return builder.build()
    }

    fun cancelCall(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(CALL_ID)

    fun cancel(context: Context, threadId: Long) =
        context.getSystemService(NotificationManager::class.java).cancel(THREAD_ID_BASE + threadId.toInt())

    private fun openCall(context: Context, answer: Boolean): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        intent.putExtra(EXTRA_SHOW_CALL, true)
        if (answer) intent.putExtra(EXTRA_ANSWER_CALL, true)
        return PendingIntent.getActivity(
            context, if (answer) REQ_ANSWER_CALL else REQ_SHOW_CALL, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun callAction(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, CallActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun open(context: Context, threadId: Long?): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        if (threadId != null) intent.putExtra(EXTRA_THREAD, threadId)
        return PendingIntent.getActivity(
            context, threadId?.toInt() ?: 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
