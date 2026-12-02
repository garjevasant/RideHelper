package com.vasant.cab

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import java.security.MessageDigest

/** Verifies release APK signing certificate and blocks re-signed / tampered builds. */
object AppIntegrity {
    private const val RELEASE_CERT_SHA256 =
        "a02ca9211e1478522705bc16737924c5f8b96acb34b9953ba3d4a4913695c3b4"

    @Volatile private var cachedTrusted: Boolean? = null

    fun isTrusted(context: Context): Boolean {
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable) return true
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) return false
        cachedTrusted?.let { return it }
        val ok = verifySignature(context)
        cachedTrusted = ok
        return ok
    }

    @Suppress("DEPRECATION")
    private fun verifySignature(context: Context): Boolean {
        return runCatching {
            val pm = context.packageManager
            val sigBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= 28) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = info.signingInfo ?: return false
                val signers = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                signers?.map { it.toByteArray() }.orEmpty()
            } else {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                info.signatures?.map { it.toByteArray() }.orEmpty()
            }
            if (sigBytes.isEmpty()) return false
            val md = MessageDigest.getInstance("SHA-256")
            sigBytes.any { raw ->
                val hex = md.digest(raw).joinToString("") { "%02x".format(it) }
                hex.equals(RELEASE_CERT_SHA256, ignoreCase = true)
            }
        }.getOrDefault(false)
    }
}
