package io.agentrepeater.protocol.sampling;

import io.agentrepeater.protocol.model.AgentCassette;
import io.agentrepeater.protocol.model.CassetteNode;
import io.agentrepeater.protocol.model.EntryInput;
import io.agentrepeater.protocol.model.LlmTurnNode;
import io.agentrepeater.protocol.model.SamplingReason;
import io.agentrepeater.protocol.model.ToolExecNode;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Bounded in-memory per-session ring buffer implementing <b>Tail-based Error Sampling</b>.
 *
 * <p>Normal traffic incurs minimal heap overhead and is discarded according to {@code baselineSampleRate}
 * (e.g., {@code 0.01} = 1%), whereas sessions experiencing tool errors, runaway tool-call loops,
 * timeouts, or negative user feedback are retained at <b>100%</b>.
 */
public final class TailSamplingSessionBuffer {

    private final String cassetteId;
    private final String framework;
    private final EntryInput entryInput;
    private final int maxBufferedNodes;
    private final int maxConsecutiveToolTurns;
    private final double baselineSampleRate;
    private final DoubleSupplier randomSource;

    private final Deque<CassetteNode> ringBuffer;
    private int consecutiveToolTurns = 0;
    private int evictedNodeCount = 0;
    private SamplingReason triggeredAbnormalReason = null;
    private boolean forceFlush = false;

    public TailSamplingSessionBuffer(
            String cassetteId,
            String framework,
            EntryInput entryInput,
            int maxBufferedNodes,
            int maxConsecutiveToolTurns,
            double baselineSampleRate
    ) {
        this(
                cassetteId,
                framework,
                entryInput,
                maxBufferedNodes,
                maxConsecutiveToolTurns,
                baselineSampleRate,
                () -> ThreadLocalRandom.current().nextDouble()
        );
    }

    public TailSamplingSessionBuffer(
            String cassetteId,
            String framework,
            EntryInput entryInput,
            int maxBufferedNodes,
            int maxConsecutiveToolTurns,
            double baselineSampleRate,
            DoubleSupplier randomSource
    ) {
        if (maxBufferedNodes <= 0) {
            throw new IllegalArgumentException("maxBufferedNodes must be > 0");
        }
        if (maxConsecutiveToolTurns <= 0) {
            throw new IllegalArgumentException("maxConsecutiveToolTurns must be > 0");
        }
        if (baselineSampleRate < 0.0 || baselineSampleRate > 1.0) {
            throw new IllegalArgumentException("baselineSampleRate must be within [0.0, 1.0]");
        }
        this.cassetteId = Objects.requireNonNull(cassetteId, "cassetteId");
        this.framework = Objects.requireNonNull(framework, "framework");
        this.entryInput = Objects.requireNonNull(entryInput, "entryInput");
        this.maxBufferedNodes = maxBufferedNodes;
        this.maxConsecutiveToolTurns = maxConsecutiveToolTurns;
        this.baselineSampleRate = baselineSampleRate;
        this.randomSource = Objects.requireNonNull(randomSource, "randomSource");
        this.ringBuffer = new ArrayDeque<>(Math.min(maxBufferedNodes, 64));
    }

    public synchronized void recordNode(CassetteNode node) {
        Objects.requireNonNull(node, "node");
        if (ringBuffer.size() >= maxBufferedNodes) {
            ringBuffer.removeFirst();
            evictedNodeCount++;
        }
        ringBuffer.addLast(node);

        if (node instanceof ToolExecNode toolNode && toolNode.failed()) {
            promoteAbnormalReason(SamplingReason.TOOL_ERROR);
        } else if (node instanceof LlmTurnNode llmNode) {
            if (!llmNode.toolCallsRequested().isEmpty()) {
                consecutiveToolTurns++;
                if (consecutiveToolTurns > maxConsecutiveToolTurns) {
                    promoteAbnormalReason(SamplingReason.LOOP_THRESHOLD_EXCEEDED);
                }
            } else {
                consecutiveToolTurns = 0;
            }
        }
    }

    public synchronized void markTimeout() {
        promoteAbnormalReason(SamplingReason.TIMEOUT);
    }

    public synchronized void markSessionError() {
        promoteAbnormalReason(SamplingReason.SESSION_ERROR);
    }

    public synchronized void markNegativeFeedback() {
        promoteAbnormalReason(SamplingReason.USER_FEEDBACK_NEGATIVE);
    }

    public synchronized void markForceFlush() {
        this.forceFlush = true;
    }

    public synchronized int evictedNodeCount() {
        return evictedNodeCount;
    }

    public synchronized Optional<AgentCassette> decideAndSeal(Map<String, String> extraMetadata) {
        SamplingReason finalReason = null;
        if (triggeredAbnormalReason != null) {
            finalReason = triggeredAbnormalReason;
        } else if (forceFlush) {
            finalReason = SamplingReason.FORCED;
        } else if (baselineSampleRate >= 1.0 || (baselineSampleRate > 0.0 && randomSource.getAsDouble() < baselineSampleRate)) {
            finalReason = SamplingReason.BASELINE_RANDOM;
        }

        if (finalReason == null) {
            return Optional.empty();
        }

        Map<String, String> mergedMeta = new java.util.LinkedHashMap<>();
        if (extraMetadata != null) {
            mergedMeta.putAll(extraMetadata);
        }
        if (evictedNodeCount > 0) {
            mergedMeta.put("ringBufferEvictedNodes", Integer.toString(evictedNodeCount));
        }

        return Optional.of(new AgentCassette(
                AgentCassette.CURRENT_SCHEMA_VERSION,
                cassetteId,
                Instant.now(),
                framework,
                finalReason,
                entryInput,
                new ArrayList<>(ringBuffer),
                mergedMeta
        ));
    }

    private void promoteAbnormalReason(SamplingReason candidate) {
        if (this.triggeredAbnormalReason == null) {
            this.triggeredAbnormalReason = candidate;
        }
    }
}
