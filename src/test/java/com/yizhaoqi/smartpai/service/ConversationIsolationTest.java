package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.controller.ConversationController;
import com.yizhaoqi.smartpai.controller.ConversationSessionController;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.ConversationSession;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.ConversationSessionRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false)
@ActiveProfiles("test")
@Import({ConversationService.class, ConversationController.class, ConversationSessionController.class, ObjectMapper.class})
class ConversationIsolationTest {
    @Autowired private ConversationService service;
    @Autowired private ConversationController history;
    @Autowired private ConversationSessionController sessions;
    @Autowired private UserRepository users;
    @Autowired private ConversationSessionRepository records;
    @MockitoBean private JwtUtils jwt;
    @MockitoBean private RedisTemplate<String, String> redis;
    private User owner;
    private User other;

    @BeforeEach
    void seed() {
        owner = createUser("owner");
        other = createUser("other");
        ConversationSession session = new ConversationSession();
        session.setConversationId("sample");
        session.setUser(owner);
        session.setTitle("新对话");
        records.saveAndFlush(session);
        service.recordConversation(owner.getId(), "question", "answer", "sample", Map.of("1", Map.of("page", 3)));
    }

    @Test
    void onlyOwnerCanAccessSessionMessagesAndReferences() {
        assertThat(history.getConversations("other", null, null, "sample").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var rows = messages(null, null);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).get("referenceMappings")).isEqualTo(Map.of("1", Map.of("page", 3)));
    }

    @Test
    void dateRangeIsAppliedToTheSelectedConversation() {
        assertThat(messages("2001-01-01", "2001-01-31")).isEmpty();
    }

    @Test
    void switchAndArchiveRejectOtherOwnersBeforeChangingState() {
        assertThat(sessions.archiveSession("other", "sample").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(sessions.unarchiveSession("other", "sample").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(sessions.switchSession("other", "sample").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        verifyNoInteractions(redis);
    }

    @Test
    void stalePointerCannotWriteToAnotherOwnersSession() {
        assertThrows(CustomException.class, () -> service.recordConversation(other.getId(), "q", "a", "sample", null));
    }

    @Test
    void staleRedisPointersAreReplacedWithoutReusingAnotherUsersHistory() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        String key = "user:" + other.getId() + ":current_conversation";
        when(values.get(key)).thenReturn("sample");

        String fresh = service.currentOrNewConversation(other.getId());

        assertThat(fresh).isNotBlank().isNotEqualTo("sample");
        assertThat(records.findByUserIdAndConversationId(other.getId(), fresh)).isPresent();
        verify(values).set(eq(key), eq(fresh), any(java.time.Duration.class));
    }

    @Test
    void archivedSessionCannotBecomeTheActiveWritingTarget() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        assertThat(sessions.archiveSession("owner", "sample").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sessions.switchSession("owner", "sample").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(messages(null, null)).hasSize(2);
        assertThat(sessions.unarchiveSession("owner", "sample").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sessions.switchSession("owner", "sample").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> messages(String start, String end) {
        var response = history.getConversations("owner", start, end, "sample");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) ((Map<?, ?>) response.getBody()).get("data");
    }

    private User createUser(String name) {
        User user = new User();
        user.setUsername(name);
        user.setPassword("unused");
        user.setRole(User.Role.USER);
        users.saveAndFlush(user);
        when(jwt.extractUsernameFromToken(name)).thenReturn(name);
        when(jwt.extractUserIdFromToken(name)).thenReturn(user.getId().toString());
        return user;
    }
}
