package io.agentrepeater.bootstrap;

import java.util.Objects;

/**
 * Thrown when unvirtualized business code attempts to perform an external side effect
 * (e.g., JDBC SQL execution, outbound microservice HTTP request, or raw socket I/O)
 * while a replay session is armed under {@link SandboxFenceBridge}.
 */
public final class SandboxEscapeException extends RuntimeException {

    private final String channel;
    private final String target;
    private final String cassetteId;

    public SandboxEscapeException(String channel, String target, String cassetteId) {
        super(String.format(
                "[AgentRepeater4J Sandbox Fence] Blocked unvirtualized %s side-effect escape during replay of cassette '%s': %s",
                Objects.requireNonNull(channel, "channel"),
                cassetteId != null ? cassetteId : "<unknown>",
                Objects.requireNonNull(target, "target")
        ));
        this.channel = channel;
        this.target = target;
        this.cassetteId = cassetteId;
    }

    public String channel() {
        return channel;
    }

    public String target() {
        return target;
    }

    public String cassetteId() {
        return cassetteId;
    }
}
