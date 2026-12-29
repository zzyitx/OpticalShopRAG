package com.yizhaoqi.smartpai.handler;

import com.yizhaoqi.smartpai.security.PermissionAuthorization;
import com.yizhaoqi.smartpai.service.ChatGenerationStateService;
import com.yizhaoqi.smartpai.service.ChatHandler;
import com.yizhaoqi.smartpai.service.ChatSessionRegistry;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatSocketAccessTest {
    @Mock JwtUtils jwt;
    @Mock ChatHandler handler;
    @Mock ChatSessionRegistry registry;
    @Mock PermissionAuthorization permissions;
    @Mock WebSocketSession session;
    @InjectMocks ChatWebSocketHandler socket;

    private void identity() {
        when(session.getUri()).thenReturn(URI.create("ws://localhost/chat/fixture"));
        when(jwt.extractUserIdFromToken("fixture")).thenReturn("42");
        when(jwt.validateToken("fixture")).thenReturn(true);
    }

    @Test
    void missingChatPermissionClosesConnectionBeforeRegistration() throws Exception {
        identity();
        socket.afterConnectionEstablished(session);
        verify(session).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(registry);
    }

    @Test
    void revokedPermissionBlocksAnAlreadyConnectedUser() throws Exception {
        when(permissions.hasForUserId("42", "rag.chat.use")).thenReturn(true, false);
        identity();
        socket.afterConnectionEstablished(session);
        verify(registry).registerSession("42", session);
        socket.handleTextMessage(session, new TextMessage("question"));
        verifyNoInteractions(handler);
        verify(session).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void failingStopIsNeverForwardedAsAPaidQuestion() {
        identity();
        when(permissions.hasForUserId("42", "rag.chat.use")).thenReturn(true);
        doThrow(new IllegalStateException("state unavailable")).when(handler).stopResponse("42", "task");
        String command = """
                {"type":"stop","generationId":"task","_internal_cmd_token":"%s"}
                """.formatted(ChatWebSocketHandler.getInternalCmdToken());
        socket.handleTextMessage(session, new TextMessage(command));
        verify(handler).stopResponse("42", "task");
        verify(handler, never()).processMessage(anyString(), anyString(), any());
    }

    @Test
    void aLateStopWithoutALocalTaskCannotChangeTerminalState() {
        ChatGenerationStateService state = mock(ChatGenerationStateService.class);
        ChatHandler chat = new ChatHandler(null, null, null, null, state, registry, null, null, null);
        chat.stopResponse("42", "old");
        verify(state, never()).markCancelled(anyString());
        verify(registry, never()).sendJsonToUser(anyString(), any());
    }
}
