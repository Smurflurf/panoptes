# Panoptes Agent Architecture & Epistemic Workflow

The Panoptes pipeline is not a single prompt passed to an LLM. It is a dialectically structured, multi-agent research engine designed to enforce academic rigor, separate empirical evidence from speculative analogies, and actively verify every claim against primary abstracts.

To optimize both reasoning quality and API quota efficiency, every agent is assigned a dedicated `ModelTier`:
*   🧠 **`SMART`** – Full reasoning models for planning, synthesis, nuanced academic writing, and strict auditing.
*   ⚡ **`FAST`** – High-throughput lightweight models for bulk relevance scoring, noise pruning, targeted query planning, and summarization.

---

## Pipeline Overview

| Phase                              | Purpose                                                                                                 | Agents Involved                                                                                                                                |
| :--------------------------------- | :------------------------------------------------------------------------------------------------------ | :--------------------------------------------------------------------------------------------------------------------------------------------- |
| **1. Discovery & Extraction**      | Distill raw multimodal input into a precise academic inquiry                                            | `IdeaExtractionAgent` 🧠                                                                                                                       |
| **2. Deep Search & Investigation** | Parallel semantic search, OpenAlex/Crossref validation, 95% abstract deduplication & fact extraction    | `PlanAgent` 🧠, `ImplicationAgent` 🧠, `RankingAgent` ⚡, `InvestigatorAgent` 🧠                                                                |
| **3. Coherence Curation**          | Prune search noise while preserving valid cross-disciplinary bridges                                    | `CoherenceAgent` ⚡                                                                                                                             |
| **4. Pre-Outline Red Teaming**     | Challenge gathered findings and retrieve counter-evidence *before* structuring the report               | `RedTeamAgent` 🧠, `AdversarialInvestigatorAgent` 🧠                                                                                           |
| **5. Outlining, Drafting & QA**    | Architect chapters with exclusive fact-routing, draft sequentially, and audit every section in parallel | `OutlineAgent` 🧠, `SectionWriterAgent` 🧠, `CitationQaAgent` 🧠, `LogicalFallacyQaAgent` 🧠, `QaCorrectionPlannerAgent` ⚡, `RevisionAgent` 🧠 |
| **6. Synthesis & Formatting**      | Deliver a balanced executive answer, TL;DR, and fully verified bibliography                             | `SilverPlateAgent` 🧠, `TldrAgent` ⚡                                                                                                           |

---

## Phase 1: Discovery & Extraction

**Goal:** Translate unstructured user input into a rigorous, non-prescriptive academic research question.

1.  **`IdeaExtractionAgent`** 🧠 (`SMART`): Parses multimodal input (text, voice notes, PDFs). Produces a polished transcription alongside a dense, academic `core_idea` while preserving the user's exact terminology, metaphors, and constraints without prematurely answering the question.

---

## Phase 2: Multi-Wave Deep Search & Investigation

**Goal:** Retrieve literature across two search waves, verify hard empirical metadata, eliminate duplicate preprint/journal twins, and extract epistemically framed findings.

*Orchestrated concurrently via `InvestigationOrchestrator` using Java 21 Virtual Threads. Papers are validated in parallel against OpenAlex and reconciled via Crossref (`PaperValidationService`), deduplicated via **95% fuzzy abstract similarity** (automatically preferring peer-reviewed/higher-cited twins), and only locked as used once they pass relevance ranking.*

1.  **`PlanAgent`** 🧠 (`SMART`): Breaks the core idea into distinct sub-questions paired with dense, abstract-style English `vector_query` paragraphs optimized for the Ideenatlas vector space.
2.  **`RankingAgent`** ⚡ (`FAST`): Evaluates all retrieved candidates (in batches of 50) based on abstract content, publication age, peer-review status, and citation count. Explicitly rewards **concrete mechanistic/mathematical isomorphisms** across disciplines while strictly penalizing superficial or purely metaphorical overlap.
3.  **`InvestigatorAgent`** 🧠 (`SMART`): Extracts findings from the highest-ranked papers using neutral third-person prose. Enforces strict epistemic humility via prefix tags (`[HISTORICAL PARADIGM]`, `[PREPRINT/UNVERIFIED]`, `[WEAK/NICHE EVIDENCE]`) and attaches inline `<cite id="..." quote="..."></cite>` tags containing exact complete sentences from the source abstracts.
4.  **`ImplicationAgent`** 🧠 (`SMART`): Analyzes the initial Phase 1 findings to uncover deeper root causes and second-order cross-disciplinary implications, generating a second wave of targeted search steps.

---

## Phase 3: Coherence Curation

**Goal:** Separate signal from search noise before adversarial testing.

1.  **`CoherenceAgent`** ⚡ (`FAST`): Reviews the pooled investigation reports against the core research question. Drops obvious search-engine mismatches and pure noise while retaining genuine cross-disciplinary parallels for downstream synthesis.

---

## Phase 4: Pre-Outline Adversarial Red Teaming

**Goal:** Expose weaknesses, single-preprint dependencies, and missing baselines *before* the report outline is frozen, ensuring thesis and antithesis are integrated organically rather than tacked onto the end.

1.  **`RedTeamAgent`** 🧠 (`SMART`): Acts as the Devil's Advocate. Inspects all curated facts to detect unsupported causality, asymmetrical skepticism, missing comparative baselines, and claims relying on weak preprints. Generates adversarial counter-search queries designed to falsify or bound those claims.
2.  **`AdversarialInvestigatorAgent`** 🧠 (`SMART`): Executes the counter-searches via `InvestigationOrchestrator` and produces structured `[ADVERSARIAL COUNTER-EVIDENCE / CRITIQUE REPORT]` documents citing opposing literature and methodological critiques.

---

## Phase 5: Dialectical Outlining, Routed Drafting & Parallel QA

**Goal:** Architect a cohesive structure integrating both supporting evidence and adversarial counter-reports, draft each section sequentially with zero cross-chapter bloat, and ruthlessly audit every single citation.

1.  **`OutlineAgent`** 🧠 (`SMART`): The Chief Architect. Reads both supporting facts and adversarial counter-reports to design a balanced report structure—preventing thin mini-sections, segregating disciplines cleanly, and reserving a dedicated `'Methodological Limitations & Disciplinary Boundaries'` chapter. Critically, it outputs **`assigned_fact_indices`** for every section so each chapter receives only its dedicated evidence pool.
2.  **`SectionWriterAgent`** 🧠 (`SMART`): Drafts each section sequentially. Receives clean prose of previously written sections (`previousDraft`, stripped of heavy XML citation bloat) to maintain narrative coherence and prevent repetition, alongside only the fact reports routed to that chapter by `OutlineAgent`. Uses hidden empirical metadata injected into `<cite>` tags (`year`, `peer_reviewed`, `citations`, `source`) to calibrate epistemic framing and enforces third-person academic prose.

### Quality Assurance Loop (`QaOrchestrator`)
Every drafted section passes through an autonomous, multi-attempt verification loop:
*   **Hard Java Verification:** Normalizes citation IDs and instantly flags any hallucinated ID missing from `paperDatabase`.
*   **Parallel Expert Audit:** Dispatches the section concurrently via `CompletableFuture` to:
    *   **`CitationQaAgent`** 🧠 (`SMART`): Verifies exact claim-to-abstract fidelity, checking for domain category errors, toy-model over-generalization, and cherry-picking background premises over paper conclusions.
    *   **`LogicalFallacyQaAgent`** 🧠 (`SMART`): Audits the draft against the full source titles and abstracts to catch false equivalences (incommensurable units), scale conflation, asymmetrical skepticism, and uncited facts drawn from LLM pre-training memory.
*   **Abstract-Grounded Correction & Verification Research:** If any citation fails, the orchestrator appends the **original abstracts of all flagged papers** directly to the auditor feedback and triggers:
    *   **`QaCorrectionPlannerAgent`** ⚡ (`FAST`): Generates targeted Ideenatlas verification queries to cross-check weak preprints or locate missing empirical baselines.
    *   **`RevisionAgent`** 🧠 (`SMART`): Rewrites the section using both the **original abstracts** (to fix framing, scope, or quote mismatches precisely) and the **newly retrieved verification facts** (to replace unsupported claims), keeping all valid citations intact.

---

## Phase 6: Executive Synthesis & Formatting

**Goal:** Synthesize a candid, direct answer to the user's question and render the final academic report.

1.  **`SilverPlateAgent`** 🧠 (`SMART`): Compares the original research question against the fully verified report (including enriched hidden metadata). Runs in plain-text XML block mode (`<reasoning>` / `<executive_answer>`) to guarantee clean inline `<cite>` tags and LaTeX rendering without JSON-escaping conflicts. Delivers a balanced, non-sycophantic Executive Answer highlighting both core findings and major limitations.
2.  **`TldrAgent`** ⚡ (`FAST`): Condenses the Executive Answer into a punchy 1–2 sentence TL;DR (combining the main finding with its primary caveat) and generates a concise report title.
3.  **`CitationFormatter`**: Resolves all `<cite>` tags into interactive tooltips with exact supporting quotes and appends a sequentially numbered `## References` section complete with authors, journal/conference venue, publication year, peer-review verification status, citation count, and normalized DOI links.