package com.rajan.meditationtimer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat

/**
 * Says when earphones are pulled out, or lose their connection, in the moment before Android sends
 * the sound to the loudspeaker instead. Rain meant for your ears shouldn't fill a sleeping house
 * because an earbud's battery died. Listens only between [listen] and [rest].
 */
class EarphonesOut(private val context: Context, private val onOut: () -> Unit) {
    private var listening = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onOut()
        }
    }

    @Synchronized
    fun listen() {
        if (listening) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        listening = runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
    }

    @Synchronized
    fun rest() {
        if (!listening) return
        listening = false
        runCatching { context.unregisterReceiver(receiver) }
    }
}
