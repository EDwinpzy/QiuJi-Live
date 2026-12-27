package com.qiubo.optimaltv.voice

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.qiubo.optimaltv.data.prefs.AspectMode

internal sealed interface ForegroundVoiceCommand {
    data object NextSource : ForegroundVoiceCommand
    data object Reconnect : ForegroundVoiceCommand
    data object ReturnSchedule : ForegroundVoiceCommand
    data object CycleAspect : ForegroundVoiceCommand
    data class SetAspect(val mode: AspectMode) : ForegroundVoiceCommand
    data class FilterLeague(val key: String) : ForegroundVoiceCommand

    companion object {
        fun parse(operation: String?, argument: String?): ForegroundVoiceCommand? {
            val value = argument?.trim().orEmpty()
            return when (operation) {
                "source_next" -> NextSource.takeIf { value.isEmpty() }
                "reconnect" -> Reconnect.takeIf { value.isEmpty() }
                "return_schedule" -> ReturnSchedule.takeIf { value.isEmpty() }
                "aspect_cycle" -> CycleAspect.takeIf { value.isEmpty() }
                "aspect_fill" -> SetAspect(AspectMode.ZOOM).takeIf { value.isEmpty() }
                "aspect_original" -> SetAspect(AspectMode.FIT).takeIf { value.isEmpty() }
                "aspect" -> when (value) {
                    "16:9" -> SetAspect(AspectMode.R16_9)
                    "4:3" -> SetAspect(AspectMode.R4_3)
                    else -> null
                }
                "filter_league" -> value.takeIf { it.length in 1..16 }?.let(::FilterLeague)
                else -> null
            }
        }
    }
}

internal const val PENDING_VOICE_LEAGUE = "pendingVoiceLeague"
private const val ACTION = "com.dongpiandi.voicehelper.action.FOREGROUND_CONTROL_V1"
private const val PERMISSION = "com.dongpiandi.voicehelper.permission.FOREGROUND_CONTROL"
private const val HELPER_PACKAGE = "com.dongpiandi.voicehelper"

@Composable
internal fun ReceiveForegroundVoiceCommands(onCommand: (ForegroundVoiceCommand) -> Boolean) {
    val activity = LocalContext.current as? Activity ?: return
    val owner = LocalLifecycleOwner.current
    val callback = rememberUpdatedState(onCommand)
    DisposableEffect(activity, owner) {
        var registered = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION || !isOrderedBroadcast ||
                    owner.lifecycle.currentState != Lifecycle.State.RESUMED ||
                    !activity.hasWindowFocus() ||
                    !hasTrustedPermissionOwner(context)
                ) return

                val command = ForegroundVoiceCommand.parse(
                    intent.getStringExtra("operation"),
                    intent.getStringExtra("argument"),
                ) ?: return
                if (callback.value(command)) resultCode = Activity.RESULT_OK
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (!registered) {
                    ContextCompat.registerReceiver(
                        activity,
                        receiver,
                        IntentFilter(ACTION),
                        PERMISSION,
                        null,
                        ContextCompat.RECEIVER_EXPORTED,
                    )
                    registered = true
                }
                Lifecycle.Event.ON_PAUSE -> if (registered) {
                    activity.unregisterReceiver(receiver)
                    registered = false
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if (registered) activity.unregisterReceiver(receiver)
        }
    }
}

private fun hasTrustedPermissionOwner(context: Context): Boolean {
    val packages = context.packageManager
    val permission = try {
        packages.getPermissionInfo(PERMISSION, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        return false
    }
    return permission.packageName == HELPER_PACKAGE &&
        permission.protection == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE &&
        packages.checkSignatures(context.packageName, HELPER_PACKAGE) == PackageManager.SIGNATURE_MATCH
}
