package chat.popopx.app.copilot

import androidx.compose.runtime.saveable.SaverScope
import chat.popopx.common.copilot.PopopxWhisperBarCollapse
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The fold state behind the assistant box's chevron-down. The box starts folded, the chevron tap
 * folds it again, focusing the composer folds an open box, and only the folded row's own tap
 * expands it. A reply, a confirm card or a recomposition never changes the flag.
 */
internal class PopopxWhisperBarCollapseTest {
  @Test
  fun theBoxStartsFoldedAndRecompositionDoesNotReopenIt() {
    val collapse = PopopxWhisperBarCollapse()
    assertTrue(collapse.collapsed, "the assistant panel starts folded")
    repeat(5) {
      // A recomposition, a late reply or a fresh confirm card only ever *read* this flag.
      assertTrue(collapse.collapsed, "reads from recomposition must not open the folded box")
    }
  }

  @Test
  fun theChevronTapFoldsAnOpenBox() {
    val collapse = PopopxWhisperBarCollapse()
    collapse.expand()
    assertFalse(collapse.collapsed, "the folded row's own tap is the one way open")
    collapse.collapse()
    assertTrue(collapse.collapsed, "the chevron-down tap folds the whole box")
    repeat(5) {
      assertTrue(collapse.collapsed, "reads from recomposition must not reopen the folded box")
    }
  }

  @Test
  fun composerFocusFoldsAnOpenBoxAndOnlyAnExplicitTapReopensIt() {
    val collapse = PopopxWhisperBarCollapse()
    assertTrue(collapse.collapsed)
    collapse.expand()
    assertFalse(collapse.collapsed, "the folded row's own tap expands the box")
    collapse.onComposerFocus()
    assertTrue(collapse.collapsed, "focusing the write-message field folds an open assistant panel")
    collapse.onComposerFocus()
    assertTrue(collapse.collapsed, "focusing again never toggles a folded box open")
    collapse.expand()
    collapse.collapse()
    collapse.collapse()
    assertTrue(collapse.collapsed, "folding twice is still folded, never a toggle in disguise")
  }

  @Test
  fun theFoldSurvivesSaveAndRestore() {
    val saver = PopopxWhisperBarCollapse.Saver
    val scope = SaverScope { true }
    val folded = PopopxWhisperBarCollapse()
    val saved = with(saver) { scope.save(folded) }
    assertTrue(saved == true, "a folded box is saved as folded")
    val restored = saver.restore(saved!!)!!
    assertTrue(restored.collapsed, "restoration (recreation) keeps the default fold")
    val unfolded = PopopxWhisperBarCollapse()
    unfolded.expand()
    val savedUnfolded = with(saver) { scope.save(unfolded) }
    assertFalse(saver.restore(savedUnfolded!!)!!.collapsed, "an unfolded box restores unfolded")
  }
}
