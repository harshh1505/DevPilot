package devPilot.backend.services.indexing;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CodeChunkerTest {

    private final CodeFileFilter fileFilter = new CodeFileFilter();
    private final CodeChunker chunker = new CodeChunker(800, fileFilter);

    @Test
    void testChunkFileWithValidCode() {
        String repoId = "devpilot-repo";
        String filePath = "src/Main.java";
        String codeContent = "public class Main { public static void main(String[] args) {} }";

        List<Document> result = chunker.chunkFile(repoId, filePath, codeContent);

        assertNotNull(result, "Result should not be null");
        assertFalse(result.isEmpty(), "Document list should contain at least one chunk");
        assertEquals(filePath, result.get(0).getMetadata().get("filePath"));
        assertEquals("java", result.get(0).getMetadata().get("language"));
        assertEquals(1, result.get(0).getMetadata().get("startLine"));
        assertEquals(1, result.get(0).getMetadata().get("endLine"));
        assertEquals(0, result.get(0).getMetadata().get("chunkIndex"));
    }

    @Test
    void testChunkFileSplitsWithLineRangesAndOverlap() {
        StringBuilder code = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            code.append("public void method").append(i).append("() { int value = ").append(i).append("; }\n");
        }
        CodeChunker smallChunker = new CodeChunker(300, 80, fileFilter);
        List<Document> chunks = smallChunker.chunkFile("repo-1", "src/Sample.java", code.toString());

        assertTrue(chunks.size() > 1, "Expected multiple chunks");
        int firstStart = (int) chunks.get(0).getMetadata().get("startLine");
        int firstEnd = (int) chunks.get(0).getMetadata().get("endLine");
        int secondStart = (int) chunks.get(1).getMetadata().get("startLine");
        assertEquals(1, firstStart);
        assertTrue(firstEnd > firstStart);
        assertTrue(secondStart <= firstEnd, "Expected line overlap between adjacent chunks");
    }

    @Test
    void testChunkFileWithEmptyContent() {
        List<Document> result = chunker.chunkFile("devpilot-repo", "src/Main.java", "");

        assertNotNull(result, "Result list should not be null");
        assertTrue(result.isEmpty(), "Result list should be empty for empty content");
    }
}