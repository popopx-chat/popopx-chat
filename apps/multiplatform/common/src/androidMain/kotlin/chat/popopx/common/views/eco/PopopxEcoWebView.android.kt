package chat.popopx.common.views.eco

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import chat.popopx.common.net.PopopxHttpPolicy
import java.io.ByteArrayInputStream

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun PopopxEcoWebView(url: String, modifier: Modifier, allowDomStorage: Boolean) {
  AndroidView(
    modifier = modifier,
    factory = { context ->
      WebView(context).apply {
        val initialUri = Uri.parse(url.trim())
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = allowDomStorage
        settings.databaseEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        // The signed /h5/video/<id> player page autoplays or taps-to-play inline <video playsinline>;
        // HLS (.m3u8) is fetched over the same allowed origin (public HTTPS or private-LAN HTTP) and
        // WebView hands the media to MediaCodec hardware decoding while the app stays hardware accelerated.
        settings.mediaPlaybackRequiresUserGesture = !PopopxHttpPolicy.isSignedVideoPlayerUrl(
          initialUri.scheme, initialUri.host, initialUri.path,
        )
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        // The signed URL is only ever meant for the service account that issued the session. A page that
        // redirects to another host would receive `popopx_uid` and `sig` as its referrer, so only web
        // targets on public HTTPS or the RFC1918 LAN are followed: public cleartext and non-web schemes
        // (`javascript:`, `file:`) are refused before a request leaves the app.
        webViewClient = object : WebViewClient() {
          override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !isAllowedWebUrl(request.url)

          // A non-web or public-cleartext target is answered here rather than by returning null, which
          // would let the stack fetch it: a 403 with no body is the only way to stop the request, and the
          // empty headers carry no referrer of their own. Same-origin HLS manifests and segments on an
          // allowed origin pass through untouched.
          override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? =
            if (isAllowedWebUrl(request.url)) null else android.webkit.WebResourceResponse(
              "text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0))
            )
        }
        if (isAllowedWebUrl(initialUri)) loadUrl(url)
      }
    },
    onRelease = { view ->
      // Clearing the page before destroy() matters: the WebView keeps its last document in the process, and a
      // signed URL is a credential while the session secret behind it is still live.
      view.stopLoading()
      view.loadUrl("about:blank")
      view.destroy()
    }
  )
}

private fun isAllowedWebUrl(uri: Uri?): Boolean =
  uri != null && PopopxHttpPolicy.urlAllowed(uri.scheme, uri.host)
