package chat.popopx.desktop.localai

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The bundled-runtime probe order. The packaged app ships the dylib at the resources root; the
 * other layouts exist so a moved dylib (subdir, Frameworks) is still found before the
 * java.library.path fallback. Order is the contract, so it is pinned here.
 */
class PopopxMnnJniCandidatesTest {
  @Test
  fun packagedCandidatesProbeTheArm64SubdirThenTheRootThenFrameworks() {
    val sandbox = Files.createTempDirectory("popopx-mnn-candidates").toFile()
    try {
      val resources = File(sandbox, "Contents/app/resources").apply { mkdirs() }
      val candidates = PopopxMnnJni.libraryCandidates(resources, sandbox)
      assertEquals(
        listOf(
          File(resources, "macos-arm64/libpopopx-mnn.dylib"),
          File(resources, "libpopopx-mnn.dylib"),
          File(sandbox, "Contents/Frameworks/libpopopx-mnn.dylib"),
        ),
        candidates,
      )
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun noResourcesDirMeansNoPackagedCandidatesAndTheRepoFallbackStillApplies() {
    val sandbox = Files.createTempDirectory("popopx-mnn-repo").toFile()
    try {
      val repoLib = File(sandbox, "common/src/commonMain/cpp/desktop/libs/mac-aarch64/libpopopx-mnn.dylib")
      repoLib.parentFile.mkdirs()
      repoLib.writeText("stub")
      val candidates = PopopxMnnJni.libraryCandidates(null, sandbox)
      assertEquals(listOf(repoLib), candidates)
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun theRepoFallbackFollowsThePackagedCandidatesRatherThanReplacingThem() {
    val sandbox = Files.createTempDirectory("popopx-mnn-mixed").toFile()
    try {
      val resources = File(sandbox, "Contents/app/resources").apply { mkdirs() }
      val repoLib = File(sandbox, "apps/multiplatform/common/src/commonMain/cpp/desktop/libs/mac-aarch64/libpopopx-mnn.dylib")
      repoLib.parentFile.mkdirs()
      repoLib.writeText("stub")
      val candidates = PopopxMnnJni.libraryCandidates(resources, sandbox)
      assertEquals(4, candidates.size)
      assertTrue(candidates[3] == repoLib)
    } finally {
      sandbox.deleteRecursively()
    }
  }
}
