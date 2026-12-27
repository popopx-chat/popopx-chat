package chat.popopx.meshtastic

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.security.SecureRandom
import java.util.UUID

class MeshtasticGattClient(
  private val context: Context,
  private val listener: Listener,
) {
  enum class GattState {
    IDLE,
    CONNECTING,
    CONNECTED,
    DISCOVERING,
    READY,
    RECONNECTING,
    DISCONNECTED,
    BLUETOOTH_OFF,
    PERMISSION_DENIED,
    ERROR,
  }

  interface Listener {
    fun onStateChanged(state: GattState)
    fun onReady()
    fun onFromRadio(bytes: ByteArray)
    fun onError(message: String)
  }

  private val handler = Handler(Looper.getMainLooper())
  private val random = SecureRandom()
  private var gatt: BluetoothGatt? = null
  private var address: String = ""
  private var desiredConnected = false
  private var closed = false
  private var reconnectAttempt = 0
  private var state: GattState = GattState.IDLE

  private var toRadioChar: BluetoothGattCharacteristic? = null
  private var fromRadioChar: BluetoothGattCharacteristic? = null
  private var fromNumChar: BluetoothGattCharacteristic? = null

  private val writeQueue = ArrayDeque<ByteArray>()
  private var writeInFlight = false
  private val descriptorQueue = ArrayDeque<BluetoothGattDescriptor>()
  private var descriptorInFlight = false
  private var readInFlight = false
  private var readAttempts = 0
  private var discoveryStarted = false

  private val discoverFallback = Runnable { startDiscoveryOnce() }
  private val reconnectRunnable = Runnable {
    if (desiredConnected && !closed) connectInternal()
  }
  private val readNextRunnable = Runnable { scheduleRead() }

  private val callback = object : BluetoothGattCallback() {
    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
      if (g !== gatt) return
      if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
        reconnectAttempt = 0
        setState(GattState.CONNECTED)
        requestMtuThenDiscover(g)
      } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
        val wasDesired = desiredConnected && !closed
        cleanupConnection()
        if (wasDesired) {
          scheduleReconnect()
        } else {
          setState(GattState.DISCONNECTED)
        }
      }
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
      if (g !== gatt) return
      if (status != BluetoothGatt.GATT_SUCCESS) {
        listener.onError("service_discovery_failed_$status")
        failAndReconnect()
        return
      }
      val service = g.getService(UUID.fromString(MeshtasticUuids.SERVICE))
      if (service == null) {
        listener.onError("meshtastic_service_missing")
        failAndReconnect()
        return
      }
      val toRadio = service.getCharacteristic(UUID.fromString(MeshtasticUuids.TO_RADIO))
      val fromRadio = service.getCharacteristic(UUID.fromString(MeshtasticUuids.FROM_RADIO))
      val fromNum = service.getCharacteristic(UUID.fromString(MeshtasticUuids.FROM_NUM))
      if (toRadio == null || fromRadio == null || fromNum == null) {
        listener.onError("meshtastic_characteristics_missing")
        failAndReconnect()
        return
      }
      toRadioChar = toRadio
      fromRadioChar = fromRadio
      fromNumChar = fromNum
      setState(GattState.CONNECTED)
      try {
        g.setCharacteristicNotification(fromRadio, true)
        g.setCharacteristicNotification(fromNum, true)
      } catch (e: SecurityException) {
        abortPermissionDenied()
        return
      } catch (e: Exception) {
        listener.onError(e.message ?: "notification_failed")
        failAndReconnect()
        return
      }
      val cccd = UUID.fromString(MeshtasticUuids.CCCD)
      val fromRadioDescriptor = fromRadio.getDescriptor(cccd)
      val fromNumDescriptor = fromNum.getDescriptor(cccd)
      if (fromRadioDescriptor != null) descriptorQueue.addLast(fromRadioDescriptor)
      if (fromNumDescriptor != null) descriptorQueue.addLast(fromNumDescriptor)
      if (descriptorQueue.isEmpty()) {
        becomeReady()
      } else {
        drainDescriptors()
      }
    }

    override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
      if (g !== gatt) return
      descriptorInFlight = false
      if (status != BluetoothGatt.GATT_SUCCESS) {
        listener.onError("descriptor_write_failed_$status")
        failAndReconnect()
        return
      }
      if (descriptorQueue.isEmpty()) {
        becomeReady()
      } else {
        drainDescriptors()
      }
    }

    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
      if (g !== gatt) return
      startDiscoveryOnce()
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
      if (g !== gatt) return
      writeInFlight = false
      if (status != BluetoothGatt.GATT_SUCCESS) {
        listener.onError("write_failed_$status")
        writeQueue.clear()
        return
      }
      drainWrites()
    }

    @Deprecated("Deprecated in API 33")
    override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
      if (g !== gatt) return
      @Suppress("DEPRECATION")
      handleCharacteristicChanged(characteristic, characteristic.value ?: ByteArray(0))
    }

    override fun onCharacteristicChanged(
      g: BluetoothGatt,
      characteristic: BluetoothGattCharacteristic,
      value: ByteArray,
    ) {
      if (g !== gatt) return
      handleCharacteristicChanged(characteristic, value)
    }

    @Deprecated("Deprecated in API 33")
    override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
      if (g !== gatt) return
      @Suppress("DEPRECATION")
      handleCharacteristicRead(status, characteristic.value ?: ByteArray(0))
    }

    override fun onCharacteristicRead(
      g: BluetoothGatt,
      characteristic: BluetoothGattCharacteristic,
      value: ByteArray,
      status: Int,
    ) {
      if (g !== gatt) return
      handleCharacteristicRead(status, value)
    }
  }

  fun connect(address: String) {
    if (closed) return
    this.address = address
    desiredConnected = true
    reconnectAttempt = 0
    handler.removeCallbacks(reconnectRunnable)
    cleanupConnection()
    connectInternal()
  }

  fun disconnect() {
    desiredConnected = false
    handler.removeCallbacks(reconnectRunnable)
    handler.removeCallbacks(discoverFallback)
    cleanupConnection()
    setState(GattState.DISCONNECTED)
  }

  fun close() {
    closed = true
    desiredConnected = false
    handler.removeCallbacksAndMessages(null)
    cleanupConnection()
    setState(GattState.DISCONNECTED)
  }

  fun sendToRadio(bytes: ByteArray): Boolean {
    if (state != GattState.READY || gatt == null || toRadioChar == null) return false
    if (writeQueue.size >= 64) return false
    writeQueue.addLast(bytes)
    drainWrites()
    return true
  }

  fun requestConfig(): Long {
    val raw = random.nextInt() and 0x7FFFFFFF
    val configId = (if (raw == 0) 1 else raw).toLong()
    sendToRadio(MeshtasticWireCodec.encodeToRadioWantConfig(configId))
    return configId
  }

  fun requestDisconnectPacket() {
    sendToRadio(MeshtasticWireCodec.encodeToRadioDisconnect())
  }

  private fun connectInternal() {
    if (!desiredConnected || closed) return
    if (Build.VERSION.SDK_INT >= 31 &&
      context.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != PackageManager.PERMISSION_GRANTED
    ) {
      abortPermissionDenied()
      return
    }
    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter = manager?.adapter
    if (adapter == null) {
      setState(GattState.ERROR)
      listener.onError("bluetooth_unsupported")
      return
    }
    if (!adapter.isEnabled) {
      setState(GattState.BLUETOOTH_OFF)
      listener.onError("bluetooth_off")
      scheduleReconnect()
      return
    }
    if (address.isBlank()) {
      setState(GattState.ERROR)
      listener.onError("missing_address")
      return
    }
    setState(GattState.CONNECTING)
    try {
      val device: BluetoothDevice = adapter.getRemoteDevice(address)
      gatt = if (Build.VERSION.SDK_INT >= 26) {
        device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
      } else {
        @Suppress("DEPRECATION")
        device.connectGatt(context, false, callback)
      }
      if (gatt == null) {
        listener.onError("connect_gatt_null")
        scheduleReconnect()
      }
    } catch (_: SecurityException) {
      abortPermissionDenied()
    } catch (e: Exception) {
      listener.onError(e.message ?: "connect_failed")
      scheduleReconnect()
    }
  }

  private fun requestMtuThenDiscover(g: BluetoothGatt) {
    discoveryStarted = false
    handler.removeCallbacks(discoverFallback)
    handler.postDelayed(discoverFallback, 350)
    try {
      val requested = g.requestMtu(512)
      if (!requested) startDiscoveryOnce()
    } catch (_: SecurityException) {
      abortPermissionDenied()
    } catch (_: Exception) {
      startDiscoveryOnce()
    }
  }

  private fun startDiscoveryOnce() {
    val g = gatt ?: return
    if (discoveryStarted) return
    if (state != GattState.CONNECTED && state != GattState.CONNECTING) return
    discoveryStarted = true
    handler.removeCallbacks(discoverFallback)
    setState(GattState.DISCOVERING)
    try {
      if (!g.discoverServices()) {
        listener.onError("discover_services_rejected")
        failAndReconnect()
      }
    } catch (_: SecurityException) {
      abortPermissionDenied()
    } catch (e: Exception) {
      listener.onError(e.message ?: "discover_failed")
      failAndReconnect()
    }
  }

  private fun becomeReady() {
    if (state == GattState.READY) return
    setState(GattState.READY)
    listener.onReady()
    // Firmware sends the first messages via FromNum notification; proactively read once too.
    triggerReadLoop()
  }

  private fun drainDescriptors() {
    if (descriptorInFlight) return
    val g = gatt ?: return
    val descriptor = descriptorQueue.removeFirstOrNull() ?: return
    descriptorInFlight = true
    val ok = try {
      if (Build.VERSION.SDK_INT >= 33) {
        g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0
      } else {
        @Suppress("DEPRECATION")
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        g.writeDescriptor(descriptor)
      }
    } catch (_: SecurityException) {
      abortPermissionDenied()
      return
    } catch (_: Exception) {
      false
    }
    if (!ok) {
      if (state != GattState.PERMISSION_DENIED) {
        descriptorInFlight = false
        listener.onError("descriptor_write_rejected")
        failAndReconnect()
      }
    }
  }

  @SuppressLint("MissingPermission")
  private fun drainWrites() {
    if (writeInFlight) return
    val g = gatt ?: return
    val characteristic = toRadioChar ?: return
    val bytes = writeQueue.removeFirstOrNull() ?: return
    writeInFlight = true
    val ok = try {
      if (Build.VERSION.SDK_INT >= 33) {
        g.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
      } else {
        @Suppress("DEPRECATION")
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        characteristic.value = bytes
        @Suppress("DEPRECATION")
        g.writeCharacteristic(characteristic)
      }
    } catch (_: SecurityException) {
      abortPermissionDenied()
      return
    } catch (_: Exception) {
      false
    }
    if (!ok) {
      if (state != GattState.PERMISSION_DENIED) {
        writeInFlight = false
        writeQueue.clear()
        listener.onError("write_rejected")
      }
    }
  }

  private fun handleCharacteristicChanged(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
    val uuid = characteristic.uuid
    when (uuid) {
      UUID.fromString(MeshtasticUuids.FROM_RADIO) -> {
        if (value.isNotEmpty()) listener.onFromRadio(value)
        triggerReadLoop()
      }
      UUID.fromString(MeshtasticUuids.FROM_NUM) -> {
        triggerReadLoop()
      }
    }
  }

  private fun triggerReadLoop() {
    if (state != GattState.READY) return
    readAttempts = 0
    handler.removeCallbacks(readNextRunnable)
    if (!readInFlight) handler.postDelayed(readNextRunnable, 20)
  }

  @SuppressLint("MissingPermission")
  private fun scheduleRead() {
    if (state != GattState.READY || readInFlight) return
    if (readAttempts >= 64) return
    val g = gatt ?: return
    val characteristic = fromRadioChar ?: return
    readAttempts++
    readInFlight = true
    val ok = try {
      g.readCharacteristic(characteristic)
    } catch (_: SecurityException) {
      abortPermissionDenied()
      return
    } catch (_: Exception) {
      false
    }
    if (!ok) {
      readInFlight = false
    }
  }

  private fun handleCharacteristicRead(status: Int, value: ByteArray) {
    readInFlight = false
    if (status != BluetoothGatt.GATT_SUCCESS) return
    if (value.isEmpty()) return
    listener.onFromRadio(value)
    handler.removeCallbacks(readNextRunnable)
    handler.postDelayed(readNextRunnable, 10)
  }

  private fun abortPermissionDenied() {
    desiredConnected = false
    handler.removeCallbacks(reconnectRunnable)
    removeCallbacksForPermission()
    cleanupConnection()
    setState(GattState.PERMISSION_DENIED)
    listener.onError("permission_denied")
  }

  private fun removeCallbacksForPermission() {
    handler.removeCallbacks(discoverFallback)
    handler.removeCallbacks(readNextRunnable)
  }

  private fun failAndReconnect() {
    if (!desiredConnected || closed) {
      cleanupConnection()
      setState(GattState.ERROR)
      return
    }
    cleanupConnection()
    scheduleReconnect()
  }

  private fun scheduleReconnect() {
    if (!desiredConnected || closed) return
    handler.removeCallbacks(reconnectRunnable)
    setState(GattState.RECONNECTING)
    val shift = reconnectAttempt.coerceAtMost(3)
    val delayMs = (1_000L shl shift).coerceAtMost(8_000L)
    reconnectAttempt++
    handler.postDelayed(reconnectRunnable, delayMs)
  }

  private fun cleanupConnection() {
    handler.removeCallbacks(discoverFallback)
    handler.removeCallbacks(readNextRunnable)
    val g = gatt
    gatt = null
    toRadioChar = null
    fromRadioChar = null
    fromNumChar = null
    writeQueue.clear()
    descriptorQueue.clear()
    writeInFlight = false
    descriptorInFlight = false
    readInFlight = false
    readAttempts = 0
    discoveryStarted = false
    if (g != null) {
      try {
        g.disconnect()
      } catch (_: Exception) {
      }
      try {
        g.close()
      } catch (_: Exception) {
      }
    }
  }

  private fun setState(next: GattState) {
    if (state == next) return
    state = next
    listener.onStateChanged(next)
  }
}
