package chat.popopx.app.meshtastic

import chat.popopx.common.meshtastic.PopopxCrossTransportState
import chat.popopx.common.meshtastic.PopopxMeshtasticConnectivityState
import chat.popopx.common.meshtastic.popopxMeshtasticConnectivity
import chat.popopx.meshtastic.BleToLoRaBridgeState
import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.TransportChannel
import chat.popopx.meshtastic.TransportRouterState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxMeshtasticConnectivityTest {
  @Test
  fun disconnectedRadioReportsDisconnectedWithoutCapsuleUnlessMeshtasticSelected() {
    val idle = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.INTERNET),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE),
      cross = PopopxCrossTransportState(),
    )
    assertEquals(PopopxMeshtasticConnectivityState.RADIO_DISCONNECTED, idle.state)
    assertFalse(idle.radioConnected)
    assertFalse(idle.bridgeActive)
    assertFalse(idle.showInStatusCapsule)

    val selected = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.MESHTASTIC),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE),
      cross = PopopxCrossTransportState(),
    )
    assertEquals(PopopxMeshtasticConnectivityState.RADIO_DISCONNECTED, selected.state)
    assertTrue(selected.meshtasticSelected)
    assertTrue(selected.showInStatusCapsule)
  }

  @Test
  fun connectedRadioReportsConnectedStateWhenMeshtasticSelected() {
    val connected = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.MESHTASTIC),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.CONNECTED),
      cross = PopopxCrossTransportState(),
    )
    assertEquals(PopopxMeshtasticConnectivityState.RADIO_CONNECTED, connected.state)
    assertTrue(connected.radioConnected)
    assertFalse(connected.bridgeActive)
    assertTrue(connected.showInStatusCapsule)
  }

  @Test
  fun nearbyBridgeTakesPrecedenceAndShowsCapsuleEvenWithoutRadio() {
    val nearby = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.INTERNET),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE),
      cross = PopopxCrossTransportState(directOfflineBridgeActive = true),
    )
    assertEquals(PopopxMeshtasticConnectivityState.NEARBY_BRIDGE, nearby.state)
    assertTrue(nearby.nearbyBridgeActive)
    assertTrue(nearby.bridgeActive)
    assertTrue(nearby.showInStatusCapsule)
  }

  @Test
  fun localBleToLoRaBridgeShowsCapsuleWhileRadioStaysConnected() {
    val local = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.INTERNET),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.CONNECTED),
      cross = PopopxCrossTransportState(
        bridgeEnabled = true,
        bleBridge = BleToLoRaBridgeState(enabled = true, radioConnected = true, active = true),
      ),
    )
    assertEquals(PopopxMeshtasticConnectivityState.RADIO_CONNECTED, local.state)
    assertTrue(local.localBridgeActive)
    assertTrue(local.bridgeActive)
    assertTrue(local.showInStatusCapsule)
  }

  @Test
  fun activeChannelAndRadioBusyTrackCapsuleVisibility() {
    val cabin = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.CABIN_BLE),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE),
      cross = PopopxCrossTransportState(),
    )
    assertEquals(TransportChannel.CABIN_BLE, cabin.activeChannel)
    assertFalse(cabin.meshtasticSelected)
    assertFalse(cabin.radioBusy)
    assertFalse(cabin.showInStatusCapsule)

    val scanning = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.CABIN_BLE),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.SCANNING),
      cross = PopopxCrossTransportState(),
    )
    assertEquals(TransportChannel.CABIN_BLE, scanning.activeChannel)
    assertFalse(scanning.meshtasticSelected)
    assertTrue(scanning.radioBusy)
    assertTrue(scanning.showInStatusCapsule)

    val connecting = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.CABIN_BLE),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.CONNECTING),
      cross = PopopxCrossTransportState(),
    )
    assertTrue(connecting.radioBusy)
    assertTrue(connecting.showInStatusCapsule)
  }

  @Test
  fun connectedRadioWithoutSelectionStaysOffCapsuleUntilSelected() {
    val connected = popopxMeshtasticConnectivity(
      router = TransportRouterState(activeChannel = TransportChannel.INTERNET),
      radio = MeshtasticRadioStatus(state = MeshtasticRadioState.CONNECTED),
      cross = PopopxCrossTransportState(),
    )
    assertEquals(PopopxMeshtasticConnectivityState.RADIO_CONNECTED, connected.state)
    assertTrue(connected.radioConnected)
    assertFalse(connected.meshtasticSelected)
    assertFalse(connected.showInStatusCapsule)
  }
}
