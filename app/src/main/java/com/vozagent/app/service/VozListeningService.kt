package com.vozagent.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.vozagent.app.MainActivity
import com.vozagent.app.R
import com.vozagent.app.VozAgentApplication
import com.vozagent.app.domain.model.AgentState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android 14/15 compliant microphone ForegroundService keeping the local Vosk engine alive
 * while the user navigates across other apps.
 */
class VozListeningService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var floatingOverlay: FloatingAssistantOverlay? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        floatingOverlay = FloatingAssistantOverlay(
            context = this,
            onTapOrb = {
                val app = application as VozAgentApplication
                app.container.orchestrator.triggerManualCommandWindow()
            }
        )
        observeAgentState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as VozAgentApplication
        val container = app.container

        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    container.orchestrator.stopVoiceSession()
                    floatingOverlay?.hide()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_TRIGGER_LISTEN -> {
                container.orchestrator.triggerManualCommandWindow()
                return START_STICKY
            }

            else -> {
                promoteToForeground("Iniciando motor local Vosk...")
                serviceScope.launch {
                    val modelDir = container.modelManager.findInstalledModelDir()
                    if (modelDir == null) {
                        updateNotification("Modelo Vosk no instalado. Abre VozAgent para configurarlo.")
                        stopSelf()
                        return@launch
                    }

                    val result = container.orchestrator.startVoiceSession(modelDir)
                    if (result.isFailure) {
                        updateNotification(
                            result.exceptionOrNull()?.message ?: "Error al iniciar escucha local"
                        )
                        stopSelf()
                    } else if (container.settingsRepository.settings.value.floatingOverlayEnabled) {
                        floatingOverlay?.show()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        floatingOverlay?.hide()
        val app = application as VozAgentApplication
        app.container.applicationScope.launch {
            app.container.orchestrator.stopVoiceSession()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeAgentState() {
        val app = application as VozAgentApplication
        val container = app.container

        serviceScope.launch {
            container.orchestrator.runtime.collect { snapshot ->
                val text = when (val st = snapshot.state) {
                    AgentState.Idle -> "En espera"
                    is AgentState.LoadingModel -> st.message
                    is AgentState.WaitingForWakeWord -> "Esperando \"${st.wakeWord}\" (100% local)"
                    is AgentState.ListeningCommand ->
                        if (st.partialText.isBlank()) "Escuchando comando..." else "«${st.partialText}»"
                    is AgentState.Processing -> "Interpretando: ${st.utterance}"
                    is AgentState.Executing -> "Ejecutando: ${st.actionSummary}"
                    is AgentState.Error -> "Error: ${st.message}"
                }
                if (snapshot.isServiceRunning) {
                    updateNotification(text)
                    if (container.settingsRepository.settings.value.floatingOverlayEnabled) {
                        floatingOverlay?.show()
                        floatingOverlay?.updateState(snapshot.state)
                    } else {
                        floatingOverlay?.hide()
                    }
                }
            }
        }
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification(statusText)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val listenNowIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VozListeningService::class.java).apply { action = ACTION_TRIGGER_LISTEN },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, VozListeningService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("VozAgent activo")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Escuchar ahora", listenNowIntent)
            .addAction(0, "Detener", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.vozagent.app.action.START"
        const val ACTION_STOP = "com.vozagent.app.action.STOP"
        const val ACTION_TRIGGER_LISTEN = "com.vozagent.app.action.TRIGGER_LISTEN"

        private const val CHANNEL_ID = "voz_agent_listening_channel"
        private const val NOTIFICATION_ID = 4102

        fun start(context: Context) {
            val intent = Intent(context, VozListeningService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VozListeningService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
