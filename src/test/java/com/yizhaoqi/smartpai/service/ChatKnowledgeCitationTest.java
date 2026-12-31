package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.entity.SearchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatKnowledgeCitationTest {
    @Mock HybridSearchService search;
    @InjectMocks AgentToolRegistry tools;

    @Test
    void multipleSearchesKeepModelLabelsAndPreviewEvidenceInSync() {
        ChatGenerationStateService state = mock(ChatGenerationStateService.class);
        ChatHandler chat = new ChatHandler(null, null, null, null, state,
                mock(ChatSessionRegistry.class), tools, null, null);
        when(search.searchWithPermission("甲", "user", 5)).thenReturn(List.of(page("A", 1)));
        when(search.searchWithPermission("乙", "user", 5)).thenReturn(List.of(page("B", 2), page("B", 1)));

        search(chat, "甲");
        String next = search(chat, "乙");
        assertEquals("A.pdf", chat.getReferenceDetail("generation", 1).fileName());
        assertTrue(next.contains("来源#2: B.pdf | 第2页"));
        assertTrue(next.contains("来源#3: B.pdf | 第1页"));
        assertEquals(2, chat.getReferenceDetail("generation", 2).pageNumber());
        assertEquals(1, chat.getReferenceDetail("generation", 3).pageNumber());
        verify(state).updateReferenceMappings(eq("generation"), argThat(refs ->
                refs.size() == 3 && "A.pdf".equals(refs.get("1").get("fileName"))
                && Integer.valueOf(1).equals(refs.get("3").get("pageNumber"))));

        clearInvocations(state);
        assertNull(chat.getReferenceDetail("generation", 4));
        verifyNoInteractions(state);
    }

    private static String search(ChatHandler chat, String query) {
        var call = new LlmProviderRouter.ToolCallDecision(query, "search_knowledge", Map.of("query", query));
        Object result = ReflectionTestUtils.invokeMethod(chat, "executeToolForReAct",
                "user", "generation", "conversation", call);
        return ReflectionTestUtils.invokeMethod(result, "content");
    }

    private static SearchResult page(String file, int pageNumber) {
        var result = new SearchResult(file, pageNumber, "产品说明", 1.0, file + ".pdf");
        result.setPageNumber(pageNumber);
        return result;
    }
}
