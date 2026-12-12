package com.tiggy.bako.data

import java.util.Locale

enum class ChatAttachmentKind { Image, Audio, Document, Unsupported }

/**
 * Pure-Kotlin attachment classifier for the unified "+" file picker in Chat.
 * Routes user-picked files automatically to vision (image), offline ASR (audio),
 * or document text extraction (PDF/DOCX/Markdown/HTML/code/plain text).
 */
object ChatAttachmentClassifier {
    private val AUDIO_EXTS = setOf("wav", "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "amr", "3gp", "wma", "mka", "weba")
    private val DOC_EXTS = setOf(
        "pdf", "docx", "txt", "md", "markdown", "html", "htm", "csv", "tsv", "json", "jsonl",
        "xml", "yaml", "yml", "toml", "ini", "cfg", "conf", "log", "sql", "rtf",
        "kt", "kts", "java", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx",
        "c", "h", "cpp", "cc", "cxx", "hpp", "rs", "go", "swift", "rb", "php",
        "sh", "bash", "zsh", "gradle", "properties", "css", "scss", "vue", "svelte"
    )
    private val UNSUPPORTED_BINARY_EXTS = setOf("apk", "exe", "dll", "so", "bin", "dmg", "iso", "tar", "gz", "7z", "rar", "mp4", "mkv", "mov", "avi", "webm")

    fun classify(fileName: String?, mimeType: String?, headerBytes: ByteArray = ByteArray(0)): ChatAttachmentKind {
        val name = fileName.orEmpty().trim()
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = mimeType.orEmpty().trim().lowercase(Locale.US)

        if (isImage(name, ext, mime, headerBytes)) return ChatAttachmentKind.Image
        if (isAudio(ext, mime, headerBytes)) return ChatAttachmentKind.Audio
        if (isDocument(ext, mime, headerBytes)) return ChatAttachmentKind.Document
        if (ext in UNSUPPORTED_BINARY_EXTS) return ChatAttachmentKind.Unsupported
        if (headerBytes.isNotEmpty() && looksLikePlainText(headerBytes)) return ChatAttachmentKind.Document
        return ChatAttachmentKind.Unsupported
    }

    private fun isImage(name: String, ext: String, mime: String, bytes: ByteArray): Boolean {
        if (DocumentTextExtractor.isImageInput(name, mime, bytes)) return true
        // GIF87a / GIF89a
        if (bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte()) return true
        // BMP
        if (bytes.size >= 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) return true
        // ISO BMFF HEIC / HEIF / AVIF ("....ftypheic" / "....ftypmif1" / "....ftypavif")
        if (bytes.size >= 12 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() && bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()) {
            val brand = String(bytes, 8, 4, Charsets.US_ASCII).lowercase(Locale.US)
            if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis")) return true
        }
        return ext in setOf("heic", "heif", "avif", "bmp", "gif", "webp", "png", "jpg", "jpeg")
    }

    private fun isAudio(ext: String, mime: String, bytes: ByteArray): Boolean {
        if (mime.startsWith("audio/")) return true
        if (ext in AUDIO_EXTS) return true
        // RIFF....WAVE
        if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() && bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()) return true
        // ID3 (MP3)
        if (bytes.size >= 3 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) return true
        // fLaC
        if (bytes.size >= 4 && bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()) return true
        // OggS
        if (bytes.size >= 4 && bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() && bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()) return true
        return false
    }

    private fun isDocument(ext: String, mime: String, bytes: ByteArray): Boolean {
        if (ext in DOC_EXTS) return true
        if (mime.startsWith("text/")) return true
        if (mime in setOf(
                "application/pdf",
                "application/json",
                "application/xml",
                "application/javascript",
                "application/x-yaml",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            )) return true
        // %PDF-
        if (bytes.size >= 5 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte() && bytes[4] == '-'.code.toByte()) return true
        return false
    }

    private fun looksLikePlainText(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 512)
        if (sampleLen == 0) return false
        var controlCount = 0
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return false
            if (b < 0x09 || (b in 0x0E..0x1F)) controlCount++
        }
        return controlCount * 10 <= sampleLen
    }
}
