package panoptes.config;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import panoptes.llm.ModelTier;

/**
 * Configuration properties binding for the Large Language Model (LLM) integration.
 * <p>
 * This class automatically maps configuration values (defined in {@code application.yml} or 
 * {@code application.properties} under the {@code panoptes.llm} prefix) to Java fields. 
 * It manages the availability of API keys and the specific model identifiers (e.g., Gemini versions) 
 * required by the {@link panoptes.llm.GeminiClient} to execute agent prompts.
 * </p>
 */
@Configuration
@ConfigurationProperties(prefix = "panoptes.llm")
public class LlmProperties {
    private List<String> apiKeys = new ArrayList<>();
    private Models models = new Models();
    private int maxConcurrentRequests = 4;

    public static class Models {
        private List<String> smart = new ArrayList<>();
        private List<String> fast = new ArrayList<>();

        public List<String> getSmart() { return smart; }
        public void setSmart(List<String> smart) { this.smart = smart; }
        public List<String> getFast() { return fast; }
        public void setFast(List<String> fast) { this.fast = fast; }
    }

    public List<String> getModelsForTier(ModelTier tier) {
        if (tier == ModelTier.FAST && models.getFast() != null && !models.getFast().isEmpty()) {
            return models.getFast();
        }
        if (models.getSmart() != null && !models.getSmart().isEmpty()) {
            return models.getSmart();
        }
        // Fallback
        return models.getFast();
    }

    public List<String> getApiKeys() { return apiKeys; }
    public void setApiKeys(List<String> apiKeys) { this.apiKeys = apiKeys; }
    public Models getModels() { return models; }
    public void setModels(Models models) { this.models = models; }
    public int getMaxConcurrentRequests() { return maxConcurrentRequests; }
    public void setMaxConcurrentRequests(int maxConcurrentRequests) { this.maxConcurrentRequests = maxConcurrentRequests; }
}