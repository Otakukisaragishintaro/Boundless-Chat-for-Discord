package io.github.otakukisaragishintaro.boundlesschatdiscord.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;

public class ModelCatalogTest {
    @Test
    public void parsesOpenAiCompatibleModelIdsAndRemovesDuplicates() throws Exception {
        assertEquals(Arrays.asList("deepseek-chat", "deepseek-reasoner"),
                ModelCatalog.parseModels("{\"data\":[{\"id\":\"deepseek-chat\"},"
                        + "{\"id\":\"deepseek-chat\"},{\"id\":\"deepseek-reasoner\"}]}"));
    }

    @Test
    public void parsesGeminiStyleModelsAndStripsResourcePrefix() throws Exception {
        assertEquals(Arrays.asList("gemini-2.5-flash", "gemini-2.5-pro"),
                ModelCatalog.parseModels("{\"models\":[{\"name\":\"models/gemini-2.5-flash\"},"
                        + "{\"name\":\"models/gemini-2.5-pro\"}]}"));
    }

    @Test
    public void emptyDataArrayReturnsEmptyListForCallerToClassify() throws Exception {
        assertEquals(Collections.emptyList(), ModelCatalog.parseModels("{\"data\":[]}"));
    }
}
