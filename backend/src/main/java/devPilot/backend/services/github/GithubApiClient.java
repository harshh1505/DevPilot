package devPilot.backend.services.github;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class GithubApiClient {

    private static final String API_BASE = "https://api.github.com";
    private static final int MAX_REPO_PAGES = 100;
    private static final int MAX_RETRIES = 3;
    private static final long INITIAL_BACKOFF_MS = 500L;
    private static final long MAX_UNCOMPRESSED_ARCHIVE_BYTES = 250L * 1024L * 1024L;

    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST_MAP = new ParameterizedTypeReference<>() {
    };
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {
    };

    private final RestClient.Builder restClientBuilder;

    @FunctionalInterface
    public interface ArchiveFileConsumer {
        void accept(String path, long sizeBytes, String content);
    }

    public List<Map<String, Object>> listUserRepos(String accessToken) {
        List<Map<String, Object>> all = new ArrayList<>();
        int page = 1;
        while (page <= MAX_REPO_PAGES) {
            final int currentPage = page;
            List<Map<String, Object>> pageRepos = executeWithRetry(() -> client(accessToken)
                    .get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/user/repos")
                            .queryParam("affiliation", "owner,collaborator,organization_member")
                            .queryParam("sort", "updated")
                            .queryParam("per_page", 100)
                            .queryParam("page", currentPage)
                            .build())
                    .retrieve()
                    .body(LIST_MAP));
            if (pageRepos == null || pageRepos.isEmpty()) {
                break;
            }
            all.addAll(pageRepos);
            if (pageRepos.size() < 100) {
                break;
            }
            page++;
        }
        return all;
    }

    /**
     * Streams a repository zipball in a single GitHub API request, avoiding N+1 /contents calls
     * and Git Trees truncation limits while enforcing per-file and total archive size caps.
     */
    public void streamRepoZipball(
            String accessToken,
            String owner,
            String repo,
            String branch,
            long maxFileBytes,
            ArchiveFileConsumer consumer) {
        executeWithRetry(() -> {
            client(accessToken)
                    .get()
                    .uri("/repos/{owner}/{repo}/zipball/{branch}", owner, repo, branch)
                    .exchange((req, res) -> {
                        if (res.getStatusCode().isError()) {
                            throw HttpClientErrorException.create(
                                    res.getStatusCode(),
                                    "GitHub archive download failed: " + res.getStatusCode(),
                                    res.getHeaders(),
                                    new byte[0],
                                    StandardCharsets.UTF_8);
                        }
                        try (InputStream body = res.getBody();
                             ZipInputStream zis = new ZipInputStream(body, StandardCharsets.UTF_8)) {
                            readZipEntries(zis, maxFileBytes, consumer);
                        }
                        return null;
                    });
            return null;
        });
    }

    private void readZipEntries(ZipInputStream zis, long maxFileBytes, ArchiveFileConsumer consumer) throws IOException {
        long totalBytes = 0L;
        byte[] buffer = new byte[8192];
        ZipEntry entry;

        while ((entry = zis.getNextEntry()) != null) {
            if (entry.isDirectory()) {
                zis.closeEntry();
                continue;
            }

            String relativePath = stripArchiveRoot(entry.getName());
            if (relativePath == null || relativePath.isBlank()) {
                zis.closeEntry();
                continue;
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long entryBytes = 0L;
            boolean oversized = false;
            int read;

            while ((read = zis.read(buffer)) != -1) {
                entryBytes += read;
                totalBytes += read;
                if (totalBytes > MAX_UNCOMPRESSED_ARCHIVE_BYTES) {
                    throw new IllegalStateException("Repository archive exceeds 250 MB safety limit");
                }
                if (entryBytes > maxFileBytes) {
                    oversized = true;
                } else if (!oversized) {
                    out.write(buffer, 0, read);
                }
            }
            zis.closeEntry();

            if (!oversized) {
                consumer.accept(relativePath, entryBytes, out.toString(StandardCharsets.UTF_8));
            }
        }
    }

    private static String stripArchiveRoot(String entryName) {
        if (entryName == null) {
            return null;
        }
        int slash = entryName.indexOf('/');
        return slash >= 0 ? entryName.substring(slash + 1) : entryName;
    }

    public String getFileContent(String accessToken, String owner, String repo, String path) {
        Map<String, Object> body = executeWithRetry(() -> client(accessToken)
                .get()
                .uri("/repos/{owner}/{repo}/contents/{path}", owner, repo, path)
                .retrieve()
                .body(MAP));
        if (body == null) {
            return null;
        }
        Object encoding = body.get("encoding");
        Object content = body.get("content");
        if (content == null) {
            return null;
        }
        if ("base64".equals(String.valueOf(encoding))) {
            String raw = String.valueOf(content).replaceAll("\\s", "");
            return new String(Base64.getDecoder().decode(raw), StandardCharsets.UTF_8);
        }
        return String.valueOf(content);
    }

    public Map<String, Object> getRepoMetadata(String accessToken, String owner, String repo) {
        return executeWithRetry(() -> client(accessToken)
                .get()
                .uri("/repos/{owner}/{repo}", owner, repo)
                .retrieve()
                .body(MAP));
    }

    public Map<String, Object> getRepoTree(String accessToken, String owner, String repo, String branch) {
        return executeWithRetry(() -> client(accessToken)
                .get()
                .uri("/repos/{owner}/{repo}/git/trees/{branch}?recursive=1", owner, repo, branch)
                .retrieve()
                .body(MAP));
    }

    private <T> T executeWithRetry(Supplier<T> call) {
        long backoff = INITIAL_BACKOFF_MS;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return call.get();
            } catch (HttpClientErrorException ex) {
                boolean rateLimited = ex.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS
                        || ex.getStatusCode() == HttpStatus.FORBIDDEN;
                if (!rateLimited || attempt == MAX_RETRIES) {
                    throw ex;
                }
                log.warn("GitHub API rate limited (attempt {}/{}), retrying in {}ms", attempt, MAX_RETRIES, backoff);
            } catch (HttpServerErrorException | ResourceAccessException ex) {
                if (attempt == MAX_RETRIES) {
                    throw ex;
                }
                log.warn("GitHub API transient error (attempt {}/{}), retrying in {}ms: {}",
                        attempt, MAX_RETRIES, backoff, ex.getMessage());
            }
            sleepQuietly(backoff);
            backoff *= 2;
        }
        throw new IllegalStateException("GitHub API retry loop exhausted");
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during GitHub API retry backoff", e);
        }
    }

    private RestClient client(String accessToken) {
        return restClientBuilder
                .baseUrl(API_BASE)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader(HttpHeaders.USER_AGENT, "DevPilot")
                .build();
    }
}
