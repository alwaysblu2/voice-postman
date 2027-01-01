package org.teslasoft.assistant.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * ver10: 오디오 모드 고정.
 *
 * 설정에서 고른 모드 하나로 듣기(마이크)와 읽기(TTS)를 모두 한다.
 * 대화(세션) 중에는 모드를 바꾸지 않는다 — ver9까지는 들을 때
 * MODE_IN_COMMUNICATION/SCO, 읽을 때 MODE_NORMAL/미디어로 오가서
 * 음량 키가 통화/미디어를 오갔다.
 *
 * - [AudioMode.BLUETOOTH]: 이어폰 듣기 + 이어폰 마이크, 통화 모드/SCO 유지, 통화 음량
 * - [AudioMode.SPEAKER]: 폰 스피커 + 폰 마이크, 미디어(MODE_NORMAL), 미디어 음량
 * - [AudioMode.QUIET]: 수화기 + 폰 마이크, 통화 모드 유지, 통화 음량
 *
 * 세션은 [beginSession]에서 모드를 확정(래치)하고 [endSession]에서만 푼다.
 * 설정 변경은 다음 세션 시작부터 적용된다.
 * 블루투스 모드인데 이어폰이 없으면 스피커로 새지 않고 수화기(조용하게)로
 * 폴백하며, [isFallbackQuiet]로 상태 문구를 띄울 수 있게 한다.
 * 유선/USB 헤드셋만 있으면 그 헤드셋을 통화 경로로 쓴다.
 */
object AudioRouteController {

    enum class OutputKind {
        BLUETOOTH,
        WIRED,
        EARPIECE,
        SPEAKER
    }

    enum class AudioMode {
        BLUETOOTH,
        SPEAKER,
        QUIET
    }

    private const val PREFS = "voicepost_audio_route"
    private const val KEY_PHONE_SPEAKER = "phone_use_speaker"
    private const val KEY_AUDIO_MODE = "audio_mode"
    private const val KEY_VOL_PHONE = "vol_phone"
    private const val KEY_VOL_COMM_HEADSET = "vol_comm_headset"
    private const val KEY_VOL_COMM_PHONE = "vol_comm_phone"
    private const val VOL_UNSET = -1

    /** 진행 중인 대화 세션에 확정된 모드. 세션 밖이면 null. */
    @Volatile
    private var activeMode: AudioMode? = null

    /** 블루투스 모드인데 이어폰이 없어 수화기로 폴백 중인지. */
    @Volatile
    private var fallbackQuiet = false

    /** 블루투스 모드인데 유선/USB 헤드셋으로 대신 쓰는 중인지. */
    @Volatile
    private var wiredHeadsetFallback = false

    // ------------------------------------------------------------------
    // 설정 저장
    // ------------------------------------------------------------------

    fun phoneUsesSpeaker(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PHONE_SPEAKER, true)

    fun setPhoneUsesSpeaker(context: Context, speaker: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PHONE_SPEAKER, speaker).apply()
    }

    /** 사용자가 설정에서 고른 모드. 아직 고른 적 없으면 null(자동). */
    fun selectedMode(context: Context): AudioMode? {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_AUDIO_MODE, "").orEmpty()
        return when (raw) {
            AudioMode.BLUETOOTH.name -> AudioMode.BLUETOOTH
            AudioMode.SPEAKER.name -> AudioMode.SPEAKER
            AudioMode.QUIET.name -> AudioMode.QUIET
            else -> null
        }
    }

    /**
     * 모드 선택 저장. 진행 중인 세션의 경로는 바꾸지 않고
     * 다음 세션 시작부터 적용된다.
     */
    fun setSelectedMode(context: Context, mode: AudioMode) {
        val editor = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_AUDIO_MODE, mode.name)
        // 구버전 스피커/수화기 선택값과 어긋나지 않게 같이 맞춘다.
        when (mode) {
            AudioMode.SPEAKER -> editor.putBoolean(KEY_PHONE_SPEAKER, true)
            AudioMode.QUIET -> editor.putBoolean(KEY_PHONE_SPEAKER, false)
            AudioMode.BLUETOOTH -> Unit
        }
        editor.apply()
    }

    /**
     * 이번 세션에 쓸 모드 결정. 사용자가 고른 값이 있으면 그대로 쓰고,
     * 고른 적 없으면 ver9까지의 동작대로 블루투스 이어폰이 있으면
     * 블루투스, 없으면 기존 스피커/수화기 선택을 따른다.
     */
    fun resolveMode(context: Context, am: AudioManager): AudioMode {
        selectedMode(context)?.let { return it }
        if (hasBluetoothOutput(am, context)) return AudioMode.BLUETOOTH
        return if (phoneUsesSpeaker(context)) AudioMode.SPEAKER else AudioMode.QUIET
    }

    // ------------------------------------------------------------------
    // 세션 (대화 단위 모드 고정)
    // ------------------------------------------------------------------

    fun activeModeOrNull(): AudioMode? = activeMode

    fun isSessionActive(): Boolean = activeMode != null

    fun isFallbackQuiet(): Boolean = fallbackQuiet

    fun isWiredHeadsetFallback(): Boolean = wiredHeadsetFallback

    /** 폴백까지 반영한 실제 동작 모드. 세션 밖이면 null. */
    fun effectiveMode(): AudioMode? {
        val mode = activeMode ?: return null
        return if (mode == AudioMode.BLUETOOTH && fallbackQuiet) AudioMode.QUIET else mode
    }

    /** 통화 경로(통화 모드·통화 음량)를 쓰는 세션인지. 전화 감지에서 자기 모드와 구분용. */
    fun isOwnCommMode(): Boolean {
        val mode = effectiveMode() ?: return false
        return mode != AudioMode.SPEAKER
    }

    /**
     * 대화 세션 시작: 모드를 확정하고 경로를 잡는다.
     * 이미 세션이 진행 중이면 확정된 모드를 그대로 유지한다(전환 없음).
     */
    @Synchronized
    fun beginSession(context: Context, am: AudioManager): AudioMode {
        val existing = activeMode
        if (existing != null) {
            ensureRoute(context, am)
            return existing
        }
        val mode = resolveMode(context, am)
        activeMode = mode
        fallbackQuiet = false
        wiredHeadsetFallback = false
        if (mode == AudioMode.BLUETOOTH && !hasBluetoothOutput(am, context)) {
            if (hasWiredOutput(am)) {
                wiredHeadsetFallback = true
            } else {
                // 이어폰 없음: 스피커로 새지 않고 수화기로 조용하게.
                fallbackQuiet = true
            }
        }
        ensureRoute(context, am)
        applyStoredVolumeForMode(context, am)
        return mode
    }

    /**
     * 확정된 모드의 경로를 다시 맞춘다. 듣기 시작·읽기 시작마다 불러도
     * 같은 모드 안에서의 재확인일 뿐, 모드/SCO/usage 전환은 일어나지 않는다.
     * 세션이 없으면 세션을 시작한다.
     */
    @Synchronized
    fun ensureRoute(context: Context, am: AudioManager): AudioMode {
        val mode = activeMode ?: return beginSession(context, am)
        if (isCallMode(am)) return mode // 전화가 우선, 통화 경로는 건드리지 않는다
        try {
            when {
                mode == AudioMode.SPEAKER -> {
                    clearCommunicationDeviceOnly(am)
                    setModeIfNeeded(am, AudioManager.MODE_NORMAL)
                    forceSpeakerphone(am, true)
                }
                mode == AudioMode.BLUETOOTH && !fallbackQuiet && !wiredHeadsetFallback -> {
                    forceSpeakerphone(am, false)
                    setModeIfNeeded(am, AudioManager.MODE_IN_COMMUNICATION)
                    routeCommunicationDevice(am, context, DevicePick.BLUETOOTH)
                }
                mode == AudioMode.BLUETOOTH && wiredHeadsetFallback -> {
                    forceSpeakerphone(am, false)
                    setModeIfNeeded(am, AudioManager.MODE_IN_COMMUNICATION)
                    routeCommunicationDevice(am, context, DevicePick.WIRED)
                }
                else -> { // QUIET 또는 블루투스 폴백(수화기)
                    forceSpeakerphone(am, false)
                    setModeIfNeeded(am, AudioManager.MODE_IN_COMMUNICATION)
                    routeCommunicationDevice(am, context, DevicePick.EARPIECE)
                }
            }
        } catch (_: Exception) {
            // best-effort: 실패해도 스피커폰을 켜는 쪽으로는 가지 않는다
        }
        return mode
    }

    /**
     * 대화가 완전히 끝났을 때만 경로를 정리한다.
     * 전화 중이면 통화 경로를 건드리지 않고 래치만 푼다.
     */
    @Synchronized
    fun endSession(am: AudioManager?) {
        if (activeMode == null) return
        activeMode = null
        fallbackQuiet = false
        wiredHeadsetFallback = false
        if (am == null || isCallMode(am)) return
        try {
            clearCommunicationDeviceOnly(am)
            forceSpeakerphone(am, false)
            if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun isCallMode(am: AudioManager): Boolean {
        return try {
            val mode = am.mode
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_CALL_SCREENING
        } catch (_: Exception) {
            false
        }
    }

    private enum class DevicePick { BLUETOOTH, WIRED, EARPIECE }

    private fun routeCommunicationDevice(am: AudioManager, context: Context, pick: DevicePick) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // 레거시: 블루투스만 SCO를 켜고, 수화기/유선은 모드+스피커 끄기로 충분하다.
            if (pick == DevicePick.BLUETOOTH && am.isBluetoothScoAvailableOffCall) {
                @Suppress("DEPRECATION")
                if (!am.isBluetoothScoOn) {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
            }
            return
        }
        if (pick == DevicePick.BLUETOOTH &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // 권한이 없으면 장치 지정을 못 한다. 통화 모드+스피커 끄기는 유지해
            // 스피커로 새지 않게 하고, 마이크는 폰 마이크가 될 수 있다.
            return
        }
        val devices = try {
            am.availableCommunicationDevices
        } catch (_: Exception) {
            return
        }
        val preferred = when (pick) {
            DevicePick.BLUETOOTH -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            DevicePick.WIRED -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES }
                ?: devices.firstOrNull { isWiredType(it.type) }
            DevicePick.EARPIECE -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        } ?: return
        // 이미 같은 종류로 잡혀 있으면 다시 지정하지 않는다(SCO 재협상 방지).
        val currentType = try {
            am.communicationDevice?.type
        } catch (_: Exception) {
            null
        }
        if (currentType == preferred.type) return
        try {
            am.setCommunicationDevice(preferred)
        } catch (_: Exception) {
            // 실패해도 통화 모드+스피커 끄기는 유지된다
        }
    }

    private fun clearCommunicationDeviceOnly(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.communicationDevice != null) {
                    am.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoOn) {
                    am.stopBluetoothSco()
                    am.isBluetoothScoOn = false
                }
            }
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun setModeIfNeeded(am: AudioManager, mode: Int) {
        try {
            if (am.mode != mode) am.mode = mode
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun forceSpeakerphone(am: AudioManager, on: Boolean) {
        try {
            @Suppress("DEPRECATION")
            if (am.isSpeakerphoneOn != on) {
                am.isSpeakerphoneOn = on
            }
        } catch (_: Exception) {
            // ignore
        }
    }

    // ------------------------------------------------------------------
    // TTS usage / 오디오 포커스 (모드와 일치)
    // ------------------------------------------------------------------

    /** 세션 모드(없으면 결정될 모드)에 맞는 TTS usage. */
    fun ttsUsage(context: Context, am: AudioManager): Int {
        val mode = effectiveMode() ?: resolveMode(context, am)
        return if (mode == AudioMode.SPEAKER) {
            AudioAttributes.USAGE_MEDIA
        } else {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        }
    }

    fun speechAudioAttributes(context: Context, am: AudioManager): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(ttsUsage(context, am))
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private fun streamTypeForMode(mode: AudioMode): Int {
        return if (mode == AudioMode.SPEAKER) {
            AudioManager.STREAM_MUSIC
        } else {
            AudioManager.STREAM_VOICE_CALL
        }
    }

    // ------------------------------------------------------------------
    // 기존 호출부 호환 (전부 세션 모드 안에서만 동작, 전환 없음)
    // ------------------------------------------------------------------

    /** 현재 연결 기준 출력 종류 (표시용). */
    fun currentOutput(context: Context, am: AudioManager): OutputKind {
        val mode = effectiveMode() ?: resolveMode(context, am)
        return when {
            mode == AudioMode.BLUETOOTH && wiredHeadsetFallback -> OutputKind.WIRED
            mode == AudioMode.BLUETOOTH -> OutputKind.BLUETOOTH
            mode == AudioMode.QUIET -> OutputKind.EARPIECE
            else -> OutputKind.SPEAKER
        }
    }

    fun hasHeadsetLikeOutput(context: Context, am: AudioManager): Boolean =
        hasBluetoothOutput(am, context) || hasWiredOutput(am)

    fun hasBluetoothOutput(am: AudioManager, context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                // 권한 없어도 레거시 플래그로 힌트
                @Suppress("DEPRECATION")
                return am.isBluetoothA2dpOn || am.isBluetoothScoOn
            }
        }
        return try {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { isBluetoothType(it.type) }
        } catch (_: Exception) {
            @Suppress("DEPRECATION")
            am.isBluetoothA2dpOn || am.isBluetoothScoOn
        }
    }

    fun hasWiredOutput(am: AudioManager): Boolean {
        return try {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { isWiredType(it.type) }
        } catch (_: Exception) {
            @Suppress("DEPRECATION")
            am.isWiredHeadsetOn
        }
    }

    private fun isBluetoothType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            (Build.VERSION.SDK_INT >= 34 && type == 32) // TYPE_BLE_BROADCAST if needed
    }

    private fun isWiredType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    /**
     * 재생 직전 호출. ver10부터는 모드를 바꾸지 않고 세션 경로만 재확인한다.
     */
    fun preparePlayback(context: Context, am: AudioManager): OutputKind {
        beginSession(context, am)
        return currentOutput(context, am)
    }

    /**
     * 청취 직전 호출. 세션 모드를 확정하고 경로를 잡는다.
     * 통화 경로(블루투스/조용하게)면 true, 스피커(미디어)면 false.
     */
    fun prepareListening(context: Context, am: AudioManager): Boolean {
        beginSession(context, am)
        return isOwnCommMode()
    }

    /** 세션 종료 시에만 쓰는 정리. 대화 중 호출하면 안 된다. */
    fun clearCommunicationRoute(am: AudioManager) {
        endSession(am)
    }

    // ------------------------------------------------------------------
    // 볼륨 기억 (모드별 스트림 분리)
    // ------------------------------------------------------------------

    private fun volumeKey(mode: AudioMode): String {
        return when (mode) {
            AudioMode.BLUETOOTH -> KEY_VOL_COMM_HEADSET
            AudioMode.QUIET -> KEY_VOL_COMM_PHONE
            AudioMode.SPEAKER -> KEY_VOL_PHONE
        }
    }

    private fun applyStoredVolumeForMode(context: Context, am: AudioManager) {
        val mode = effectiveMode() ?: return
        // 블루투스 폴백(수화기)은 폰 통화 볼륨 슬롯을 쓴다.
        val key = if (fallbackQuiet) KEY_VOL_COMM_PHONE else volumeKey(mode)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getInt(key, VOL_UNSET)
        if (stored == VOL_UNSET) return
        try {
            val stream = streamTypeForMode(mode)
            val max = am.getStreamMaxVolume(stream)
            am.setStreamVolume(stream, stored.coerceIn(0, max), 0)
        } catch (_: Exception) {
            // ignore
        }
    }

    /** 현재 모드 스트림 볼륨을 모드 슬롯에 저장. */
    fun rememberCurrentVolume(context: Context, am: AudioManager) {
        val mode = effectiveMode() ?: return
        try {
            val vol = am.getStreamVolume(streamTypeForMode(mode))
            val key = if (fallbackQuiet) KEY_VOL_COMM_PHONE else volumeKey(mode)
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(key, vol).apply()
        } catch (_: Exception) {
            // ignore
        }
    }

    fun routeLabel(context: Context, am: AudioManager): String {
        return when (currentOutput(context, am)) {
            OutputKind.BLUETOOTH -> "블루투스"
            OutputKind.WIRED -> "유선 이어폰"
            OutputKind.EARPIECE -> "수화기"
            OutputKind.SPEAKER -> "스피커"
        }
    }

    /** 오버레이 버튼용 모드 이름. 폴백 중이면 그 사실도 붙인다. */
    fun modeLabel(context: Context, am: AudioManager): String {
        val mode = activeMode ?: resolveMode(context, am)
        return when {
            mode == AudioMode.BLUETOOTH && fallbackQuiet -> "조용하게(이어폰 없음)"
            mode == AudioMode.BLUETOOTH && wiredHeadsetFallback -> "유선 이어폰"
            mode == AudioMode.BLUETOOTH -> "블루투스 이어폰"
            mode == AudioMode.SPEAKER -> "스피커"
            else -> "조용하게(수화기)"
        }
    }
}
