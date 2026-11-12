package io.github.cgsaxto.energyops.analysis;

import java.util.UUID;

/** The watchdog gave up on a job after its maximum attempts (ADR-0005); the energy manager is alerted (Phase 4). */
public record AnalysisJobFailed(UUID jobId, UUID buildingId, String reason) {
}
