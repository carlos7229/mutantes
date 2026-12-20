package com.vozagent.app.data.executor

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.DeviceActionExecutor
import com.vozagent.app.domain.model.ActionExecutionResult
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.VolumeDirection
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Non-root executor combining Android System Intents, AudioManager, CameraManager,
 * fuzzy PackageManager app discovery, and [AccessibilityGateway].
 */
class AndroidDeviceActionExecutor(
    private val context: Context,
    private val accessibilityGateway: AccessibilityGateway
) : DeviceActionExecutor {

    private var flashlightOn: Boolean = false

    override suspend fun execute(action: AgentAction): ActionExecutionResult = when (action) {
        is AgentAction.GlobalNavigation ->
            accessibilityGateway.performGlobalNavigation(action.action)

        is AgentAction.ClickElement ->
            accessibilityGateway.clickElementVerified(action.query, action.longClick)

        is AgentAction.TypeText ->
            accessibilityGateway.typeTextInFocusedField(action.text, action.submit)

        is AgentAction.SearchInApp ->
            accessibilityGateway.searchInCurrentApp(action.query, action.openMatch)

        is AgentAction.SelectDisambiguatedOption ->
            accessibilityGateway.clickOccurrenceVerified(action.targetLabel, action.occurrenceIndex)

        is AgentAction.WaitForUi -> waitForUiTransition(action.durationMs)

        is AgentAction.Scroll ->
            accessibilityGateway.performScroll(action.direction)

        AgentAction.ReadScreen ->
            accessibilityGateway.readScreenSummary()

        is AgentAction.OpenApp -> openInstalledApp(action.appQuery)
        is AgentAction.AdjustVolume -> adjustVolume(action.direction)
        is AgentAction.SetAlarm -> setAlarm(action.hour, action.minute, action.label)
        is AgentAction.SetTimer -> setTimer(action.seconds, action.label)
        is AgentAction.ToggleFlashlight -> toggleFlashlight(action.enabled)
        is AgentAction.WebSearch -> performWebSearch(action.query)
        is AgentAction.DialNumber -> openDialer(action.query)

        AgentAction.EndConversationSession,
        AgentAction.PauseListening,
        AgentAction.StopAgent,
        AgentAction.RepeatLast,
        AgentAction.ShowHelp,
        is AgentAction.SpeakResponse,
        is AgentAction.AskUser,
        is AgentAction.LearnAlias,
        is AgentAction.LearnRoutine -> ActionExecutionResult(true, "Listo.")
    }

    private suspend fun waitForUiTransition(maxDurationMs: Long): ActionExecutionResult {
        val initialPkg = accessibilityGateway.currentPackageName()
        val deadline = System.currentTimeMillis() + maxDurationMs.coerceIn(300L, 5000L)
        while (System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(200L)
            val currentPkg = accessibilityGateway.currentPackageName()
            if (initialPkg != null && currentPkg != null && currentPkg != initialPkg) {
                // Window switched to the new app — allow brief UI settle
                kotlinx.coroutines.delay(550L)
                break
            }
        }
        return ActionExecutionResult(true, "")
    }

    private suspend fun openInstalledApp(rawQuery: String): ActionExecutionResult =
        withContext(Dispatchers.IO) {
            val normQuery = SpanishTextNormalizer.normalize(rawQuery)

            // Quick shortcuts for common Android system screens
            when (normQuery) {
                "ajustes", "configuracion", "settings" -> {
                    launchIntent(Intent(Settings.ACTION_SETTINGS))
                    return@withContext ActionExecutionResult(true, "Abriendo Ajustes.")
                }

                "wifi", "wi fi", "redes" -> {
                    launchIntent(Intent(Settings.ACTION_WIFI_SETTINGS))
                    return@withContext ActionExecutionResult(true, "Abriendo ajustes de Wi-Fi.")
                }

                "bluetooth" -> {
                    launchIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    return@withContext ActionExecutionResult(true, "Abriendo ajustes de Bluetooth.")
                }
            }

            val pm = context.packageManager

            // Direct package-name launch (used when returning to a target app after disambiguation)
            if (rawQuery.contains('.') && !rawQuery.contains(' ')) {
                val directIntent = pm.getLaunchIntentForPackage(rawQuery.trim())
                if (directIntent != null) {
                    launchIntent(directIntent)
                    return@withContext ActionExecutionResult(true, "Volviendo a la aplicación.")
                }
            }

            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }

            val bestMatch = apps.mapNotNull { info ->
                val label = info.loadLabel(pm)?.toString().orEmpty()
                val normLabel = SpanishTextNormalizer.normalize(label)
                if (normLabel.isBlank()) return@mapNotNull null

                val score = when {
                    normLabel == normQuery -> 1.0
                    normLabel.startsWith(normQuery) -> 0.92
                    normLabel.contains(normQuery) -> 0.85
                    else -> SpanishTextNormalizer.similarity(normLabel, normQuery)
                }
                if (score >= 0.62) Triple(info.activityInfo.packageName, label, score) else null
            }.maxByOrNull { it.third }

            if (bestMatch == null) {
                return@withContext ActionExecutionResult(
                    false,
                    "No encontré ninguna aplicación instalada parecida a \"$rawQuery\"."
                )
            }

            val launchIntent = pm.getLaunchIntentForPackage(bestMatch.first)
                ?: return@withContext ActionExecutionResult(false, "No pude abrir ${bestMatch.second}.")

            val previousPkg = accessibilityGateway.currentPackageName()
            val launched = launchIntent(launchIntent)
            if (!launched) {
                return@withContext ActionExecutionResult(false, "Falló al abrir ${bestMatch.second}.")
            }

            // Wait briefly for the target app to reach foreground so follow-up screen analysis sees the new app
            if (accessibilityGateway.isConnected.value && previousPkg != bestMatch.first) {
                var switched = false
                repeat(5) {
                    kotlinx.coroutines.delay(150L)
                    val nowPkg = accessibilityGateway.currentPackageName()
                    if (nowPkg != null && nowPkg != previousPkg) {
                        switched = true
                        return@repeat
                    }
                }
                if (!switched && previousPkg == context.packageName) {
                    return@withContext ActionExecutionResult(
                        success = false,
                        spokenFeedback = "Intenté abrir ${bestMatch.second}, pero Android no cambió la pantalla. " +
                            "Verifica que VozAgent tenga permiso de inicio en segundo plano o ábrela manualmente."
                    )
                }
            }

            ActionExecutionResult(true, "Abrí ${bestMatch.second}.")
        }

    private fun adjustVolume(direction: VolumeDirection): ActionExecutionResult {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return runCatching {
            when (direction) {
                VolumeDirection.UP -> {
                    audioManager.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_RAISE,
                        AudioManager.FLAG_SHOW_UI
                    )
                    ActionExecutionResult(true, "Subiendo volumen.")
                }

                VolumeDirection.DOWN -> {
                    audioManager.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI
                    )
                    ActionExecutionResult(true, "Bajando volumen.")
                }

                VolumeDirection.MUTE -> {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                    ActionExecutionResult(true, "Volumen silenciado.")
                }

                VolumeDirection.MAX -> {
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, AudioManager.FLAG_SHOW_UI)
                    ActionExecutionResult(true, "Volumen al máximo.")
                }
            }
        }.getOrElse {
            ActionExecutionResult(false, "No pude modificar el volumen.")
        }
    }

    private fun setAlarm(hour: Int, minute: Int, label: String?): ActionExecutionResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            if (!label.isNullOrBlank()) {
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
            }
        }
        val ok = launchIntent(intent)
        val formatted = "%02d:%02d".format(hour, minute)
        return if (ok) {
            ActionExecutionResult(true, "Alarma configurada a las $formatted.")
        } else {
            ActionExecutionResult(false, "No encontré una app de reloj compatible para crear la alarma.")
        }
    }

    private fun setTimer(seconds: Int, label: String?): ActionExecutionResult {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            if (!label.isNullOrBlank()) {
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
            }
        }
        val ok = launchIntent(intent)
        return if (ok) {
            ActionExecutionResult(true, "Temporizador iniciado.")
        } else {
            ActionExecutionResult(false, "No encontré una app de reloj para el temporizador.")
        }
    }

    private fun toggleFlashlight(enabled: Boolean?): ActionExecutionResult {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return runCatching {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ActionExecutionResult(false, "Este dispositivo no tiene flash disponible.")

            val nextState = enabled ?: !flashlightOn
            cameraManager.setTorchMode(cameraId, nextState)
            flashlightOn = nextState
            ActionExecutionResult(
                true,
                if (nextState) "Linterna encendida." else "Linterna apagada."
            )
        }.getOrElse {
            ActionExecutionResult(false, "No pude controlar la linterna.")
        }
    }

    private fun performWebSearch(query: String): ActionExecutionResult {
        val searchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, query)
        }
        val ok = launchIntent(searchIntent) || launchIntent(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}")
            )
        )
        return if (ok) {
            ActionExecutionResult(true, "Buscando «$query» en Google.")
        } else {
            ActionExecutionResult(false, "No encontré un navegador disponible para buscar «$query».")
        }
    }

    private fun openDialer(rawTarget: String): ActionExecutionResult {
        val digits = rawTarget.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        val uri = if (digits.isNotBlank()) Uri.parse("tel:$digits") else Uri.parse("tel:")
        val ok = launchIntent(Intent(Intent.ACTION_DIAL, uri))
        return if (ok) {
            ActionExecutionResult(true, "Abriendo marcador para $rawTarget.")
        } else {
            ActionExecutionResult(false, "No pude abrir la aplicación de teléfono.")
        }
    }

    private fun launchIntent(intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (com.vozagent.app.service.AccessibilityBridge.launchActivityViaAccessibility(intent)) {
            return true
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
