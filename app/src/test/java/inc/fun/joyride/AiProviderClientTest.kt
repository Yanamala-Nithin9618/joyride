package inc.`fun`.joyride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.json.JSONObject

class AiProviderClientTest {
    @Test fun parsesStructuredAgentActions() {
        val parsed = AiProviderClient.parseAgentResponse(
            """{"say":"انجام شد","done":false,"actions":[{"type":"tap","x":12,"y":34}]}"""
        )
        assertEquals("انجام شد", parsed.getString("say"))
        assertEquals("tap", parsed.getJSONArray("actions").getJSONObject(0).getString("type"))
        assertEquals(12, parsed.getJSONArray("actions").getJSONObject(0).getInt("x"))
    }

    @Test fun parsesJsonCodeFences() {
        val parsed = AiProviderClient.parseAgentResponse("```json\n{\"say\":\"ok\",\"actions\":[]}\n```")
        assertEquals("ok", parsed.getString("say"))
    }

    @Test fun parsesGeminiOnlyModelsThatSupportGenerateContent() {
        val models = AiProviderClient.parseGeminiModels(JSONObject("""
            {"models":[
              {"name":"models/gemini-2.5-flash","displayName":"Gemini Flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/text-embedding-004","supportedGenerationMethods":["embedContent"]}
            ]}
        """))
        assertEquals(listOf("gemini-2.5-flash"), models.map { it.id })
        assertEquals("Gemini Flash", models.first().displayName)
    }

    @Test fun parsesGroqModelIds() {
        val models = AiProviderClient.parseOpenAiModels(JSONObject("""
            {"data":[{"id":"qwen/qwen3.8-27b"},{"id":"llama-3.3-70b-versatile"}]}
        """))
        assertEquals(listOf("llama-3.3-70b-versatile", "qwen/qwen3.8-27b"), models.map { it.id })
    }

    @Test fun groqUsesOfficialOpenAiCompatibleBaseUrl() {
        assertEquals("https://api.groq.com/openai/v1",
            AiProviderStore.defaultBaseUrl(AiProviderStore.Provider.GROQ))
    }


    @Test fun groqVisionModelAllowlistExcludesTextOnlyModels() {
        assertTrue(AiProviderClient.isKnownGroqVisionModel("qwen/qwen3.8-27b"))
        assertTrue(AiProviderClient.isKnownGroqVisionModel("meta-models/muse-spark-open"))
        assertFalse(AiProviderClient.isKnownGroqVisionModel("llama-3.3-70b-versatile"))
    }

    @Test fun parsesCodeFencedJsonWithoutOptionalDoneField() {
        val parsed = AiProviderClient.parseAgentResponse("```json\n{\"say\":\"ok\",\"actions\":[]}\n```")
        assertEquals("ok", parsed.getString("say"))
    }

    @Test fun rejectsNonJsonModelOutput() {
        assertThrows(IllegalArgumentException::class.java) {
            AiProviderClient.parseAgentResponse("I cannot parse this")
        }
    }
}
