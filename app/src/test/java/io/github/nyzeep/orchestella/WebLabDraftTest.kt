package io.github.nyzeep.orchestella

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WebLabDraftTest {
    @Test fun extraBytesCannotStrandAFullProjectOrOverwriteANewerPage() {
        val page = "a".toByteArray()
        val selected = ProjectIdentity("one", "volume", "项目", "digest", "readWrite",
            "index.html", "stamp", ProjectRoots.PRIVATE)
        val all = mapOf("index.html" to page, "other" to ByteArray(ProjectRules.EACH),
            "large" to ByteArray(ProjectRules.EACH - 1))
        val draft = WebLabDraft("one", "boot", Any(), selected, page, "汉字")
        draft.checkReplacement(all, "index.html", "b".toByteArray())
        for (newText in listOf("ab", "汉字")) {
            assertThrows(ProjectProblem::class.java) { draft.checkReplacement(all, "index.html", newText.toByteArray()) }
        }
        assertThrows(ProjectProblem::class.java) {
            draft.checkReplacement(mapOf("index.html" to "new".toByteArray()), "index.html", page)
        }
        assertEquals("汉字", draft.text)
        assertArrayEquals(page, all.getValue("index.html"))
    }

    @Test fun failedSaveKeepsOriginalRevisionAndChineseDraftOnlyForThisTabAndLaunch() {
        val owner = Any()
        val page = "原始网页".toByteArray()
        val edited = "草稿📝".repeat(6000)
        val identity = ProjectIdentity("one", "volume", "web-lab-abcdef", "digest", "template",
            "public/index.html", "stamp", ProjectRoots.PRIVATE)
        val draft = WebLabDraft("one", "boot", owner, identity, page, edited)
        page.fill(0)
        assertNull(draft.recover("two", "boot", owner))
        assertNull(draft.recover("one", "next", owner))
        assertNull(draft.recover("one", "boot", Any()))
        val saved = requireNotNull(draft.recover("one", "boot", owner))
        assertEquals(edited, saved.text)
        assertNull(saved.revision)
        saved.revision = "own-save"
        assertEquals("own-save", draft.recover("one", "boot", owner)?.revision)
        assertNull(WebLabDraft("one", "boot", owner, identity, page, "新草稿").revision)
        assertEquals(identity, saved.identity)
        assertArrayEquals("原始网页".toByteArray(), saved.original)
    }
}
