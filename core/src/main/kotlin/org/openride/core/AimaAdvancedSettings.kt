package org.openride.core

sealed interface AimaSettingAction {
    data object ReadNfc : AimaSettingAction
    data class EnableNfc(val enabled: Boolean) : AimaSettingAction
    data class LearnNfc(val slot: Int) : AimaSettingAction { init { require(slot in 1..3) } }
    data class DeleteNfc(val id: String) : AimaSettingAction {
        init { require(id.matches(Regex("[0-9a-fA-F]{8}"))) }
    }
    data object StopNfc : AimaSettingAction
    data object ReadSound : AimaSettingAction
    data class WriteSound(val value: AimaSoundSettings) : AimaSettingAction
    data class PlaySound(val effectId: Int) : AimaSettingAction { init { require(effectId in 0..255) } }
    data class WritePeripheral(val setting: AimaPeripheralSetting) : AimaSettingAction
    data object ReadDvr : AimaSettingAction
    data object ReadControllerLimits : AimaSettingAction
    data class UploadSound(val clip: AimaAudioClip) : AimaSettingAction
    data object StopAudio : AimaSettingAction
    data class ReadPlayer(val mode: Int) : AimaSettingAction { init { require(mode in 1..2) } }
    data class UploadPattern(val pattern: AimaMatrixPattern) : AimaSettingAction
    data object StopPattern : AimaSettingAction
    data class ReadPeripheral(val request: AimaPeripheralRead) : AimaSettingAction
}

enum class NfcLearningResult { LOADING, SUCCEEDED, FAILED, NOT_FOUND, DUPLICATE_PRIMARY, DUPLICATE_SECONDARY, NEED_POWER, CANCELLED, TIMEOUT, UNKNOWN }

data class AimaNfcSettings(val ids: List<String>, val availability: Int)

data class AimaSoundSettings(val effectId: Int, val volume: Int?, val eggEnabled: Boolean,
    val supportedEvents: Int = 0, val enabledEvents: Int = 0) {
    init { require(effectId in 0..255 && (volume == null || volume in 0..255) && supportedEvents in 0..15 && enabledEvents in 0..15) }
    fun payload(): ByteArray = byteArrayOf(effectId.toByte(),requireNotNull(volume) { "Read the vehicle sound settings first" }.toByte(),
        if(eggEnabled) 1 else 0,enabledEvents.toByte())
}

data class AimaSettingResult(val nfc: AimaNfcSettings? = null, val sound: AimaSoundSettings? = null,
    val learning: NfcLearningResult? = null, val dvr: AimaDvrSettings? = null,
    val controllerLimits: AimaControllerLimits? = null, val peripheralStatus: Int? = null, val audioCompleted: Boolean? = null,
    val player: AimaPeripheralSetting.Player? = null,
    val peripheral: Pair<AimaPeripheralRead,AimaPeripheralStatus>? = null)

object AimaSettingsCodec {
    fun player(data: ByteArray): AimaPeripheralSetting.Player {
        require(data.size >= 17) { "Incomplete custom driving mode" }
        val nameLength=if(data.size >= 19) data.u8(18) else 0
        require(nameLength == 0 || data.size >= 19+nameLength) { "Incomplete custom driving mode name" }
        val name=if(nameLength == 0) "" else Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data,19,nameLength)).toString()
        return AimaPeripheralSetting.Player(data.u8(0),data.u8(1),data.u8(2),data.u8(3),data.copyOfRange(4,14).map { it.toInt() and 255 },
            data.u8(14),data.u8(15),data.u8(16),if(data.size >= 18) data.u8(17) else 0,name).also { it.payload() }
    }
    fun nfcIds(data: ByteArray): List<String> {
        require(data.size >= 12) { "Incomplete NFC key list" }
        return (0..2).map { slot -> data.copyOfRange(slot*4,slot*4+4).reversedArray() }
            .filter { id -> !id.all { it == 0.toByte() } && !id.all { it == 0xFF.toByte() } }
            .map(AimaCrypto::hex)
    }

    fun nfcLearning(data: ByteArray): NfcLearningResult = when(data.firstOrNull()?.toInt()?.and(255)) {
        0 -> NfcLearningResult.LOADING
        1 -> NfcLearningResult.SUCCEEDED
        2 -> NfcLearningResult.FAILED
        3 -> NfcLearningResult.NOT_FOUND
        4 -> NfcLearningResult.DUPLICATE_PRIMARY
        5 -> NfcLearningResult.DUPLICATE_SECONDARY
        6 -> NfcLearningResult.NEED_POWER
        else -> NfcLearningResult.UNKNOWN
    }

    fun sound(data: ByteArray): AimaSoundSettings {
        require(data.isNotEmpty()) { "Empty vehicle sound settings" }
        if(data.size < 5) return AimaSoundSettings(data.u8(0),null,false)
        return AimaSoundSettings(data.u8(0),data.u8(1),data.u8(2) == 1,data.u8(3) and 15,data.u8(4) and 15)
    }
}

fun AimaStandardVehicleDriver.setting(action: AimaSettingAction, cancelled: () -> Boolean = { false }): AimaSettingResult =
    setting(action,cancelled,{})

fun AimaStandardVehicleDriver.setting(action: AimaSettingAction, cancelled: () -> Boolean, progress: (Int) -> Unit): AimaSettingResult {
    fun accepted(command: Int, data: ByteArray = byteArrayOf()) {
        val response = execute(1,command,data).data
        require(response.isNotEmpty()) { "Empty vehicle setting reply" }
        if(response.u8(0) != 0) throw VehicleCommandRejected(response.u8(0))
    }
    fun readNfc(): AimaNfcSettings {
        val ids = AimaSettingsCodec.nfcIds(execute(2,36,byteArrayOf()).data)
        val available = execute(2,37,byteArrayOf()).data
        require(available.isNotEmpty()) { "Empty NFC availability reply" }
        return AimaNfcSettings(ids,available.u8(0))
    }
    return when(action) {
        AimaSettingAction.ReadNfc -> AimaSettingResult(nfc=readNfc())
        is AimaSettingAction.EnableNfc -> {
            accepted(39,byteArrayOf(if(action.enabled) 0 else 1))
            AimaSettingResult(nfc=readNfc())
        }
        is AimaSettingAction.DeleteNfc -> {
            accepted(37,AimaCrypto.fromHex(action.id))
            AimaSettingResult(nfc=readNfc())
        }
        is AimaSettingAction.LearnNfc -> {
            val response = learnNfc(action.slot,cancelled)
            AimaSettingResult(nfc=readNfc(),learning=response)
        }
        AimaSettingAction.StopNfc -> { accepted(38); AimaSettingResult(learning=NfcLearningResult.CANCELLED) }
        AimaSettingAction.ReadSound -> AimaSettingResult(sound=AimaSettingsCodec.sound(execute(2,25,byteArrayOf()).data))
        is AimaSettingAction.WriteSound -> {
            accepted(25,action.value.payload())
            AimaSettingResult(sound=AimaSettingsCodec.sound(execute(2,25,byteArrayOf()).data))
        }
        is AimaSettingAction.PlaySound -> { accepted(16,byteArrayOf(0,action.effectId.toByte())); AimaSettingResult() }
        is AimaSettingAction.WritePeripheral -> {
            val status=writePeripheral(action.setting)
            val player=(action.setting as? AimaPeripheralSetting.Player)?.let { requested ->
                AimaSettingsCodec.player(execute(2,60,bytes(requested.mode)).data).also { require(it.mode == requested.mode) { "Unrelated custom driving mode reply" } }
            }
            val driving=if(action.setting is AimaPeripheralSetting.DrivingConditions) {
                val request=AimaPeripheralRead(AimaPeripheralQuery.DRIVING)
                request to readPeripheral(request)
            } else null
            AimaSettingResult(peripheralStatus=status,player=player,peripheral=driving)
        }
        AimaSettingAction.ReadDvr -> AimaSettingResult(dvr=AimaDvrSettings.decode(execute(2,66,byteArrayOf(0)).data))
        AimaSettingAction.ReadControllerLimits -> AimaSettingResult(controllerLimits=AimaControllerLimits.decode(execute(2,51,byteArrayOf()).data))
        is AimaSettingAction.UploadSound -> { uploadAudio(action.clip,cancelled,progress); AimaSettingResult(audioCompleted=true) }
        AimaSettingAction.StopAudio -> AimaSettingResult(audioCompleted=false)
        is AimaSettingAction.ReadPlayer -> {
            val player=AimaSettingsCodec.player(execute(2,60,bytes(action.mode)).data)
            require(player.mode == action.mode) { "Unrelated custom driving mode reply" }
            AimaSettingResult(player=player)
        }
        is AimaSettingAction.UploadPattern -> {
            val packets=action.pattern.packets()
            packets.forEachIndexed { index, packet ->
                if(cancelled()) throw AimaPatternCancelled()
                for(attempt in 0..2) {
                    try { writePeripheral(packet,cancelled); break }
                    catch(failure: java.util.concurrent.TimeoutException) { if(attempt == 2) throw failure }
                }
                progress((index+1)*99/packets.size)
            }
            if(cancelled()) throw AimaPatternCancelled()
            writePeripheral(AimaPeripheralSetting.Matrix(action.pattern.gallery,action.pattern.id),cancelled)
            progress(100)
            AimaSettingResult()
        }
        AimaSettingAction.StopPattern -> AimaSettingResult()
        is AimaSettingAction.ReadPeripheral -> AimaSettingResult(peripheral=action.request to readPeripheral(action.request))
    }
}
