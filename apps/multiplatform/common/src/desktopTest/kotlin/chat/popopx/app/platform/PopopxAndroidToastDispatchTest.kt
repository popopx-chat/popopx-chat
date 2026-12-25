package chat.popopx.app.platform

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun repoFile(relative: String): File {
  var dir: File? = File(System.getProperty("user.dir")).absoluteFile
  while (dir != null) {
    for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
      if (candidate.isFile) return candidate
    }
    dir = dir.parentFile
  }
  error("$relative not found walking up from ${System.getProperty("user.dir")}")
}

private fun stripped(relative: String): String =
  repoFile(relative).readText()
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\\n]*"), " ")

class PopopxAndroidToastDispatchTest {
  @Test
  fun androidToastFromBackgroundThreadsPostsToTheMainLooper() {
    val source = stripped("common/src/androidMain/kotlin/chat/popopx/common/platform/UI.android.kt")
    assertFalse(
      "actual fun showToast(text: String, timeout: Long) = Toast.makeText(" in source,
      "showToast must not call Toast.makeText directly: background helpers such as withBGApi have no Looper and crash",
    )
    assertTrue(
      "if (Looper.myLooper() == null)" in source,
      "showToast must detect a calling thread without a Looper",
    )
    assertTrue(
      "Handler(Looper.getMainLooper()).post {" in source,
      "showToast must hop to the main Looper when called from a background thread",
    )
    assertEquals(
      2,
      Regex("Toast\\.makeText\\(androidAppContext, text, Toast\\.LENGTH_SHORT\\)\\.show\\(\\)").findAll(source).count(),
      "both the main-thread and posted branches must show the toast",
    )
  }
}
