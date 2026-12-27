package io.agentrepeater.bootstrap;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * Propagates causal execution DAG lineage ({@code sessionId} + active causal {@code parentNodeId}s)
 * across synchronous frames, JDK 21 Virtual Threads, executor pools, and reactive/coroutine hooks.
 */
public final class ExecutionContextBridge {

    private static final ThreadLocal<TraceCarrier> CURRENT = new ThreadLocal<>();

    private ExecutionContextBridge() {
    }

    public static TraceScope startSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        TraceCarrier previous = CURRENT.get();
        CURRENT.set(new TraceCarrier(sessionId, List.of()));
        return () -> restoreOrRemove(previous);
    }

    /**
     * Enters a new DAG node, returning the causal parent node IDs that were active upon entry
     * and installing {@code nodeId} as the causal parent for nested downstream calls (such as parallel {@code @Tool} executions).
     */
    public static EnteredNode enterNode(String nodeId) {
        Objects.requireNonNull(nodeId, "nodeId");
        TraceCarrier previous = CURRENT.get();
        List<String> parents = previous != null ? previous.activeParentIds() : List.of();
        String sessionId = previous != null ? previous.sessionId() : "detached";
        CURRENT.set(new TraceCarrier(sessionId, List.of(nodeId)));
        return new EnteredNode(sessionId, parents, () -> restoreOrRemove(previous));
    }

    /**
     * Updates the sequential causal frontier in the current thread so subsequent sequential operations
     * (e.g., {@code RAG_RETRIEVE -> LLM_TURN}) link causally to the last completed sibling when appropriate.
     */
    public static void advanceFrontier(List<String> completedNodeIds) {
        TraceCarrier current = CURRENT.get();
        if (current != null && completedNodeIds != null && !completedNodeIds.isEmpty()) {
            CURRENT.set(new TraceCarrier(current.sessionId(), List.copyOf(completedNodeIds)));
        }
    }

    public static TraceCarrier capture() {
        return CURRENT.get();
    }

    public static TraceScope restore(TraceCarrier snapshot) {
        TraceCarrier previous = CURRENT.get();
        if (snapshot == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(snapshot);
        }
        return () -> restoreOrRemove(previous);
    }

    public static <T> Callable<T> wrap(Callable<T> task) {
        TraceCarrier snapshot = capture();
        return () -> {
            try (TraceScope ignored = restore(snapshot)) {
                return task.call();
            }
        };
    }

    public static Runnable wrap(Runnable task) {
        TraceCarrier snapshot = capture();
        return () -> {
            try (TraceScope ignored = restore(snapshot)) {
                task.run();
            }
        };
    }

    private static void restoreOrRemove(TraceCarrier previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    public record TraceCarrier(String sessionId, List<String> activeParentIds) {
    }

    public record EnteredNode(String sessionId, List<String> parentIds, TraceScope scope) implements AutoCloseable {
        @Override
        public void close() {
            scope.close();
        }
    }

    @FunctionalInterface
    public interface TraceScope extends AutoCloseable {
        @Override
        void close();
    }
}
