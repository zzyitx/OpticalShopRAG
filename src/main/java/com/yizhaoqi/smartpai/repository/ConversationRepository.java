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

    // 两张表都按用户隔离，防止历史上错误关联到同一会话的其他用户消息混入结果。
    @Query("""
            select c from Conversation c
            where c.user.id = :userId and c.conversationId = :conversationId
              and (:start is null or c.timestamp >= :start)
              and (:end is null or c.timestamp <= :end)
            order by c.timestamp, c.id
            """)
    List<Conversation> findSessionHistory(@Param("userId") Long userId,
                                          @Param("conversationId") String conversationId,
                                          @Param("start") LocalDateTime start,
                                          @Param("end") LocalDateTime end);
}
