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
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@Import({ConversationService.class, ConversationController.class, ConversationSessionController.class, ObjectMapper.class})
class ConversationIsolationTest {
    @Autowired private ConversationService service;
    @Autowired private ConversationController history;
    @Autowired private ConversationSessionController sessions;
    @Autowired private UserRepository users;
    @Autowired private ConversationSessionRepository records;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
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
    void checksOwnershipAndReadsOnlyTheOwnersMessagesInOneQuery() {
        // 历史脏数据可能沿用他人的会话号，两侧的用户条件都必须生效。
        em.flush();
        jdbc.update("""
                insert into conversations (user_id, conversation_id, question, answer) values
                  (?, 'sample', 'other question', 'other answer'), (?, 'different', 'another', 'answer')
                """, other.getId(), owner.getId());
        em.clear();
        assertThat(history.getConversations("other", null, null, "sample").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(history.getConversations("owner", null, null, "different").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var rows = messages(null, null);
        assertThat(rows).extracting(row -> row.get("content")).containsExactly("question", "answer");
        assertThat(rows.get(1).get("referenceMappings")).isEqualTo(Map.of("1", Map.of("page", 3)));
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
    }

    @Test
    void ownedEmptySessionReturnsAnEmptyHistory() {
        ConversationSession empty = new ConversationSession();
        empty.setConversationId("empty");
        empty.setUser(owner);
        records.saveAndFlush(empty);

        var response = history.getConversations("owner", null, null, "empty");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<?, ?>) response.getBody()).get("data")).isEqualTo(List.of());
    }

    @Test
    void historyOrdersTiesByIdAndKeepsUndatedMessagesOnlyOutsideDateFilters() {
        // 固定消息时间，验证闭区间、同一时间按 ID 排序，以及无时间的旧消息排在最后。
        em.flush();
        jdbc.update("update conversations set timestamp = '2026-01-02 08:00:00' where conversation_id = 'sample'");
        jdbc.update("""
                insert into conversations (user_id, conversation_id, question, answer, timestamp) values
                  (?, 'sample', 'unknown', 'a0', null),
                  (?, 'sample', 'same', 'a1', '2026-01-02 08:00:00'),
                  (?, 'sample', 'earlier', 'a2', '2026-01-01 08:00:00')
                """, owner.getId(), owner.getId(), owner.getId());
        em.clear();

        assertThat(messages(null, null)).extracting(row -> row.get("content"))
                .containsExactly("earlier", "a2", "question", "answer", "same", "a1", "unknown", "a0");
        assertThat(messages("2026-01-02T08:00:00", "2026-01-02T08:00:00")).extracting(row -> row.get("content"))
                .containsExactly("question", "answer", "same", "a1");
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
