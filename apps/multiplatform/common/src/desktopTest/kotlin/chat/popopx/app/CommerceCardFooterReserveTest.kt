package com.popopxchat.popopx

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.popopx.common.views.chat.item.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommerceCardFooterReserveTest {
  private val placed = mutableMapOf<String, Placed>()

  @Test
  fun classicMetaSitsBelowCommerceCard() {
    renderScene {
      Box(Modifier.width(300.dp).record(placed, "bubble"), contentAlignment = Alignment.BottomEnd) {
        Column(Modifier.record(placed, "body")) {
          Box(Modifier.fillMaxWidth().height(120.dp).record(placed, "card"))
          CommerceCardMetaReserve(terminal = false) {
            Box(Modifier.record(placed, "reserveMeta").fixed(60, 17, 13))
          }
        }
        Box(Modifier.bubbleMeta()) {
          Box(Modifier.record(placed, "meta").fixed(60, 17, 13))
        }
      }
    }
    val card = placed.getValue("card")
    val meta = placed.getValue("meta")
    assertEquals(card.y + card.height + 4, meta.y, "classic footer must start 4dp below the card")
    assertTrue(meta.y >= card.y + card.height, "classic footer must not overlap the card")
  }

  @Test
  fun terminalMetaSitsBelowCommerceCard() {
    renderScene {
      CompositionLocalProvider(LocalTerminalLayout provides true) {
        Box(Modifier.width(300.dp).record(placed, "row")) {
          ItemWithMeta(
            meta = { Box(Modifier.record(placed, "meta").fixed(60, 16, 12)) },
            metaReserved = true
          ) { _ ->
            Column(Modifier.record(placed, "body")) {
              Box(Modifier.fillMaxWidth().height(120.dp).record(placed, "card"))
              CommerceCardMetaReserve(terminal = true) {
                Box(Modifier.record(placed, "reserveMeta").fixed(60, 16, 12))
              }
            }
          }
        }
      }
    }
    val card = placed.getValue("card")
    val meta = placed.getValue("meta")
    assertEquals(card.y + card.height + 4, meta.y, "terminal footer must start 4dp below the card")
    assertTrue(meta.y >= card.y + card.height, "terminal footer must not overlap the card")
  }
}
