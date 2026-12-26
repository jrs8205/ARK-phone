package org.jarsi.arkphone.voip

import android.content.Context
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

/** Initialize libwebrtc once. Each recorder keeps the callback of its own call,
 *  even if a late error arrives while the next call is being set up. */
class PeerConnectionFactoryProvider(private val context: Context) {

    private val initialized by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions(),
        )
    }

    fun create(onFailure: () -> Unit): PeerConnectionFactory {
        initialized
        val audioModule = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(message: String) = onFailure()
                override fun onWebRtcAudioRecordStartError(
                    code: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                    message: String,
                ) = onFailure()
                override fun onWebRtcAudioRecordError(message: String) = onFailure()
            })
            .createAudioDeviceModule()
        return try {
            PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioModule)
                .createPeerConnectionFactory()
        } finally {
            // The native factory holds its own reference after creation.
            audioModule.release()
        }
    }
}
