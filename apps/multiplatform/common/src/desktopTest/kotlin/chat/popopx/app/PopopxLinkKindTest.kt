package chat.popopx.app

import chat.popopx.common.views.chatlist.PopopxLinkKind
import chat.popopx.common.views.chatlist.popopxLinkKind
import kotlin.test.Test
import kotlin.test.assertEquals

class PopopxLinkKindTest {
  // Shapes only: an RFC 1918 address and placeholder keys, never a deployment host.
  private val deviceSyncOffer =
    "popopx://link-device?v=1&device=QUJDREVGRw&did=ab-12&token=tok3n&name=MacBook&lan=192.168.1.20" +
      "&port=50001&sync=50140&iat=1765000000000&exp=1765003600000&sig=c2ln"
  private val remoteCtrlInvitation =
    "xrcp:/Zm9vYmFy@192.168.1.2:64370#/?v=1-4&app=9.9.9&ts=1765000000000" +
      "&skey=AAAA&idkey=BBBB&dh=CCCC&ssig=DDDD&idsig=EEEE"

  @Test
  fun contactAndGroupLinksStayConnectionLinks() {
    assertEquals(PopopxLinkKind.Connection, popopxLinkKind("popopx:/contact#abc123"))
    assertEquals(PopopxLinkKind.Connection, popopxLinkKind("popopx:/group#abc123"))
    assertEquals(PopopxLinkKind.Connection, popopxLinkKind("POPOPX:/contact#abc123"))
    assertEquals(PopopxLinkKind.Connection, popopxLinkKind("popopx://popopx.chat/i/v1/abc"))
  }

  // the regression the greedy popopx: prefix caused: a sync code is not a contact link
  @Test
  fun deviceSyncCodeIsNeverAContactLink() {
    assertEquals(PopopxLinkKind.DeviceSync, popopxLinkKind(deviceSyncOffer))
    assertEquals(PopopxLinkKind.DeviceSync, popopxLinkKind("\n $deviceSyncOffer \t"))
    assertEquals(PopopxLinkKind.DeviceSync, popopxLinkKind("POPOPX://LINK-DEVICE?v=1"))
  }

  @Test
  fun remoteCtrlInvitationIsItsOwnKind() {
    assertEquals(PopopxLinkKind.RemoteCtrl, popopxLinkKind(remoteCtrlInvitation))
    assertEquals(PopopxLinkKind.RemoteCtrl, popopxLinkKind("XRCP:/Zm9vYmFy@192.168.1.2:64370#/?v=1-4"))
  }

  @Test
  fun appLinksClassifyBeforeAnythingElse() {
    assertEquals(PopopxLinkKind.AppLink, popopxLinkKind("popopxchat:badge/code/XYZ"))
    assertEquals(PopopxLinkKind.AppLink, popopxLinkKind("simplexchat:badge/code/XYZ"))
  }

  @Test
  fun everythingElseIsOther() {
    assertEquals(PopopxLinkKind.Other, popopxLinkKind(""))
    assertEquals(PopopxLinkKind.Other, popopxLinkKind("https://popopx.chat/contact#/?v=2-7"))
    assertEquals(PopopxLinkKind.Other, popopxLinkKind("popopx"))
    assertEquals(PopopxLinkKind.Other, popopxLinkKind("popopxfile:/x"))
    assertEquals(PopopxLinkKind.Other, popopxLinkKind("PPXNODE1-QQQQ.RRRR"))
  }
}
