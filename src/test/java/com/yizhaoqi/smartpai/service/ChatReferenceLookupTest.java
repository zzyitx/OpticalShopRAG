package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatReferenceLookupTest {
    private static final String META = "chat:generation:g:meta";
    private static final String REFS = "chat:generation:g:refs";
    private static final String CONTENT = "chat:generation:g:content";
    private static final String GENERATION = """
            {"generationId":"g","userId":"u","conversationId":"c","question":"问","status":"COMPLETED"}
            """;
    private static final String MAPPINGS = """
            {"1":{"fileName":"A.pdf"},"2":{"fileMd5":"md5","fileName":"B.pdf","pageNumber":7,"anchorText":"定位",
            "retrievalMode":"TEXT_ONLY","retrievalLabel":"关键词召回","retrievalQuery":"查询","matchedChunkText":"命中",
            "evidenceSnippet":"证据","score":0.75,"chunkId":42}}
            """;

    @Mock RedisTemplate<String, String> redis;
    @Mock ValueOperations<String, String> values;
    private ChatGenerationStateService state;
    private ChatHandler chat;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        lenient().when(values.get(CONTENT)).thenReturn("回答");
        var mapper = new ObjectMapper();
        state = new ChatGenerationStateService(redis, mapper);
        chat = new ChatHandler(redis, null, null, null, state, null, null, mapper, null);
    }

    @Test
    void fallbackReadsOnlyMetadataAndReferencesAndPreservesEveryField() {
        when(values.get(META)).thenReturn(GENERATION);
        when(values.get(REFS)).thenReturn(MAPPINGS);

        assertEquals(new ChatHandler.ReferenceInfo("md5", "B.pdf", 7, "定位", "TEXT_ONLY", "关键词召回",
                "查询", "命中", "证据", 0.75, 42), chat.getReferenceDetail("g", 2));
        var order = inOrder(values);
        order.verify(values).get(META);
        order.verify(values).get(REFS);
        verifyNoMoreInteractions(values);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {" ", "{", "null"})
    void unavailableMetadataStopsLookupBeforeReadingReferences(String meta) {
        when(values.get(META)).thenReturn(meta);
        assertNull(chat.getReferenceDetail("g", 1));
        verify(values).get(META);
        verifyNoMoreInteractions(values);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {" ", "{", "null", "{}"})
    void unavailableMappingsReturnNoDetail(String refs) {
        when(values.get(META)).thenReturn(GENERATION);
        when(values.get(REFS)).thenReturn(refs);
        assertNull(chat.getReferenceDetail("g", 1));
        verify(values, never()).get(CONTENT);
    }

    @ParameterizedTest
    @ValueSource(strings = {META, REFS})
    void redisFailuresPropagate(String key) {
        if (key.equals(REFS)) {
            when(values.get(META)).thenReturn(GENERATION);
        }
        var failure = new RedisConnectionFailureException("Redis unavailable");
        when(values.get(key)).thenThrow(failure);
        assertSame(failure, assertThrows(RedisConnectionFailureException.class, () -> chat.getReferenceDetail("g", 1)));
    }

    @Test
    void fullSnapshotStillLoadsContentAndChecksOwner() {
        when(values.get(META)).thenReturn(GENERATION);
        when(values.get(REFS)).thenReturn(MAPPINGS);

        var snapshot = state.getGenerationForUser("g", "u").orElseThrow();
        assertEquals("回答", snapshot.content());
        assertEquals("A.pdf", snapshot.referenceMappings().get("1").get("fileName"));
        assertTrue(state.getGenerationForUser("g", "other").isEmpty());
    }
}
