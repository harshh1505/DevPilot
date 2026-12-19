package devPilot.backend.services.indexing;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import devPilot.backend.services.ai.RagSettings;

/**
 * Line-aware, boundary-preferring code chunker that records {@code startLine} and {@code endLine}
 * metadata for accurate citations and applies configurable overlap between adjacent chunks.
 */
@Component
public class CodeChunker {

    private static final int MIN_CHUNK_CHARS = 200;
    private static final Pattern BOUNDARY_LINE = Pattern.compile(
            "^\\s*(public|private|protected|class|interface|record|enum|def|async\\s+def|function|export|func|fn|impl|struct|type)\\b.*");

    private final int maxChunkChars;
    private final int chunkOverlapChars;
    private final CodeFileFilter fileFilter;

    public CodeChunker(int maxChunkChars, CodeFileFilter fileFilter) {
        this(maxChunkChars, 100, fileFilter);
    }

    @Autowired
    public CodeChunker(
            @Value("${app.indexing.max-chunk-size:${app.indexing.chunk-size:800}}") int maxChunkChars,
            @Value("${app.indexing.chunk-overlap:100}") int chunkOverlapChars,
            CodeFileFilter fileFilter) {
        this.maxChunkChars = Math.max(MIN_CHUNK_CHARS, maxChunkChars);
        this.chunkOverlapChars = Math.max(0, Math.min(chunkOverlapChars, this.maxChunkChars / 2));
        this.fileFilter = fileFilter;
    }

    public List<Document> chunkFile(String repoId, String filePath, String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }

        String sanitized = fileFilter.redactSecrets(content);
        String language = fileFilter.detectLanguage(filePath);
        String[] lines = sanitized.split("\\r?\\n", -1);

        List<Document> documents = new ArrayList<>();
        int startIdx = 0;
        int chunkIndex = 0;

        while (startIdx < lines.length) {
            int currentChars = 0;
            int endIdx = startIdx;
            int lastPreferredBreak = -1;

            while (endIdx < lines.length) {
                int lineLen = lines[endIdx].length() + 1;
                if (endIdx > startIdx && currentChars + lineLen > maxChunkChars) {
                    break;
                }
                currentChars += lineLen;

                if (currentChars >= maxChunkChars / 2 && endIdx > startIdx) {
                    String trimmed = lines[endIdx].trim();
                    if (trimmed.isEmpty() || BOUNDARY_LINE.matcher(lines[endIdx]).matches()) {
                        lastPreferredBreak = endIdx;
                    }
                }
                endIdx++;
            }

            if (endIdx < lines.length && lastPreferredBreak > startIdx) {
                endIdx = lastPreferredBreak;
            }

            int startLine = startIdx + 1;
            int endLine = endIdx;
            String body = joinLines(lines, startIdx, endIdx);
            if (!body.isBlank()) {
                String header = "// File: " + filePath + " (lines " + startLine + "-" + endLine + ")\n";
                documents.add(new Document(
                        header + body,
                        metadata(repoId, filePath, language, chunkIndex, startLine, endLine)));
                chunkIndex++;
            }

            if (endIdx >= lines.length) {
                break;
            }

            int nextStart = computeOverlapStart(lines, startIdx, endIdx);
            startIdx = Math.max(startIdx + 1, nextStart);
        }

        return documents;
    }

    private int computeOverlapStart(String[] lines, int chunkStart, int chunkEnd) {
        if (chunkOverlapChars <= 0) {
            return chunkEnd;
        }
        int overlapChars = 0;
        int idx = chunkEnd;
        while (idx > chunkStart + 1) {
            int prevLen = lines[idx - 1].length() + 1;
            if (overlapChars + prevLen > chunkOverlapChars) {
                break;
            }
            overlapChars += prevLen;
            idx--;
        }
        return idx;
    }

    private static String joinLines(String[] lines, int startInclusive, int endExclusive) {
        StringBuilder sb = new StringBuilder();
        for (int i = startInclusive; i < endExclusive; i++) {
            if (i > startInclusive) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    private static Map<String, Object> metadata(
            String repoId,
            String filePath,
            String language,
            int chunkIndex,
            int startLine,
            int endLine) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(RagSettings.METADATA_REPO_ID, repoId);
        metadata.put("filePath", filePath);
        metadata.put("language", language);
        metadata.put("chunkIndex", chunkIndex);
        metadata.put("startLine", startLine);
        metadata.put("endLine", endLine);
        return metadata;
    }
}
