package com.echoflow.app.llm

import java.net.URI

internal object RelayUrlPolicy {
    fun resolve(value: String, debug: Boolean): String {
        val url = value.trim().trimEnd('/')
        val uri = runCatching { URI(url) }.getOrNull() ?: return ""
        if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            (uri.port != -1 && uri.port !in 1..65535)) return ""
        if (uri.scheme == "https") return url
        if (debug && uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") &&
            uri.port == 8787 && uri.rawPath.isNullOrEmpty()) return url
        return ""
    }
}
