# 👁️ Panoptes

**An Autonomous, Cross-Disciplinary AI Research Pipeline**

Panoptes is a multi-agent artificial intelligence system built with Java 21 and Spring Boot. Designed to function as an autonomous academic researcher, the system moves far beyond simple text summarization. It actively queries semantic literature spaces, discovers mechanistically transferable cross-disciplinary insights, verifies empirical metadata against academic registries, challenges its own findings via pre-outline adversarial red teaming, and rigorously audits every citation to eliminate hallucinations.

By combining the semantic cluster search of [Ideenatlas.eu](https://ideenatlas.eu) with the empirical metadata verification of [OpenAlex](https://openalex.org) and [Crossref](https://www.crossref.org) alongside tiered Google Gemini reasoning models, Panoptes produces deep, dialectically balanced, and fully cited research reports.

---

## Core Capabilities

*   **Tiered Multi-Agent Orchestration (`SMART` vs. `FAST`):** Separates high-volume tasks (bulk paper ranking, coherence filtering, QA query planning, TL;DR synthesis) onto lightweight `FAST` models while reserving `SMART` reasoning models for deep planning, writing, adversarial critique, and auditing.
*   **Resilient LLM Routing & Free-Tier Hardening:** Features thread-safe, global health tracking across all Virtual Threads. Automatically distinguishes model-level overloads (`503` $\rightarrow$ global model cooldown & immediate model switch) from per-key rate limits (`429` $\rightarrow$ key rotation on the same model) and dead keys (`400` $\rightarrow$ automatic blacklisting).
*   **Dual-Source Epistemic Verification (OpenAlex + Crossref):** Validates retrieved literature against OpenAlex and cross-checks ambiguous or preprint records via Crossref (`is-preprint-of` relations & bibliographic title search). Prevents pure preprint repositories (e.g., arXiv, bioRxiv, SSRN) from being misclassified as peer-reviewed, filters out retracted papers, and extracts full empirical metadata (**authors, publication venue, year, peer-review status, citation count, and DOI**).
*   **95% Fuzzy Abstract Deduplication:** Automatically detects duplicate preprint/journal twins indexed from multiple sources and retains the highest-validated (peer-reviewed / higher-cited) record.
*   **Mechanistic Cross-Disciplinary Discovery:** Utilizes the Ideenatlas API to discover structurally analogous research across disparate fields while explicitly filtering out superficial or purely metaphorical leaps.
*   **Pre-Outline Adversarial Red Teaming:** Before the report structure is even architected, the system acts as its own devil's advocate—analyzing gathered evidence for blind spots and launching targeted counter-searches so scientific controversies are woven natively into the report from the ground up.
*   **Parallel Hallucination & Logic Auditing:** A dedicated Quality Assurance Orchestrator verifies cited IDs in Java before running a `CitationQaAgent` and `LogicalFallacyQaAgent` **in parallel**. On failure, it supplies the flagged papers' **original abstracts** alongside fresh verification searches to an autonomous revision loop.
*   **High-Concurrency Architecture:** Built on Java 21 Virtual Threads (`Executors.newVirtualThreadPerTaskExecutor()`) for parallel semantic searches, concurrent OpenAlex/Crossref validation, and non-blocking SSE streaming.
*   **Publication-Grade Academic Formatting:** Converts inline XML citations into interactive hover tooltips with exact source quotes and generates a sequentially numbered bibliography featuring authors, journal/conference venues, peer-review indicators, citation metrics, and direct DOI links.

---

## Architecture & Agent Methodology

For a detailed breakdown of the six pipeline phases, the `SMART`/`FAST` model tier assignments, the dialectical red teaming workflow, and the responsibilities of every agent, see the dedicated documentation:

👉 **[Read the Agent Architecture Documentation](src/main/java/panoptes/agent/README.md)**

---

## Getting Started

### Prerequisites
*   **Java 21** (or higher) – Required for Virtual Threads.
*   **Maven** – For building the project.
*   **API Keys** – Google Gemini API key(s) for inference, plus an email for the OpenAlex & Crossref polite pools.

### 1. Configuration
Rename `src/main/resources/application-template.properties` to `application.properties` and configure your keys and model tiers:

*   **Google Gemini (Tiered Models & Key Rotation):** Obtain free or paid API keys at [Google AI Studio](https://aistudio.google.com/app/apikey). Multiple keys separated by commas are automatically rotated to mitigate rate limits.
    ```properties
    panoptes.llm.models.smart=gemini-4-hydrogen,gemini-3.8-flash,gemini-3.6-flash,gemini-3-flash-preview,gemini-2.5-flash
    panoptes.llm.models.fast=gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemini-2.5-flash-lite
    panoptes.llm.api-keys=YOUR_GEMINI_KEY_1,YOUR_GEMINI_KEY_2
    ```
*   **OpenAlex & Crossref (Metadata Verification):** Providing a registered email unlocks the "Polite Pool" for faster, more reliable responses on both OpenAlex and Crossref. OpenAlex API keys are optional.
    ```properties
    openalex.email=your.email@example.com
    openalex.api-keys=
    ```

### 2. Build and Run
Clone the repository, compile the project, and start the Spring Boot application:

```bash
git clone https://github.com/Smurflurf/panoptes.git
cd panoptes
mvn clean install
mvn spring-boot:run
```

### 3. Access the Interface
Open your web browser and navigate to:
**`http://localhost:9090`**

*Note: The UI supports multimodal input (text, audio recordings, and PDF uploads) and streams live agent status updates via Server-Sent Events (SSE).*

---

## License

This project is open-source and available under the **Apache License 2.0**. You are free to use, modify, and distribute this software, provided that proper credit is given to the original author(s) as outlined in the license terms.

*Note: Data provided by external search and metadata APIs (Ideenatlas, OpenAlex, Crossref) are subject to their respective terms of service.*