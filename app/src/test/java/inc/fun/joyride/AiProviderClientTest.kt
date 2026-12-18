package inc.`fun`.joyride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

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

    @Test fun rejectsNonJsonModelOutput() {
        assertThrows(IllegalArgumentException::class.java) {
            AiProviderClient.parseAgentResponse("I cannot parse this")
        }
    }
}
