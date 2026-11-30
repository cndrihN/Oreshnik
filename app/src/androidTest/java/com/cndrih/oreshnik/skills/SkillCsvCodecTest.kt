package com.cndrih.oreshnik.skills

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SkillCsvCodecTest {
    @Test
    fun csvRoundTripsQuotedCommasQuotesAndMultilineInstructions() {
        val original = listOf(AgentSkill(
            id = "skill-1",
            name = "Network, Security",
            description = "Line one, \"quoted\"",
            instructions = "First line\nSecond line, with commas\nUse \"care\".",
            enabled = false,
            updatedAt = 1234L,
            category = "Networking"
        ))
        assertEquals(original, SkillCsvCodec.decode(SkillCsvCodec.encode(original)))
    }

    @Test
    fun csvRequiresNameAndInstructionsColumns() {
        val error = runCatching { SkillCsvCodec.decode("name,description\nA,B\n") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun catalogueHasTenThousandEntriesAndTwentyCategories() {
        assertEquals(10_000, ProfessionalSkillCatalog.SIZE)
        assertEquals(20, ProfessionalSkillCatalog.categories.size)
        var count = 0
        for (offset in 0 until 500 step 100) {
            count += ProfessionalSkillCatalog.search(category = "Software Engineering", offset = offset, limit = 100).size
        }
        assertEquals(500, count)
    }

    @Test
    fun cataloguePagesAreStableAndDoNotOverlap() {
        val first = ProfessionalSkillCatalog.search(limit = 100)
        val second = ProfessionalSkillCatalog.search(offset = 100, limit = 100)
        assertEquals(100, first.size)
        assertEquals(100, second.size)
        assertTrue(first.map { it.id }.intersect(second.map { it.id }.toSet()).isEmpty())
    }
    @Test
    fun completeProfessionalCatalogueCanBeExportedAsCsv() {
        val csv = SkillCsvCodec.encodeProfessionalCatalogue()
        val rows = SkillCsvCodec.decode(csv)
        assertEquals(10_000, rows.size)
        assertTrue(rows.first().id.startsWith("builtin-"))
        assertTrue(rows.last().id.startsWith("builtin-"))
    }

}
