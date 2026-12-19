package chat.popopx.common.mesh

data class PopopxGattDescriptorPlan(
  val uuid: String,
  val permissions: Int,
)

data class PopopxGattCharacteristicPlan(
  val uuid: String,
  val properties: Int,
  val permissions: Int,
  val descriptors: List<PopopxGattDescriptorPlan>,
)

data class PopopxGattServicePlan(
  val uuid: String,
  val characteristics: List<PopopxGattCharacteristicPlan>,
)

/**
 * Platform-independent description of the GATT database we publish. Android builds its
 * `BluetoothGattService` from this plan so the CCCD attach path can be asserted on desktopTest, where
 * Android framework classes are not compiled.
 */
object PopopxBLEGattContract {
  const val CCCD_UUID: String = "00002902-0000-1000-8000-00805f9b34fb"

  const val PROPERTY_WRITE_NO_RESPONSE: Int = 0x04
  const val PROPERTY_WRITE: Int = 0x08
  const val PROPERTY_NOTIFY: Int = 0x10
  const val PROPERTY_INDICATE: Int = 0x20

  const val PERMISSION_WRITE: Int = 0x10

  const val DESCRIPTOR_PERMISSION_READ: Int = 0x0001
  const val DESCRIPTOR_PERMISSION_WRITE: Int = 0x0010

  val SERVER_CHARACTERISTIC_PROPERTIES: Int =
    PROPERTY_NOTIFY or PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE

  val CCCD_PERMISSIONS: Int = DESCRIPTOR_PERMISSION_READ or DESCRIPTOR_PERMISSION_WRITE

  fun requiresCccd(properties: Int): Boolean =
    (properties and (PROPERTY_NOTIFY or PROPERTY_INDICATE)) != 0

  fun descriptorsFor(properties: Int): List<PopopxGattDescriptorPlan> =
    if (requiresCccd(properties)) {
      listOf(PopopxGattDescriptorPlan(CCCD_UUID, CCCD_PERMISSIONS))
    } else {
      emptyList()
    }

  fun servicePlan(serviceUuid: String, characteristicUuid: String): PopopxGattServicePlan =
    PopopxGattServicePlan(
      uuid = serviceUuid,
      characteristics = listOf(
        PopopxGattCharacteristicPlan(
          uuid = characteristicUuid,
          properties = SERVER_CHARACTERISTIC_PROPERTIES,
          permissions = PERMISSION_WRITE,
          descriptors = descriptorsFor(SERVER_CHARACTERISTIC_PROPERTIES),
        ),
      ),
    )
}
