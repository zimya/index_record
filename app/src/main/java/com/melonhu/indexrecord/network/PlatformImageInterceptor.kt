package com.melonhu.indexrecord.network

import com.melonhu.indexrecord.legacy.LegacyRecordCompat
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Shared image request policy driven by plugin manifest imageRules, with read-only
 * legacy fallbacks delegated to [LegacyRecordCompat] for archived records.
 */
object PlatformImageInterceptor : Interceptor {
    private const val DEFAULT_BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    override fun intercept(chain: Interceptor.Chain): Response {
        return chain.proceed(rewrite(chain.request()))
    }

    internal fun rewrite(request: Request): Request {
        var workingUrl = LegacyRecordCompat.upgradeLegacyImageUrl(request.url)
        val dynamicRules = DynamicPlatformRegistry.current.imageRules
        val matchedRule = dynamicRules.firstOrNull { rule ->
            val host = workingUrl.host.lowercase()
            host == rule.hostSuffix || host.endsWith(".${rule.hostSuffix}")
        }
        if (matchedRule != null && matchedRule.upgradeHttps && !workingUrl.isHttps && workingUrl.port == 80) {
            workingUrl = workingUrl.newBuilder().scheme("https").port(443).build()
        }
        val builder = if (workingUrl == request.url) {
            request.newBuilder()
        } else {
            request.newBuilder().url(workingUrl)
        }
        builder.header("User-Agent", DEFAULT_BROWSER_USER_AGENT)
        if (matchedRule != null) {
            matchedRule.headers.forEach { (k, v) -> builder.header(k, v) }
            return builder.build()
        }
        LegacyRecordCompat.resolveLegacyImageHeaders(workingUrl).forEach { (k, v) ->
            builder.header(k, v)
        }
        return builder.build()
    }
}
