package io.agentrepeater.bootstrap;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free BootstrapClassLoader dispatch table connecting ByteBuddy advice hooks
 * injected into application classes (Spring AI, LangChain4j, Koog, JDBC) to the isolated
 * {@code RepeaterClassLoader} runtime without polluting application dependencies.
 */
public final class AdviceDispatcher {

    public interface SpiHandler {
        SpiHandler NOOP = new SpiHandler() {
        };

        default InvocationOutcome onBeforeCall(String spiKind, String component, String operation, Object[] args) {
            return InvocationOutcome.PROCEED;
        }

        default void onAfterCall(Object token, Object result, Throwable error, long durationNanos) {
        }
    }

    public record InvocationOutcome(boolean shortCircuit, Object virtualizedReturnValue, Object traceToken) {
        public static final InvocationOutcome PROCEED = new InvocationOutcome(false, null, null);

        public static InvocationOutcome proceedWithToken(Object traceToken) {
            return new InvocationOutcome(false, null, traceToken);
        }

        public static InvocationOutcome virtualized(Object returnValue, Object traceToken) {
            return new InvocationOutcome(true, returnValue, traceToken);
        }
    }

    private static final AtomicReference<SpiHandler> ACTIVE_HANDLER = new AtomicReference<>(SpiHandler.NOOP);

    private AdviceDispatcher() {
    }

    public static void install(SpiHandler handler) {
        ACTIVE_HANDLER.set(Objects.requireNonNull(handler, "handler"));
    }

    public static void reset() {
        ACTIVE_HANDLER.set(SpiHandler.NOOP);
    }

    public static SpiHandler current() {
        return ACTIVE_HANDLER.get();
    }
}
