package eu.kanade.tachiyomi.network.interceptor

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Adds a `Sec-Fetch-Dest: empty` header to requests targeting the given hosts
 * that don't already carry one, mimicking a browser fetch. Requests to any
 * other host, or where the source sets its own value (`document` for
 * navigations, `image` for CDN fetches, etc.), are left untouched.
 */
class SecFetchDestInterceptor(
    private val hosts: Set<String>,
) : Interceptor {

    private fun HttpUrl.matchesHost(): Boolean = host in hosts || hosts.any { host.endsWith(".$it") }

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        if (!originalRequest.url.matchesHost() ||
            !originalRequest.header("Sec-Fetch-Dest").isNullOrEmpty()
        ) {
            return chain.proceed(originalRequest)
        }

        val newRequest = originalRequest
            .newBuilder()
            .header("Sec-Fetch-Dest", "empty")
            .build()
        return chain.proceed(newRequest)
    }
}
