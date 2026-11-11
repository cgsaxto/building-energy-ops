package io.github.cgsaxto.energyops.analysis;

import java.util.UUID;

/**
 * A job's inputs are in S3 and it is ready for the analytics service. Relayed to the {@code analysis-requests}
 * queue (ADR-0017, Phase 3b-2b); the message body is contracts/analysis/requested.schema.json.
 */
public record AnalysisRequested(UUID jobId, String kind, String manifestKey) {
}
