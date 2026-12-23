package com.byd.extend

import android.content.Context
import java.io.IOException

internal object TabletVin {
    private val number = Regex("[A-HJ-NPR-Z0-9]{17}")
    private val field = Regex("""(?i)\bVIN\b\s*[:=]\s*["']?([a-z0-9]+)\b""")
    private val line = Regex("""(?im)^[ \t]*VIN[ \t]+([a-z0-9]{17})[ \t]*$""")
    private val denied = Regex("""(?i)\b(permission denial|permission denied|securityexception|not allowed)\b""")

    fun parse(value: String, dump: Boolean): String {
        val source = if (dump) "AutoiotService" else "sys.vin"
        if (denied.containsMatchIn(value)) throw SecurityException("$source permission denied")
        val entries = if (dump) (field.findAll(value) + line.findAll(value))
            .map { it.groupValues[1].uppercase(java.util.Locale.ROOT) }.distinct().toList()
            else listOfNotNull(value.trim().takeIf { it.isNotEmpty() })
        if (entries.isEmpty()) throw IOException("$source VIN missing")
        if (entries.size != 1) throw IOException("$source ambiguous VIN")
        return entries.single().uppercase(java.util.Locale.ROOT).also {
            if (!number.matches(it)) throw IOException("$source invalid VIN format")
        }
    }

    fun read(context: Context): String {
        fun fetch(dump: Boolean): String {
            val command = if (dump) "dumpsys activity service com.byd.autoiot.service/.AutoiotService"
                else "getprop sys.vin"
            // Dedicated bounded streams never include command output in ADB diagnostics.
            val result = LocalAdbClient.executeDedicatedText(context, command, 1024L * 1024, 10000, null, null)
            if (!result.ok) throw IOException("$command exit=" + result.exitCode + " " + result.error, result.cause)
            return parse(result.output, dump)
        }
        return try { fetch(false) } catch (first: Exception) {
            try { fetch(true) } catch (second: Exception) {
                first.addSuppressed(second)
                throw first
            }
        }
    }
}
