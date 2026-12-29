package com.ainvr.rtsp;

import com.ainvr.model.ShareBoard;
import com.ainvr.store.ShareBoardStore;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

public final class BoardRtspTickets {
    private static final long TTL_MS = 120_000;
    private static final long RENEW_BEFORE_MS = 30_000;

    private final ShareBoardStore boards;
    private final Clock clock;
    private final Map<String, Ticket> tickets = new HashMap<>();

    public BoardRtspTickets(ShareBoardStore boards, Clock clock) {
        this.boards = boards;
        this.clock = clock;
    }

    public synchronized String issue(String boardId, String shareToken, String did) {
        long now = clock.millis();
        Ticket ticket = new Ticket(boardId, shareToken, did, now + TTL_MS);
        if (!isActive(ticket, false)) {
            return null;
        }
        tickets.values().removeIf(existing -> existing.expiresAt <= now);
        for (var entry : tickets.entrySet()) {
            Ticket existing = entry.getValue();
            if (existing.expiresAt > now + RENEW_BEFORE_MS && existing.boardId.equals(boardId)
                    && existing.shareToken.equals(shareToken) && existing.did.equals(did)) {
                return entry.getKey();
            }
        }
        String value = boards.newSecret();
        tickets.put(value, ticket);
        return value;
    }

    synchronized Ticket authorize(String value, String did) {
        Ticket ticket = tickets.get(value);
        return ticket != null && ticket.did.equals(did) && isActive(ticket, false) ? ticket : null;
    }

    boolean isActive(Ticket ticket, boolean playing) {
        long now = clock.millis();
        ShareBoard board = boards.findById(ticket.boardId);
        return (playing || ticket.expiresAt > now) && board != null && board.enabled
                && (board.expireAt == null || board.expireAt > now)
                && ticket.shareToken.equals(board.shareToken) && board.cameras != null
                && board.cameras.contains(ticket.did);
    }

    static final class Ticket {
        private final String boardId;
        private final String shareToken;
        private final String did;
        private final long expiresAt;

        private Ticket(String boardId, String shareToken, String did, long expiresAt) {
            this.boardId = boardId;
            this.shareToken = shareToken;
            this.did = did;
            this.expiresAt = expiresAt;
        }
    }
}
