package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBLEGattContract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxBLEGattContractTest {
  private val serviceUuid = "11111111-2222-3333-4444-555555555555"
  private val characteristicUuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

  @Test
  fun serverServicePlanAttachesCccd2902WithReadWritePermissions() {
    val plan = PopopxBLEGattContract.servicePlan(serviceUuid, characteristicUuid)
    assertEquals(serviceUuid, plan.uuid)
    assertEquals(1, plan.characteristics.size)
    val characteristic = plan.characteristics.single()
    assertEquals(characteristicUuid, characteristic.uuid)
    assertTrue((characteristic.properties and PopopxBLEGattContract.PROPERTY_NOTIFY) != 0)
    assertTrue((characteristic.properties and PopopxBLEGattContract.PROPERTY_WRITE) != 0)
    assertTrue((characteristic.properties and PopopxBLEGattContract.PROPERTY_WRITE_NO_RESPONSE) != 0)
    val descriptor = characteristic.descriptors.single()
    assertEquals("00002902-0000-1000-8000-00805f9b34fb", descriptor.uuid)
    assertEquals(PopopxBLEGattContract.CCCD_UUID, descriptor.uuid)
    assertEquals(0x0001 or 0x0010, descriptor.permissions, "CCCD must carry PERMISSION_READ | PERMISSION_WRITE")
    assertEquals(0x0011, descriptor.permissions)
  }

  @Test
  fun cccdIsRequiredOnlyForNotifyOrIndicateCharacteristics() {
    val plainWrite =
      PopopxBLEGattContract.PROPERTY_WRITE or PopopxBLEGattContract.PROPERTY_WRITE_NO_RESPONSE
    assertFalse(PopopxBLEGattContract.requiresCccd(plainWrite))
    assertTrue(PopopxBLEGattContract.descriptorsFor(plainWrite).isEmpty())

    val notifyOnly = PopopxBLEGattContract.descriptorsFor(PopopxBLEGattContract.PROPERTY_NOTIFY)
    assertEquals(1, notifyOnly.size)
    assertEquals(PopopxBLEGattContract.CCCD_UUID, notifyOnly.single().uuid)

    val indicateOnly = PopopxBLEGattContract.descriptorsFor(PopopxBLEGattContract.PROPERTY_INDICATE)
    assertEquals(1, indicateOnly.size)
    assertEquals(PopopxBLEGattContract.CCCD_PERMISSIONS, indicateOnly.single().permissions)

    val both =
      PopopxBLEGattContract.descriptorsFor(
        PopopxBLEGattContract.PROPERTY_NOTIFY or PopopxBLEGattContract.PROPERTY_INDICATE,
      )
    assertEquals(1, both.size, "one CCCD per characteristic, never duplicated")
  }

  @Test
  fun serverCharacteristicDoesNotExposeRead() {
    val characteristic = PopopxBLEGattContract.servicePlan(serviceUuid, characteristicUuid).characteristics.single()
    assertEquals(0, characteristic.properties and 0x02, "a readable characteristic we never answer looks dead")
  }
}
