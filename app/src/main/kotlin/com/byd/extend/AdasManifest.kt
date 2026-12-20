package com.byd.extend

import android.content.pm.PackageManager
import com.byd.extend.sr.SrWire
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A single signed release, retained unchanged for the lifetime of a confirmed operation. */
internal class AdasManifest(val revision: Int, val bytes: Long, val digest: String, val document: String) {
    val url get() = BASE + fileName(revision)
    fun matches(identity: AdasIdentity) = identity.compatible && identity.revision == revision

    companion object {
        private const val BASE = "https://github.com/sunlixWhyNotAvailable/byd-turnsignal-cameraview/releases/download/supplementary-v1/"
        const val MAX_BYTES = 4096
        private fun fileName(revision: Int) = "byd-adas-103-r$revision.apk"
        private val http by lazy {
            OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).followSslRedirects(false).build()
        }

        fun fetch(pm: PackageManager): AdasManifest = try {
            val request = Request.Builder().url(BASE + "adas.json")
                .header("User-Agent", BuildConfig.UPDATE_USER_AGENT).header("Cache-Control", "no-cache").build()
            http.newCall(request).execute().use { response ->
                if (response.code != 200) throw IOException("ADAS manifest HTTP ${response.code}")
                val source = response.body!!.source()
                if (source.request(MAX_BYTES + 1L)) throw IOException("ADAS manifest exceeds $MAX_BYTES bytes")
                verify(source.readUtf8(), AdasPackage.manifestKey(pm))
            }
        } catch (error: AdasFailure) {
            throw error
        } catch (error: IOException) {
            throw AdasFailure(AdasProblem.Download, "Cannot fetch ADAS manifest", error)
        }

        fun verify(document: String, key: PublicKey): AdasManifest = try {
            require(document.length in 1..MAX_BYTES) { "Invalid ADAS manifest length" }
            val input = JSONTokener(document)
            val envelope = JSONObject(input)
            require(input.nextClean() == '\u0000') { "Trailing data in ADAS manifest" }
            val release = envelope.getJSONObject("release")
            require(envelope.length() == 2 && release.length() == 8 && release.get("schema") == 1 &&
                release.get("package") == SrWire.SR && release.get("versionCode") == 103 &&
                release.get("protocol") == SrWire.VERSION) { "Unsupported ADAS manifest" }
            val revision = release.get("revision") as Int
            val bytes = (release.get("size") as Int).toLong()
            val digest = release.get("sha256") as String
            val name = fileName(revision)
            require(revision > 0 && bytes > 0 && release.get("file") == name &&
                digest.matches(Regex("[0-9a-f]{64}"))) { "Invalid ADAS release metadata" }
            // Signature covers the compact release object in this fixed order, independent of JSON whitespace.
            val payload = """{"schema":1,"package":"${SrWire.SR}","versionCode":103,"protocol":${SrWire.VERSION},"revision":$revision,"file":"$name","size":$bytes,"sha256":"$digest"}"""
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(key)
            verifier.update(payload.toByteArray(Charsets.UTF_8))
            require(verifier.verify(Base64.getDecoder().decode(envelope.getString("signature")))) {
                "ADAS manifest signature mismatch"
            }
            AdasManifest(revision, bytes, digest, document)
        } catch (error: Exception) {
            throw AdasFailure(AdasProblem.Verification, "Cannot verify ADAS manifest", error)
        }
    }
}
