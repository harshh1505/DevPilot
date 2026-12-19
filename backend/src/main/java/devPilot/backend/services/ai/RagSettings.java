package devPilot.backend.services.ai;

public final class RagSettings {
    // How many code chunks to fetch from the vector database per question.
    public static final int TOP_K_CHUNKS = 8;

    // Minimum similarity score required to include a retrieved chunk.
    public static final double SIMILARITY_THRESHOLD = 0.25;

    // Maximum recent conversation messages included for multi-turn context.
    public static final int MAX_HISTORY_MESSAGES = 8;

    // Character budgets to prevent prompt/context window overflow.
    public static final int MAX_HISTORY_CHARS = 6_000;
    public static final int MAX_CONTEXT_CHARS = 16_000;

    // Max time (ms) to keep an SSE stream open while the model is responding.
    public static final long STREAM_TIMEOUT_MS = 180_000L;

    // Metadata key stored on each embedded document.
    public static final String METADATA_REPO_ID = "repoId";

    private RagSettings() {
    }
}
