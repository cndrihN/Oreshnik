package com.cndrih.oreshnik.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCapabilitiesTest {
    @Test
    fun reasonerPlannerAndRunnerNamesRemainGenerative() {
        assertTrue(ModelCapabilities.isGenerativeChatModel("deepseek-reasoner"))
        assertTrue(ModelCapabilities.isGenerativeChatModel("planner"))
        assertTrue(ModelCapabilities.isGenerativeChatModel("runner"))
    }

    @Test
    fun rejectsNerAsAWholeModelTokenButNotInsideOtherWords() {
        assertFalse(ModelCapabilities.isGenerativeChatModel("provider/ner"))
        assertTrue(ModelCapabilities.isGenerativeChatModel("provider/deepseek-reasoner"))
        assertTrue(ModelCapabilities.isGenerativeChatModel("provider/runner"))
    }
    @Test
    fun detectsNvidiaVisionLanguageModels() {
        assertTrue(ModelCapabilities.detectVision("nvidia/nemotron-nano-12b-v2-vl"))
        assertTrue(ModelCapabilities.detectVision("nvidia/nemotron-vl-1"))
    }

    @Test
    fun keepsTextOnlyNemotronModelOutOfVisionRoute() {
        assertFalse(ModelCapabilities.detectVision("nvidia/nemotron-3-ultra-550b-a55b"))
    }

    @Test
    fun rejectsEmbeddingAndRetrieverModelsForGenerativeMedia() {
        val model = "nvidia/llama-3.2-nemoretriever-1b-vlm-embed-v1"
        assertFalse(ModelCapabilities.isGenerativeChatModel(model))
        assertFalse(ModelCapabilities.detectVision(model))
    }

    @Test
    fun doesNotDetectEmbeddingModelsAsAudioModels() {
        assertFalse(ModelCapabilities.detectAudio("gemini-embedding-001"))
    }
}
