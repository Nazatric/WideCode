package app.ocmobile.widecode

import app.ocmobile.data.SkillSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The public skills index, as it actually answers.
 *
 * The shape below is the one the registry's own documentation and the `find-skills` skill both describe: a query, the
 * kind of search it ran, and rows with `id`, `skillId`, `name`, `installs` and `source`. There is no description and no
 * star count — the app must not invent one, and the row's subtitle has to work from three fields.
 */
class SkillSearchTest {
    @Test
    fun `a search answer becomes name, source and install count`() {
        val hits = SkillSearch.parse(
            """
            {
              "query": "react performance",
              "searchType": "fuzzy",
              "durationMs": 41,
              "skills": [
                {"id": "vercel-labs/skills/optimize", "skillId": "optimize", "name": "Optimize",
                 "installs": 31672, "source": "vercel-labs/skills"},
                {"id": "expo/skills/react-native", "skillId": "react-native", "name": "React Native",
                 "installs": 3842, "source": "expo/skills"}
              ]
            }
            """.trimIndent(),
        )
        assertEquals(2, hits.size)
        assertEquals(SkillSearch.Found("vercel-labs/skills/optimize", "Optimize", "vercel-labs/skills", 31672), hits[0])
        assertEquals("expo/skills", hits[1].source)
    }

    @Test
    fun `a row without a usable source is dropped rather than shown as an uninstallable skill`() {
        val hits = SkillSearch.parse(
            """{"skills":[{"id":"x","name":"Nameless","installs":3},{"id":"a/b/c","name":"Ok","installs":1,"source":"a/b"}]}""",
        )
        assertEquals(1, hits.size)
        assertEquals("a/b/c", hits.single().id)
    }

    @Test
    fun `a missing name falls back to the id, so a row is never blank`() {
        val hit = SkillSearch.parse("""{"skills":[{"source":"owner/repo","skillId":"pr-review","installs":9}]}""").single()
        assertEquals("pr-review", hit.name)
        assertEquals("owner/repo/pr-review", hit.id)
    }

    @Test
    fun `an error body or empty answer is an empty list, not a crash`() {
        assertTrue(SkillSearch.parse("""{"error":"authentication_required"}""").isEmpty())
        assertTrue(SkillSearch.parse("not json").isEmpty())
        assertTrue(SkillSearch.parse("").isEmpty())
    }

    @Test
    fun `install counts are human, and small ones are not rounded to nothing`() {
        assertEquals("31.7K installs", SkillSearch.installs(31672))
        assertEquals("1.2M installs", SkillSearch.installs(1_200_000))
        assertEquals("1 install", SkillSearch.installs(1))
        // A zero is spelled out: "0 installs" reads like a broken counter, "no installs counted" does not.
        assertEquals("no installs counted", SkillSearch.installs(0))
    }
}
