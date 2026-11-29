package panoptes.llm;

/**
 * Defines the intelligence and speed tier required by an agent.
 */
public enum ModelTier {
    /**
     * High-reasoning models (e.g., gemini-3.5-flash, gemini-2.5-flash) 
     * for complex synthesis, writing, planning, and strict QA auditing.
     */
    SMART,

    /**
     * High-throughput, lightweight models (e.g., gemini-3.1-flash-lite, gemini-2.5-flash-lite)
     * for bulk scoring, classification, and simple summarization.
     */
    FAST
}