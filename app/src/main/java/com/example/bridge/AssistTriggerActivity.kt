package com.example.bridge

import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import com.example.data.MuseBridgePreferences
import com.example.data.TargetAssistant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Handles Digital Assistant / Voice Command hardware button triggers when the user long-presses
 * the glasses' Action button or temple touchpad, and also acts as a lock-screen wake trampoline
 * when waking the display to launch Meta Muse or Google Gemini Live.
 */
class AssistTriggerActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenWake()

        val action = intent?.action
        val extraTarget = intent?.getStringExtra(EXTRA_TARGET_ASSISTANT)?.let { TargetAssistant.fromId(it) }
        if (action == ACTION_WAKE_AND_LAUNCH_MUSE && intent?.hasExtra(EXTRA_AUTO_UNLOCK_AND_RELOCK) == true) {
            val autoUnlock = intent.getBooleanExtra(EXTRA_AUTO_UNLOCK_AND_RELOCK, false)
            if (!autoUnlock) {
                requestUnlockIfNeeded()
            }
            MuseTriggerController.launchTargetAssistantApp(
                applicationContext,
                extraTarget ?: TargetAssistant.MUSE
            )
            finish()
            return
        }

        scope.launch {
            val settings = MuseBridgePreferences(applicationContext).settingsFlow.first()
            val target = extraTarget ?: settings.keywordRelayAction.toTargetAssistant()

            if (target == null) {
                BridgeRuntimeState.addLog(
                    title = "Tap & Hold Unmapped",
                    detail = "Slot 4 (Tap & Hold) is set to None in Settings",
                    severity = LogSeverity.INFO
                )
            } else if (action == ACTION_WAKE_AND_LAUNCH_MUSE) {
                if (!settings.autoUnlockAndRelock && target != TargetAssistant.MEETING_NOTES) {
                    requestUnlockIfNeeded()
                }
                MuseTriggerController.launchTargetAssistantApp(applicationContext, target)
            } else {
                if (!settings.autoUnlockAndRelock && target != TargetAssistant.MEETING_NOTES) {
                    requestUnlockIfNeeded()
                }
                MuseTriggerController.handleTrigger(
                    context = applicationContext,
                    source = TriggerSource.VOICE_ASSIST_INTENT,
                    settings = settings,
                    targetAssistant = target
                )
            }
            finish()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun configureLockScreenWake() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    private fun requestUnlockIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val keyguardManager = getSystemService(KeyguardManager::class.java)
            if (keyguardManager?.isKeyguardLocked == true) {
                runCatching {
                    keyguardManager.requestDismissKeyguard(this, null)
                }
            }
        }
    }

    companion object {
        const val ACTION_WAKE_AND_LAUNCH_MUSE = "com.example.bridge.action.WAKE_AND_LAUNCH_MUSE"
        const val EXTRA_AUTO_UNLOCK_AND_RELOCK = "com.example.bridge.extra.AUTO_UNLOCK_AND_RELOCK"
        const val EXTRA_TARGET_ASSISTANT = "com.example.bridge.extra.TARGET_ASSISTANT"
    }
}
