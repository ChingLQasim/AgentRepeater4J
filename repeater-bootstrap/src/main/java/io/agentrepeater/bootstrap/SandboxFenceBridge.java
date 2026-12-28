package io.agentrepeater.bootstrap;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-dependency BootstrapClassLoader sandbox fence preventing unmocked side effects
 * (JDBC writes/queries, non-whitelisted outbound HTTP, raw sockets) from escaping during CI replay.
 *
 * <p>Uses {@link InheritableThreadLocal} with an explicit scope lifecycle flag so child platform threads
 * and JDK 21 virtual threads inherit the active sandbox boundary without leaking stale fences onto
 * reused thread-pool workers after the arming scope closes.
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

        FenceState previous = resolveActiveFence();
        FenceState next = new FenceState(cassetteId, normalizedHosts, previous);
        ACTIVE_FENCE.set(next);
        AtomicBoolean closed = new AtomicBoolean(false);
        return () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            next.deactivate();
            if (ACTIVE_FENCE.get() == next) {
                restoreActive(previous);
            }
        };
    }

    public static boolean isArmed() {
        return resolveActiveFence() != null;
    }

    /**
     * Invoked by JDBC Connection/Statement bytecode hooks or explicit repository guards.
     */
    public static void checkJdbc(String sqlOrUrl) {
        FenceState state = resolveActiveFence();
        if (state != null) {
            throw new SandboxEscapeException("JDBC", sqlOrUrl != null ? sqlOrUrl : "<sql>", state.cassetteId);
        }
    }

    /**
     * Invoked by outbound HTTP client hooks (JDK HttpClient / OkHttp / Netty).
     * Allows whitelisted live LLM endpoints during HYBRID_SHADOW replay while blocking business RPCs.
     */
    public static void checkHttp(String host, String uri) {
        FenceState state = resolveActiveFence();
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
        FenceState state = resolveActiveFence();
        if (state != null) {
            throw new SandboxEscapeException(channel, target, state.cassetteId);
        }
    }

    private static FenceState resolveActiveFence() {
        FenceState original = ACTIVE_FENCE.get();
        FenceState current = original;
        while (current != null && !current.active) {
            current = current.parent;
        }
        if (current != original) {
            restoreActive(current);
        }
        return current;
    }

    private static void restoreActive(FenceState candidate) {
        FenceState current = candidate;
        while (current != null && !current.active) {
            current = current.parent;
        }
        if (current == null) {
            ACTIVE_FENCE.remove();
        } else {
            ACTIVE_FENCE.set(current);
        }
    }

    @FunctionalInterface
    public interface FenceScope extends AutoCloseable {
        @Override
        void close();
    }

    private static final class FenceState {
        private final String cassetteId;
        private final Set<String> allowedHttpHosts;
        private final FenceState parent;
        private volatile boolean active = true;

        private FenceState(String cassetteId, Set<String> allowedHttpHosts, FenceState parent) {
            this.cassetteId = cassetteId;
            this.allowedHttpHosts = allowedHttpHosts;
            this.parent = parent;
        }

        private void deactivate() {
            this.active = false;
        }
    }
}
