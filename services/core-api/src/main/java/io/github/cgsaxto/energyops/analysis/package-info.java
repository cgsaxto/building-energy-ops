/**
 * Analysis job orchestration: S3 extracts, SQS job requests, applying results once per job, anomaly candidates.
 */
@ApplicationModule(displayName = "Analysis")
package io.github.cgsaxto.energyops.analysis;

import org.springframework.modulith.ApplicationModule;
