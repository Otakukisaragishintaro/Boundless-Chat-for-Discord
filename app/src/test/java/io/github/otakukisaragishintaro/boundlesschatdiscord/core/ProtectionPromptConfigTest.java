package io.github.otakukisaragishintaro.boundlesschatdiscord.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.json.JSONArray;
import org.json.JSONObject;

public class ProtectionPromptConfigTest {
    @Test
    public void everySupportedLanguageHasItsOwnProtectionPromptPreview() {
        for (String language : LanguagePromptConfig.LANGUAGES) {
            String prompt = Protocols.protectionPromptFor(language);
            assertTrue(prompt.contains(language));
            assertFalse(prompt.contains("<keep"));
            assertTrue(prompt.contains("exactly once"));
            assertTrue(prompt.contains("same source content"));
        }
    }

    @Test
    public void requestWithoutProtectedMarkersExplicitlyForbidsGeneratingAny() throws Exception {
        for (String protocol : new String[]{Config.PROTOCOL_OPENAI_COMPATIBLE,
                Config.PROTOCOL_OPENAI_RESPONSES, Config.PROTOCOL_ANTHROPIC_MESSAGES}) {
            String body = Protocols.requestBody(protocol, "Stock lighthouse drivers don't know what Doorman is",
                    "translate", "model", false, true, "简体中文");
            String prompt = systemPrompt(protocol, body);
            assertTrue(prompt.contains("exact source-marker inventory is: NONE"));
            assertTrue(prompt.contains("do not output any keep marker"));
            assertFalse(prompt.contains("<keep1/>"));
        }
    }

    @Test
    public void requestWithOneProtectedMarkerListsOnlyThatExactMarker() throws Exception {
        for (String protocol : new String[]{Config.PROTOCOL_OPENAI_COMPATIBLE,
                Config.PROTOCOL_OPENAI_RESPONSES, Config.PROTOCOL_ANTHROPIC_MESSAGES}) {
            String body = Protocols.requestBody(protocol, "hello <keep1/> world",
                    "translate", "model", false, true, "简体中文");
            String prompt = systemPrompt(protocol, body);
            assertTrue(prompt.contains("exact source-marker inventory is: <keep1/>"));
            assertTrue(prompt.contains("Output every listed marker exactly once"));
            assertFalse(prompt.contains("<keep2/>"));
        }
    }

    @Test
    public void requestWithMultipleProtectedMarkersListsEachExactMarkerOnce() throws Exception {
        for (String protocol : new String[]{Config.PROTOCOL_OPENAI_COMPATIBLE,
                Config.PROTOCOL_OPENAI_RESPONSES, Config.PROTOCOL_ANTHROPIC_MESSAGES}) {
            String body = Protocols.requestBody(protocol, "first <keep1/> middle <keep2/> last",
                    "translate", "model", false, true, "简体中文");
            String prompt = systemPrompt(protocol, body);
            assertTrue(prompt.contains("exact source-marker inventory is: <keep1/>, <keep2/>"));
            assertTrue(prompt.contains("do not output any marker outside this inventory"));
        }
    }

    @Test
    public void protectionPromptCanBeDisabledForEveryProtocolWithoutRemovingBoundaryRule()
            throws Exception {
        for (String protocol : new String[]{Config.PROTOCOL_OPENAI_COMPATIBLE,
                Config.PROTOCOL_OPENAI_RESPONSES, Config.PROTOCOL_ANTHROPIC_MESSAGES}) {
            String enabled = Protocols.requestBody(protocol, "source", "translate", "model",
                    false, true, "日本語");
            String disabled = Protocols.requestBody(protocol, "source", "translate", "model",
                    false, false, "日本語");
            String enabledSystem = systemPrompt(protocol, enabled);
            String disabledSystem = systemPrompt(protocol, disabled);
            assertTrue(enabledSystem.contains("protected marker"));
            assertTrue(enabledSystem.contains("literally occur in the current source text"));
            assertFalse(enabledSystem.contains("<keep"));
            assertTrue(enabledSystem.contains("structural boundary tags"));
            assertTrue(enabledSystem.contains("never merge text across pairs"));
            assertFalse(disabledSystem.contains("protected marker"));
            assertFalse(disabledSystem.contains("<keepN/>"));
            assertTrue(disabledSystem.contains("Translate only the text between"));
            assertTrue("结构边界保护不受可选保护提示词开关影响",
                    disabledSystem.contains("never merge text across pairs"));
        }
    }

    private static String systemPrompt(String protocol, String body) throws Exception {
        JSONObject request = new JSONObject(body);
        if (Config.PROTOCOL_OPENAI_RESPONSES.equals(protocol)) {
            return request.getString("instructions");
        }
        if (Config.PROTOCOL_ANTHROPIC_MESSAGES.equals(protocol)) {
            return request.getString("system");
        }
        JSONArray messages = request.getJSONArray("messages");
        return messages.getJSONObject(0).getString("content");
    }
}
