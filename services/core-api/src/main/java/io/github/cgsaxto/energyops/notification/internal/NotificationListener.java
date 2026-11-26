package io.github.cgsaxto.energyops.notification.internal;

import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import io.github.cgsaxto.energyops.analysis.AnalysisJobFailed;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.cases.CaseAssigned;
import io.github.cgsaxto.energyops.cases.CaseOpened;
import io.github.cgsaxto.energyops.cases.CaseSlaApproaching;
import io.github.cgsaxto.energyops.cases.CaseSlaBreached;
import io.github.cgsaxto.energyops.ingestion.ImportFailed;
import io.github.cgsaxto.energyops.notification.internal.NotificationStore.Item;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.staff.StaffDirectory.StaffMember;
import io.github.cgsaxto.energyops.verification.VerificationCompleted;
import io.github.cgsaxto.energyops.verification.VerificationDeferred;

import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Who hears about what (NOT-01): assignees about their cases and SLAs, energy managers about breaches, failed
 * imports and failed analysis jobs, and about SLAs of cases nobody is assigned to. Addresses come from the staff
 * directory (ADR-0022) when the event is handled. Each event adds its items once (source keys).
 */
@Component
class NotificationListener {

	static final String ENERGY_MANAGER = "ENERGY_MANAGER";

	private final NotificationStore store;

	private final StaffDirectory staff;

	private final BuildingDirectory buildings;

	private final Clock clock;

	NotificationListener(NotificationStore store, StaffDirectory staff, BuildingDirectory buildings,
			Optional<Clock> clock) {
		this.store = store;
		this.staff = staff;
		this.buildings = buildings;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	/** Grouped per building and import: one email for every case one import opened for one building. */
	@ApplicationModuleListener
	void on(CaseOpened e) {
		if (e.assignee() == null) {
			return; // OPEN for the energy manager, who sees it in the case list
		}
		Map<String, Object> p = caseItem(e.reference(), e.buildingId(), e.severity());
		p.put("type", e.type());
		p.put("acknowledgeBy", e.acknowledgeBy().toString());
		p.put("resolveBy", e.resolveBy().toString());
		String group = "assigned:" + e.buildingId() + ":" + (e.batchId() != null ? e.batchId() : e.caseId());
		add("CASE_ASSIGNED", Set.of(e.assignee()), group, "opened:" + e.caseId(), p);
	}

	@ApplicationModuleListener
	void on(CaseAssigned e) {
		Map<String, Object> p = caseItem(e.reference(), e.buildingId(), e.severity());
		p.put("type", "");
		String key = "assigned:" + e.caseId() + ":" + e.at();
		add("CASE_ASSIGNED", Set.of(e.assignee()), key, key, p);
	}

	@ApplicationModuleListener
	void on(CaseSlaApproaching e) {
		Map<String, Object> p = slaItem(e.reference(), e.buildingId(), e.severity(), e.sla(), e.dueOn().toString());
		Set<String> to = e.assignee() != null ? Set.of(e.assignee()) : energyManagers();
		add("SLA_APPROACHING", to, "sla:" + e.caseId() + ":" + e.sla() + ":" + e.dueOn() + ":approaching", null, p);
	}

	/** The assignee and every energy manager. */
	@ApplicationModuleListener
	void on(CaseSlaBreached e) {
		Map<String, Object> p = slaItem(e.reference(), e.buildingId(), e.severity(), e.sla(), e.dueOn().toString());
		Set<String> to = new LinkedHashSet<>();
		if (e.assignee() != null) {
			to.add(e.assignee());
		}
		to.addAll(energyManagers());
		add("SLA_BREACHED", to, "sla:" + e.caseId() + ":" + e.sla() + ":" + e.dueOn() + ":breached", null, p);
	}

	/** Phase 6e: the assignee who resolved the case and every energy manager learn it won't be verified. */
	@ApplicationModuleListener
	void on(VerificationDeferred e) {
		Map<String, Object> p = new HashMap<>();
		p.put("reference", e.caseReference());
		p.put("building", code(e.buildingId()));
		p.put("type", e.caseType());
		p.put("reason", e.reason());
		Set<String> to = new LinkedHashSet<>();
		if (e.assignee() != null) {
			to.add(e.assignee());
		}
		to.addAll(energyManagers());
		add("VERIFICATION_DEFERRED", to, "verification:" + e.verificationId(), null, p);
	}

	/** NOT-01: the assignee who resolved the case and every energy manager. */
	@ApplicationModuleListener
	void on(VerificationCompleted e) {
		if (e.rerun() && e.previousOutcome().equals(e.recoveryOutcome())) {
			return; // VER-06: a re-run after revised readings is only news if the outcome changed
		}
		Map<String, Object> p = new HashMap<>();
		p.put("reference", e.caseReference());
		p.put("building", code(e.buildingId()));
		p.put("outcome", e.recoveryOutcome());
		p.put("savingsStatus", e.savingsStatus());
		if (e.savingsReason() != null) {
			p.put("savingsReason", e.savingsReason());
		}
		p.put("faultDays", e.faultDaysUsed());
		p.put("reportingFrom", e.reportingFrom().toString());
		p.put("reportingTo", e.reportingTo().toString());
		p.put("extension", e.extension());
		p.put("lowConfidence", e.lowConfidence());
		if (e.rerun()) {
			p.put("previousOutcome", e.previousOutcome());
		}
		putIfPresent(p, "avoidedKwh", e.avoidedKwh());
		putIfPresent(p, "avoidedCiLowKwh", e.avoidedCiLowKwh());
		putIfPresent(p, "avoidedCiHighKwh", e.avoidedCiHighKwh());
		putIfPresent(p, "avoidedEur", e.avoidedEur());
		putIfPresent(p, "annualKwh", e.annualKwh());
		putIfPresent(p, "annualEur", e.annualEur());
		putIfPresent(p, "annualKgCo2", e.annualKgCo2());
		Set<String> to = new LinkedHashSet<>();
		if (e.assignee() != null) {
			to.add(e.assignee());
		}
		to.addAll(energyManagers());
		add("VERIFICATION_RESULT", to, "verification:" + e.verificationId(), null, p);
	}

	private static void putIfPresent(Map<String, Object> p, String key, java.math.BigDecimal value) {
		if (value != null) {
			p.put(key, value.toPlainString());
		}
	}

	@ApplicationModuleListener
	void on(ImportFailed e) {
		Map<String, Object> p = new HashMap<>();
		p.put("filename", e.originalFilename() == null ? "(unnamed)" : e.originalFilename());
		p.put("reason", e.reason());
		p.put("batchId", e.batchId().toString());
		add("IMPORT_FAILED", energyManagers(), "import:" + e.batchId(), null, p);
	}

	@ApplicationModuleListener
	void on(AnalysisJobFailed e) {
		Map<String, Object> p = new HashMap<>();
		p.put("building", code(e.buildingId()));
		p.put("reason", e.reason());
		p.put("jobId", e.jobId().toString());
		add("JOB_FAILED", energyManagers(), "job:" + e.jobId(), null, p);
	}

	/**
	 * One item per recipient.
	 *
	 * @param source the event's key; null to use the group key (one item per group and recipient)
	 */
	private void add(String kind, Set<String> recipients, String group, String source, Map<String, Object> payload) {
		for (String subject : recipients) {
			StaffMember member = staff.bySubject(subject).orElse(null);
			Map<String, Object> p = new HashMap<>(payload);
			p.put("name", member == null || member.displayName() == null ? "" : member.displayName());
			store.enqueue(new Item(kind, subject, member == null ? null : member.email(), group,
					(source == null ? group : source) + ":" + subject, p), clock.instant());
		}
	}

	private Set<String> energyManagers() {
		Set<String> subjects = new LinkedHashSet<>();
		staff.withRole(ENERGY_MANAGER).forEach(m -> subjects.add(m.subject()));
		return subjects;
	}

	private Map<String, Object> caseItem(String reference, UUID buildingId, String severity) {
		Map<String, Object> p = new HashMap<>();
		p.put("reference", reference);
		p.put("building", code(buildingId));
		p.put("severity", severity);
		return p;
	}

	private Map<String, Object> slaItem(String reference, UUID buildingId, String severity, String sla, String due) {
		Map<String, Object> p = caseItem(reference, buildingId, severity);
		p.put("sla", sla);
		p.put("dueOn", due);
		return p;
	}

	private String code(UUID buildingId) {
		return buildingId == null ? "?" : buildings.building(buildingId).map(b -> b.code()).orElse(buildingId.toString());
	}
}
