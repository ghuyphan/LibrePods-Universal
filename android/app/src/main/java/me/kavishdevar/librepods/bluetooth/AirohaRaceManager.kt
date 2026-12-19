/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.AirPodsInformation
import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.ControlCommandIdentifiers
import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.Opcodes
import me.kavishdevar.librepods.data.BatteryComponent
import me.kavishdevar.librepods.data.BatteryStatus
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Airoha RACE / YFY (TigerBuilder) RFCOMM backend for LibrePods.
 *
 * Connects over Airoha's SPP UUID (00000000-0000-0000-0099-aabbccddeeff) when
 * Apple L2CAP PSM 0x1001 is rejected by replica firmware, without root or Xposed.
 */
class AirohaRaceManager(private val callbacks: Callbacks) {

    interface Callbacks {
        fun onAacpPacket(packet: ByteArray)
        fun onDeviceInfo(info: AirPodsInformation)
        fun onConnected(device: BluetoothDevice)
        fun onDisconnected()
    }

    companion object {
        private const val TAG = "AirohaRace"
        val AIROHA_SPP_UUID: UUID = UUID.fromString("00000000-0000-0000-0099-aabbccddeeff")
        val AIROHA_PARCEL_UUID: ParcelUuid = ParcelUuid(AIROHA_SPP_UUID)

        private const val RACE_HEAD: Byte = 0x05
        private const val RACE_HEAD_FOTA: Byte = 0x15
        private const val RACE_TYPE_REQUEST: Byte = 0x5A
        private const val RACE_TYPE_RESPONSE: Byte = 0x5B
        private const val RACE_TYPE_INDICATION: Byte = 0x5D

        private const val CMD_GET_SDK_VERSION = 0x0301
        private const val CMD_NVKEY_READ = 0x0A00
        private const val CMD_NVKEY_WRITE = 0x0A01
        private const val CMD_TWS_GET_BATTERY = 0x0CD6
        private const val CMD_RELAY_GET_AVA_DST = 0x0D00
        private const val CMD_RELAY_PASS_TO_DST = 0x0D01
        private const val AWS_PEER_TYPE: Byte = 0x05
        private const val CMD_FOTA_GET_VERSION = 0x1C07
        private const val CMD_FOTA_GET_AE_INFO = 0x1C09
        private const val CMD_GET_BUILD_INFO = 0x1E08
        private const val CMD_YFY_VENDOR = 0x2100

        private const val YFY_CHECK_DEVICE: Byte = 0x09
        private const val YFY_GET_SETTINGS: Byte = 0x0A
        private const val YFY_SET_CONFIG_LEGACY: Byte = 0x0B
        private const val YFY_STATUS: Byte = 0x0D
        private const val YFY_SET_SETTING: Byte = 0x0F

        private const val SETTING_IN_EAR_DETECTION = 1
        private const val SETTING_ANC_MODE = 9
        private const val SETTING_PRESS_TIMING = 19
        private const val SETTING_CASE_CHIME = 23
        private const val SETTING_DIGITAL_CROWN = 24
        private const val SETTING_END_CALL = 26
        private const val SETTING_ADAPTIVE_ANC = 28
        private const val SETTING_CONVERSATION_AWARENESS = 33
        private const val SETTING_EMP_MULTIPOINT = 36

        private const val NVKEY_BT_NAME = 0xF203
        private const val NVKEY_LE_NAME = 0xF202
        private const val NVKEY_APPLE_NAME = 0x3901
        private const val NVKEY_SERIAL_MAIN = 0xFB01
        private const val NVKEY_MODEL = 0xFB02
        private const val NVKEY_SERIAL_LEFT = 0xFB17
        private const val NVKEY_SERIAL_RIGHT = 0xFB18
        private const val NVKEY_FW_VERSION = 0xFC06

        private const val EAR_IN: Byte = 0x00
        private const val EAR_OUT: Byte = 0x01
        private const val DEFAULT_MODEL = "A3056"

        private val CHECK_DEVICE_PAYLOAD = byteArrayOf(
            YFY_CHECK_DEVICE, 0x44, 0x45, 0x56, 0x49, 0x43, 0x45 // "DEVICE"
        )
        private val GET_SETTINGS_PAYLOAD = byteArrayOf(YFY_GET_SETTINGS)
        private val FOTA_AGENT_PAYLOAD = byteArrayOf(0x01, 0xFF.toByte())
        private val AACP_HEADER = byteArrayOf(0x04, 0x00, 0x04, 0x00)
        private val EMPTY_BYTES = ByteArray(0)

        fun hasAirohaUuid(device: BluetoothDevice): Boolean = try {
            @SuppressLint("MissingPermission")
            device.uuids?.contains(AIROHA_PARCEL_UUID) == true
        } catch (_: Exception) {
            false
        }

        private fun buildFrame(cmd: Int, payload: ByteArray, type: Byte = RACE_TYPE_REQUEST): ByteArray {
            val length = 2 + payload.size
            val out = ByteArray(6 + payload.size)
            out[0] = RACE_HEAD
            out[1] = type
            out[2] = (length and 0xFF).toByte()
            out[3] = ((length shr 8) and 0xFF).toByte()
            out[4] = (cmd and 0xFF).toByte()
            out[5] = ((cmd shr 8) and 0xFF).toByte()
            if (payload.isNotEmpty()) System.arraycopy(payload, 0, out, 6, payload.size)
            return out
        }

        internal fun packBatteryKey(
            lLvl: Int, lSt: Int, rLvl: Int, rSt: Int, cLvl: Int, cSt: Int
        ): Long = (lLvl.toLong() shl 40) or (lSt.toLong() shl 32) or
            (rLvl.toLong() shl 24) or (rSt.toLong() shl 16) or
            (cLvl.toLong() shl 8) or cSt.toLong()

        internal fun buildBatteryPacket(
            leftLevel: Int, leftStatus: Int,
            rightLevel: Int, rightStatus: Int,
            caseLevel: Int, caseStatus: Int
        ): ByteArray = byteArrayOf(
            0x04, 0x00, 0x04, 0x00, Opcodes.BATTERY_INFO, 0x00, 0x03,
            BatteryComponent.LEFT.toByte(), 0x01, leftLevel.coerceIn(0, 100).toByte(), leftStatus.toByte(), 0x01,
            BatteryComponent.RIGHT.toByte(), 0x01, rightLevel.coerceIn(0, 100).toByte(), rightStatus.toByte(), 0x01,
            BatteryComponent.CASE.toByte(), 0x01, caseLevel.coerceIn(0, 100).toByte(), caseStatus.toByte(), 0x01
        )

        internal fun buildControlPacket(identifier: Byte, value: ByteArray): ByteArray {
            val out = ByteArray(11)
            System.arraycopy(AACP_HEADER, 0, out, 0, 4)
            out[4] = Opcodes.CONTROL_COMMAND
            out[6] = identifier
            System.arraycopy(value, 0, out, 7, minOf(value.size, 4))
            return out
        }

        internal fun buildEarDetectionPacket(left: Byte, right: Byte): ByteArray = byteArrayOf(
            0x04, 0x00, 0x04, 0x00, Opcodes.EAR_DETECTION, 0x00, left, right
        )

        private fun ByteArray.toHexString(len: Int = size): String {
            val hex = "0123456789ABCDEF"
            val chars = CharArray(maxOf(0, len * 3 - 1))
            var p = 0
            for (i in 0 until len) {
                if (i > 0) chars[p++] = ' '
                val v = this[i].toInt() and 0xFF
                chars[p++] = hex[v ushr 4]
                chars[p++] = hex[v and 0x0F]
            }
            return String(chars)
        }

        private fun logd(msg: () -> String) {
            if (BuildConfig.DEBUG) Log.d(TAG, msg())
        }
    }

    private class RaceFrame(val type: Byte, val cmd: Int, val payload: ByteArray)

    private class PendingWaiter(
        val matcher: (RaceFrame) -> Boolean,
        val deferred: CompletableDeferred<RaceFrame>
    )

    /** Zero-boxing primitive sliding buffer for streaming RACE frames over RFCOMM. */
    private class RaceStreamParser {
        private var buf = ByteArray(2048)
        private var r = 0
        private var w = 0

        fun feed(chunk: ByteArray, count: Int, onFrame: (RaceFrame) -> Unit) {
            ensureCapacity(count)
            System.arraycopy(chunk, 0, buf, w, count)
            w += count

            while (w - r >= 6) {
                val head = buf[r]
                val type = buf[r + 1]
                if ((head != RACE_HEAD && head != RACE_HEAD_FOTA) ||
                    (type != RACE_TYPE_REQUEST && type != RACE_TYPE_RESPONSE && type != RACE_TYPE_INDICATION)
                ) {
                    r++
                    continue
                }
                val length = (buf[r + 2].toInt() and 0xFF) or ((buf[r + 3].toInt() and 0xFF) shl 8)
                if (length < 2 || length > 4096) {
                    r++
                    continue
                }
                val total = 4 + length
                if (w - r < total) break

                val cmd = (buf[r + 4].toInt() and 0xFF) or ((buf[r + 5].toInt() and 0xFF) shl 8)
                val payload = buf.copyOfRange(r + 6, r + total)
                r += total
                onFrame(RaceFrame(type, cmd, payload))
            }

            if (r == w) {
                r = 0; w = 0
            } else if (r > 0 && (r >= buf.size / 2 || w - r > 4096)) {
                compact()
            }
        }

        private fun ensureCapacity(extra: Int) {
            if (buf.size - w >= extra) return
            if (buf.size - (w - r) >= extra) {
                compact()
                return
            }
            val needed = (w - r) + extra
            val grown = ByteArray(maxOf(buf.size * 2, needed))
            System.arraycopy(buf, r, grown, 0, w - r)
            w -= r
            r = 0
            buf = grown
        }

        private fun compact() {
            val remaining = w - r
            System.arraycopy(buf, r, buf, 0, remaining)
            r = 0
            w = remaining
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val rpcMutex = Mutex()
    private val renameMutex = Mutex()
    private val waiters = CopyOnWriteArrayList<PendingWaiter>()
    private val pendingSettings = ConcurrentHashMap<Int, Int>()
    private val connecting = AtomicBoolean(false)

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var isConnected = false
    @Volatile private var isVerifiedYfy = false
    @Volatile private var callbacksFired = false
    @Volatile private var lastRawSettings: ByteArray? = null

    @Volatile private var inputStream: InputStream? = null
    @Volatile private var outputStream: OutputStream? = null
    private var readerJob: Job? = null
    @Volatile private var settingsFlushJob: Job? = null

    @Volatile private var useNewProtocol = true
    @Volatile private var lastBatteryKey = -1L
    @Volatile private var lastAncMode = -1
    @Volatile private var lastWearRaw = -1
    @Volatile private var deviceName = "AirPods"

    /** Refreshes live settings from the earbuds (e.g., on app resume). */
    fun refreshSettings() {
        if (!isConnected || !isVerifiedYfy) return
        scope.launch {
            requestSettings(1500)?.let {
                lastRawSettings = it.copyOf()
                emitSettings(it)
            }
        }
    }

    /** Starts an async RFCOMM connection if one is not already active or in progress. */
    fun connectAsync(adapter: BluetoothAdapter, device: BluetoothDevice) {
        if (isConnected || !connecting.compareAndSet(false, true)) return
        BluetoothConnectionManager.isConnecting.value = true
        scope.launch {
            try {
                connect(adapter, device)
            } finally {
                connecting.set(false)
                BluetoothConnectionManager.isConnecting.value = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connect(adapter: BluetoothAdapter, device: BluetoothDevice): Boolean {
        close(clearConnecting = false)
        deviceName = device.name ?: "AirPods"
        logd { "Connecting RFCOMM to ${device.address} ($deviceName)" }
        runCatching { adapter.cancelDiscovery() }

        val active = openRfcommSocket(device) ?: run {
            Log.w(TAG, "RFCOMM connect failed for ${device.address}")
            return false
        }
        val (inStream, outStream) = try {
            active.inputStream to active.outputStream
        } catch (_: Exception) {
            runCatching { active.close() }
            return false
        }
        synchronized(stateLock) {
            socket = active
            inputStream = inStream
            outputStream = outStream
            isConnected = true
            isVerifiedYfy = false
            callbacksFired = false
            BluetoothConnectionManager.airohaSocket = active
            BluetoothConnectionManager.airohaConnected = true
            BluetoothConnectionManager.replicaVendorLabel.value = "Airoha / TigerBuilder"
        }

        startReader(active)
        Log.i(TAG, "RFCOMM connected to ${device.address}")

        val verified = performHandshake()
        if (!verified && isConnected) {
            Log.w(TAG, "YFY handshake failed; using generic RACE battery fallback")
            readTwsBatteryFallback()
            emitInfo(deviceName, DEFAULT_MODEL, "Airoha (RACE)", "", "RACE", "", "", "")
            emitControl(ControlCommandIdentifiers.ALLOW_OFF_OPTION, 1)
        }

        val shouldNotify = synchronized(stateLock) {
            if (isConnected && socket === active) {
                callbacksFired = true
                true
            } else {
                false
            }
        }
        if (shouldNotify) callbacks.onConnected(device)
        return shouldNotify
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket? {
        for (secure in booleanArrayOf(true, false)) {
            val s = runCatching {
                if (secure) device.createRfcommSocketToServiceRecord(AIROHA_SPP_UUID)
                else device.createInsecureRfcommSocketToServiceRecord(AIROHA_SPP_UUID)
            }.getOrNull() ?: continue
            try {
                s.connect()
                return s
            } catch (e: Exception) {
                logd { "${if (secure) "Secure" else "Insecure"} RFCOMM failed: ${e.message}" }
                runCatching { s.close() }
            }
        }
        return null
    }

    private fun startReader(active: BluetoothSocket) {
        readerJob?.cancel()
        readerJob = scope.launch {
            val parser = RaceStreamParser()
            val chunk = ByteArray(1024)
            try {
                val input = inputStream ?: return@launch
                while (active.isConnected && isConnected) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    parser.feed(chunk, n) { frame ->
                        logd { "RX type=0x${frame.type.toInt().and(0xFF).toString(16)} cmd=0x${frame.cmd.toString(16)} ${frame.payload.toHexString()}" }
                        handleFrame(frame)
                    }
                }
            } catch (e: Exception) {
                logd { "RFCOMM reader stopped: ${e.message}" }
            } finally {
                if (cleanupState(expectedSocket = active)) {
                    callbacks.onDisconnected()
                }
            }
        }
    }

    private fun handleFrame(frame: RaceFrame) {
        for (w in waiters) {
            if (w.matcher(frame)) {
                waiters.remove(w)
                w.deferred.complete(frame)
                break
            }
        }
        if (frame.cmd == CMD_TWS_GET_BATTERY && frame.type == RACE_TYPE_INDICATION &&
            frame.payload.size >= 3 && frame.payload[0] == 0.toByte()
        ) {
            logd { "TWS battery indication: role=${frame.payload[1]} level=${frame.payload[2].toInt() and 0xFF}%" }
            return
        }
        if (frame.cmd != CMD_YFY_VENDOR || frame.payload.isEmpty() || frame.payload[0] != YFY_STATUS) return

        val p = frame.payload
        parseAndEmitBattery(p)
        if (p.size < 3) return
        val sub = p[1].toInt() and 0xFF
        val v = p[2].toInt() and 0xFF
        when (sub) {
            0x03 -> emitWearState(v)
            0x08 -> if (v in 1..4) emitAncMode(v)
            0x00, 0x05 -> if (p.size > 6) {
                val anc = p[6].toInt() and 0xFF
                if (anc in 1..4) emitAncMode(anc)
            }
            else -> logd { "Unhandled YFY status sub=0x${sub.toString(16)} val=0x${v.toString(16)}" }
        }
    }

    private suspend fun performHandshake(): Boolean {
        val chk = requestYfy(YFY_CHECK_DEVICE, CHECK_DEVICE_PAYLOAD, 2000)
        if (chk != null && chk.payload.size >= 3) {
            val flags1 = chk.payload[2].toInt() and 0xFF
            useNewProtocol = (flags1 and 0x80) != 0
            logd { "CHECK_DEVICE project=0x${(chk.payload[1].toInt() and 0xFF).toString(16)} flags1=0x${flags1.toString(16)} newProto=$useNewProtocol" }
            parseAndEmitBattery(chk.payload)
        }

        val settings = requestSettings(2500) ?: return false
        lastRawSettings = settings.copyOf()
        isVerifiedYfy = true
        emitSettings(settings)

        // Sequential reads (Airoha drops concurrent requests over RFCOMM)
        val nvFw = decodeAscii(readNvkey(NVKEY_FW_VERSION))
        val fotaFw = if (nvFw == null) readFotaVersion1562() else null
        val fw = nvFw ?: fotaFw ?: decodeAscii(requestSimple(CMD_GET_SDK_VERSION)) ?: "Unknown"
        val (fotaCompany, fotaModule) = readFotaAeInfo1562()
        val model = decodeAscii(readNvkey(NVKEY_MODEL)) ?: DEFAULT_MODEL
        val name = decodeAscii(readNvkey(NVKEY_BT_NAME))
            ?: decodeAscii(readNvkey(NVKEY_LE_NAME))
            ?: decodeAscii(readNvkey(NVKEY_APPLE_NAME))
            ?: deviceName
        val serial = decodeAscii(readNvkey(NVKEY_SERIAL_MAIN)).orEmpty()
        val leftSerial = decodeAscii(readNvkey(NVKEY_SERIAL_LEFT)).orEmpty()
        val rightSerial = decodeAscii(readNvkey(NVKEY_SERIAL_RIGHT)).orEmpty()
        val build = decodeAscii(requestSimple(CMD_GET_BUILD_INFO)).orEmpty()
        val version3 = listOfNotNull(fotaCompany, fotaModule).joinToString(" / ")
        val hwRev = detectChipLabel(fotaModule, build)
        Log.i(TAG, "FOTA info: chip='$hwRev' fw='$fw' company='$fotaCompany' module='$fotaModule' build='$build'")
        BluetoothConnectionManager.replicaVendorLabel.value = "Airoha / TigerBuilder · $hwRev"

        emitInfo(name, model, "Airoha / TigerBuilder", serial, fw, build, leftSerial, rightSerial, version3, hwRev)
        if (lastBatteryKey == -1L) readTwsBatteryFallback()
        emitControl(ControlCommandIdentifiers.ALLOW_OFF_OPTION, 1)
        return true
    }

    private fun detectChipLabel(fotaModule: String?, build: String): String {
        val hint = "${fotaModule.orEmpty()} $build".uppercase()
        val chip = Regex("AB15[5-8][0-9X][A-Z]{0,2}").find(hint)?.value ?: "Airoha"
        return "$chip/RACE"
    }

    private fun emitInfo(
        name: String, model: String, manufacturer: String,
        serial: String, fw: String, build: String,
        leftSerial: String, rightSerial: String,
        version3: String = "",
        hardwareRevision: String = "Airoha/RACE"
    ) {
        callbacks.onDeviceInfo(
            AirPodsInformation(
                name = name, modelNumber = model, manufacturer = manufacturer,
                serialNumber = serial, version1 = fw, version2 = build,
                hardwareRevision = hardwareRevision, updaterIdentifier = "",
                leftSerialNumber = leftSerial, rightSerialNumber = rightSerial, version3 = version3
            )
        )
    }

    private suspend fun readFotaVersion1562(): String? {
        val resp = request(
            buildFrame(CMD_FOTA_GET_VERSION, FOTA_AGENT_PAYLOAD),
            matcher = { it.cmd == CMD_FOTA_GET_VERSION && it.type == RACE_TYPE_INDICATION },
            timeoutMs = 1500
        ) ?: return null
        val p = resp.payload
        if (p.size < 5 || p[0] != 0.toByte() || p[1] != 1.toByte()) return null
        val len = p[3].toInt() and 0xFF
        return if (len > 0 && 4 + len <= p.size) decodeAscii(p.copyOfRange(4, 4 + len)) else null
    }

    private suspend fun readFotaAeInfo1562(): Pair<String?, String?> {
        val resp = request(
            buildFrame(CMD_FOTA_GET_AE_INFO, FOTA_AGENT_PAYLOAD),
            matcher = { it.cmd == CMD_FOTA_GET_AE_INFO && it.type == RACE_TYPE_INDICATION },
            timeoutMs = 1500
        ) ?: return null to null
        val p = resp.payload
        if (p.size < 5 || p[0] != 0.toByte()) return null to null
        val len = p[3].toInt() and 0xFF
        if (len == 0 || 4 + len > p.size) return null to null
        val info = p.copyOfRange(4, 4 + len)
        return if (info.size > 20) {
            val company = decodeAscii(info.copyOfRange(9, minOf(29, info.size)))
            val module = if (info.size > 29) decodeAscii(info.copyOfRange(29, minOf(49, info.size))) else null
            company to module
        } else {
            null to decodeAscii(info)
        }
    }

    private fun emitSettings(p: ByteArray) {
        val anc = p[SETTING_ANC_MODE].toInt() and 0xFF
        emitAncMode(if (anc in 1..4) anc else 1)

        p.validByte(SETTING_IN_EAR_DETECTION)?.let {
            emitControl(ControlCommandIdentifiers.EAR_DETECTION_CONFIG, if (it == 1) 1 else 2)
        }
        p.validByte(SETTING_CONVERSATION_AWARENESS)?.let {
            emitControl(ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG, if (it == 1) 1 else 2)
        }
        p.validByte(SETTING_PRESS_TIMING)?.let {
            emitControl(ControlCommandIdentifiers.DOUBLE_CLICK_INTERVAL, (it and 0x0F).coerceIn(0, 2))
            emitControl(ControlCommandIdentifiers.CLICK_HOLD_INTERVAL, ((it ushr 4) and 0x0F).coerceIn(0, 2))
        }
        p.validByte(SETTING_CASE_CHIME)?.let {
            emitControl(ControlCommandIdentifiers.IN_CASE_TONE_CONFIG, if (it == 1) 1 else 2)
        }
        p.validByte(SETTING_DIGITAL_CROWN)?.let {
            emitControl(ControlCommandIdentifiers.CROWN_ROTATION_DIRECTION, if (it == 1) 1 else 0)
        }
        p.validByte(SETTING_END_CALL)?.let {
            // CallControlScreen: [0x00, 0x02] = Press Once (0), [0x00, 0x03] = Press Twice (1)
            callbacks.onAacpPacket(
                buildControlPacket(
                    ControlCommandIdentifiers.CALL_MANAGEMENT_CONFIG.value,
                    byteArrayOf(0x00, if (it == 0) 0x02 else 0x03)
                )
            )
        }
        p.validByte(SETTING_ADAPTIVE_ANC)?.let {
            emitControl(ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG, if (it != 0) 1 else 2)
        }
        p.validByte(SETTING_EMP_MULTIPOINT)?.takeIf { it == 1 || it == 2 }?.let {
            emitControl(ControlCommandIdentifiers.AUTOMATIC_CONNECTION_CONFIG, it)
        }
        emitControl(ControlCommandIdentifiers.LISTENING_MODE_CONFIGS, 0x0F)
    }

    private fun ByteArray.validByte(index: Int): Int? {
        if (index >= size) return null
        val v = this[index].toInt() and 0xFF
        return if (v == 0xFF) null else v
    }

    private fun emitAncMode(mode: Int) {
        if (mode == lastAncMode) return
        lastAncMode = mode
        emitControl(ControlCommandIdentifiers.LISTENING_MODE, mode)
    }

    private fun emitWearState(raw: Int) {
        if (raw == lastWearRaw) return
        lastWearRaw = raw
        val left = if ((raw and 0x10) != 0) EAR_IN else EAR_OUT
        val right = if ((raw and 0x01) != 0) EAR_IN else EAR_OUT
        logd { "Wear state: 0x${raw.toString(16)} -> L=$left R=$right" }
        callbacks.onAacpPacket(buildEarDetectionPacket(left, right))
    }

    private fun emitControl(id: ControlCommandIdentifiers, value: Int) {
        callbacks.onAacpPacket(buildControlPacket(id.value, byteArrayOf(value.toByte())))
    }

    private fun parseAndEmitBattery(p: ByteArray) {
        val isCheck = p.isNotEmpty() && p[0] == YFY_CHECK_DEVICE
        val sub = if (p.size > 1) p[1].toInt() and 0xFF else -1
        val isEvent = p.size >= 6 && p[0] == YFY_STATUS && (sub == 0 || sub == 1 || sub == 5 || sub == 6)

        if (isCheck) {
            if (p.size < 13 || (p[2].toInt() and 0x04) == 0) return
        } else if (!isEvent) {
            return
        }

        val off = if (isCheck) 9 else 2
        val rawR = p[off].toInt() and 0xFF
        val rawL = p[off + 1].toInt() and 0xFF
        val rawC = p[off + 2].toInt() and 0xFF
        val earStatus = p[off + 3].toInt() and 0xFF

        val both = (earStatus and 0x7F) == 5
        val leftPrimary = (earStatus and 0x80) != 0
        val (lLvl, lSt) = unpackBattery(if (both || leftPrimary) rawL else 0xFF)
        val (rLvl, rSt) = unpackBattery(if (both || !leftPrimary) rawR else 0xFF)
        val (cLvl, cSt) = unpackBattery(rawC)

        emitBattery(lLvl, lSt, rLvl, rSt, cLvl, cSt)
    }

    private fun emitBattery(lLvl: Int, lSt: Int, rLvl: Int, rSt: Int, cLvl: Int, cSt: Int) {
        val key = packBatteryKey(lLvl, lSt, rLvl, rSt, cLvl, cSt)
        if (key == lastBatteryKey) return
        lastBatteryKey = key
        Log.i(TAG, "Battery: L=$lLvl%($lSt) R=$rLvl%($rSt) Case=$cLvl%($cSt)")
        callbacks.onAacpPacket(buildBatteryPacket(lLvl, lSt, rLvl, rSt, cLvl, cSt))
    }

    private fun unpackBattery(raw: Int): Pair<Int, Int> {
        val level = raw and 0x7F
        if (level !in 0..100) return 0 to BatteryStatus.DISCONNECTED
        return level to if ((raw and 0x80) != 0) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING
    }

    private suspend fun readTwsBatteryFallback() {
        suspend fun role(r: Byte): Int? {
            val resp = request(
                buildFrame(CMD_TWS_GET_BATTERY, byteArrayOf(r)),
                matcher = {
                    it.cmd == CMD_TWS_GET_BATTERY &&
                        ((it.type == RACE_TYPE_INDICATION && it.payload.size >= 3 && it.payload[1] == r) ||
                            (it.type == RACE_TYPE_RESPONSE && it.payload.size == 1 && it.payload[0] != 0.toByte()))
                },
                timeoutMs = 1500
            ) ?: return null
            if (resp.payload[0] != 0.toByte() || resp.payload.size < 3) return null
            return (resp.payload[2].toInt() and 0xFF).takeIf { it in 0..100 }
        }
        val agent = role(0)
        val partner = role(1)
        if (agent != null || partner != null) {
            emitBattery(
                agent ?: 0, if (agent != null) BatteryStatus.NOT_CHARGING else BatteryStatus.DISCONNECTED,
                partner ?: 0, if (partner != null) BatteryStatus.NOT_CHARGING else BatteryStatus.DISCONNECTED,
                0, BatteryStatus.DISCONNECTED
            )
        }
    }

    /** Translates outgoing AACP control commands to YFY settings, coalescing rapid updates. */
    fun handleOutgoingControlCommand(identifier: Byte, value: ByteArray): Boolean {
        if (!isConnected) return false
        val id = ControlCommandIdentifiers.fromByte(identifier) ?: return true
        if (!isVerifiedYfy) return true
        val v0 = if (value.isNotEmpty()) value[0].toInt() and 0xFF else 0

        val raw = lastRawSettings
        val timing = raw?.validByte(SETTING_PRESS_TIMING) ?: 0x11
        fun supported(settingId: Int): Boolean = raw == null || raw.validByte(settingId) != null

        when (id) {
            ControlCommandIdentifiers.LISTENING_MODE -> if (supported(SETTING_ANC_MODE)) queueSetting(SETTING_ANC_MODE, v0.coerceIn(1, 4))
            ControlCommandIdentifiers.EAR_DETECTION_CONFIG -> if (supported(SETTING_IN_EAR_DETECTION)) queueSetting(SETTING_IN_EAR_DETECTION, if (v0 == 1) 1 else 0)
            ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG -> if (supported(SETTING_CONVERSATION_AWARENESS)) queueSetting(SETTING_CONVERSATION_AWARENESS, if (v0 == 1) 1 else 2)
            ControlCommandIdentifiers.DOUBLE_CLICK_INTERVAL -> if (supported(SETTING_PRESS_TIMING)) queueSetting(SETTING_PRESS_TIMING, (timing and 0xF0) or v0.coerceIn(0, 2))
            ControlCommandIdentifiers.CLICK_HOLD_INTERVAL -> if (supported(SETTING_PRESS_TIMING)) queueSetting(SETTING_PRESS_TIMING, ((v0.coerceIn(0, 2)) shl 4) or (timing and 0x0F))
            ControlCommandIdentifiers.IN_CASE_TONE_CONFIG -> if (supported(SETTING_CASE_CHIME)) queueSetting(SETTING_CASE_CHIME, if (v0 == 1) 1 else 0)
            ControlCommandIdentifiers.CROWN_ROTATION_DIRECTION -> if (supported(SETTING_DIGITAL_CROWN)) queueSetting(SETTING_DIGITAL_CROWN, if (v0 == 1) 1 else 0)
            ControlCommandIdentifiers.CALL_MANAGEMENT_CONFIG -> if (supported(SETTING_END_CALL)) {
                val b1 = if (value.size > 1) value[1].toInt() and 0xFF else 0x03
                queueSetting(SETTING_END_CALL, if (b1 == 0x02) 0 else 1)
            }
            ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG -> if (supported(SETTING_ADAPTIVE_ANC)) queueSetting(SETTING_ADAPTIVE_ANC, if (v0 == 1) 1 else 0)
            ControlCommandIdentifiers.AUTOMATIC_CONNECTION_CONFIG -> {
                val cur = raw?.validByte(SETTING_EMP_MULTIPOINT)
                if (cur == 1 || cur == 2) queueSetting(SETTING_EMP_MULTIPOINT, if (v0 == 1) 1 else 2)
            }
            ControlCommandIdentifiers.ALLOW_OFF_OPTION -> Unit
            else -> logd { "No YFY mapping for ${id.name}" }
        }
        return true
    }

    private fun queueSetting(settingId: Int, value: Int) {
        pendingSettings[settingId] = value
        synchronized(stateLock) {
            if (settingsFlushJob?.isActive == true) return
            settingsFlushJob = scope.launch {
                do {
                    while (pendingSettings.isNotEmpty() && isConnected) {
                        val it = pendingSettings.entries.iterator()
                        if (!it.hasNext()) break
                        val entry = it.next()
                        val id = entry.key
                        val v = entry.value
                        pendingSettings.remove(id, v)
                        val ok = writeSetting(id, v)
                        logd { "SET_SETTING id=$id val=$v ok=$ok" }
                    }
                    if (isConnected) {
                        delay(80)
                        if (pendingSettings.isEmpty()) {
                            requestSettings(1500)?.let {
                                lastRawSettings = it.copyOf()
                                emitSettings(it)
                            }
                        }
                    }
                } while (pendingSettings.isNotEmpty() && isConnected)
            }
        }
    }

    private suspend fun writeSetting(settingId: Int, value: Int): Boolean {
        if (useNewProtocol || lastRawSettings == null) {
            return writeSettingNew(settingId, value)
        }
        val base = lastRawSettings!!
        val payload = ByteArray(maxOf(38, base.size, settingId + 1))
        System.arraycopy(base, 0, payload, 0, base.size)
        payload[0] = YFY_SET_CONFIG_LEGACY
        payload[settingId] = (value and 0xFF).toByte()
        if (requestYfy(YFY_SET_CONFIG_LEGACY, payload, 1500) != null) return true
        return writeSettingNew(settingId, value).also { if (it) useNewProtocol = true }
    }

    private suspend fun writeSettingNew(settingId: Int, value: Int): Boolean {
        val payload = byteArrayOf(YFY_SET_SETTING, (settingId and 0xFF).toByte(), 0, 0, (value and 0xFF).toByte(), 0)
        return requestYfy(YFY_SET_SETTING, payload, 2000) != null
    }

    private suspend fun requestSettings(timeoutMs: Long): ByteArray? {
        val resp = requestYfy(YFY_GET_SETTINGS, GET_SETTINGS_PAYLOAD, timeoutMs) ?: return null
        return resp.payload.takeIf { it.size >= 10 }
    }

    private suspend fun requestYfy(subCmd: Byte, payload: ByteArray, timeoutMs: Long): RaceFrame? = request(
        buildFrame(CMD_YFY_VENDOR, payload),
        matcher = {
            it.cmd == CMD_YFY_VENDOR &&
                it.type == RACE_TYPE_RESPONSE &&
                it.payload.isNotEmpty() &&
                it.payload[0] == subCmd
        },
        timeoutMs = timeoutMs
    )

    private suspend fun requestSimple(cmd: Int, timeoutMs: Long = 1200): ByteArray? = request(
        buildFrame(cmd, EMPTY_BYTES),
        matcher = { it.cmd == cmd && it.type == RACE_TYPE_RESPONSE },
        timeoutMs = timeoutMs
    )?.payload

    /**
     * Persists a Bluetooth rename to Airoha NVKEYs (0xF203 / 0xF202 / 0x3901) on both primary
     * and AWS partner earbuds, verifying readback after writing.
     */
    fun rename(name: String): Boolean {
        if (!isConnected || !isVerifiedYfy) return false
        val clean = name.trim()
        val bytes = clean.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > 32 || clean.contains('\u0000')) {
            Log.w(TAG, "Rejecting invalid rename value (len=${bytes.size} bytes)")
            return false
        }
        scope.launch {
            renameMutex.withLock {
                if (!isConnected || !isVerifiedYfy) return@withLock
                val peer = getPeerDestination() ?: run {
                    delay(200)
                    getPeerDestination()
                }
                if (peer == null) {
                    Log.w(TAG, "Rename aborted: both earbuds must be connected to sync name safely")
                    return@withLock
                }
                val keys = intArrayOf(NVKEY_BT_NAME, NVKEY_LE_NAME, NVKEY_APPLE_NAME)
                val toWrite = mutableListOf<Triple<Int, String?, String?>>()
                for (key in keys) {
                    val agent = readNvkey(key)
                    val partner = readPeerNvkey(key, peer)
                    if (agent == null || partner == null) {
                        Log.w(TAG, "Rename aborted: incomplete read for NVKEY 0x${key.toString(16)}")
                        return@withLock
                    }
                    val agentName = decodeName(agent)
                    val partnerName = decodeName(partner)
                    if (agent.isEmpty() && partner.isEmpty() && key != NVKEY_BT_NAME) continue
                    toWrite.add(Triple(key, agentName, partnerName))
                }
                for ((key, agentName, partnerName) in toWrite) {
                    if (agentName != clean && !writeNvkey(key, bytes)) {
                        Log.w(TAG, "Rename failed: primary rejected NVKEY 0x${key.toString(16)}")
                        return@withLock
                    }
                    if (partnerName != clean && !writePeerNvkey(key, bytes, peer)) {
                        Log.w(TAG, "Rename failed: partner rejected NVKEY 0x${key.toString(16)}")
                        return@withLock
                    }
                }
                for ((key, _, _) in toWrite) {
                    val a = decodeName(readNvkey(key))
                    val p = decodeName(readPeerNvkey(key, peer))
                    if (a != clean || p != clean) {
                        Log.w(TAG, "Rename verify mismatch on 0x${key.toString(16)}: primary='$a' partner='$p'")
                        return@withLock
                    }
                }
                Log.i(TAG, "Firmware rename verified on both earbuds: '$clean'")
            }
        }
        return true
    }

    private fun decodeName(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return String(bytes, Charsets.UTF_8).trimEnd('\u0000').trim().ifEmpty { null }
    }

    private fun buildWriteNvkeyFrame(nvkey: Int, value: ByteArray): ByteArray {
        val payload = ByteArray(2 + value.size)
        payload[0] = (nvkey and 0xFF).toByte()
        payload[1] = ((nvkey ushr 8) and 0xFF).toByte()
        System.arraycopy(value, 0, payload, 2, value.size)
        return buildFrame(CMD_NVKEY_WRITE, payload)
    }

    private fun buildReadNvkeyFrame(nvkey: Int, maxLen: Int = 256): ByteArray = buildFrame(
        CMD_NVKEY_READ,
        byteArrayOf(
            (nvkey and 0xFF).toByte(), ((nvkey ushr 8) and 0xFF).toByte(),
            (maxLen and 0xFF).toByte(), ((maxLen ushr 8) and 0xFF).toByte()
        )
    )

    private fun buildRelayFrame(inner: ByteArray, peer: Pair<Byte, Byte>): ByteArray {
        val payload = ByteArray(2 + inner.size)
        payload[0] = peer.first
        payload[1] = peer.second
        System.arraycopy(inner, 0, payload, 2, inner.size)
        return buildFrame(CMD_RELAY_PASS_TO_DST, payload)
    }

    private suspend fun getPeerDestination(timeoutMs: Long = 1200): Pair<Byte, Byte>? {
        val p = requestSimple(CMD_RELAY_GET_AVA_DST, timeoutMs) ?: return null
        var i = 0
        while (i + 1 < p.size) {
            if (p[i] == AWS_PEER_TYPE) return p[i] to p[i + 1]
            i += 2
        }
        return null
    }

    private suspend fun relayRaceFrame(
        inner: ByteArray,
        peer: Pair<Byte, Byte>,
        expectedInnerCmd: Int,
        timeoutMs: Long = 2500
    ): RaceFrame? {
        val resp = request(
            buildRelayFrame(inner, peer),
            matcher = { f ->
                if (f.cmd != CMD_RELAY_PASS_TO_DST) return@request false
                val p = f.payload
                if (f.type == RACE_TYPE_RESPONSE) return@request p.size == 1 && p[0] != 0.toByte()
                f.type == RACE_TYPE_INDICATION &&
                    p.size >= 8 &&
                    p[0] == peer.first &&
                    p[1] == peer.second &&
                    p[2] == RACE_HEAD &&
                    p[3] == RACE_TYPE_RESPONSE &&
                    ((p[4].toInt() and 0xFF) or ((p[5].toInt() and 0xFF) shl 8)) == p.size - 6 &&
                    ((p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8)) == expectedInnerCmd
            },
            timeoutMs = timeoutMs
        ) ?: return null
        return if (resp.type == RACE_TYPE_INDICATION) resp else null
    }

    private suspend fun writeNvkey(nvkey: Int, value: ByteArray, timeoutMs: Long = 1800): Boolean {
        val resp = request(
            buildWriteNvkeyFrame(nvkey, value),
            matcher = { it.cmd == CMD_NVKEY_WRITE && it.type == RACE_TYPE_RESPONSE },
            timeoutMs = timeoutMs
        ) ?: return false
        return resp.payload.isNotEmpty() && resp.payload[0] == 0.toByte()
    }

    private suspend fun readPeerNvkey(nvkey: Int, peer: Pair<Byte, Byte>, timeoutMs: Long = 2500): ByteArray? {
        val reply = relayRaceFrame(buildReadNvkeyFrame(nvkey), peer, CMD_NVKEY_READ, timeoutMs) ?: return null
        if (reply.payload.size < 10) return null
        val len = (reply.payload[8].toInt() and 0xFF) or ((reply.payload[9].toInt() and 0xFF) shl 8)
        return if (reply.payload.size >= 10 + len) reply.payload.copyOfRange(10, 10 + len) else null
    }

    private suspend fun writePeerNvkey(nvkey: Int, value: ByteArray, peer: Pair<Byte, Byte>, timeoutMs: Long = 2500): Boolean {
        val reply = relayRaceFrame(buildWriteNvkeyFrame(nvkey, value), peer, CMD_NVKEY_WRITE, timeoutMs) ?: return false
        return reply.payload.size >= 9 && reply.payload[8] == 0.toByte()
    }

    private suspend fun readNvkey(nvkey: Int, maxLen: Int = 256): ByteArray? {
        val resp = request(
            buildReadNvkeyFrame(nvkey, maxLen),
            matcher = { it.cmd == CMD_NVKEY_READ && it.type == RACE_TYPE_RESPONSE },
            timeoutMs = 1200
        ) ?: return null
        if (resp.payload.size < 2) return null
        val len = (resp.payload[0].toInt() and 0xFF) or ((resp.payload[1].toInt() and 0xFF) shl 8)
        return if (resp.payload.size >= 2 + len) resp.payload.copyOfRange(2, 2 + len) else null
    }

    /**
     * Strictly serializes RACE request/response RPCs over RFCOMM (Airoha drops concurrent frames).
     */
    private suspend fun request(
        frame: ByteArray,
        matcher: (RaceFrame) -> Boolean,
        timeoutMs: Long = 2000
    ): RaceFrame? = rpcMutex.withLock {
        val deferred = CompletableDeferred<RaceFrame>()
        val waiter = PendingWaiter(matcher, deferred)
        waiters.add(waiter)
        val sent = try {
            val out = outputStream ?: return@withLock null
            logd { "TX: ${frame.toHexString()}" }
            out.write(frame)
            out.flush()
            true
        } catch (e: Exception) {
            logd { "TX failed: ${e.message}" }
            false
        }
        if (!sent) {
            waiters.remove(waiter)
            return@withLock null
        }
        try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            waiters.remove(waiter)
        }
    }

    private fun decodeAscii(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 32..126) sb.append(c.toChar())
            else if (c == 0 && sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
        }
        return sb.toString().trim().ifEmpty { null }
    }

    private fun cleanupState(expectedSocket: BluetoothSocket? = null, clearConnecting: Boolean = true): Boolean {
        synchronized(stateLock) {
            val cur = socket
            if (expectedSocket != null && cur !== expectedSocket) return false
            val shouldNotify = callbacksFired
            isConnected = false
            isVerifiedYfy = false
            callbacksFired = false
            lastBatteryKey = -1L
            lastAncMode = -1
            lastWearRaw = -1
            pendingSettings.clear()
            settingsFlushJob?.cancel()
            settingsFlushJob = null
            waiters.forEach { it.deferred.cancel() }
            waiters.clear()
            if (cur != null && BluetoothConnectionManager.airohaSocket === cur) {
                BluetoothConnectionManager.airohaConnected = false
                BluetoothConnectionManager.airohaSocket = null
                BluetoothConnectionManager.replicaVendorLabel.value = null
            }
            if (clearConnecting) BluetoothConnectionManager.isConnecting.value = false
            socket = null
            inputStream = null
            outputStream = null
            return shouldNotify
        }
    }

    fun close(clearConnecting: Boolean = true) {
        readerJob?.cancel()
        readerJob = null
        runCatching { socket?.close() }
        cleanupState(clearConnecting = clearConnecting)
    }

    fun destroy() {
        close()
        scope.cancel()
    }
}
