package com.music.bitchord.auth

import android.webkit.CookieManager
import android.webkit.WebStorage

/**
 * Clears a provider extension's WebView session.
 *
 * Core owns cleanup so disconnecting an extension can't sign the next
 * sign-in straight back in. The extension supplies its own cookie domains
 * when it registers; core ships none.
 */
fun clearExtensionWebSession(cookieDomains: List<String> = emptyList()) {
    if (cookieDomains.isEmpty()) return
    val cookies = CookieManager.getInstance()
    for (url in cookieDomains) {
        val names = cookies.getCookie(url)?.split(";")
            ?.map { it.substringBefore("=").trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        for (name in names) {
            val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
            cookies.setCookie(url, expired)
            for (domain in cookieDomains) {
                val host = domain.removePrefix("https://").removePrefix("http://").substringBefore("/")
                if (host.isNotBlank()) cookies.setCookie(url, "$expired; Domain=.$host")
            }
        }
    }
    cookies.flush()
    runCatching {
        val storage = WebStorage.getInstance()
        cookieDomains.forEach { storage.deleteOrigin(it) }
    }
}
