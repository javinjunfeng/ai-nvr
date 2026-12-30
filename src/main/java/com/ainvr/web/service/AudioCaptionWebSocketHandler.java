package com.ainvr.web.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 实时字幕 WebSocket，路径为 {@code /ws/audio/{did}}。 */
@Component
public class AudioCaptionWebSocketHandler extends AbstractWebSocketHandler {

    private static final Pattern DID_PATTERN = Pattern.compile("/ws/audio/([^/?]+)");

    private final AudioCaptionService captions;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Consumer<AudioCaptionService.CaptionCue>> subscriptions =
            new ConcurrentHashMap<>();

    public AudioCaptionWebSocketHandler(AudioCaptionService captions) {
        this.captions = captions;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String did = extractDid(session);
        if (did == null || did.isBlank()) {
            session.close(CloseStatus.BAD_DATA);
            return;
        }
        String key = session.getId();
        Consumer<AudioCaptionService.CaptionCue> listener = cue -> {
            if (!session.isOpen()) {
                return;
            }
            try {
                session.sendMessage(new TextMessage(mapper.writeValueAsString(cue.asMap())));
            } catch (Exception error) {
                closeQuietly(session, CloseStatus.SERVER_ERROR);
            }
        };
        subscriptions.put(key, listener);
        session.getAttributes().put("audioDid", did);
        captions.addListener(did, listener);
        session.sendMessage(new TextMessage("{\"type\":\"connected\",\"did\":\""
                + escapeJson(did) + "\"}"));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        unsubscribe(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        unsubscribe(session);
        closeQuietly(session, CloseStatus.SERVER_ERROR);
    }

    private void unsubscribe(WebSocketSession session) {
        String did = (String) session.getAttributes().get("audioDid");
        Consumer<AudioCaptionService.CaptionCue> listener = subscriptions.remove(session.getId());
        if (did != null && listener != null) {
            captions.removeListener(did, listener);
        }
    }

    private static String extractDid(WebSocketSession session) {
        if (session.getUri() == null) {
            return null;
        }
        Matcher matcher = DID_PATTERN.matcher(session.getUri().getPath());
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (Exception ignore) {
            // ignore
        }
    }
}
