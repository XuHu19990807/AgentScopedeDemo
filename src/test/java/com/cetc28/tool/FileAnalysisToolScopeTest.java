package com.cetc28.tool;

import com.cetc28.identity.KnowledgeScopeService;
import com.cetc28.rag.KnowledgeBaseService;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileAnalysisToolScopeTest {

    private FileAnalysisTool tool;
    private KnowledgeBaseService knowledgeBaseService;
    private KnowledgeScopeService scopeService;
    private final RuntimeContext user = RuntimeContext.builder().userId("u_1").build();

    @BeforeEach
    void setUp() {
        knowledgeBaseService = mock(KnowledgeBaseService.class);
        scopeService = mock(KnowledgeScopeService.class);
        tool = new FileAnalysisTool();
        ReflectionTestUtils.setField(tool, "knowledgeBaseService", knowledgeBaseService);
        ReflectionTestUtils.setField(tool, "knowledgeScopeService", scopeService);
    }

    private static KnowledgeBaseService.FileMeta meta(String name, String domain) {
        return new KnowledgeBaseService.FileMeta(name, 10, "2026-01-01", 1, "text", null,
                0, false, 0, 0, domain);
    }

    @Test
    void listsOnlyVisibleDomainFiles() {
        when(scopeService.scopeFor("u_1"))
                .thenReturn(new KnowledgeScopeService.Scope(false, false, Set.of("default")));
        when(knowledgeBaseService.listUploadedFiles()).thenReturn(List.of(
                meta("default.txt", "default"),
                meta("ops.txt", "ops")));

        String output = tool.listUploadedFiles(user);

        assertTrue(output.contains("default.txt"));
        assertFalse(output.contains("ops.txt"));
    }

    @Test
    void deniesCrossDomainFileRead() {
        when(scopeService.scopeFor("u_1"))
                .thenReturn(new KnowledgeScopeService.Scope(false, false, Set.of("default")));
        when(knowledgeBaseService.fileMetaOrNull("ops.txt")).thenReturn(meta("ops.txt", "ops"));

        String output = tool.getFileContent("ops.txt", 5, user);

        assertTrue(output.contains("无权访问"));
    }

    @Test
    void reportsMissingFile() {
        when(scopeService.scopeFor("u_1"))
                .thenReturn(new KnowledgeScopeService.Scope(false, false, Set.of("default")));

        String output = tool.getFileContent("gone.txt", 5, user);

        assertTrue(output.contains("文件不存在"));
    }

    @Test
    void adminCanListEverything() {
        when(scopeService.scopeFor("u_1"))
                .thenReturn(new KnowledgeScopeService.Scope(true, false, Set.of()));
        when(knowledgeBaseService.listUploadedFiles()).thenReturn(List.of(
                meta("default.txt", "default"),
                meta("ops.txt", "ops")));

        String output = tool.listUploadedFiles(user);

        assertTrue(output.contains("default.txt"));
        assertTrue(output.contains("ops.txt"));
    }

    @Test
    void denyAllBlocksListing() {
        when(scopeService.scopeFor("u_1"))
                .thenReturn(new KnowledgeScopeService.Scope(false, true, Set.of()));

        String output = tool.listUploadedFiles(user);

        assertTrue(output.contains("没有知识库访问授权"));
    }
}
