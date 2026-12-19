package devPilot.backend.services.indexing;

import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

@Component
public class CodeFileFilter {
    private static final Set<String> SKIP_DIR_PARTS = Set.of(
            "node_modules",
            ".git",
            "dist",
            "build",
            "target",
            ".next",
            "vendor",
            "__pycache__",
            ".idea",
            ".vscode",
            "coverage",
            "out");

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "java", "kt", "kts", "scala",
            "ts", "tsx", "js", "jsx", "mjs", "cjs",
            "py", "go", "rs", "rb", "php",
            "c", "h", "cpp", "hpp", "cs",
            "swift", "m", "mm",
            "md", "mdx", "txt",
            "yml", "yaml", "json", "toml", "xml",
            "properties", "gradle", "sql",
            "sh", "bash", "zsh",
            "dockerfile", "makefile",
            "html", "css", "scss", "sass",
            "vue", "svelte");

    private static final Set<String> SKIP_FILENAMES = Set.of(
            "package-lock.json",
            "yarn.lock",
            "pnpm-lock.yaml",
            "composer.lock",
            "cargo.lock",
            "poetry.lock",
            "id_rsa",
            "id_ed25519",
            "id_ecdsa");

    private static final Set<String> SKIP_SENSITIVE_PREFIXES = Set.of(
            "secrets.",
            "credentials.",
            "service-account");

    private static final java.util.regex.Pattern PRIVATE_KEY_BLOCK = java.util.regex.Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");

    private static final java.util.regex.Pattern TOKEN_PATTERN = java.util.regex.Pattern.compile(
            "(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|gsk_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16})");
// backend\src\main\java\devPilot\backend\repository\filename.java
    public boolean isEligible(String path, long sizeBytes, long maxFileBytes) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = path.replace('\\', '/');
        String lower = normalized.toLowerCase(Locale.ROOT);

        for (String part : lower.split("/")) {
            if (SKIP_DIR_PARTS.contains(part)) {
                return false;
            }
        }

        String fileName = lower.substring(lower.lastIndexOf('/') + 1);
        if (SKIP_FILENAMES.contains(fileName)) {
            return false;
        }
        for (String prefix : SKIP_SENSITIVE_PREFIXES) {
            if (fileName.startsWith(prefix)) {
                return false;
            }
        }
        if (fileName.startsWith(".")) {
            return false;
        }
        if (sizeBytes > maxFileBytes) {
            return false;
        }

        if ("dockerfile".equals(fileName) || "makefile".equals(fileName)) {
            return true;
        }

        int dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        String ext = fileName.substring(dot + 1);
        return ALLOWED_EXTENSIONS.contains(ext);
    }

 public String detectLanguage(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        String fileName = lower.substring(lower.lastIndexOf('/') + 1);
        if ("dockerfile".equals(fileName)) {
            return "dockerfile";
        }
        if ("makefile".equals(fileName)) {
            return "makefile";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return "text";
        }
        return fileName.substring(dot + 1);
    }

    /**
     * Redacts common secret tokens and private key blocks before embedding into the vector store.
     */
    public String redactSecrets(String content) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        String redacted = PRIVATE_KEY_BLOCK.matcher(content).replaceAll("[REDACTED_PRIVATE_KEY]");
        return TOKEN_PATTERN.matcher(redacted).replaceAll("[REDACTED_SECRET]");
    }
}