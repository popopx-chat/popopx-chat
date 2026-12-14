package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshPermissionPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the permission answer for every API level the app ships to. The defect this guards: from Android 12
 * the manifest's deliberate no-`neverForLocation` stance keeps scan results gated on location permission and
 * the Location-services switch, so a policy that stopped at the `BLUETOOTH_*` trio made the radio look
 * running while the scan returned nothing.
 */
internal class PopopxMeshPermissionPolicyTest {
  private val levels = PopopxMeshPermissionPolicy.MIN_SUPPORTED_API..36

  @Test
  fun grantRequestsStayExactlyThePlatformSets() {
    val expected =
      mapOf(
        26 to listOf(PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION),
        30 to listOf(PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION),
        31 to
          listOf(
            PopopxMeshPermissionPolicy.BLUETOOTH_SCAN,
            PopopxMeshPermissionPolicy.BLUETOOTH_ADVERTISE,
            PopopxMeshPermissionPolicy.BLUETOOTH_CONNECT,
            PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION,
            PopopxMeshPermissionPolicy.ACCESS_COARSE_LOCATION,
          ),
        33 to
          listOf(
            PopopxMeshPermissionPolicy.BLUETOOTH_SCAN,
            PopopxMeshPermissionPolicy.BLUETOOTH_ADVERTISE,
            PopopxMeshPermissionPolicy.BLUETOOTH_CONNECT,
            PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION,
            PopopxMeshPermissionPolicy.ACCESS_COARSE_LOCATION,
          ),
      )
    for ((level, permissions) in expected) {
      assertEquals(permissions, PopopxMeshPermissionPolicy.runtimeGrantRequests(level), "grant requests at API $level")
    }
  }

  @Test
  fun everyLevelFrom31OnRequestsFineLocationAlongsideTheTrio() {
    for (level in 31..36) {
      val requested = PopopxMeshPermissionPolicy.runtimeGrantRequests(level)
      assertTrue(PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION in requested, "fine location requested at API $level")
      // Android 12+ pairs the two tiers in the system dialog; fine alone gets no dialog on some builds.
      assertTrue(PopopxMeshPermissionPolicy.ACCESS_COARSE_LOCATION in requested, "coarse location requested at API $level")
    }
  }

  @Test
  fun radioRequirementsGateOnFineLocationFrom31OnButNeverOnCoarse() {
    for (level in levels) {
      val required = PopopxMeshPermissionPolicy.radioRequirements(level)
      assertTrue(PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION in required, "fine location checked at API $level")
      assertTrue(
        PopopxMeshPermissionPolicy.ACCESS_COARSE_LOCATION !in required,
        "coarse alone must not satisfy the scan gate at API $level",
      )
      if (level >= 31) {
        assertEquals(
          listOf(
            PopopxMeshPermissionPolicy.BLUETOOTH_SCAN,
            PopopxMeshPermissionPolicy.BLUETOOTH_ADVERTISE,
            PopopxMeshPermissionPolicy.BLUETOOTH_CONNECT,
            PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION,
          ),
          required,
          "radio requirements at API $level",
        )
      } else {
        assertEquals(listOf(PopopxMeshPermissionPolicy.ACCESS_FINE_LOCATION), required, "radio requirements at API $level")
      }
    }
  }

  @Test
  fun locationServicesGateAppliesToEverySupportedLevel() {
    for (level in levels) {
      assertTrue(
        PopopxMeshPermissionPolicy.scanNeedsLocationServices(level),
        "scan must stay gated on the Location-services switch at API $level",
      )
    }
  }
}
