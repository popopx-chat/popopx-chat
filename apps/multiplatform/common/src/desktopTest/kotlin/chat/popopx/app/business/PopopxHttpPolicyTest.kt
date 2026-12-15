package chat.popopx.app.business

import chat.popopx.common.business.ConnectOrigin
import chat.popopx.common.business.PopopxBusinessClient
import chat.popopx.common.business.PopopxTicketUrlResolver
import chat.popopx.common.business.decideConnectOrigin
import chat.popopx.common.net.PopopxHttpPolicy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Public traffic stays HTTPS-only; cleartext http is reserved for loopback and RFC1918 LAN hosts so a
// phone on Wi-Fi can reach a local popopx-mac-node gateway. Android's network-security-config cannot
// express CIDR ranges, so the app-layer policy is the enforcement point and these tests pin both the
// RFC1918 boundaries and the WebView/media settings that let signed /h5/video pages play inline HLS.
class PopopxHttpPolicyTest {

  private fun source(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val candidate = File(dir, relative)
      if (candidate.isFile) return candidate.readText()
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  @Test
  fun rfc1918AndLoopbackHostsArePrivateLan() {
    for (host in listOf(
      "127.0.0.1", "localhost", "::1", "[::1]",
      "10.0.0.0", "10.0.0.1", "10.255.255.255",
      "172.16.0.0", "172.20.1.2", "172.31.255.255",
      "192.168.0.0", "192.168.1.20", "192.168.255.255",
    )) {
      assertTrue(PopopxHttpPolicy.isPrivateLanHost(host), "expected private: $host")
    }
    for (host in listOf(
      "", "   ", null, "10.0.0.256", "9.255.255.255", "11.0.0.0",
      "172.15.255.255", "172.32.0.0",
      "192.167.255.255", "192.169.0.0",
      "127.0.0.2", "169.254.1.1", "8.8.8.8", "192.168.1", "192.168.01.1",
      "192.168.1.a", "merchant.example.invalid", "192.168.1.20:18920",
    )) {
      assertFalse(PopopxHttpPolicy.isPrivateLanHost(host), "expected non-private: $host")
    }
  }

  @Test
  fun publicHostsMustBeHttpsWhilePrivateLanMayBeCleartext() {
    assertTrue(PopopxHttpPolicy.urlAllowed("https", "merchant.example.invalid"))
    assertTrue(PopopxHttpPolicy.urlAllowed("HTTPS", "8.8.8.8"))
    assertFalse(PopopxHttpPolicy.urlAllowed("http", "merchant.example.invalid"))
    assertFalse(PopopxHttpPolicy.urlAllowed("http", "8.8.8.8"))
    assertFalse(PopopxHttpPolicy.urlAllowed("http", "169.254.169.254"))
    for (host in listOf("127.0.0.1", "192.168.1.20", "10.20.30.40", "172.20.0.5", "localhost")) {
      assertTrue(PopopxHttpPolicy.urlAllowed("http", host), host)
      assertTrue(PopopxHttpPolicy.urlAllowed("HTTP", host), host)
    }
    assertFalse(PopopxHttpPolicy.urlAllowed("file", "/tmp/x"))
    assertFalse(PopopxHttpPolicy.urlAllowed("javascript", "merchant.example.invalid"))
    assertFalse(PopopxHttpPolicy.urlAllowed("https", ""))
  }

  @Test
  fun normalizeOriginAcceptsLanHttpAndPublicHttpsOnly() {
    assertEquals("http://192.168.1.20:18920", PopopxBusinessClient.normalizeOrigin("http://192.168.1.20:18920/"))
    assertEquals("http://10.0.0.5:18920", PopopxBusinessClient.normalizeOrigin("http://10.0.0.5:18920"))
    assertEquals("http://172.20.3.4:18920", PopopxBusinessClient.normalizeOrigin("http://172.20.3.4:18920"))
    assertEquals("http://127.0.0.1:18920", PopopxBusinessClient.normalizeOrigin("http://127.0.0.1:18920"))
    assertEquals("https://merchant.example.invalid", PopopxBusinessClient.normalizeOrigin("https://merchant.example.invalid/"))
    for (raw in listOf(
      "http://merchant.example.invalid",
      "http://8.8.8.8:18920",
      "http://172.32.0.1:18920",
      "http://192.169.1.1:18920",
      "http://169.254.169.254",
      "http://192.168.1.20:99999",
      "http://user:pass@192.168.1.20:18920",
      "http://192.168.1.20:18920?x=1",
    )) {
      assertNull(PopopxBusinessClient.normalizeOrigin(raw), raw)
    }
  }

  @Test
  fun typedOriginAndTicketResolverAllowLanGatewayHttpButRefusePublicHttp() {
    val ready = assertIs<ConnectOrigin.Ready>(decideConnectOrigin("http://192.168.1.20:18920"))
    assertEquals("http://192.168.1.20:18920", ready.origin)
    assertEquals("origin_invalid", assertIs<ConnectOrigin.Refused>(decideConnectOrigin("http://merchant.example.invalid")).code)
    assertEquals("origin_invalid", assertIs<ConnectOrigin.Refused>(decideConnectOrigin("http://8.8.8.8:18920")).code)

    assertEquals(
      "http://192.168.1.20:18920/h5/video/vid_1?ticket=vht1.a.b",
      PopopxTicketUrlResolver.resolve("/h5/video/vid_1?ticket=vht1.a.b", "http://192.168.1.20:18920"),
    )
    assertNull(PopopxTicketUrlResolver.resolve("/h5/video/vid_1?ticket=vht1.a.b", "http://merchant.example.invalid"))
    assertNull(PopopxTicketUrlResolver.resolve("/h5/video/vid_1?ticket=vht1.a.b", "http://8.8.8.8:18920"))
  }

  @Test
  fun signedVideoPlayerPathGateCoversH5VideoUnderAllowedOrigins() {
    assertTrue(PopopxHttpPolicy.isSignedVideoPlayerUrl("https", "merchant.example.invalid", "/h5/video/vid_1"))
    assertTrue(PopopxHttpPolicy.isSignedVideoPlayerUrl("http", "192.168.1.20", "/h5/video/vid_1"))
    assertTrue(PopopxHttpPolicy.isSignedVideoPlayerUrl("http", "127.0.0.1", "/h5/video/vid%201"))
    assertFalse(PopopxHttpPolicy.isSignedVideoPlayerUrl("http", "merchant.example.invalid", "/h5/video/vid_1"))
    assertFalse(PopopxHttpPolicy.isSignedVideoPlayerUrl("https", "merchant.example.invalid", "/h5/video/"))
    assertFalse(PopopxHttpPolicy.isSignedVideoPlayerUrl("https", "merchant.example.invalid", "/h5/video/../x"))
    assertFalse(PopopxHttpPolicy.isSignedVideoPlayerUrl("https", "merchant.example.invalid", "/other"))
    assertFalse(PopopxHttpPolicy.isSignedVideoPlayerUrl("file", "", "/h5/video/vid_1"))
  }

  @Test
  fun webViewEnforcesTheCleartextPolicyAndAllowsInlineHlsPlayback() {
    val webView = source("apps/multiplatform/common/src/androidMain/kotlin/chat/popopx/common/views/eco/PopopxEcoWebView.android.kt")
    assertTrue("PopopxHttpPolicy.urlAllowed(uri.scheme, uri.host)" in webView, "WebView origin gate delegates to the shared policy")
    assertTrue(
      "PopopxHttpPolicy.isSignedVideoPlayerUrl(" in webView &&
        "settings.mediaPlaybackRequiresUserGesture = !PopopxHttpPolicy.isSignedVideoPlayerUrl(" in webView,
      "signed /h5/video pages drop the user-gesture requirement so playsinline HLS can start",
    )
    assertTrue("settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW" in webView, "https pages may not downgrade to cleartext HLS")
    assertTrue("if (isAllowedWebUrl(initialUri)) loadUrl(url)" in webView, "a disallowed initial URL never mounts")
    assertTrue("isAllowedWebUrl(request.url)" in webView, "navigation and subresource requests share the same gate")

    val xml = source("apps/multiplatform/android/src/main/res/xml/network_security_config.xml")
    assertTrue("cleartextTrafficPermitted=\"true\"" in xml, "socket policy admits RFC1918 LAN cleartext the app-layer gate permits")
    assertTrue("127.0.0.1" in xml && "192.168.0.0/16" in xml && "172.16.0.0/12" in xml && "10.0.0.0/8" in xml, "LAN ranges are documented")

    val manifest = source("apps/multiplatform/android/src/main/AndroidManifest.xml")
    assertTrue("android:hardwareAccelerated=\"true\"" in manifest, "hardware acceleration stays explicitly on for WebView/MediaCodec video decode")
    assertTrue("android:networkSecurityConfig=\"@xml/network_security_config\"" in manifest, "manifest binds the cleartext policy XML")
  }
}
