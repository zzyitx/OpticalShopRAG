package com.yizhaoqi.smartpai.handler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.service.ChatHandler;
import com.yizhaoqi.smartpai.security.PermissionAuthorization;
import com.yizhaoqi.smartpai.service.ChatSessionRegistry;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import java.util.Map;

@Component
public class ChatWebSocketHandler extends TextWebSocketHandler {
    
    private static final Logger logger = LoggerFactory.getLogger(ChatWebSocketHandler.class);
    private static final String HEARTBEAT_PING = "__chat_ping__";
    private static final String HEARTBEAT_PONG = "__chat_pong__";
    private final ChatHandler chatHandler;
    private final ChatSessionRegistry chatSessionRegistry;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JwtUtils jwtUtils;
    private final PermissionAuthorization permissions;
    
    private static final String INTERNAL_CMD_TOKEN = "WSS_STOP_CMD_" + System.currentTimeMillis() % 1000000;

    public ChatWebSocketHandler(ChatHandler chatHandler, JwtUtils jwtUtils, ChatSessionRegistry chatSessionRegistry,
                                PermissionAuthorization permissions) {
        this.permissions = permissions;
        this.chatHandler = chatHandler;
        this.jwtUtils = jwtUtils;
        this.chatSessionRegistry = chatSessionRegistry;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String userId;
        try {
            userId = authorizedUser(session);
            if (userId == null) {
                logger.debug("拒绝无效WebSocket连接，会话ID: {}", session.getId());
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
        } catch (Exception exception) {
            logger.warn("拒绝非法WebSocket连接，会话ID: {}", session.getId());
            try {
                session.close(CloseStatus.POLICY_VIOLATION);
            } catch (Exception closeException) {
                logger.error("关闭无效WebSocket连接失败: {}", closeException.getMessage(), closeException);
            }
            return;
        }

        chatSessionRegistry.registerSession(userId, session);
        logger.info("WebSocket连接已建立，用户ID: {}，会话ID: {}", userId, session.getId());

        try {
            Map<String, String> connectionMessage = Map.of(
                "type", "connection",
                "sessionId", session.getId(),
                "message", "WebSocket连接已建立"
            );
            String jsonMessage = objectMapper.writeValueAsString(connectionMessage);
            session.sendMessage(new TextMessage(jsonMessage));
            logger.info("已发送会话ID到前端: sessionId={}", session.getId());
        } catch (Exception e) {
            logger.error("发送会话ID失败: {}", e.getMessage(), e);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String userId = null;
        try {
            String payload = message.getPayload();

            // 心跳消息只用于保活连接，不进入聊天处理链路。
            if (HEARTBEAT_PING.equals(payload)) {
                session.sendMessage(new TextMessage(HEARTBEAT_PONG));
                return;
            }

            // 长连接可能跨越凭证有效期，管理员也可能在连接期间撤销聊天权限。
            userId = authorizedUser(session);
            if (userId == null) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }

            logger.info("接收到消息，用户ID: {}，会话ID: {}，消息长度: {}", 
                       userId, session.getId(), payload.length());
            
            // 停止命令执行失败也不能落入普通提问路径，否则会再次调用并计费。
            if (payload.stripLeading().startsWith("{")) {
                JsonNode command = parseCommand(payload);
                if (command != null && "stop".equals(command.path("type").asText())
                        && command.has("_internal_cmd_token")) {
                    if (!INTERNAL_CMD_TOKEN.equals(command.path("_internal_cmd_token").asText())) {
                        sendErrorMessage(session, "停止指令已失效，请重新操作");
                        return;
                    }
                    chatHandler.stopResponse(userId, command.path("generationId").asText(null));
                    return;
                }
            }
            chatHandler.processMessage(userId, payload, session);
            
        } catch (Exception e) {
            logger.error("处理消息出错，用户ID: {}，会话ID: {}，错误: {}", 
                        userId, session.getId(), e.getMessage(), e);
            sendErrorMessage(session, "消息处理失败，请稍后重试");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String userId = "unknown";
        try {
            userId = extractUserId(extractToken(session));
            chatSessionRegistry.unregisterSession(userId, session);
        } catch (Exception e) {
            logger.debug("关闭连接时无法解析用户信息，会话ID: {}", session.getId());
        }

        if (CloseStatus.POLICY_VIOLATION.equals(status)) {
            logger.debug("WebSocket连接因策略校验失败被关闭，用户ID: {}，会话ID: {}，状态: {}",
                    userId, session.getId(), status);
        } else {
            logger.info("WebSocket连接已关闭，用户ID: {}，会话ID: {}，状态: {}",
                    userId, session.getId(), status);
        }

    }

    private JsonNode parseCommand(String payload) {
        try {
            return objectMapper.readTree(payload);
        } catch (JsonProcessingException ignored) {
            // 用户输入可以是以大括号开头的普通文本。
            return null;
        }
    }

    private String authorizedUser(WebSocketSession session) {
        String token = extractToken(session);
        if (!jwtUtils.validateToken(token)) {
            return null;
        }
        String userId = extractUserId(token);
        return permissions.hasForUserId(userId, "rag.chat.use") ? userId : null;
    }

    private String extractUserId(String jwtToken) {
        String userId = jwtUtils.extractUserIdFromToken(jwtToken);
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("无法从JWT令牌中提取用户ID");
        }

        logger.debug("从JWT令牌中提取的用户ID: {}", userId);
        return userId;
    }

    private String extractToken(WebSocketSession session) {
        if (session.getUri() == null || session.getUri().getPath() == null) {
            throw new IllegalArgumentException("WebSocket URI is missing");
        }
        String path = session.getUri().getPath();
        String[] segments = path.split("/");
        return segments[segments.length - 1];
    }

    private void sendErrorMessage(WebSocketSession session, String errorMessage) {
        try {
            Map<String, String> error = Map.of("error", errorMessage);
            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(error)));
            logger.info("已发送错误消息到会话: {}, 错误: {}", session.getId(), errorMessage);
        } catch (Exception e) {
            logger.error("发送错误消息失败: {}", e.getMessage(), e);
        }
    }
    
    /**
     * 获取内部指令令牌 - 供前端调用
     */
    public static String getInternalCmdToken() {
        return INTERNAL_CMD_TOKEN;
    }
} 
