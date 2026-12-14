package com.mobileagent.app

import com.mobileagent.app.data.AppSettings
import com.mobileagent.app.skills.SkillManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PureLogicTest {

    @Test
    fun normalizeUrl_addsSchemeAndPort() {
        assertEquals("http://192.168.1.5:11434", AppSettings.normalizeUrl("192.168.1.5"))
        assertEquals("http://192.168.1.5:11434", AppSettings.normalizeUrl(" http://192.168.1.5:11434/ "))
        assertEquals("http://pc.local:8080", AppSettings.normalizeUrl("pc.local:8080"))
        assertEquals("https://ollama.example.com", AppSettings.normalizeUrl("https://ollama.example.com/"))
        assertEquals("http://localhost:11434", AppSettings.normalizeUrl("http://localhost:11434/api"))
        assertEquals(AppSettings.DEFAULT_URL, AppSettings.normalizeUrl("   "))
    }

    @Test
    fun frontmatter_parsesNameAndDescription() {
        val (meta, body) = SkillManager.parseFrontmatter("---\nname: demo\ndescription: \"Use for demos\"\n---\n\n# Body\nstep")
        assertEquals("demo", meta["name"])
        assertEquals("Use for demos", meta["description"])
        assertTrue(body.startsWith("# Body"))
    }

    @Test
    fun frontmatter_foldedDescription() {
        val (meta, _) = SkillManager.parseFrontmatter("---\nname: x\ndescription: >\n  first line\n  second line\n---\nbody")
        assertEquals("first line second line", meta["description"])
    }

    @Test
    fun frontmatter_missing() {
        val (meta, body) = SkillManager.parseFrontmatter("# Just markdown")
        assertTrue(meta.isEmpty())
        assertEquals("# Just markdown", body)
    }

    @Test
    fun slugAndCompose() {
        assertEquals("pdf-summarizer", SkillManager.slug("PDF Summarizer!"))
        val text = SkillManager.compose("a", "when x", "do y")
        val (meta, body) = SkillManager.parseFrontmatter(text)
        assertEquals("a", meta["name"])
        assertEquals("when x", meta["description"])
        assertEquals("do y", body.trim())
    }
}
