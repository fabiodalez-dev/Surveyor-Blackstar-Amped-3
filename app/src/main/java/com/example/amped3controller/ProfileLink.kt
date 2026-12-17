package com.example.amped3controller

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * A profile as a link, `surveyor://cab?v=1&d=…`: the export JSON without indentation, deflated
 * and base64url. A profile is 260 bytes of coefficients plus its provenance, about 700 characters
 * once packed, which a QR code holds comfortably and a phone camera opens straight into the app.
 */
object ProfileLink {
    const val PREFIX = "surveyor://cab?v=1&d="

    fun encode(exportJson: String): String {
        val json = org.json.JSONObject(exportJson).toString().toByteArray(Charsets.UTF_8)
        val deflater = Deflater(9)
        deflater.setInput(json); deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    /** The JSON inside a link; throws on anything that is not one, or that inflates past 256 KiB. */
    fun decode(link: String): String {
        val data = Regex("""^surveyor://cab\?(?:.*&)?d=([A-Za-z0-9_-]+)""").find(link.trim())?.groupValues?.get(1) ?: error("not a Surveyor link")
        val packed = Base64.getUrlDecoder().decode(data)
        require(packed.size < 64 * 1024) { "link too large" }
        val inflater = Inflater()
        try {
            inflater.setInput(packed)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) error("truncated link")
                out.write(buffer, 0, n)
                require(out.size() < 256 * 1024) { "link too large" }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally { inflater.end() }
    }
}
