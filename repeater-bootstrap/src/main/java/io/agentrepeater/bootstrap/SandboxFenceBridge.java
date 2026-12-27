package io.agentrepeater.bootstrap;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Zero-dependency BootstrapClassLoader sandbox fence preventing unmocked side effects
 * (JDBC writes/queries, non-whitelisted outbound HTTP, raw sockets) from escaping during CI replay.
 *
 * <p>Uses {@link InheritableThreadLocal} so child platform threads and JDK 21 virtual threads
 * spawned inside a replay test automatically inherit the active sandbox boundary.
 */
public final class SandboxFenceBridge {

    private static final InheritableThreadLocal<FenceState> ACTIVE_FENCE = new InheritableThreadLocal<>();

    private SandboxFenceBridge() {
    }

    public static FenceScope arm(String cassetteId, Set<String> allowedHttpHosts) {
        Objects.requireNonNull(cassetteId, "cassetteId");
        Set<String> normalizedHosts;
        if (allowedHttpHosts == null || allowedHttpHosts.isEmpty()) {
            normalizedHosts = Collections.emptySet();
        } else {
            Set<String> copy = new HashSet<>(allowedHttpHosts.size());
            for (String host : allowedHttpHosts) {
                if (host != null && !host.isBlank()) {
                    copy.add(host.trim().toLowerCase(Locale.ROOT));
                }
            }
            normalizedHosts = Collections.unmodifiableSet(copy);
        }

        FenceState previous = ACTIVE_FENCE.get();
        FenceState next = new FenceState(cassetteId, normalizedHosts);
        ACTIVE_FENCE.set(next);
        return () -> {
            if (previous == null) {
                ACTIVE_FENCE.remove();
            } else {
                ACTIVE_FENCE.set(previous);
            }
        };
    }

    public static boolean isArmed() {
        return ACTIVE_FENCE.get() != null;
    }

    /**
     * Invoked by JDBC Connection/Statement bytecode hooks or explicit repository guards.
     */
    public static void checkJdbc(String sqlOrUrl) {
        FenceState state = ACTIVE_FENCE.get();
        if (state != null) {
            throw new SandboxEscapeException("JDBC", sqlOrUrl != null ? sqlOrUrl : "<sql>", state.cassetteId);
        }
    }

    /**
     * Invoked by outbound HTTP client hooks (JDK HttpClient / OkHttp / Netty).
     * Allows whitelisted live LLM endpoints during HYBRID_SHADOW replay while blocking business RPCs.
     */
    public static void checkHttp(String host, String uri) {
        FenceState state = ACTIVE_FENCE.get();
        if (state == null) {
            return;
        }
        String normalizedHost = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (!normalizedHost.isEmpty() && state.allowedHttpHosts.contains(normalizedHost)) {
            return;
        }
        String target = uri != null ? uri : normalizedHost;
        throw new SandboxEscapeException("HTTP", target, state.cassetteId);
    }

    public static void checkCustomSideEffect(String channel, String target) {
        FenceState state = ACTIVE_FENCE.get();
        if (state != null) {
            throw new SandboxEscapeException(channel, target, state.cassetteId);
        }
    }

    @FunctionalInterface
    public interface FenceScope extends AutoCloseable {
        @Override
        void close();
    }

    private record FenceState(String cassetteId, Set<String> allowedHttpHosts) {
    }
}
