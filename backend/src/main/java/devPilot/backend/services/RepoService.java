package devPilot.backend.services;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;

import devPilot.backend.dto.IndexStatusResponse;
import devPilot.backend.dto.RepositoryResponse;
import devPilot.backend.entity.Repository;
import devPilot.backend.entity.User;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GithubApiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class RepoService {

    private static final Pattern SEGMENT_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]+$");

    private final RepositoryRepository repositoryRepository;
    private final UserService userService;
    private final GithubApiClient githubApiClient;
    private final VectorStore vectorStore;

    @Transactional
    public List<RepositoryResponse> syncAndListRepos(UUID userId) {
        User user = userService.requiredById(userId);
        String token = userService.decryptAccessToken(user);
        List<Map<String, Object>> remoteRepos = githubApiClient.listUserRepos(token);

        List<Repository> saved = new ArrayList<>();
        Set<Long> seenGithubIds = new HashSet<>();

        for (Map<String, Object> remote : remoteRepos) {
            Long githubRepoId = toLong(remote.get("id"));
            seenGithubIds.add(githubRepoId);
            Repository repo = repositoryRepository
                    .findByUserIdAndGithubRepoId(userId, githubRepoId)
                    .orElseGet(Repository::new);

            String fullName = remote.get("full_name") != null ? String.valueOf(remote.get("full_name")) : "";
            String[] parts = fullName.split("/", 2);

            String ownerLogin = parts.length > 0 && !parts[0].isBlank() ? parts[0] : null;
            if (ownerLogin == null) {
                Object ownerObj = remote.get("owner");
                if (ownerObj instanceof Map<?, ?> ownerMap && ownerMap.get("login") != null) {
                    ownerLogin = String.valueOf(ownerMap.get("login"));
                } else if (ownerObj != null) {
                    ownerLogin = String.valueOf(ownerObj);
                } else {
                    ownerLogin = user.getGithubUsername();
                }
            }

            String repoName = parts.length > 1 && !parts[1].isBlank()
                    ? parts[1]
                    : String.valueOf(remote.get("name"));

            repo.setUserId(userId);
            repo.setGithubRepoId(githubRepoId);
            repo.setOwner(ownerLogin);
            repo.setName(repoName);
            repo.setFullName(!fullName.isBlank() ? fullName : (ownerLogin + "/" + repoName));
            repo.setPrivate(Boolean.TRUE.equals(remote.get("private")));
            repo.setDefaultBranch(remote.get("default_branch") != null
                    ? String.valueOf(remote.get("default_branch"))
                    : "main");
            repo.setLanguage(remote.get("language") != null ? String.valueOf(remote.get("language")) : null);
            repo.setHtmlUrl(remote.get("html_url") != null ? String.valueOf(remote.get("html_url")) : null);
            repo.setDescription(remote.get("description") != null ? String.valueOf(remote.get("description")) : null);
            repo.setUpdatedAt(Instant.now());

            saved.add(repositoryRepository.save(repo));
        }

        // Prune repositories that were deleted or unshared on GitHub (keep URL-imported public repos).
        for (Repository existing : repositoryRepository.findByUserIdOrderByFullNameAsc(userId)) {
            if (!existing.isImportedByUrl() && !seenGithubIds.contains(existing.getGithubRepoId())) {
                try {
                    var filter = new FilterExpressionBuilder()
                            .eq(RagSettings.METADATA_REPO_ID, existing.getId().toString())
                            .build();
                    vectorStore.delete(filter);
                } catch (Exception ex) {
                    log.warn("Could not delete vectors for removed repo {}: {}", existing.getId(), ex.getMessage());
                }
                repositoryRepository.delete(existing);
            }
        }

        return saved.stream()
                .sorted((a, b) -> a.getFullName().compareToIgnoreCase(b.getFullName()))
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public RepositoryResponse importPublicRepo(UUID userId, String rawUrl) {
        String[] ownerAndRepo = parseGithubOwnerAndRepo(rawUrl);
        String owner = ownerAndRepo[0];
        String repoName = ownerAndRepo[1];

        User user = userService.requiredById(userId);
        String token = userService.decryptAccessToken(user);

        Map<String, Object> remote;
        try {
            remote = githubApiClient.getRepoMetadata(token, owner, repoName);
        } catch (HttpClientErrorException.NotFound ex) {
            throw new NotFoundException("GitHub repository not found or not accessible: " + owner + "/" + repoName);
        }

        if (remote == null || remote.get("id") == null) {
            throw new BadRequestException("Invalid response from GitHub for " + owner + "/" + repoName);
        }

        Long githubRepoId = toLong(remote.get("id"));
        Repository repo = repositoryRepository
                .findByUserIdAndGithubRepoId(userId, githubRepoId)
                .orElseGet(Repository::new);

        String fullName = remote.get("full_name") != null
                ? String.valueOf(remote.get("full_name"))
                : owner + "/" + repoName;

        repo.setUserId(userId);
        repo.setGithubRepoId(githubRepoId);
        repo.setOwner(owner);
        repo.setName(remote.get("name") != null ? String.valueOf(remote.get("name")) : repoName);
        repo.setFullName(fullName);
        repo.setPrivate(Boolean.TRUE.equals(remote.get("private")));
        repo.setImportedByUrl(true);
        repo.setDefaultBranch(remote.get("default_branch") != null
                ? String.valueOf(remote.get("default_branch"))
                : "main");
        repo.setLanguage(remote.get("language") != null ? String.valueOf(remote.get("language")) : null);
        repo.setHtmlUrl(remote.get("html_url") != null ? String.valueOf(remote.get("html_url")) : null);
        repo.setDescription(remote.get("description") != null ? String.valueOf(remote.get("description")) : null);
        repo.setUpdatedAt(Instant.now());

        return toResponse(repositoryRepository.save(repo));
    }

    static String[] parseGithubOwnerAndRepo(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BadRequestException("Repository URL is required");
        }
        String trimmed = rawUrl.trim();
        String path;
        if (trimmed.contains("://")) {
            URI uri;
            try {
                uri = URI.create(trimmed);
            } catch (IllegalArgumentException ex) {
                throw new BadRequestException("Invalid GitHub repository URL");
            }
            String host = uri.getHost();
            if (host == null || (!host.equalsIgnoreCase("github.com") && !host.equalsIgnoreCase("www.github.com"))) {
                throw new BadRequestException("Only github.com repository URLs are supported");
            }
            path = uri.getPath();
        } else {
            path = trimmed;
        }

        if (path == null) {
            throw new BadRequestException("Invalid GitHub repository path");
        }
        String cleaned = path.replaceAll("^/+", "").replaceAll("/+$", "");
        String[] parts = cleaned.split("/");
        if (parts.length < 2) {
            throw new BadRequestException("Expected format: https://github.com/owner/repo or owner/repo");
        }
        String owner = parts[0];
        String repo = parts[1].endsWith(".git") ? parts[1].substring(0, parts[1].length() - 4) : parts[1];
        if (!SEGMENT_PATTERN.matcher(owner).matches() || !SEGMENT_PATTERN.matcher(repo).matches()) {
            throw new BadRequestException("Invalid GitHub owner or repository name");
        }
        return new String[] { owner, repo };
    }

    @Transactional(readOnly = true)
    public List<RepositoryResponse> listStored(UUID userId) {
        return repositoryRepository.findByUserIdOrderByFullNameAsc(userId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    public RepositoryResponse toResponse(Repository repo) {
        return new RepositoryResponse(
                repo.getId(),
                repo.getGithubRepoId(),
                repo.getOwner(),
                repo.getName(),
                repo.getFullName(),
                repo.isPrivate(),
                repo.isImportedByUrl(),
                repo.getDefaultBranch(),
                repo.getLanguage(),
                repo.getHtmlUrl(),
                repo.getDescription(),
                repo.getIndexStatus(),
                repo.getIndexedAt(),
                repo.getChunkCount(),
                repo.getFilesTotal(),
                repo.getFilesProcessed(),
                repo.getErrorMessage());
    }

    @Transactional(readOnly = true)
    public Repository requireOwned(UUID repoId, UUID userId) {
        return repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
    }

    @Transactional(readOnly = true)
    public IndexStatusResponse status(UUID repoId, UUID userId) {
        Repository repo = requireOwned(repoId, userId);
        return new IndexStatusResponse(
                repo.getId(),
                repo.getIndexStatus(),
                repo.getFilesTotal(),
                repo.getFilesProcessed(),
                repo.getChunkCount(),
                repo.getIndexedAt(),
                repo.getErrorMessage());
    }

    private Long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
