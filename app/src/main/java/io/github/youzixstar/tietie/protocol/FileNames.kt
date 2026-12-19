package io.github.youzixstar.tietie.protocol

import java.io.File

/** Helpers for text limits and received file names. */
object Utf8 {
    fun byteLength(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** Cuts [text] at a code point boundary so its UTF-8 form is at most [maxBytes]. */
    fun truncate(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (byteLength(text) <= maxBytes) return text
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val piece = String(Character.toChars(cp))
            val size = piece.toByteArray(Charsets.UTF_8).size
            if (used + size > maxBytes) break
            out.append(piece)
            used += size
            i += Character.charCount(cp)
        }
        return out.toString()
    }
}

object FileNames {
    private const val MAX_NAME_BYTES = 200

    /**
     * Makes an untrusted file name safe for app-private storage: strips path
     * components and control characters, replaces reserved characters and
     * bounds the UTF-8 length.
     */
    fun sanitize(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString {
            for (ch in base) {
                when {
                    ch.code < 0x20 || ch.code == 0x7F -> Unit
                    ch in "<>:\"|?*" -> append('_')
                    else -> append(ch)
                }
            }
        }.trim().trimEnd('.', ' ')

        val limited = fitBytes(cleaned, MAX_NAME_BYTES)
        return limited.ifEmpty { "file" }
    }

    /** Returns a non-existing file in [dir], appending " (n)" before the extension if needed. */
    fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (true) {
            candidate = File(dir, "$stem ($index)$extension")
            if (!candidate.exists()) return candidate
            index++
        }
    }

    private fun fitBytes(value: String, maxBytes: Int): String {
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val piece = String(Character.toChars(cp))
            val size = piece.toByteArray(Charsets.UTF_8).size
            if (used + size > maxBytes) break
            out.append(piece)
            used += size
            i += Character.charCount(cp)
        }
        return out.toString()
    }
}
