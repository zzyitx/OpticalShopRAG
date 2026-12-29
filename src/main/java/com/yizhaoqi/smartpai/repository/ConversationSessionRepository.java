package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.ConversationSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ConversationSessionRepository extends JpaRepository<ConversationSession, Long> {

    List<ConversationSession> findByUserIdOrderByUpdatedAtDesc(Long userId);

    Optional<ConversationSession> findByUserIdAndConversationId(Long userId, String conversationId);
}
