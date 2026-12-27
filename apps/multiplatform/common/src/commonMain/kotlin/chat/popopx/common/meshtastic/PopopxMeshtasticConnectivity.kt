package chat.popopx.common.meshtastic

import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.TransportChannel
import chat.popopx.meshtastic.TransportRouterState

enum class PopopxMeshtasticConnectivityState {
  RADIO_CONNECTED,
  NEARBY_BRIDGE,
  RADIO_DISCONNECTED,
}

data class PopopxMeshtasticConnectivity(
  val state: PopopxMeshtasticConnectivityState = PopopxMeshtasticConnectivityState.RADIO_DISCONNECTED,
  val radioState: MeshtasticRadioState = MeshtasticRadioState.IDLE,
  val meshtasticSelected: Boolean = false,
  val nearbyBridgeActive: Boolean = false,
  val localBridgeActive: Boolean = false,
) {
  val bridgeActive: Boolean
    get() = nearbyBridgeActive || localBridgeActive

  val showInStatusCapsule: Boolean
    get() = meshtasticSelected || bridgeActive

  val radioConnected: Boolean
    get() = state == PopopxMeshtasticConnectivityState.RADIO_CONNECTED
}

fun popopxMeshtasticConnectivity(
  router: TransportRouterState,
  radio: MeshtasticRadioStatus,
  cross: PopopxCrossTransportState,
): PopopxMeshtasticConnectivity {
  val connected = radio.state == MeshtasticRadioState.CONNECTED
  val nearby = cross.directOfflineBridgeActive
  val local = cross.bleBridge.active
  val state = when {
    nearby -> PopopxMeshtasticConnectivityState.NEARBY_BRIDGE
    connected -> PopopxMeshtasticConnectivityState.RADIO_CONNECTED
    else -> PopopxMeshtasticConnectivityState.RADIO_DISCONNECTED
  }
  return PopopxMeshtasticConnectivity(
    state = state,
    radioState = radio.state,
    meshtasticSelected = router.activeChannel == TransportChannel.MESHTASTIC,
    nearbyBridgeActive = nearby,
    localBridgeActive = local,
  )
}
