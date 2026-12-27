package chat.popopx.app.meshtastic

import chat.popopx.meshtastic.MeshtasticBleCoexistence
import chat.popopx.meshtastic.MeshtasticBleOwner
import chat.popopx.meshtastic.MeshtasticPermissionPolicy
import chat.popopx.meshtastic.TransportChannel
import chat.popopx.meshtastic.TransportRecovery
import chat.popopx.meshtastic.TransportRouter
import chat.popopx.meshtastic.TransportSelectionMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshtasticTransportCoreTest {
  @Test
  fun internetNeedsThreeSecondStabilityAndFallsBackToCabinBleOffline() {
    val router = TransportRouter(onlineDebounceMs = 3_000L)
    var state = router.onNetworkSample(true, 1_000L)
    assertTrue(state.networkRawOnline)
    assertFalse(state.onlineStable)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)

    state = router.tick(3_999L)
    assertFalse(state.onlineStable, "2999ms of online samples must not clear the debounce")
    assertTrue(state.pending)

    state = router.tick(4_000L)
    assertTrue(state.onlineStable)
    assertEquals(TransportChannel.INTERNET, state.activeChannel)
    assertFalse(state.pending)
    assertFalse(state.showMeshtasticPrompt)

    state = router.onNetworkSample(false, 4_100L)
    assertFalse(state.networkRawOnline)
    assertFalse(state.onlineStable)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)
    assertNotEquals(TransportChannel.MESHTASTIC, state.activeChannel)

    state = router.onCabinBleAvailability(true, 4_200L)
    assertEquals(TransportChannel.CABIN_BLE, state.activeChannel)
    assertFalse(state.pending)
    assertFalse(state.showMeshtasticPrompt)

    state = router.onCabinBleFailed(true, 4_300L)
    assertTrue(state.cabinBleFailed)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)
    assertNotEquals(TransportChannel.MESHTASTIC, state.activeChannel)

    state = router.onCabinBleAvailability(true, 4_400L)
    assertFalse(state.cabinBleFailed)
    assertEquals(TransportChannel.CABIN_BLE, state.activeChannel)

    state = router.onCabinBleAvailability(false, 4_500L)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)
    assertNotEquals(TransportChannel.MESHTASTIC, state.activeChannel)
  }

  @Test
  fun offlineWithoutCabinBleKeepsPendingAndNeverAutoSelectsMeshtastic() {
    val router = TransportRouter()
    var state = router.onNetworkSample(false, 0L)
    state = router.onCabinBleAvailability(false, 10L)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)
    assertFalse(state.meshtasticConnected)
    assertNotEquals(TransportChannel.MESHTASTIC, state.activeChannel)
    assertEquals(TransportSelectionMode.AUTO, state.mode)

    assertTrue(router.recordPendingMessage("pending-1", TransportChannel.CABIN_BLE, 20L))
    assertFalse(router.recordPendingMessage("pending-1", TransportChannel.CABIN_BLE, 21L))
    assertFalse(router.recordPendingMessage("   ", TransportChannel.CABIN_BLE, 22L))
    assertTrue(router.recordPendingMessage("pending-2", TransportChannel.CABIN_BLE, 23L))
    state = router.tick(24L)
    assertEquals(2, state.pendingMessageCount)
    assertEquals(listOf("pending-1", "pending-2"), router.pendingMessageIds())
  }

  @Test
  fun manualMeshtasticRequiresGuideUntilConnectedThenStaysManual() {
    val router = TransportRouter()
    router.onNetworkSample(false, 0L)
    router.onCabinBleAvailability(false, 0L)

    var state = router.selectManualChannel(TransportChannel.MESHTASTIC, 100L)
    assertTrue(state.meshtasticGuideRequired)
    assertEquals(TransportSelectionMode.AUTO, state.mode)
    assertNotEquals(TransportChannel.MESHTASTIC, state.activeChannel)

    state = router.dismissMeshtasticGuide(110L)
    assertFalse(state.meshtasticGuideRequired)

    state = router.selectManualChannel(TransportChannel.MESHTASTIC, 120L)
    assertTrue(state.meshtasticGuideRequired)

    state = router.onMeshtasticConnection(true, 130L)
    assertFalse(state.meshtasticGuideRequired)
    assertTrue(state.meshtasticConnected)
    assertTrue(state.keepMeshtasticConnectionOpen)
    assertEquals(TransportSelectionMode.AUTO, state.mode)

    state = router.selectManualChannel(TransportChannel.MESHTASTIC, 135L)
    assertEquals(TransportChannel.MESHTASTIC, state.activeChannel)
    assertEquals(TransportSelectionMode.MANUAL, state.mode)
    assertFalse(state.pending)
    assertFalse(state.showMeshtasticPrompt)

    state = router.onCabinBleAvailability(true, 140L)
    assertEquals(TransportChannel.MESHTASTIC, state.activeChannel, "cabin BLE must not override a manual LoRa selection")

    state = router.onMeshtasticConnection(false, 150L)
    assertFalse(state.meshtasticConnected)
    assertFalse(state.keepMeshtasticConnectionOpen)
    assertEquals(TransportSelectionMode.AUTO, state.mode)
    assertEquals(TransportChannel.CABIN_BLE, state.activeChannel)
    assertFalse(state.pending)
  }

  @Test
  fun networkRestoreMovesPendingToRecoveryAndKeepsRadioConnected() {
    val router = TransportRouter()
    router.onNetworkSample(false, 0L)
    router.onMeshtasticConnection(true, 50L)
    router.recordPendingMessage("m1", TransportChannel.MESHTASTIC, 60L)
    router.recordPendingMessage("m2", TransportChannel.MESHTASTIC, 61L)
    router.selectManualChannel(TransportChannel.MESHTASTIC, 62L)
    assertEquals(TransportChannel.MESHTASTIC, router.snapshot().activeChannel)

    var state = router.onNetworkSample(true, 1_000L)
    assertFalse(state.onlineStable)
    assertEquals(TransportChannel.MESHTASTIC, state.activeChannel)

    state = router.tick(3_999L)
    assertFalse(state.onlineStable)
    assertEquals(TransportChannel.MESHTASTIC, state.activeChannel)
    assertEquals(2, state.pendingMessageCount)

    state = router.tick(4_000L)
    assertTrue(state.onlineStable)
    assertEquals(TransportChannel.INTERNET, state.activeChannel)
    assertEquals(TransportSelectionMode.AUTO, state.mode)
    assertTrue(state.keepMeshtasticConnectionOpen, "restore keeps the connected Meshtastic BLE link open")
    assertTrue(state.meshtasticConnected)
    assertFalse(state.pending)
    assertFalse(state.showMeshtasticPrompt)
    assertEquals(0, state.pendingMessageCount)
    assertTrue(router.pendingMessageIds().isEmpty())
    assertEquals(listOf("m1", "m2"), router.recoveringMessageIds())

    val recovery = assertNotNull(router.takeRecovery())
    assertEquals(listOf("m1", "m2"), recovery.messageIds)
    assertEquals(TransportChannel.INTERNET, recovery.targetChannel)
    assertTrue(recovery.keepMeshtasticConnectionOpen)
    assertNull(router.takeRecovery(), "recovery is consumed once")

    assertTrue(router.acknowledgeMessage("m1"))
    assertFalse(router.acknowledgeMessage("m1"))
    assertEquals(listOf("m2"), router.recoveringMessageIds())

    assertTrue(router.requeueRecovery(listOf("m2", "missing")))
    assertFalse(router.requeueRecovery(listOf("m2")))
    assertEquals(listOf("m2"), router.pendingMessageIds())
    assertTrue(router.recoveringMessageIds().isEmpty())
    val retry = assertNotNull(router.takeRecovery())
    assertEquals(listOf("m2"), retry.messageIds)
    assertTrue(retry.keepMeshtasticConnectionOpen)
    assertTrue(router.acknowledgeMessage("m2"))
    assertEquals(0, router.snapshot().pendingMessageCount)
  }

  @Test
  fun repeatedOnlineSamplesDoNotRepeatRecoveryAndSecondLossRestartsDebounce() {
    val router = TransportRouter()
    router.onNetworkSample(false, 0L)
    assertTrue(router.recordPendingMessage("once", TransportChannel.CABIN_BLE, 10L))
    router.onNetworkSample(true, 100L)
    var state = router.tick(3_100L)
    assertTrue(state.onlineStable)
    val firstRecovery = assertNotNull(router.takeRecovery())
    assertEquals(listOf("once"), firstRecovery.messageIds)

    state = router.onNetworkSample(true, 4_000L)
    assertTrue(state.onlineStable)
    assertNull(router.takeRecovery(), "a still-online sample must not create another recovery")

    state = router.onNetworkSample(false, 4_100L)
    assertFalse(state.onlineStable)
    state = router.onNetworkSample(true, 4_200L)
    state = router.tick(7_199L)
    assertFalse(state.onlineStable)
    state = router.tick(7_200L)
    assertTrue(state.onlineStable)
    assertNull(router.takeRecovery(), "nothing new was pending")
  }

  @Test
  fun manualInternetAndCabinModesSurfacePendingWithoutEverUsingLora() {
    val router = TransportRouter()
    router.onNetworkSample(false, 0L)

    var state = router.selectManualChannel(TransportChannel.INTERNET, 10L)
    assertEquals(TransportChannel.INTERNET, state.activeChannel)
    assertEquals(TransportSelectionMode.MANUAL, state.mode)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)

    state = router.selectManualChannel(TransportChannel.CABIN_BLE, 20L)
    assertEquals(TransportChannel.CABIN_BLE, state.activeChannel)
    assertEquals(TransportSelectionMode.MANUAL, state.mode)
    assertTrue(state.pending)
    assertTrue(state.showMeshtasticPrompt)

    state = router.onCabinBleAvailability(true, 30L)
    assertEquals(TransportChannel.CABIN_BLE, state.activeChannel)
    assertFalse(state.pending)
    assertFalse(state.showMeshtasticPrompt)

    state = router.clearManualChannel(40L)
    assertEquals(TransportSelectionMode.AUTO, state.mode)
    assertEquals(TransportChannel.CABIN_BLE, state.activeChannel)

    state = router.onNetworkSample(true, 50L)
    assertFalse(state.onlineStable)
    state = router.tick(3_050L)
    assertTrue(state.onlineStable)
    assertEquals(TransportChannel.INTERNET, state.activeChannel)
    assertFalse(state.pending)
  }

  @Test
  fun forceOnlineAndResetHelpersMaintainConsistentState() {
    val router = TransportRouter()
    router.onNetworkSample(false, 0L)
    router.selectManualChannel(TransportChannel.INTERNET, 10L)
    router.recordPendingMessage("kept", TransportChannel.INTERNET, 20L)
    router.forceOnlineForTest(true)
    var state = router.snapshot()
    assertTrue(state.onlineStable)
    assertTrue(state.networkRawOnline)
    assertEquals(1, state.pendingMessageCount)

    router.forceOnlineForTest(false)
    state = router.snapshot()
    assertFalse(state.onlineStable)
    assertFalse(state.networkRawOnline)

    router.resetForTest()
    assertEquals(TransportChannel.INTERNET, router.snapshot().activeChannel)
    assertEquals(TransportSelectionMode.AUTO, router.snapshot().mode)
    assertTrue(router.pendingMessageIds().isEmpty())
    assertTrue(router.recoveringMessageIds().isEmpty())
    assertNull(router.takeRecovery())
  }

  @Test
  fun permissionPolicyAdaptsToAndroidApiLevels() {
    assertEquals(
      listOf(MeshtasticPermissionPolicy.BLUETOOTH_SCAN, MeshtasticPermissionPolicy.BLUETOOTH_CONNECT),
      MeshtasticPermissionPolicy.scanPermissions(31),
    )
    assertEquals(
      listOf(MeshtasticPermissionPolicy.BLUETOOTH_SCAN, MeshtasticPermissionPolicy.BLUETOOTH_CONNECT),
      MeshtasticPermissionPolicy.scanPermissions(36),
    )
    assertEquals(
      listOf(MeshtasticPermissionPolicy.ACCESS_FINE_LOCATION),
      MeshtasticPermissionPolicy.scanPermissions(30),
    )
    assertEquals(
      listOf(MeshtasticPermissionPolicy.ACCESS_FINE_LOCATION),
      MeshtasticPermissionPolicy.scanPermissions(26),
    )
    assertEquals(
      listOf(MeshtasticPermissionPolicy.BLUETOOTH_CONNECT),
      MeshtasticPermissionPolicy.connectPermissions(31),
    )
    assertTrue(MeshtasticPermissionPolicy.connectPermissions(30).isEmpty())
    assertEquals(MeshtasticPermissionPolicy.scanPermissions(30), MeshtasticPermissionPolicy.runtimeGrantRequests(30))
    assertEquals(MeshtasticPermissionPolicy.scanPermissions(36), MeshtasticPermissionPolicy.runtimeGrantRequests(36))
    assertTrue(MeshtasticPermissionPolicy.needsLocationServicesForScan(26))
    assertTrue(MeshtasticPermissionPolicy.needsLocationServicesForScan(36))
    assertFalse(MeshtasticPermissionPolicy.needsLocationServicesForScan(25))
    assertTrue(MeshtasticPermissionPolicy.permissionDeniedHint().isNotBlank())
  }

  @Test
  fun cabinBleAndMeshtasticBleScopesAreMutuallyExclusive() {
    val coexistence = MeshtasticBleCoexistence()
    assertNull(coexistence.currentOwner())

    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.CABIN_BLE))
    assertTrue(coexistence.isCabinBleBusy())
    assertEquals(MeshtasticBleOwner.CABIN_BLE, coexistence.currentOwner())
    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.CABIN_BLE), "same owner may reacquire")
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN))
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT))
    coexistence.release(MeshtasticBleOwner.MESHTASTIC_SCAN)
    assertTrue(coexistence.isCabinBleBusy(), "wrong-owner release must not free cabin BLE")
    coexistence.release(MeshtasticBleOwner.CABIN_BLE)
    assertFalse(coexistence.isCabinBleBusy())
    assertNull(coexistence.currentOwner())

    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN))
    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN))
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT))
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.CABIN_BLE))
    coexistence.release(MeshtasticBleOwner.MESHTASTIC_GATT)
    assertEquals(MeshtasticBleOwner.MESHTASTIC_SCAN, coexistence.currentOwner())
    coexistence.release(MeshtasticBleOwner.MESHTASTIC_SCAN)
    assertNull(coexistence.currentOwner())

    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT))
    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT))
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN))
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.CABIN_BLE))
    coexistence.release(MeshtasticBleOwner.MESHTASTIC_GATT)
    assertNull(coexistence.currentOwner())

    coexistence.setCabinBleBusy(true)
    assertTrue(coexistence.isCabinBleBusy())
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN))
    assertFalse(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT))
    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.CABIN_BLE))
    coexistence.release(MeshtasticBleOwner.CABIN_BLE)
    assertFalse(coexistence.isCabinBleBusy())

    coexistence.setCabinBleBusy(true)
    coexistence.resetForTest()
    assertNull(coexistence.currentOwner())
    assertFalse(coexistence.isCabinBleBusy())
    assertTrue(coexistence.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN))
  }
}
