package org.jellyfin.mobile.webapp

import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.WebResourceErrorCompat
import androidx.webkit.WebViewAssetLoader.AssetsPathHandler
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jellyfin.mobile.MainViewModel
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jellyfin.mobile.app.ServerEndpoint
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.initLocale
import org.jellyfin.mobile.utils.inject
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.io.Reader
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

abstract class JellyfinWebViewClient(
    private val coroutineScope: CoroutineScope,
    private val endpoint: ServerEndpoint,
    private val assetsPathHandler: AssetsPathHandler,
    private val mainViewModel: MainViewModel,
) : WebViewClientCompat() {

    abstract fun onConnectedToWebapp()

    abstract fun onErrorReceived()

    private val selectedUrl = endpoint.url.toHttpUrlOrNull()
    private val alternateUrl = endpoint.alternateUrl?.toHttpUrlOrNull()

    private fun HttpUrl.matchesOrigin(other: HttpUrl?): Boolean =
        other != null && scheme == other.scheme && host == other.host && port == other.port

    private fun isAlternateEndpoint(candidate: HttpUrl): Boolean {
        val alternate = alternateUrl ?: return false
        if (!candidate.matchesOrigin(alternate)) return false
        val base = alternate.encodedPath.trimEnd('/')
        return !candidate.matchesOrigin(selectedUrl) ||
            (base.isNotEmpty() && (candidate.encodedPath == base || candidate.encodedPath.startsWith("$base/")))
    }

    private fun isSelectedOrigin(url: String?): Boolean {
        val candidate = url?.toHttpUrlOrNull() ?: return false
        return candidate.matchesOrigin(selectedUrl)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        request.isForMainFrame && request.url.toString().toHttpUrlOrNull()?.let(::isAlternateEndpoint) == true

    override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        if (url.toString().toHttpUrlOrNull()?.let(::isAlternateEndpoint) == true) {
            return WebResourceResponse("text/plain", "UTF-8", 403, "Inactive server URL", emptyMap(), null)
        }
        if (!isSelectedOrigin(url.toString()) || mainViewModel.endpoint.value != endpoint) return null
        val path = url.path?.lowercase(Locale.ROOT) ?: return null
        return when {
            path.matches(Constants.MAIN_BUNDLE_PATH_REGEX) && "deferred" !in url.query.orEmpty() -> {
                onConnectedToWebapp()
                assetsPathHandler.inject("native/injectionScript.js")
            }
            // Load injected scripts from application assets
            path.contains("/native/") -> assetsPathHandler.inject("native/${url.lastPathSegment}")
            // Load the chrome.cast.js library instead
            path.endsWith(Constants.CAST_SDK_PATH) -> assetsPathHandler.inject("native/chrome.cast.js")
            path.endsWith(Constants.SESSION_CAPABILITIES_PATH) -> {
                coroutineScope.launch {
                    if (!isSelectedOrigin(webView.url) || mainViewModel.endpoint.value != endpoint) return@launch
                    val credentials = suspendCoroutine { continuation ->
                        webView.evaluateJavascript(
                            "JSON.parse(window.localStorage.getItem('jellyfin_credentials'))",
                        ) { result ->
                            try {
                                continuation.resume(Json.parseToJsonElement(result).jsonObject)
                            } catch (e: Exception) {
                                val message = "Failed to extract credentials"
                                Timber.e(e, message)
                                continuation.resumeWithException(Exception(message, e))
                            }
                        }
                    }

                    if (!isSelectedOrigin(webView.url) || mainViewModel.endpoint.value != endpoint) return@launch
                    val servers = credentials["Servers"]?.jsonArray.orEmpty()
                    val storedServer = servers.firstOrNull { server ->
                        val address = server.jsonObject["ManualAddress"]?.jsonPrimitive?.contentOrNull?.toHttpUrlOrNull()
                        address?.toString()?.trimEnd('/') == selectedUrl?.toString()?.trimEnd('/')
                    }?.jsonObject ?: servers.singleOrNull()?.jsonObject
                    val user = storedServer?.get("UserId")?.jsonPrimitive?.contentOrNull?.toUUIDOrNull()
                    val token = storedServer?.get("AccessToken")?.jsonPrimitive?.contentOrNull

                    if (user == null || token == null) {
                        Timber.e("Unable to find user in webview credentials")
                        onErrorReceived()
                        return@launch
                    }

                    if (mainViewModel.setupUser(endpoint, user, token)) webView.initLocale(user)
                }
                null
            }
            else -> null
        }
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) {
        val errorMessage = errorResponse.data?.run { bufferedReader().use(Reader::readText) }
        Timber.e("Received WebView HTTP %d error: %s", errorResponse.statusCode, errorMessage)

        if (request.isForMainFrame && mainViewModel.endpoint.value == endpoint) onErrorReceived()
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceErrorCompat,
    ) {
        val description = when {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_DESCRIPTION) -> error.description
            else -> null
        }
        val errorCode = when {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_CODE) -> error.errorCode
            else -> ERROR_UNKNOWN
        }
        Timber.e("Received WebView error %d at %s: %s", errorCode, request.url.toString(), description)

        // Abort on some specific error codes or when the request url matches the server url
        if (request.isForMainFrame && mainViewModel.endpoint.value == endpoint) onErrorReceived()
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        Timber.e("Received SSL error: %s", error.toString())
        handler.cancel()
    }
}
