package dev.budgetgateway.chat;

import dev.budgetgateway.auth.Team;
import java.time.Duration;
import java.util.UUID;

/** One request on its way through the gateway. Used by a single thread. */
public final class ChatContext {
    private final UUID requestId;
    private final Team team;
    private final ChatRequest chat;
    private Duration waited = Duration.ZERO;

    public ChatContext(UUID requestId, Team team, ChatRequest chat) {
        this.requestId = requestId;
        this.team = team;
        this.chat = chat;
    }

    public UUID requestId() {
        return requestId;
    }

    public Team team() {
        return team;
    }

    public ChatRequest chat() {
        return chat;
    }

    /** Records time that was not the gateway's own: provider calls and pauses between retries. */
    public void waited(Duration time) {
        waited = waited.plus(time);
    }

    public Duration waited() {
        return waited;
    }
}
