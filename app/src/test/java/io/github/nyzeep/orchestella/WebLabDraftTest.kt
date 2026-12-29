package io.github.nyzeep.orchestella

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebLabDraftTest {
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
        assertEquals(identity, saved.identity)
        assertArrayEquals("原始网页".toByteArray(), saved.original)
    }
}
