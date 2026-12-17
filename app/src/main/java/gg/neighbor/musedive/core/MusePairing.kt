// Portions translated from the Muse Gadget SDK (linux/src/musegadget/) and MuseDive for iPhone.
// Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.core

import org.json.JSONObject

object MuseConstants {
    const val SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c"
    const val RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01"
    const val TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c"
    const val DEFAULT_API_BASE = "https://api.muse.ai"
    const val DEFAULT_NOISE_HOST = "hatch.metaaivm.com"
    val ALLOWED_API_URLS = setOf("https://api.muse.ai", "https://hatch-api.meta.ai")
    val ALLOWED_NOISE_HOSTS = setOf("hatch.metaaivm.com")
}

object MuseServerHosts {
    fun apiAllowed(url: String?): Boolean {
        if (url.isNullOrEmpty()) return true
        return url in MuseConstants.ALLOWED_API_URLS
    }

    fun noiseAllowed(host: String?): Boolean {
        if (host.isNullOrEmpty()) return true
        return host in MuseConstants.ALLOWED_NOISE_HOSTS
    }

    fun apiRoot(apiUrlV2: String?): String {
        val chosen = if (apiAllowed(apiUrlV2)) apiUrlV2.orEmpty() else ""
        val base = chosen.ifEmpty { MuseConstants.DEFAULT_API_BASE }
        return if (base.endsWith("/")) base.dropLast(1) else base
    }

    fun noiseHost(saved: String?): String {
        if (saved.isNullOrEmpty() || !noiseAllowed(saved)) {
            return MuseConstants.DEFAULT_NOISE_HOST
        }
        return saved
    }
}

data class MusePairingRecord(
    val nodeId: String,
    val accessToken: String,
    val refreshToken: String,
    val username: String = "",
    val apiUrl: String = "",
    val apiUrlV2: String = MuseConstants.DEFAULT_API_BASE,
    val noiseHost: String = MuseConstants.DEFAULT_NOISE_HOST,
    val preferredVmId: String = "",
    val sdkToken: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("node_id", nodeId)
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("username", username)
        put("api_url", apiUrl)
        put("api_url_v2", apiUrlV2)
        put("noise_host", noiseHost)
        put("preferred_vm_id", preferredVmId)
        if (!sdkToken.isNullOrEmpty()) put("sdk_token", sdkToken)
    }

    companion object {
        fun fromJsonString(text: String): MusePairingRecord? {
            return try {
                val obj = JSONObject(text.trim())
                val nodeId = obj.optString("node_id", "").trim()
                val accessToken = obj.optString("access_token", "").trim()
                val refreshToken = obj.optString("refresh_token", "").trim()
                if (nodeId.isEmpty() || accessToken.isEmpty() || refreshToken.isEmpty()) return null
                MusePairingRecord(
                    nodeId = nodeId,
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    username = obj.optString("username", ""),
                    apiUrl = obj.optString("api_url", ""),
                    apiUrlV2 = obj.optString("api_url_v2", "").ifEmpty { MuseConstants.DEFAULT_API_BASE },
                    noiseHost = obj.optString("noise_host", "").ifEmpty { MuseConstants.DEFAULT_NOISE_HOST },
                    preferredVmId = obj.optString("preferred_vm_id", ""),
                    sdkToken = if (obj.has("sdk_token") && !obj.isNull("sdk_token")) {
                        obj.optString("sdk_token", "").ifEmpty { null }
                    } else null,
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class MuseVM(
    val vmId: String,
    val vmName: String,
    val vmUrl: String,
    val vmAuthToken: String,
    val isDefault: Boolean,
)

object MuseVMSelector {
    fun sessionId(vm: MuseVM): String {
        if (vm.vmId.isNotEmpty()) return vm.vmId
        val schemeIdx = vm.vmUrl.indexOf("://")
        if (schemeIdx < 0) return ""
        val host = vm.vmUrl.substring(schemeIdx + 3)
        val dotIdx = host.indexOf('.')
        if (dotIdx <= 0) return ""
        val label = host.substring(0, dotIdx)
        val valid = label.all { c ->
            (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '-'
        }
        return if (valid) label else ""
    }

    fun select(vms: List<MuseVM>, preferred: String): Pair<MuseVM, String>? {
        val valid = vms.mapNotNull { vm ->
            val sid = sessionId(vm)
            if (sid.isEmpty()) null else vm to sid
        }
        if (valid.isEmpty()) return null
        if (preferred.isNotEmpty()) {
            valid.firstOrNull { it.second == preferred }?.let { return it }
        }
        valid.firstOrNull { it.first.isDefault }?.let { return it }
        return valid.first()
    }
}
