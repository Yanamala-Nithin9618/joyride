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

    @Test fun parsesOnlyAvailableGeminiFreeVisionRecommendations() {
        val models = AiProviderClient.parseGeminiModels(JSONObject("""
            {"models":[
              {"name":"models/gemini-3.8-flash","displayName":"Gemini Flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-2.5-flash","displayName":"Legacy Flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/text-embedding-004","supportedGenerationMethods":["embedContent"]}
            ]}
        """))
        assertEquals(listOf("gemini-3.8-flash"), models.map { it.id })
        assertTrue(models.first().displayName.contains("رایگان"))
    }

    @Test fun geminiFreeTierSuggestionsArePrioritizedWhenAvailable() {
        val models = AiProviderClient.parseGeminiModels(JSONObject("""
            {"models":[
              {"name":"models/gemini-3.5-flash-lite","displayName":"Gemini 3.5 Flash-Lite","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-3.8-flash","displayName":"Gemini 3.8 Flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-4-carbon","displayName":"Gemini Carbon","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-embedding-2","supportedGenerationMethods":["embedContent"]}
            ]}
        """))
        assertEquals(
            listOf("gemini-3.8-flash", "gemini-3.5-flash-lite"),
            models.map { it.id }
        )
        assertTrue(models.all { it.displayName.contains("رایگان") })
    }

    @Test fun openRouterFreeModelsAreFilteredToVisionCapableModels() {
        val models = AiProviderClient.parseOpenRouterFreeVisionModels(JSONObject("""
            {"data":[
              {"id":"google/gemma-4-26b-a4b-it:free","name":"Gemma 4 26B","architecture":{"input_modalities":["text","image"]}},
              {"id":"google/gemma-4-31b-it:free","name":"Gemma 4 31B","architecture":{"input_modalities":["text","image"]}},
              {"id":"nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free","name":"Nano Omni","architecture":{"input_modalities":["text","image","audio"]}},
              {"id":"meta/llama-text:free","name":"Text only","architecture":{"input_modalities":["text"]}},
              {"id":"google/gemma-paid","name":"Paid Vision","architecture":{"input_modalities":["text","image"]}}
            ]}
        """))
        assertEquals(listOf("google/gemma-4-26b-a4b-it:free", "google/gemma-4-31b-it:free"),
            models.map { it.id })
        assertTrue(models.all { it.displayName.contains("Vision") })
    }

    @Test fun parsesGroqModelIds() {
        val models = AiProviderClient.parseOpenAiModels(JSONObject("""
            {"data":[{"id":"qwen/qwen3.8-27b"},{"id":"llama-3.3-70b-versatile"}]}
        """))
        assertEquals(listOf("llama-3.3-70b-versatile", "qwen/qwen3.8-27b"), models.map { it.id })
    }


    @Test fun defaultsSelectSuggestedFreeVisionModels() {
        assertEquals("gemini-3.8-flash", AiProviderStore.defaultModel(AiProviderStore.Provider.GEMINI))
        assertEquals("google/gemma-4-26b-a4b-it:free", AiProviderStore.defaultModel(AiProviderStore.Provider.OPENROUTER))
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
