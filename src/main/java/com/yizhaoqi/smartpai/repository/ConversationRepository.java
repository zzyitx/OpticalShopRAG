package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.Conversation;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface ConversationRepository extends JpaRepository<Conversation, Long> {

    @EntityGraph(attributePaths = "user")
    List<Conversation> findByUserIdAndTimestampBetweenOrderByTimestampAsc(Long userId, LocalDateTime startDate, LocalDateTime endDate);

    @EntityGraph(attributePaths = "user")
    List<Conversation> findByUserIdOrderByTimestampAsc(Long userId);
    
    @EntityGraph(attributePaths = "user")
    List<Conversation> findByTimestampBetweenOrderByTimestampAsc(LocalDateTime startDate, LocalDateTime endDate);

    @EntityGraph(attributePaths = "user")
    List<Conversation> findAllByOrderByTimestampAsc();

    // 会话归属决定是否返回行。消息侧独立校验归属，时间条件放在 ON 中以保留空会话。
    // toMessageHistory 统一按时间和 ID 排序，避免 MySQL 对左连接的长文本结果再建临时表排序。
    @Query("""
            select new com.yizhaoqi.smartpai.repository.ConversationRepository$SessionHistoryRow(s.id, c)
            from ConversationSession s
            left join Conversation c on c.user.id = :userId and c.conversationId = :conversationId
              and (:start is null or c.timestamp >= :start)
              and (:end is null or c.timestamp <= :end)
            where s.user.id = :userId and s.conversationId = :conversationId
            """)
    List<SessionHistoryRow> findSessionHistory(@Param("userId") Long userId,
                                                @Param("conversationId") String conversationId,
                                                @Param("start") LocalDateTime start,
                                                @Param("end") LocalDateTime end);

    record SessionHistoryRow(Long sessionId, Conversation conversation) {}
}
