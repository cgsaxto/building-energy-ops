package io.github.cgsaxto.energyops.reports.internal;

import io.github.cgsaxto.energyops.verification.VerificationCompleted;

import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A verification completed: its report is made after the verification's own transaction committed. Meter and
 * deferred verifications have no analysis and get none. If this fails, the event stays incomplete for Modulith to
 * resubmit, and the hourly catch-up makes the report anyway.
 */
@Component
class ReportListener {

	private final ReportService reports;

	ReportListener(ReportService reports) {
		this.reports = reports;
	}

	@ApplicationModuleListener
	void on(VerificationCompleted e) {
		reports.create(e.verificationId());
	}
}
