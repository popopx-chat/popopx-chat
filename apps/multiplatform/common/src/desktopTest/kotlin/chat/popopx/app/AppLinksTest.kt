package com.popopxchat.popopx

import chat.popopx.common.MAX_LINK_BYTES
import chat.popopx.common.linkFromArgs
import chat.popopx.common.isAcceptedLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppLinksTest {
  @Test
  fun acceptsTheOnlyArgumentWhenItIsAnAppLink() {
    assertEquals(BADGE_LINK, linkFromArgs(arrayOf(BADGE_LINK)))
  }

  @Test
  fun acceptsTheSchemeInAnyCase() {
    val link = "PopopxChat:/badge/code/SB0000000000000000000"
    assertEquals(link, linkFromArgs(arrayOf(link)))
  }

  // a code handed over before the scheme moved is still an app link, not a connection attempt
  @Test
  fun acceptsTheLinkSpelledWithTheInheritedScheme() {
    val legacy = "${LEGACY_BADGE_LINK_PREFIX}SB0000000000000000000"
    assertEquals(legacy, linkFromArgs(arrayOf(legacy)))
  }

  @Test
  fun ignoresNoArguments() {
    assertNull(linkFromArgs(arrayOf()))
  }

  @Test
  fun acceptsAConnectionLink() {
    assertEquals(SHORT_CONNECTION_LINK, linkFromArgs(arrayOf(SHORT_CONNECTION_LINK)), "short link")
    val oneTimeLink = oneTimeLinkWithKemKey()
    assertEquals(oneTimeLink, linkFromArgs(arrayOf(oneTimeLink)), "one-time link of ${oneTimeLink.length} bytes with its post-quantum key")
    val upperCase = "Popopx:/a#lrdvu2d8A1GumSmoKb2krQmtKhWXq-tyGpHuM7aMwsw?h=smp6.simplex.im"
    assertEquals(upperCase, linkFromArgs(arrayOf(upperCase)), "scheme in another case")
  }

  // the two custom pairing codes are accepted as their own kinds, not misfiled as contact links
  @Test
  fun acceptsDeviceSyncAndRemoteCtrlCodes() {
    val sync = "popopx://link-device?v=1&device=QUJDREVGRw&did=ab-12&token=tok3n&name=MacBook" +
      "&lan=192.168.1.20&port=50001&sync=50140&iat=1765000000000&exp=1765003600000&sig=c2ln"
    assertEquals(sync, linkFromArgs(arrayOf(sync)), "device-sync offer")
    val ctrl = "xrcp:/Zm9vYmFy@192.168.1.2:64370#/?v=1-4&app=9.9.9"
    assertEquals(ctrl, linkFromArgs(arrayOf(ctrl)), "remote-control invitation")
  }

  @Test
  fun ignoresWebAndOtherLinks() {
    assertNull(linkFromArgs(arrayOf("https://popopx.chat/contact#/?v=2-7")), "web link")
    assertNull(linkFromArgs(arrayOf("popopxfile:/x")), "another scheme sharing the prefix")
    assertNull(linkFromArgs(arrayOf("/home/user/popopx:/a")), "path")
  }

  @Test
  fun ignoresALinkThatIsNotTheOnlyArgument() {
    // a URL split by quotes in a handler command arrives as several arguments
    assertNull(linkFromArgs(arrayOf("--flag", BADGE_LINK)), "flag before link")
    assertNull(linkFromArgs(arrayOf(BADGE_LINK, "extra")), "argument after link")
  }

  @Test
  fun ignoresAnEmptyArgument() {
    assertNull(linkFromArgs(arrayOf("")))
  }

  @Test
  fun lengthBoundIsInclusive() {
    val atLimit = badgeLinkOfBytes(MAX_LINK_BYTES)
    val overLimit = atLimit + "A"
    assertTrue(isAcceptedLink(atLimit), "link of exactly $MAX_LINK_BYTES bytes")
    assertFalse(isAcceptedLink(overLimit), "link of ${overLimit.length} bytes")
    assertNull(linkFromArgs(arrayOf(overLimit)))
  }

  @Test
  fun lengthBoundCountsUtf8Bytes() {
    // The link has 4213 characters but 8413 bytes, so a bound counted in characters would accept it.
    assertNull(linkFromArgs(arrayOf("simplexchat:/" + "é".repeat(4200))))
  }
}
