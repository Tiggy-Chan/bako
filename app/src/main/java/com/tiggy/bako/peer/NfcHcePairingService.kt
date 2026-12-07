package com.tiggy.bako.peer

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets

/**
 * Holds the currently active `bako://connect?...` pairing URI for Android NFC HCE tap-to-pair.
 * When `null`, [NfcHcePairingService] returns `6A82` so normal NFC interactions are untouched.
 */
object NfcPairingPayloadHolder {
    private val _activeUri = MutableStateFlow<String?>(null)
    val activeUri: StateFlow<String?> = _activeUri.asStateFlow()

    fun setActiveConnectUri(uri: String?) {
        _activeUri.value = uri?.trim()?.takeIf { it.startsWith("bako://connect", ignoreCase = true) }
    }

    fun clear() {
        _activeUri.value = null
    }
}

/**
 * Pure-Kotlin NFC Forum Type 4 Tag (T4T v2.0) APDU state machine emulating an NDEF URI record
 * (`bako://connect?...`) so another Android phone can tap-to-pair without Android Beam.
 */
class NfcType4TagEmulator(
    private val uriProvider: () -> String?
) {
    private enum class SelectedFile { None, Application, CapabilityContainer, NdefFile }

    private var selected: SelectedFile = SelectedFile.None
    private var cachedNdefFile: ByteArray = ByteArray(2)

    fun reset() {
        selected = SelectedFile.None
    }

    fun processCommand(apdu: ByteArray): ByteArray {
        val activeUri = uriProvider()?.takeIf { it.isNotBlank() } ?: run {
            selected = SelectedFile.None
            return SW_FILE_NOT_FOUND
        }
        if (apdu.size < 4) return SW_WRONG_LENGTH

        val cla = apdu[0].toInt() and 0xFF
        val ins = apdu[1].toInt() and 0xFF
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF

        if (cla != 0x00) return SW_CLA_NOT_SUPPORTED

        // SELECT command (INS = 0xA4)
        if (ins == 0xA4) {
            if (apdu.size < 5) return SW_WRONG_LENGTH
            val lc = apdu[4].toInt() and 0xFF
            if (apdu.size < 5 + lc) return SW_WRONG_LENGTH
            val data = apdu.copyOfRange(5, 5 + lc)

            // SELECT NDEF Tag Application AID: D2 76 00 00 85 01 01
            if (p1 == 0x04 && p2 == 0x00 && data.contentEquals(NDEF_AID)) {
                selected = SelectedFile.Application
                cachedNdefFile = buildNdefFileBytes(activeUri)
                return SW_OK
            }
            // SELECT File by FID (P1=0x00, P2=0x0C)
            if (p1 == 0x00 && (p2 == 0x0C || p2 == 0x00) && selected != SelectedFile.None) {
                if (data.contentEquals(CC_FILE_ID)) {
                    selected = SelectedFile.CapabilityContainer
                    return SW_OK
                }
                if (data.contentEquals(NDEF_FILE_ID)) {
                    selected = SelectedFile.NdefFile
                    cachedNdefFile = buildNdefFileBytes(activeUri)
                    return SW_OK
                }
                return SW_FILE_NOT_FOUND
            }
            return SW_FILE_NOT_FOUND
        }

        // READ BINARY (INS = 0xB0)
        if (ins == 0xB0) {
            val offset = (p1 shl 8) or p2
            val leRaw = if (apdu.size >= 5) apdu[4].toInt() and 0xFF else 0
            val requestedLen = if (leRaw == 0) 256 else leRaw
            val fileBytes = when (selected) {
                SelectedFile.CapabilityContainer -> CC_FILE_BYTES
                SelectedFile.NdefFile -> cachedNdefFile
                else -> return SW_CONDITIONS_NOT_SATISFIED
            }
            if (offset >= fileBytes.size) return SW_WRONG_PARAMS
            val end = minOf(offset + requestedLen, fileBytes.size)
            val slice = fileBytes.copyOfRange(offset, end)
            return slice + SW_OK
        }

        return SW_INS_NOT_SUPPORTED
    }

    companion object {
        val NDEF_AID = byteArrayOf(0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01)
        val CC_FILE_ID = byteArrayOf(0xE1.toByte(), 0x03)
        val NDEF_FILE_ID = byteArrayOf(0xE1.toByte(), 0x04)

        // NFC Forum Type 4 Tag v2.0 Capability Container (15 bytes, read-only NDEF file up to 1024 bytes)
        val CC_FILE_BYTES = byteArrayOf(
            0x00, 0x0F, // CCLEN = 15
            0x20,       // Mapping Version 2.0
            0x00, 0xFF.toByte(), // MLe = 255 bytes
            0x00, 0xFF.toByte(), // MLc = 255 bytes
            0x04, 0x06, // NDEF File Control TLV (T=0x04, L=0x06)
            0xE1.toByte(), 0x04, // File ID = E104
            0x04, 0x00, // Max NDEF size = 1024 bytes
            0x00,       // Read access: open
            0xFF.toByte() // Write access: read-only
        )

        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
        val SW_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
        val SW_WRONG_PARAMS = byteArrayOf(0x6B, 0x00)
        val SW_CONDITIONS_NOT_SATISFIED = byteArrayOf(0x69, 0x85.toByte())
        val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D, 0x00)
        val SW_CLA_NOT_SUPPORTED = byteArrayOf(0x6E, 0x00)

        const val MAX_NDEF_FILE_BYTES = 1024

        /**
         * Encodes a UTF-8 URI into an NFC Type 4 NDEF file (`[2-byte big-endian NLEN][NDEF URI Record]`),
         * strictly bounded to CC's declared [MAX_NDEF_FILE_BYTES] (1024 bytes).
         */
        fun buildNdefFileBytes(uri: String): ByteArray {
            val uriBytes = uri.toByteArray(StandardCharsets.UTF_8)
            val payloadLen = 1 + uriBytes.size // 0x00 prefix code + full URI
            require(2 + (if (payloadLen <= 255) 4 else 7) + payloadLen <= MAX_NDEF_FILE_BYTES) {
                "NDEF URI exceeds CC max NDEF file size ($MAX_NDEF_FILE_BYTES bytes)"
            }
            val record = if (payloadLen <= 255) {
                ByteArray(4 + payloadLen).apply {
                    this[0] = 0xD1.toByte() // MB=1, ME=1, CF=0, SR=1, IL=0, TNF=0x01 (Well-Known)
                    this[1] = 0x01          // Type length = 1 ("U")
                    this[2] = payloadLen.toByte()
                    this[3] = 0x55          // 'U' (URI RTD)
                    this[4] = 0x00          // No abbreviation prefix
                    System.arraycopy(uriBytes, 0, this, 5, uriBytes.size)
                }
            } else {
                ByteArray(7 + payloadLen).apply {
                    this[0] = 0xC1.toByte() // SR=0 (32-bit payload length)
                    this[1] = 0x01
                    this[2] = ((payloadLen ushr 24) and 0xFF).toByte()
                    this[3] = ((payloadLen ushr 16) and 0xFF).toByte()
                    this[4] = ((payloadLen ushr 8) and 0xFF).toByte()
                    this[5] = (payloadLen and 0xFF).toByte()
                    this[6] = 0x55
                    this[7] = 0x00
                    System.arraycopy(uriBytes, 0, this, 8, uriBytes.size)
                }
            }
            val nlen = record.size
            return ByteArray(2 + nlen).apply {
                this[0] = ((nlen ushr 8) and 0xFF).toByte()
                this[1] = (nlen and 0xFF).toByte()
                System.arraycopy(record, 0, this, 2, nlen)
            }
        }
    }
}

/**
 * Android Host Card Emulation service exposing Bako's tap-to-pair `bako://connect?...` NDEF tag.
 */
class NfcHcePairingService : HostApduService() {
    private val emulator = NfcType4TagEmulator { NfcPairingPayloadHolder.activeUri.value }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val cmd = commandApdu ?: return NfcType4TagEmulator.SW_WRONG_LENGTH
        return emulator.processCommand(cmd)
    }

    override fun onDeactivated(reason: Int) {
        emulator.reset()
    }
}
