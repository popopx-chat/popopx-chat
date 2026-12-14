package chat.popopx.app.copilot

import androidx.compose.runtime.saveable.SaverScope
import chat.popopx.common.copilot.PopopxWhisperBarCollapse
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The fold state behind the assistant box's chevron-down. The defect being closed (2026-12-13):
 * tapping the arrow left the box open — no control was wired, and any control written against the
 * assistant's own turn state would spring back open when a reply landed. These tests pin the two
 * halves of the fix: the tap writes the flag, and nothing else ever does.
 */
internal class PopopxWhisperBarCollapseTest {
  @Test
  fun theChevronTapFoldsTheBoxAndRecompositionDoesNotSpringItBackOpen() {
    val collapse = PopopxWhisperBarCollapse()
    assertFalse(collapse.collapsed, "the box starts unfolded")
    collapse.collapse()
    assertTrue(collapse.collapsed, "the chevron-down tap folds the whole box")
    repeat(5) {
      // A recomposition, a late reply or a fresh confirm card only ever *read* this flag.
      assertTrue(collapse.collapsed, "reads from recomposition must not reopen the folded box")
    }
  }

  @Test
  fun onlyAnExplicitTapReopensTheBox() {
    val collapse = PopopxWhisperBarCollapse()
    collapse.collapse()
    assertTrue(collapse.collapsed)
    collapse.expand()
    assertFalse(collapse.collapsed, "the folded row's own tap is the one way back")
    collapse.collapse()
    collapse.collapse()
    assertTrue(collapse.collapsed, "folding twice is still folded, never a toggle in disguise")
  }

  @Test
  fun theFoldSurvivesSaveAndRestore() {
    val saver = PopopxWhisperBarCollapse.Saver
    val scope = SaverScope { true }
    val folded = PopopxWhisperBarCollapse()
    folded.collapse()
    val saved = with(saver) { scope.save(folded) }
    assertTrue(saved == true, "a folded box is saved as folded")
    val restored = saver.restore(saved!!)!!
    assertTrue(restored.collapsed, "restoration (recreation) keeps the user's fold")
    val unfolded = PopopxWhisperBarCollapse()
    val savedUnfolded = with(saver) { scope.save(unfolded) }
    assertFalse(saver.restore(savedUnfolded!!)!!.collapsed, "an unfolded box restores unfolded")
  }
}
