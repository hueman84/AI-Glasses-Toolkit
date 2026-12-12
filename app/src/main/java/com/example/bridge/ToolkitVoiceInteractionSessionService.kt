package com.example.bridge

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.example.data.MuseBridgePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Session service paired with [ToolkitVoiceInteractionService].
 * When Android invokes the Default Digital Assistant (e.g., Ray-Ban Meta Tap & Hold),
 * this session immediately dispatches the user's configured Slot 4 action and closes
 * its invisible overlay cleanly.
 */
class ToolkitVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return ToolkitVoiceInteractionSession(this)
    }
}

private class ToolkitVoiceInteractionSession(
    context: Context
) : VoiceInteractionSession(context) {

    private var sessionScope: CoroutineScope? = null

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        sessionScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        sessionScope = scope

        scope.launch {
            runCatching {
                val appCtx = context.applicationContext
                val settings = MuseBridgePreferences(appCtx).settingsFlow.first()
                val target = settings.keywordRelayAction.toTargetAssistant()
                if (target == null) {
                    BridgeRuntimeState.addLog(
                        title = "Tap & Hold Unmapped",
                        detail = "Slot 4 (Tap & Hold) is set to None in Settings",
                        severity = LogSeverity.INFO
                    )
                } else {
                    BridgeRuntimeState.addLog(
                        title = "Default Assistant Hold Fired",
                        detail = "VoiceInteractionSession → ${target.displayName}",
                        severity = LogSeverity.SUCCESS
                    )
                    MuseTriggerController.handleTrigger(
                        context = appCtx,
                        source = TriggerSource.VOICE_ASSIST_INTENT,
                        settings = settings,
                        targetAssistant = target
                    )
                }
            }
            runCatching { hide() }
            runCatching { finish() }
        }
    }

    override fun onHide() {
        sessionScope?.cancel()
        sessionScope = null
        super.onHide()
    }

    override fun onDestroy() {
        sessionScope?.cancel()
        sessionScope = null
        super.onDestroy()
    }
}
