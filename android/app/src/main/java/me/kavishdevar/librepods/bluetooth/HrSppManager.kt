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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.AirPodsInformation
import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.ControlCommandIdentifiers
import me.kavishdevar.librepods.data.BatteryStatus
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HR (BullSuper) AT-over-SPP backend for LibrePods.
 *
 * Implemented from the BullSuper / airreps-studio specification (untested on physical HR hardware).
 * Because HR shares the standard SPP UUID (0x1101) with many non-earbud accessories, callers MUST
 * gate probing behind [canProbeHr] (Apple AACP UUID present + L2CAP PSM 0x1001 rejected).
 * The device is only promoted to connected after answering `AT+CB` with `CB=` or `VER=`.
 */
class HrSppManager(
    private val callbacks: AirohaRaceManager.Callbacks,
    private val onProbeFailed: ((device: BluetoothDevice, reason: String) -> Unit)? = null
) {
    companion object {
        private const val TAG = "HrSpp"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        val SPP_PARCEL_UUID: ParcelUuid = ParcelUuid(SPP_UUID)
        val AACP_PARCEL_UUID: ParcelUuid = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

        private const val BATTERY_POLL_MS = 15_000L
        private const val DEFAULT_MODEL = "A3056"

        private val IC_MAP = mapOf(
            "02" to "AB1562",
            "02E" to "AB1562E",
            "03" to "AB1562A",
            "03E" to "AB1562AE",
            "03M" to "AB1562AM",
            "04" to "AB1562",
            "04E" to "AB1562E",
            "05E" to "AB1562AE",
            "06E" to "AB1562AE",
            "14E" to "AB1563E",
            "15E" to "AB1563E"
        )

        private val KEY_REGEX = Regex("^[A-Z0-9]+$")

        /** Safety gate: require BOTH Apple AACP UUID and Standard SPP UUID before probing 0x1101. */
        fun canProbeHr(device: BluetoothDevice): Boolean = try {
            @SuppressLint("MissingPermission")
            val uuids = device.uuids ?: return false
            uuids.contains(AACP_PARCEL_UUID) && uuids.contains(SPP_PARCEL_UUID)
        } catch (_: Exception) {
            false
        }

        private fun extractChipCode(ver: String): String {
            val parts = ver.split('_')
            for (part in parts) {
                val up = part.trim().uppercase()
                if (IC_MAP.containsKey(up)) return up
            }
            return parts.firstOrNull()?.trim()?.uppercase().orEmpty()
        }

        private fun chipLabel(code: String): String {
            val ic = IC_MAP[code] ?: "Airoha"
            return "$ic/HR"
        }

        // BullSuper AT+CE: 0=ANC, 1=Off, 2=Transparency, 3=Adaptive
        // LibrePods AACP LISTENING_MODE: 1=Off, 2=ANC, 3=Transparency, 4=Adaptive
        private fun hrAncToAacp(code: Int): Int = when (code) {
            0 -> 2
            1 -> 1
            2 -> 3
            3 -> 4
            else -> 1
        }

        private fun aacpToHrAnc(mode: Int): Int = when (mode) {
            2 -> 0
            1 -> 1
            3 -> 2
            4 -> 3
            else -> 1
        }

        private fun unpackBattery(raw: String?): Pair<Int, Int> {
            val n = raw?.trim()?.toIntOrNull() ?: return 0 to BatteryStatus.DISCONNECTED
            if (n < 0 || n == 127 || n == 255) return 0 to BatteryStatus.DISCONNECTED
            val charging = n >= 128
            val pct = if (charging) n - 128 else n
            if (pct !in 0..100) return 0 to BatteryStatus.DISCONNECTED
            return pct to if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING
        }

        private fun parseKeyValue(line: String): Pair<String, String>? {
            val eq = line.indexOf('=')
            if (eq <= 0) return null
            var key = line.substring(0, eq).trim().uppercase()
            if (key.startsWith("AT+")) key = key.substring(3)
            if (!KEY_REGEX.matches(key)) return null
            return key to line.substring(eq + 1).trim()
        }

        private fun logd(msg: () -> String) {
            if (BuildConfig.DEBUG) Log.d(TAG, msg())
        }
    }

    private class PendingLineWaiter(
        val prefix: String,
        val deferred: CompletableDeferred<String>
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val atMutex = Mutex()
    private val waiters = CopyOnWriteArrayList<PendingLineWaiter>()
    private val kvCache = ConcurrentHashMap<String, String>()
    private val connecting = AtomicBoolean(false)

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var inputStream: InputStream? = null
    @Volatile private var outputStream: OutputStream? = null
    @Volatile private var isConnected = false
    @Volatile private var isVerifiedHr = false
    @Volatile private var callbacksFired = false
    @Volatile private var lastRxAt = 0L
    @Volatile private var lastBatteryKey = -1L
    @Volatile private var lastAncMode = -1
    @Volatile private var keyLeft = 5
    @Volatile private var keyRight = 5
    @Volatile private var ancCycleMask = 7
    @Volatile private var supportsAnc = true
    @Volatile private var supportsConversationAwareness = false

    private var readerJob: Job? = null
    private var pollJob: Job? = null

    @SuppressLint("MissingPermission")
    fun connectAsync(adapter: BluetoothAdapter, device: BluetoothDevice) {
        if (isConnected || !connecting.compareAndSet(false, true)) return
        BluetoothConnectionManager.isConnecting.value = true

        scope.launch {
            var active: BluetoothSocket? = null
            try {
                runCatching { adapter.cancelDiscovery() }
                active = device.createRfcommSocketToServiceRecord(SPP_UUID)
                active.connect()
                startSession(active, device)
            } catch (e: Exception) {
                Log.w(TAG, "HR SPP connect failed for ${device.address}: ${e.message}")
                runCatching { active?.close() }
                if (active != null) cleanupState(expectedSocket = active, clearConnecting = false)
                onProbeFailed?.invoke(device, e.localizedMessage ?: "SPP connection failed")
            } finally {
                connecting.set(false)
                if (!isConnected) BluetoothConnectionManager.isConnecting.value = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun startSession(active: BluetoothSocket, device: BluetoothDevice) {
        val (inStream, outStream) = active.inputStream to active.outputStream
        synchronized(stateLock) {
            socket = active
            inputStream = inStream
            outputStream = outStream
            isConnected = true
            isVerifiedHr = false
            callbacksFired = false
            kvCache.clear()
        }
        startReader(active)

        val verified = runHandshake(device)
        if (!verified) {
            Log.i(TAG, "${device.address} did not answer HR AT+CB handshake; closing SPP")
            runCatching { active.close() }
            cleanupState(active)
            onProbeFailed?.invoke(device, "Device did not respond to HR/BullSuper protocol")
            return
        }

        val shouldNotify = synchronized(stateLock) {
            if (isConnected && socket === active) {
                isVerifiedHr = true
                callbacksFired = true
                BluetoothConnectionManager.airohaSocket = active
                BluetoothConnectionManager.airohaConnected = true
                BluetoothConnectionManager.isConnecting.value = false
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            callbacks.onConnected(device)
            startBatteryPolling()
        }
    }

    private fun startReader(active: BluetoothSocket) {
        readerJob?.cancel()
        readerJob = scope.launch {
            val stream = inputStream ?: return@launch
            val chunk = ByteArray(1024)
            var lineBuf = ByteArray(512)
            var lineLen = 0
            try {
                while (isConnected && socket === active) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    lastRxAt = System.currentTimeMillis()
                    for (i in 0 until read) {
                        val b = chunk[i]
                        if (b == '\r'.code.toByte() || b == '\n'.code.toByte()) {
                            if (lineLen > 0) {
                                val line = String(lineBuf, 0, lineLen, Charsets.UTF_8).trim()
                                lineLen = 0
                                if (line.isNotEmpty()) handleLine(line)
                            }
                        } else if (lineLen < 2048) {
                            if (lineLen == lineBuf.size) lineBuf = lineBuf.copyOf(lineBuf.size * 2)
                            lineBuf[lineLen++] = b
                        } else {
                            lineLen = 0 // drop runaway line
                        }
                    }
                }
            } catch (e: Exception) {
                logd { "Reader stopped: ${e.message}" }
            } finally {
                if (cleanupState(active)) {
                    callbacks.onDisconnected()
                }
            }
        }
    }

    private fun handleLine(line: String) {
        logd { "RX: $line" }
        parseKeyValue(line)?.let { (k, v) ->
            kvCache[k] = v
            if (isVerifiedHr) handleUnsolicited(k, v)
        }
        for (waiter in waiters) {
            if (line.contains(waiter.prefix)) {
                waiters.remove(waiter)
                waiter.deferred.complete(line)
                break
            }
        }
    }

    private fun handleUnsolicited(key: String, value: String) {
        when (key) {
            "CC" -> emitBatteryFromRaw(value)
            "CE" -> if (supportsAnc) value.toIntOrNull()?.let { emitAncMode(hrAncToAacp(it)) }
            "CD" -> emitControl(ControlCommandIdentifiers.EAR_DETECTION_CONFIG, if (value == "1") 1 else 2)
            "VAD" -> if (supportsConversationAwareness) {
                emitControl(ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG, if (value == "1") 1 else 2)
            }
            "CI" -> parseAndEmitKeyConfig(value)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runHandshake(device: BluetoothDevice): Boolean {
        val cbLine = sendAt("AT+CB", "CB=", 1800)
            ?: sendAt("AT+CB", "VER=", 1200)
            ?: return false

        // Wait briefly for the post-AT+CB burst to finish.
        val burstStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - burstStart < 200L) {
            delay(20)
            if (System.currentTimeMillis() - lastRxAt >= 40L) break
        }

        val cbRaw = kvCache["CB"]
            ?: cbLine.substringAfter("CB=", cbLine.substringAfter("VER=", "")).trim()
        val cbVal = cbRaw.substringBefore(',').trim()
        val chipCode = extractChipCode(cbVal)
        val hwRev = chipLabel(chipCode)

        val btName = cachedOrQuery("CA", "AT+CA", 900) ?: device.name ?: "AirPods"
        val ccRaw = cachedOrQuery("CC", "AT+CC", 900)
        val serial = cachedOrQuery("SN", "AT+SN", 800).orEmpty()
        val leftSerial = cachedOrQuery("SNL", "AT+SNL", 800).orEmpty()
        val rightSerial = cachedOrQuery("SNR", "AT+SNR", 800).orEmpty()

        val ceRaw = cachedOrQuery("CE", "AT+CE", 600)
        val cdRaw = cachedOrQuery("CD", "AT+CD", 600)
        val ciRaw = cachedOrQuery("CI", "AT+CI", 500)
        val vadRaw = kvCache["VAD"]
        val pro = kvCache["PRO"].orEmpty()
        val manu = kvCache["MANU"].orEmpty().ifEmpty { "BullSuper (HR)" }

        supportsAnc = !chipCode.contains("02") && !chipCode.contains("04") && !chipCode.contains("14")
        supportsConversationAwareness = vadRaw != null ||
            chipCode == "05E" || chipCode == "03M" || chipCode == "06E"

        BluetoothConnectionManager.replicaVendorLabel.value = "Airoha / BullSuper (HR) · $hwRev"
        Log.i(TAG, "HR handshake OK: chip='$hwRev' code='$chipCode' fw='$cbVal' pro='$pro'")

        val version3 = listOf(manu, pro).filter { it.isNotEmpty() }.joinToString(" / ")
        callbacks.onDeviceInfo(
            AirPodsInformation(
                name = btName,
                modelNumber = DEFAULT_MODEL,
                manufacturer = "Airoha / BullSuper (HR)",
                serialNumber = serial,
                version1 = cbVal.ifEmpty { "HR" },
                version2 = kvCache["VER"].orEmpty(),
                hardwareRevision = hwRev,
                updaterIdentifier = "",
                leftSerialNumber = leftSerial,
                rightSerialNumber = rightSerial,
                version3 = version3
            )
        )

        ccRaw?.let { emitBatteryFromRaw(it) }
        if (supportsAnc) {
            emitAncMode(hrAncToAacp(ceRaw?.toIntOrNull() ?: 1))
        }
        cdRaw?.let { emitControl(ControlCommandIdentifiers.EAR_DETECTION_CONFIG, if (it == "1") 1 else 2) }
        ciRaw?.let { parseAndEmitKeyConfig(it) }
        if (supportsConversationAwareness && vadRaw != null) {
            emitControl(ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG, if (vadRaw == "1") 1 else 2)
        }
        emitControl(ControlCommandIdentifiers.ALLOW_OFF_OPTION, 1)
        return true
    }

    private fun startBatteryPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && isConnected && isVerifiedHr) {
                delay(BATTERY_POLL_MS)
                if (!isConnected || !isVerifiedHr) break
                safeQuery("AT+CC", "CC=", 1200)?.let { emitBatteryFromRaw(it) }
            }
        }
    }

    fun refreshSettings() {
        if (!isConnected || !isVerifiedHr) return
        scope.launch {
            safeQuery("AT+CC", "CC=", 1000)?.let { emitBatteryFromRaw(it) }
            if (supportsAnc) {
                safeQuery("AT+CE", "CE=", 700)?.toIntOrNull()?.let { emitAncMode(hrAncToAacp(it)) }
            }
            safeQuery("AT+CD", "CD=", 700)?.let {
                emitControl(ControlCommandIdentifiers.EAR_DETECTION_CONFIG, if (it == "1") 1 else 2)
            }
            safeQuery("AT+CI", "CI=", 700)?.let { parseAndEmitKeyConfig(it) }
            if (supportsConversationAwareness) {
                safeQuery("AT+VAD", "VAD=", 700)?.let {
                    emitControl(ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG, if (it == "1") 1 else 2)
                }
            }
        }
    }

    /** Persists a Bluetooth rename via `AT+CA=<name>` and checks echo/readback. */
    fun rename(name: String): Boolean {
        if (!isConnected || !isVerifiedHr) return false
        val clean = name.trim()
        if (clean.isEmpty() || clean.length > 32 || clean.any { it.code < 0x20 || it.code == 0x7F }) {
            Log.w(TAG, "Rejecting invalid HR rename value (len=${clean.length})")
            return false
        }
        scope.launch {
            val confirmed = safeQuery("AT+CA=$clean", "CA=", 600)
                ?: safeQuery("AT+CA", "CA=", 1000)
            Log.i(TAG, "HR rename sent: '$clean' (confirmed='${confirmed ?: "no-echo"}')")
        }
        return true
    }

    fun handleOutgoingControlCommand(identifier: Byte, value: ByteArray): Boolean {
        if (!isConnected) return false
        val id = ControlCommandIdentifiers.fromByte(identifier) ?: return true
        if (!isVerifiedHr) return true
        val v0 = if (value.isNotEmpty()) value[0].toInt() and 0xFF else 0

        scope.launch {
            when (id) {
                ControlCommandIdentifiers.LISTENING_MODE -> if (supportsAnc) {
                    val code = aacpToHrAnc(v0.coerceIn(1, 4))
                    val confirmed = safeQuery("AT+CE=$code", "CE=", 600)
                        ?: safeQuery("AT+CE", "CE=", 800)
                    val finalMode = hrAncToAacp(confirmed?.toIntOrNull() ?: code)
                    lastAncMode = finalMode
                    emitControl(ControlCommandIdentifiers.LISTENING_MODE, finalMode)
                }
                ControlCommandIdentifiers.LISTENING_MODE_CONFIGS -> {
                    val mask = v0 and 0x0F
                    if (mask != 0) {
                        ancCycleMask = mask
                        sendCommand("AT+CI=$keyLeft,$keyRight,$mask")
                    }
                }
                ControlCommandIdentifiers.EAR_DETECTION_CONFIG -> {
                    sendCommand("AT+CD=${if (v0 == 1) 1 else 0}")
                }
                ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG -> if (supportsConversationAwareness) {
                    sendCommand("AT+VAD=${if (v0 == 1) 1 else 0}")
                }
                else -> logd { "Ignoring unsupported HR command: $id" }
            }
        }
        return true
    }

    private fun parseAndEmitKeyConfig(raw: String) {
        val parts = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.isNotEmpty()) keyLeft = parts[0]
        if (parts.size > 1) keyRight = parts[1]
        if (parts.size > 2) {
            val mask = parts[2] and 0x0F
            if (mask != 0) ancCycleMask = mask
        }
        emitControl(ControlCommandIdentifiers.LISTENING_MODE_CONFIGS, ancCycleMask)
    }

    private fun emitBatteryFromRaw(raw: String) {
        val parts = raw.split(',')
        val (lLvl, lSt) = unpackBattery(parts.getOrNull(0))
        val (rLvl, rSt) = unpackBattery(parts.getOrNull(1))
        val (cLvl, cSt) = unpackBattery(parts.getOrNull(2))
        val key = AirohaRaceManager.packBatteryKey(lLvl, lSt, rLvl, rSt, cLvl, cSt)
        if (key == lastBatteryKey) return
        lastBatteryKey = key
        Log.i(TAG, "Battery: L=$lLvl%($lSt) R=$rLvl%($rSt) Case=$cLvl%($cSt)")
        callbacks.onAacpPacket(AirohaRaceManager.buildBatteryPacket(lLvl, lSt, rLvl, rSt, cLvl, cSt))
    }

    private fun emitAncMode(mode: Int) {
        if (mode == lastAncMode) return
        lastAncMode = mode
        emitControl(ControlCommandIdentifiers.LISTENING_MODE, mode)
    }

    private fun emitControl(id: ControlCommandIdentifiers, value: Int) {
        callbacks.onAacpPacket(AirohaRaceManager.buildControlPacket(id.value, byteArrayOf(value.toByte())))
    }

    private suspend fun cachedOrQuery(key: String, cmd: String, timeoutMs: Long): String? =
        kvCache[key] ?: safeQuery(cmd, "$key=", timeoutMs)

    private suspend fun safeQuery(cmd: String, prefix: String, timeoutMs: Long): String? {
        val line = sendAt(cmd, prefix, timeoutMs) ?: return null
        val idx = line.indexOf(prefix)
        return if (idx >= 0) line.substring(idx + prefix.length).trim() else null
    }

    private suspend fun sendCommand(cmd: String): Boolean = atMutex.withLock {
        writeLineLocked(cmd)
    }

    private fun writeLineLocked(cmd: String): Boolean = try {
        val out = outputStream ?: return false
        logd { "TX: $cmd" }
        out.write("$cmd\r\n".toByteArray(Charsets.UTF_8))
        out.flush()
        true
    } catch (e: Exception) {
        logd { "TX failed: ${e.message}" }
        false
    }

    private suspend fun sendAt(cmd: String, expectedPrefix: String, timeoutMs: Long): String? =
        atMutex.withLock {
            val deferred = CompletableDeferred<String>()
            val waiter = PendingLineWaiter(expectedPrefix, deferred)
            waiters.add(waiter)
            if (!writeLineLocked(cmd)) {
                waiters.remove(waiter)
                return@withLock null
            }
            try {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } finally {
                waiters.remove(waiter)
            }
        }

    private fun cleanupState(expectedSocket: BluetoothSocket? = null, clearConnecting: Boolean = true): Boolean {
        synchronized(stateLock) {
            val cur = socket
            if (expectedSocket != null && cur !== expectedSocket) return false
            val shouldNotify = callbacksFired
            isConnected = false
            isVerifiedHr = false
            callbacksFired = false
            lastBatteryKey = -1L
            lastAncMode = -1
            pollJob?.cancel()
            pollJob = null
            waiters.forEach { it.deferred.cancel() }
            waiters.clear()
            kvCache.clear()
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

    fun close() {
        readerJob?.cancel()
        readerJob = null
        pollJob?.cancel()
        pollJob = null
        runCatching { socket?.close() }
        cleanupState()
    }

    fun destroy() {
        close()
        scope.cancel()
    }
}
