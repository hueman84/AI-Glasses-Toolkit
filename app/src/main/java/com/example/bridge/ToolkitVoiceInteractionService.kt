package com.example.bridge

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionService

/**
 * Registers AI Glasses Toolkit as a valid Android Default Digital Assistant so that
 * Ray-Ban Meta Tap & Hold (Bluetooth HFP voice assist / system assist gesture) can
 * route directly into Slot 4 even when the screen is locked.
 */
class ToolkitVoiceInteractionService : VoiceInteractionService() {

    override fun onLaunchVoiceAssistFromKeyguard() {
        super.onLaunchVoiceAssistFromKeyguard()
        runCatching {
            showSession(Bundle(), 0)
        }
    }

    companion object {
        fun isDefaultAssistant(context: Context): Boolean {
            val activeViaApi = runCatching {
                isActiveService(
                    context,
                    ComponentName(context, ToolkitVoiceInteractionService::class.java)
                )
            }.getOrDefault(false)
            if (activeViaApi) return true

            val pkg = context.packageName
            val assistantSetting = runCatching {
                Settings.Secure.getString(context.contentResolver, "assistant")
            }.getOrNull().orEmpty()
            if (assistantSetting.contains(pkg, ignoreCase = true)) {
                return true
            }

            val voiceServiceSetting = runCatching {
                Settings.Secure.getString(context.contentResolver, "voice_interaction_service")
            }.getOrNull().orEmpty()
            return voiceServiceSetting.contains(pkg, ignoreCase = true)
        }
    }
}
