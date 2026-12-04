// SPDX-License-Identifier: Apache-2.0
// Host fakes: only what LiveAudioIo touches. AudioManager can reorder callbacks, drop a device between
// reading the list and selecting it, and accept a selection before applying it.
package android.media

import android.os.Handler
import java.util.concurrent.Executor

data class AudioDeviceInfo(val id: Int, val type: Int) {
    companion object {
        const val TYPE_BUILTIN_EARPIECE=1; const val TYPE_BUILTIN_SPEAKER=2
        const val TYPE_WIRED_HEADSET=3; const val TYPE_WIRED_HEADPHONES=4
        const val TYPE_BLUETOOTH_SCO=7; const val TYPE_USB_DEVICE=11
        const val TYPE_USB_HEADSET=22; const val TYPE_HEARING_AID=23
        const val TYPE_BLE_HEADSET=26; const val TYPE_BLE_SPEAKER=27
    }
}
open class AudioDeviceCallback {
    open fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {}
    open fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {}
}
class AudioManager {
    companion object {
        const val AUDIOFOCUS_GAIN_TRANSIENT=2; const val AUDIOFOCUS_REQUEST_GRANTED=1
        const val MODE_NORMAL=0; const val MODE_IN_CALL=2; const val MODE_IN_COMMUNICATION=3
    }
    fun interface OnCommunicationDeviceChangedListener { fun onCommunicationDeviceChanged(device: AudioDeviceInfo?) }
    var mode=MODE_NORMAL
    var communicationDevice: AudioDeviceInfo?=null
    var availableCommunicationDevices=listOf<AudioDeviceInfo>()
    var listener: OnCommunicationDeviceChangedListener?=null
    var callback: AudioDeviceCallback?=null
    var beforeSelect: ((AudioDeviceInfo)->Unit)?=null
    var autoApply=true
    var selection: AudioDeviceInfo?=null
    var clearCalls=0
    val selections=mutableListOf<Int>()
    fun setCommunicationDevice(device: AudioDeviceInfo): Boolean {
        selections.add(device.id)
        beforeSelect?.invoke(device)
        // Android rejects a device which disappeared after the available-device snapshot.
        if(availableCommunicationDevices.none { it.id==device.id }) return false
        selection=device
        if(autoApply) communicationDevice=device
        return true
    }
    fun clearCommunicationDevice() { clearCalls++; selection=null }
    fun requestAudioFocus(request: AudioFocusRequest)=AUDIOFOCUS_REQUEST_GRANTED
    fun abandonAudioFocusRequest(request: AudioFocusRequest)=1
    fun addOnCommunicationDeviceChangedListener(executor: Executor, value: OnCommunicationDeviceChangedListener) { listener=value }
    fun removeOnCommunicationDeviceChangedListener(value: OnCommunicationDeviceChangedListener) { listener=null }
    fun registerAudioDeviceCallback(value: AudioDeviceCallback, handler: Handler) { callback=value }
    fun unregisterAudioDeviceCallback(value: AudioDeviceCallback) { callback=null }
}
class AudioAttributes {
    companion object { const val USAGE_VOICE_COMMUNICATION=2; const val CONTENT_TYPE_SPEECH=1 }
    class Builder { fun setUsage(v:Int)=this; fun setContentType(v:Int)=this; fun build()=AudioAttributes() }
}
class AudioFocusRequest {
    class Builder(v:Int) { fun setAudioAttributes(v:AudioAttributes)=this; fun setOnAudioFocusChangeListener(v:(Int)->Unit)=this; fun build()=AudioFocusRequest() }
}
class AudioFormat {
    companion object { const val CHANNEL_IN_MONO=16; const val CHANNEL_OUT_MONO=4; const val ENCODING_PCM_16BIT=2 }
    class Builder { fun setSampleRate(v:Int)=this; fun setChannelMask(v:Int)=this; fun setEncoding(v:Int)=this; fun build()=AudioFormat() }
}
object MediaRecorder { object AudioSource { const val VOICE_COMMUNICATION=7 } }
class AudioRecordingConfiguration { val isClientSilenced=false }
class AudioRecord(source:Int,rate:Int,channel:Int,encoding:Int,size:Int) {
    companion object { const val RECORDSTATE_RECORDING=3; const val STATE_INITIALIZED=1; const val READ_NON_BLOCKING=1; fun getMinBufferSize(a:Int,b:Int,c:Int)=6400 }
    val state=STATE_INITIALIZED; val audioSessionId=1; val bufferSizeInFrames=3200
    var recordingState=0
    val activeRecordingConfiguration=AudioRecordingConfiguration()
    fun startRecording() { recordingState=RECORDSTATE_RECORDING }
    fun stop() { recordingState=0 }; fun release() {}
    fun read(b:ByteArray,o:Int,n:Int,mode:Int)=0
}
class AudioTrack {
    companion object { const val STATE_INITIALIZED=1; const val PLAYSTATE_PLAYING=3; const val WRITE_NON_BLOCKING=1; fun getMinBufferSize(a:Int,b:Int,c:Int)=6400 }
    val state=STATE_INITIALIZED; val bufferSizeInFrames=3200; val playbackHeadPosition=0
    var playState=0
    fun play() { playState=PLAYSTATE_PLAYING }; fun pause() { playState=0 }; fun flush() {}; fun release() {}
    fun write(b:ByteArray,o:Int,n:Int,mode:Int)=n
    class Builder { fun setAudioAttributes(v:AudioAttributes)=this; fun setAudioFormat(v:AudioFormat)=this; fun setBufferSizeInBytes(v:Int)=this; fun build()=AudioTrack() }
}
