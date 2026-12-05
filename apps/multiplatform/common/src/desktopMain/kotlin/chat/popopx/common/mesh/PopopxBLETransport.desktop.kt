package chat.popopx.common.mesh

import java.io.File

/**
 * The desktop actual of the radio.
 *
 * The real transport is [PopopxBleHelperRadio], which drives the Swift CoreBluetooth helper. It is
 * only selected when the helper executable is explicitly identified through the `popopx.blehelper`
 * system property (set by the desktop launcher) or the `POPOPX_BLE_HELPER` environment variable —
 * there is deliberately no build-directory probing here, because `desktopTest` runs on machines that
 * may have a helper binary lying around and a test that starts a radio is a hardware test.
 *
 * With no helper configured the app gets [PopopxNoBLETransport]: the mesh banner reads
 * [PopopxBluetoothState.UNSUPPORTED] rather than pretending the radio is merely off, and the engine
 * can still be built and driven with frames injected through `receive`.
 */
private class PopopxNoBLETransport : PopopxBLETransporting {
  private var delegate: PopopxBLETransportDelegate? = null

  override fun state(): PopopxBluetoothState = PopopxBluetoothState.UNSUPPORTED

  override fun links(): List<PopopxBLELink> = emptyList()

  override fun setDelegate(delegate: PopopxBLETransportDelegate?) {
    this.delegate = delegate
  }

  override fun start() = Unit

  override fun stop() = Unit

  override fun send(data: ByteArray, linkID: String): Boolean {
    delegate?.didFailToSend(data, linkID, PopopxBLETransportError.RadioOff)
    return false
  }

  override fun notifySubscribers(data: ByteArray) = Unit

  override fun connect(linkID: String) = Unit

  override fun disconnect(linkID: String) = Unit
}

actual fun popopxBLETransport(config: PopopxMeshConfig): PopopxBLETransporting {
  val helper = System.getProperty("popopx.blehelper")
    ?: System.getenv("POPOPX_BLE_HELPER")
  return if (helper != null && File(helper).canExecute()) {
    PopopxBleHelperRadio(helper, config)
  } else {
    PopopxNoBLETransport()
  }
}
