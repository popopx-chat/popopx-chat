package chat.popopx.common.localai

import kotlin.test.Test
import kotlin.test.assertEquals

// The mirror list is what turns a black-holed huggingface.co into one timeout instead of a dead
// install button. These are pure-shape assertions; the transport behavior (demotion, bounded
// retries, digest gate across sources) is driven against loopback servers in the desktop module.

class PopopxLocalModelMirrorsTest {
  @Test
  fun candidatesKeepThePinnedPrimaryFirstAndSwapOnlyTheHost() {
    val file = PopopxLocalModelFile("llm.mnn.weight", 1, "00")
    val primary = PopopxLocalModelCatalog.qwen17.fileUrl(file)
    val candidates = PopopxLocalModelMirrors.candidates(primary)
    assertEquals(primary, candidates.first(), "the pinned primary must stay the first attempt")
    assertEquals(2, candidates.size)
    assertEquals(
      "https://hf-mirror.com/taobao-mnn/Qwen3-1.7B-MNN/resolve/${PopopxLocalModelCatalog.qwen17.commit}/llm.mnn.weight",
      candidates[1],
      "the mirror must serve the same path; the pinned size and SHA-256 stay the only authority",
    )
  }

  @Test
  fun nonHuggingFaceUrlsGetNoExtraSources() {
    val loopback = "http://127.0.0.1:8080/models/x.bin"
    assertEquals(listOf(loopback), PopopxLocalModelMirrors.candidates(loopback))
    assertEquals(listOf("https://example.com/a/b"), PopopxLocalModelMirrors.candidates("https://example.com/a/b"))
  }
}
