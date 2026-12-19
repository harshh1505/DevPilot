package devPilot.backend.services.indexing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GithubApiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexingService {
    private static final int VECTOR_BATCH_SIZE = 32;
    private static final int PROGRESS_EVERY_N_FILES = 10;
    private static final int MAX_OVERVIEW_PATHS = 150;
    private static final int MAX_OVERVIEW_CHARS = 4500;
    private static final java.util.Set<String> MANIFEST_FILENAMES = java.util.Set.of(
            "readme.md", "pom.xml", "build.gradle", "build.gradle.kts",
            "package.json", "pyproject.toml", "requirements.txt", "go.mod", "cargo.toml", "docker-compose.yml");

    private final RepositoryRepository repositoryRepository;
    private final IndexingProgressService progressService;
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final VectorStore vectorStore;

    @Value("${app.indexing.max-file-bytes:102400}")
    private long maxFileBytes;

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void recoverStaleIndexingJobs() {
        int recovered = repositoryRepository.markStaleIndexingFailed(
                IndexStatus.INDEXING,
                IndexStatus.FAILED,
                "Indexing was interrupted by a server restart. Please retry.",
                Instant.now());
        if (recovered > 0) {
            log.warn("Recovered {} repository(ies) left in INDEXING state after restart", recovered);
        }
    }

    @Transactional
    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        if (repo.getIndexStatus() == IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is already being indexed");
        }

        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        try {
            return repositoryRepository.save(repo);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw new BadRequestException("Repository is already being indexed");
        }
    }

    @Async("indexingExecutor")
    public void indexAsync(UUID repoId, UUID userId) {
        try {
            doIndex(repoId, userId);
        } catch (Exception ex) {
            log.error("Indexing failed for repo {}", repoId, ex);
            progressService.markFailed(repoId, ex.getMessage());
        }
    }

    private void doIndex(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
        String token = userService.decryptAccessToken(userService.requiredById(userId));
        String indexRunId = UUID.randomUUID().toString();

        List<Document> batch = new ArrayList<>();
        List<String> overviewPaths = new ArrayList<>();
        StringBuilder manifestExcerpts = new StringBuilder();
        AtomicInteger eligibleFiles = new AtomicInteger(0);
        AtomicInteger totalChunks = new AtomicInteger(0);

        gitHubApiClient.streamRepoZipball(
                token,
                repo.getOwner(),
                repo.getName(),
                repo.getDefaultBranch(),
                maxFileBytes,
                (path, sizeBytes, content) -> {
                    if (!fileFilter.isEligible(path, sizeBytes, maxFileBytes)) {
                        return;
                    }
                    int count = eligibleFiles.incrementAndGet();
                    if (overviewPaths.size() < MAX_OVERVIEW_PATHS) {
                        overviewPaths.add(path);
                    }
                    collectManifestExcerpt(path, content, manifestExcerpts);
                    List<Document> chunks = codeChunker.chunkFile(repoId.toString(), path, content);
                    for (Document chunk : chunks) {
                        Map<String, Object> meta = new HashMap<>(chunk.getMetadata());
                        meta.put("indexRunId", indexRunId);
                        batch.add(new Document(chunk.getText(), meta));
                    }
                    int chunksCount = totalChunks.addAndGet(chunks.size());

                    if (batch.size() >= VECTOR_BATCH_SIZE) {
                        vectorStore.add(new ArrayList<>(batch));
                        batch.clear();
                    }
                    if (count % PROGRESS_EVERY_N_FILES == 0) {
                        progressService.updateProgress(
                                repoId, count, count, chunksCount, IndexStatus.INDEXING, null);
                    }
                });

        if (!batch.isEmpty()) {
            vectorStore.add(batch);
        }

        // Delete previous vectors only after the new index run has succeeded.
        deleteStaleVectors(repoId.toString(), indexRunId);
        String overview = buildRepoOverview(overviewPaths, manifestExcerpts, eligibleFiles.get());
        progressService.markReady(
                repoId, eligibleFiles.get(), eligibleFiles.get(), totalChunks.get(), repo.getFullName(), overview);
    }

    private void collectManifestExcerpt(String path, String content, StringBuilder out) {
        if (content == null || content.isBlank() || out.length() >= MAX_OVERVIEW_CHARS / 2) {
            return;
        }
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        String fileName = lower.substring(lower.lastIndexOf('/') + 1);
        if (!MANIFEST_FILENAMES.contains(fileName)) {
            return;
        }
        String redacted = fileFilter.redactSecrets(content);
        String excerpt = redacted.length() > 900 ? redacted.substring(0, 900) + "\n..." : redacted;
        out.append("--- ").append(path).append(" ---\n").append(excerpt).append("\n\n");
    }

    private static String buildRepoOverview(List<String> paths, StringBuilder manifests, int totalEligible) {
        StringBuilder sb = new StringBuilder();
        sb.append("Total indexed files: ").append(totalEligible).append("\n");
        if (!paths.isEmpty()) {
            sb.append("Sample file tree:\n");
            for (String p : paths) {
                if (sb.length() > MAX_OVERVIEW_CHARS - 500) {
                    sb.append("... (truncated)\n");
                    break;
                }
                sb.append("- ").append(p).append('\n');
            }
        }
        if (!manifests.isEmpty() && sb.length() < MAX_OVERVIEW_CHARS) {
            sb.append("\nKey project files:\n");
            int remaining = MAX_OVERVIEW_CHARS - sb.length();
            sb.append(manifests.length() > remaining ? manifests.substring(0, remaining) : manifests);
        }
        return sb.toString();
    }

    private void deleteStaleVectors(String repoId, String currentRunId) {
        try {
            var b = new FilterExpressionBuilder();
            var filter = b.and(
                    b.eq(RagSettings.METADATA_REPO_ID, repoId),
                    b.ne("indexRunId", currentRunId)).build();
            vectorStore.delete(filter);
        } catch (Exception ex) {
            log.warn("Could not delete previous vectors for repo {}: {}", repoId, ex.getMessage());
        }
    }
}
