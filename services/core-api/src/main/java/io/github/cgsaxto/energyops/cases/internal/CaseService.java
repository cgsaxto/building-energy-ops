package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.analysis.CandidateLabels;
import io.github.cgsaxto.energyops.analysis.ConsumptionQuery;
import io.github.cgsaxto.energyops.analysis.ConsumptionQuery.DailyConsumption;
import io.github.cgsaxto.energyops.buildings.BuildingAccess;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingScope;
import io.github.cgsaxto.energyops.buildings.MeterDirectory;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.cases.CaseAssigned;
import io.github.cgsaxto.energyops.cases.CaseResolved;
import io.github.cgsaxto.energyops.cases.CaseStateChanged;
import io.github.cgsaxto.energyops.cases.domain.Actor;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase.Snapshot;
import io.github.cgsaxto.energyops.cases.domain.CaseChange;
import io.github.cgsaxto.energyops.cases.domain.CaseRuleViolation;
import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.DismissReason;
import io.github.cgsaxto.energyops.cases.domain.RootCause;
import io.github.cgsaxto.energyops.cases.domain.SlaStatus;
import io.github.cgsaxto.energyops.cases.internal.CaseRepository.OccurrenceRow;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.verification.VerificationResults;
import io.github.cgsaxto.energyops.verification.VerificationScheduler;
import io.github.cgsaxto.energyops.staff.StaffDirectory.StaffMember;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The case API's application service (CASE-03, CASE-06, CASE-07, CASE-08): scoped reads, lifecycle commands with
 * optimistic locking, comments. The rules themselves are in {@link AnomalyCase}.
 */
@Service
@Transactional(readOnly = true)
class CaseService {

	static final int MAX_PAGE = 100;

	/** Days of consumption shown around a case's occurrences in its detail. */
	static final int CONTEXT_DAYS = 7;

	private final CaseRepository cases;

	private final BuildingAccess access;

	private final BuildingDirectory buildings;

	private final MeterDirectory meters;

	private final StaffDirectory staff;

	private final ConsumptionQuery consumption;

	private final CandidateLabels labels;

	private final VerificationScheduler verifications;

	private final VerificationResults verificationResults;

	private final ApplicationEventPublisher events;

	private final JsonMapper json;

	private final Clock clock;

	private final WorkingCalendar calendar;

	CaseService(CaseRepository cases, BuildingAccess access, BuildingDirectory buildings, MeterDirectory meters,
			StaffDirectory staff, ConsumptionQuery consumption, CandidateLabels labels, VerificationScheduler verifications,
			VerificationResults verificationResults, ApplicationEventPublisher events,
			JsonMapper json, WorkingCalendar calendar, Optional<Clock> clock) {
		this.calendar = calendar;
		this.cases = cases;
		this.access = access;
		this.buildings = buildings;
		this.meters = meters;
		this.staff = staff;
		this.consumption = consumption;
		this.labels = labels;
		this.verifications = verifications;
		this.verificationResults = verificationResults;
		this.events = events;
		this.json = json;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	// --- Views ---------------------------------------------------------------------------------------

	record Person(String username, String displayName) {
	}

	record Sla(LocalDate acknowledgeBy, LocalDate resolveBy, SlaStatus status) {
	}

	record Resolution(RootCause rootCause, String rootCauseNote, String actionTaken, Instant resolvedAt) {
	}

	record Dismissal(DismissReason reason, String note) {
	}

	/** @param mprn data-quality cases only */
	record CaseView(String reference, String type, CaseState state, String severity, String building, String mprn,
			Person assignee, Instant openedAt, Sla sla, Instant acknowledgedAt, Resolution resolution,
			Dismissal dismissal, int reopenCount, int extensions, boolean unverified, long version) {
	}

	/**
	 * One detection of the case. {@code firstDay..lastDay} is the event's span; {@code evidenceDays} are the days in
	 * it that were judged and flagged, and {@code unassessedDays} the ones that couldn't be judged (INCOMPLETE_DATA,
	 * 6b-3). The excess comes from the evidence days only.
	 */
	record Occurrence(String source, LocalDate firstDay, LocalDate lastDay, List<LocalDate> evidenceDays,
			List<LocalDate> unassessedDays, BigDecimal excessKwh, BigDecimal estCostEurPerWeek, String findingType,
			Instant detectedAt) {
	}

	record HistoryEntry(String kind, String from, String to, Person actor, JsonNode details, Instant at) {
	}

	record Comment(UUID id, Person author, String body, Instant at) {
	}

	/** @param verifications newest first (CASE-08, VER-05) */
	record CaseDetail(@JsonUnwrapped CaseView summary, List<Occurrence> occurrences, List<HistoryEntry> history,
			List<Comment> comments, List<DailyConsumption> consumption,
			List<VerificationResults.Summary> verifications) {
	}

	record CasePage(List<CaseView> items, String nextCursor) {
	}

	// --- Queries -------------------------------------------------------------------------------------

	/**
	 * Newest first. Facility managers see their buildings' cases only.
	 *
	 * @param mine   only cases assigned to the caller
	 * @param cursor from a previous page's {@code nextCursor}
	 */
	CasePage list(Authentication caller, Set<CaseState> states, String buildingCode, boolean mine, String cursor,
			int limit) {
		if (limit < 1 || limit > MAX_PAGE) {
			throw new IllegalArgumentException("limit must be 1 to " + MAX_PAGE);
		}
		BuildingScope scope = access.scopeOf(caller);
		Set<UUID> buildingIds = scope.unrestricted() ? null : scope.buildingIds();
		if (buildingCode != null) {
			UUID id = buildings.building(buildingCode, scope)
				.orElseThrow(() -> new NotFoundException("No building with code " + buildingCode)).id();
			buildingIds = Set.of(id);
		}
		Cursor after = cursor == null ? null : Cursor.decode(cursor);
		List<AnomalyCase> rows = cases.page(buildingIds, states.stream().map(Enum::name).toList(),
				mine ? caller.getName() : null, after == null ? null : after.openedAt(),
				after == null ? null : after.id(), limit + 1);
		boolean more = rows.size() > limit;
		List<AnomalyCase> page = more ? rows.subList(0, limit) : rows;
		Views views = new Views();
		String next = more ? new Cursor(page.getLast().snapshot().openedAt(), page.getLast().snapshot().id()).encode()
				: null;
		return new CasePage(page.stream().map(views::view).toList(), next);
	}

	CaseDetail detail(Authentication caller, String reference) {
		AnomalyCase c = load(caller, reference);
		Snapshot s = c.snapshot();
		Views views = new Views();
		List<OccurrenceRow> occurrences = cases.occurrences(s.id());
		LocalDate from = occurrences.stream().map(OccurrenceRow::firstDay).min(Comparator.naturalOrder())
			.orElse(DublinTime.localDate(s.openedAt())).minusDays(CONTEXT_DAYS);
		LocalDate to = occurrences.stream().map(OccurrenceRow::lastDay).max(Comparator.naturalOrder())
			.orElse(DublinTime.localDate(s.openedAt())).plusDays(CONTEXT_DAYS);
		return new CaseDetail(views.view(c),
				occurrences.stream().map(o -> new Occurrence(o.source(), o.firstDay(), o.lastDay(),
						o.firstDay().datesUntil(o.lastDay().plusDays(1)).filter(d -> !o.unassessedDays().contains(d))
							.toList(),
						o.unassessedDays(), o.excessKwh(), o.estCostEur(), o.findingType(), o.detectedAt())).toList(),
				cases.history(s.id()).stream().map(e -> new HistoryEntry(e.kind(), e.from(), e.to(),
						views.person(e.actor()), json.readTree(e.details()), e.at())).toList(),
				cases.comments(s.id()).stream().map(m -> new Comment(m.id(), views.person(m.author()), m.body(), m.at()))
					.toList(),
				consumption.daily(s.buildingId(), from, to), verificationResults.forCase(s.id()));
	}

	// --- Commands ------------------------------------------------------------------------------------

	record ResolveCommand(RootCause rootCause, String rootCauseNote, String actionTaken, Instant resolvedAt) {
	}

	@Transactional
	CaseView acknowledge(Authentication caller, String reference, long version) {
		return change(caller, reference, version, (c, actor) -> c.acknowledge(actor, clock.instant()));
	}

	@Transactional
	CaseView resolve(Authentication caller, String reference, long version, ResolveCommand command) {
		Instant now = clock.instant();
		CaseView view = change(caller, reference, version, (c, actor) -> c.resolve(actor, command.rootCause(),
				command.rootCauseNote(), command.actionTaken(), command.resolvedAt() == null ? now
						: command.resolvedAt(), now));
		Snapshot s = cases.findByReference(reference).orElseThrow().snapshot();
		List<OccurrenceRow> occurrences = cases.occurrences(s.id());
		events.publishEvent(new CaseResolved(s.id(), s.reference(), s.buildingId(), s.meterId(), s.type().name(),
				s.rootCause().name(), s.resolvedAt(),
				occurrences.stream().map(OccurrenceRow::firstDay).min(Comparator.naturalOrder()).orElse(null),
				occurrences.stream().map(OccurrenceRow::lastDay).max(Comparator.naturalOrder()).orElse(null)));
		// VER-01, in this transaction: a resolved case always has its verification scheduled.
		verifications.schedule(new VerificationScheduler.ResolvedCase(s.id(), s.reference(), s.buildingId(),
				s.meterId(), s.type().name(),
				occurrences.stream().map(OccurrenceRow::firstDay).min(Comparator.naturalOrder())
					.orElse(DublinTime.localDate(s.openedAt())),
				s.resolvedAt(), s.assignee()));
		return view;
	}

	/**
	 * CASE-07: the reason also labels the case's anomaly candidates in analysis, as evaluation data and for training
	 * exclusion (ANA-05: a FALSE_POSITIVE's days return to baseline training).
	 */
	@Transactional
	CaseView dismiss(Authentication caller, String reference, long version, DismissReason reason, String note) {
		CaseView view = change(caller, reference, version, (c, actor) -> c.dismiss(actor, reason, note));
		UUID id = cases.findByReference(reference).orElseThrow().snapshot().id();
		labels.label(cases.occurrences(id).stream().filter(o -> o.source().equals("ANOMALY_CANDIDATE"))
			.map(OccurrenceRow::sourceId).toList(), reason.name());
		return view;
	}

	@Transactional
	CaseView close(Authentication caller, String reference, long version) {
		return change(caller, reference, version, (c, actor) -> c.close(actor));
	}

	@Transactional
	CaseView closeUnverified(Authentication caller, String reference, long version, String note) {
		return change(caller, reference, version, (c, actor) -> c.closeUnverified(actor, note));
	}

	/**
	 * Assigns an OPEN case or reassigns one (energy manager). The assignee must be one of the building's facility
	 * managers or an energy manager (docs/case-lifecycle.md, OPEN → ASSIGNED).
	 */
	@Transactional
	CaseView assign(Authentication caller, String reference, long version, String username) {
		StaffMember assignee = staff.byUsername(username == null ? "" : username)
			.orElseThrow(() -> new CaseRuleViolation(CaseRuleViolation.Kind.INVALID_INPUT,
					"No staff member " + username));
		return change(caller, reference, version, (c, actor) -> {
			boolean eligible = assignee.hasRole(CaseOpeningService.ENERGY_MANAGER)
					|| buildings.facilityManagers(c.snapshot().buildingId()).contains(assignee.subject());
			if (!eligible) {
				throw new CaseRuleViolation(CaseRuleViolation.Kind.INVALID_INPUT,
						username + " isn't a facility manager of this building or an energy manager");
			}
			return c.assign(assignee.subject(), actor);
		});
	}

	@Transactional
	Comment comment(Authentication caller, String reference, String body) {
		AnomalyCase c = load(caller, reference);
		if (body == null || body.isBlank() || body.length() > 4000) {
			throw new CaseRuleViolation(CaseRuleViolation.Kind.INVALID_INPUT, "A comment has 1 to 4000 characters");
		}
		var row = cases.addComment(c.snapshot().id(), caller.getName(), body.strip(), clock.instant());
		return new Comment(row.id(), new Views().person(row.author()), row.body(), row.at());
	}

	// --- Internals -----------------------------------------------------------------------------------

	@FunctionalInterface
	private interface Operation {

		CaseChange apply(AnomalyCase c, Actor actor);
	}

	private CaseView change(Authentication caller, String reference, long version, Operation operation) {
		AnomalyCase c = load(caller, reference);
		Snapshot before = c.snapshot();
		if (before.version() != version) {
			throw new StaleCaseException("Case " + reference + " is at version " + before.version() + ", not "
					+ version + "; reload it");
		}
		boolean energyManager = caller.getAuthorities().stream()
			.anyMatch(a -> a.getAuthority().equals("ROLE_" + CaseOpeningService.ENERGY_MANAGER));
		Actor actor = Actor.user(caller.getName(), energyManager, caller.getName().equals(before.assignee()));
		CaseChange change = operation.apply(c, actor);
		Instant now = clock.instant();
		cases.update(c);
		cases.appendEvent(before.id(), change, now);
		Snapshot after = c.snapshot();
		if (change.kind().equals("ASSIGN") || change.kind().equals("REASSIGNED")) {
			events.publishEvent(new CaseAssigned(after.id(), after.reference(), after.buildingId(), after.assignee(),
					before.assignee(), after.severity().name(), now));
		}
		if (!change.kind().equals("REASSIGNED")) {
			events.publishEvent(new CaseStateChanged(after.id(), after.reference(), after.buildingId(), change.kind(),
					before.state().name(), after.state().name(), caller.getName()));
		}
		// The stored version is one higher now; reread so the view (and its ETag) is what was written.
		return new Views().view(cases.find(after.id()).orElseThrow());
	}

	/** The case if the caller may see its building (ADR-0007). */
	private AnomalyCase load(Authentication caller, String reference) {
		AnomalyCase c = cases.findByReference(reference)
			.orElseThrow(() -> new NotFoundException("No case " + reference));
		if (!access.scopeOf(caller).includes(c.snapshot().buildingId())) {
			throw new AccessDeniedException("Not assigned to the building of case " + reference);
		}
		return c;
	}

	/** Per-request lookups of names, cached. */
	private final class Views {

		private final Map<String, Person> people = new HashMap<>();

		private final Map<UUID, String> buildingCodes = new HashMap<>();

		private final OrganisationCalendar organisationCalendar = calendar.current();

		CaseView view(AnomalyCase c) {
			Snapshot s = c.snapshot();
			LocalDate today = DublinTime.localDate(clock.instant());
			return new CaseView(s.reference(), s.type().name(), s.state(), s.severity().name(),
					buildingCodes.computeIfAbsent(s.buildingId(), id -> buildings.building(id).orElseThrow().code()),
					s.meterId() == null ? null : meters.byId(s.meterId()).map(m -> m.mprn().value()).orElse(null),
					person(s.assignee()), s.openedAt(),
					new Sla(s.acknowledgeBy(), s.resolveBy(),
							SlaStatus.of(s.state(), s.acknowledgeBy(), s.resolveBy(), today, organisationCalendar)),
					s.acknowledgedAt(),
					s.rootCause() == null ? null
							: new Resolution(s.rootCause(), s.rootCauseNote(), s.actionTaken(), s.resolvedAt()),
					s.dismissReason() == null ? null : new Dismissal(s.dismissReason(), s.closingNote()),
					s.reopenCount(), s.extensions(), s.unverified(), s.version());
		}

		Person person(String subject) {
			if (subject == null) {
				return null;
			}
			return people.computeIfAbsent(subject, id -> staff.bySubject(id)
				.map(m -> new Person(m.username(), m.displayName())).orElse(new Person(id, null)));
		}
	}

	/** Opaque keyset cursor: the opening time and id of the last case on the page. */
	record Cursor(Instant openedAt, UUID id) {

		String encode() {
			return Base64.getUrlEncoder().withoutPadding()
				.encodeToString((openedAt + "|" + id).getBytes(StandardCharsets.UTF_8));
		}

		static Cursor decode(String value) {
			try {
				String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|");
				return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
			}
			catch (RuntimeException e) {
				throw new IllegalArgumentException("Invalid cursor");
			}
		}
	}
}
