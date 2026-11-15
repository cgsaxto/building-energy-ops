package io.github.cgsaxto.energyops.cases.internal;

import java.net.URI;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.DismissReason;
import io.github.cgsaxto.energyops.cases.domain.RootCause;
import io.github.cgsaxto.energyops.cases.internal.CaseService.CaseDetail;
import io.github.cgsaxto.energyops.cases.internal.CaseService.CasePage;
import io.github.cgsaxto.energyops.cases.internal.CaseService.CaseView;
import io.github.cgsaxto.energyops.cases.internal.CaseService.Comment;
import io.github.cgsaxto.energyops.cases.internal.CaseService.ResolveCommand;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cases (CASE-03, CASE-06..08, NFR-07). Every lifecycle action needs {@code If-Match} with the case's ETag (its
 * version): missing → 428, stale → 412. Illegal transitions are 409, actions by the wrong person 403.
 */
@RestController
@RequestMapping("/api/v1/cases")
class CaseController {

	static final String READERS = "hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER', 'VIEWER')";

	static final String ACTORS = "hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER')";

	private final CaseService service;

	CaseController(CaseService service) {
		this.service = service;
	}

	@GetMapping
	@PreAuthorize(READERS)
	@Operation(summary = "Cases the caller may see, newest first; filter by state (repeatable), building or mine")
	CasePage list(@RequestParam(required = false) List<CaseState> state,
			@RequestParam(required = false) String building, @RequestParam(defaultValue = "false") boolean mine,
			@RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit,
			Authentication caller) {
		Set<CaseState> states = state == null || state.isEmpty() ? Set.of() : EnumSet.copyOf(state);
		return service.list(caller, states, building, mine, cursor, limit);
	}

	@GetMapping("/{reference}")
	@PreAuthorize(READERS)
	@Operation(summary = "A case with occurrences, history, comments and daily actual vs expected around it")
	ResponseEntity<CaseDetail> get(@PathVariable String reference, Authentication caller) {
		CaseDetail detail = service.detail(caller, reference);
		return ResponseEntity.ok().eTag(etag(detail.summary().version())).body(detail);
	}

	@PostMapping("/{reference}/acknowledge")
	@PreAuthorize(ACTORS)
	@Operation(summary = "The assignee acknowledges the case: ASSIGNED → INVESTIGATING")
	ResponseEntity<CaseView> acknowledge(@PathVariable String reference,
			@RequestHeader(name = "If-Match", required = false) String ifMatch, Authentication caller) {
		return withEtag(service.acknowledge(caller, reference, version(ifMatch)));
	}

	record Resolve(RootCause rootCause, String rootCauseNote, String actionTaken, Instant resolvedAt) {
	}

	@PostMapping("/{reference}/resolve")
	@PreAuthorize(ACTORS)
	@Operation(summary = "The assignee resolves the case: INVESTIGATING → MONITORING (resolvedAt defaults to now)")
	ResponseEntity<CaseView> resolve(@PathVariable String reference, @RequestBody Resolve body,
			@RequestHeader(name = "If-Match", required = false) String ifMatch, Authentication caller) {
		return withEtag(service.resolve(caller, reference, version(ifMatch),
				new ResolveCommand(body.rootCause(), body.rootCauseNote(), body.actionTaken(), body.resolvedAt())));
	}

	record Dismiss(DismissReason reason, String note) {
	}

	@PostMapping("/{reference}/dismiss")
	@PreAuthorize(ACTORS)
	@Operation(summary = "The assignee or the energy manager dismisses the case, with a reason and a note")
	ResponseEntity<CaseView> dismiss(@PathVariable String reference, @RequestBody Dismiss body,
			@RequestHeader(name = "If-Match", required = false) String ifMatch, Authentication caller) {
		return withEtag(service.dismiss(caller, reference, version(ifMatch), body.reason(), body.note()));
	}

	record Assign(String username) {
	}

	@PostMapping("/{reference}/assign")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Assign an OPEN case, or reassign one")
	ResponseEntity<CaseView> assign(@PathVariable String reference, @RequestBody Assign body,
			@RequestHeader(name = "If-Match", required = false) String ifMatch, Authentication caller) {
		return withEtag(service.assign(caller, reference, version(ifMatch), body.username()));
	}

	@PostMapping("/{reference}/close")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Close a VERIFIED case")
	ResponseEntity<CaseView> close(@PathVariable String reference,
			@RequestHeader(name = "If-Match", required = false) String ifMatch, Authentication caller) {
		return withEtag(service.close(caller, reference, version(ifMatch)));
	}

	record Note(String note) {
	}

	@PostMapping("/{reference}/close-unverified")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Close a MONITORING case as UNVERIFIED after two extensions, with a note")
	ResponseEntity<CaseView> closeUnverified(@PathVariable String reference, @RequestBody Note body,
			@RequestHeader(name = "If-Match", required = false) String ifMatch, Authentication caller) {
		return withEtag(service.closeUnverified(caller, reference, version(ifMatch), body.note()));
	}

	record NewComment(String body) {
	}

	@PostMapping("/{reference}/comments")
	@PreAuthorize(ACTORS)
	@Operation(summary = "Comment on a case (doesn't change it, so no If-Match)")
	ResponseEntity<Comment> comment(@PathVariable String reference, @RequestBody NewComment body,
			Authentication caller) {
		Comment comment = service.comment(caller, reference, body.body());
		return ResponseEntity.created(URI.create("/api/v1/cases/" + reference)).body(comment);
	}

	private static ResponseEntity<CaseView> withEtag(CaseView view) {
		return ResponseEntity.ok().eTag(etag(view.version())).body(view);
	}

	static String etag(long version) {
		return "\"" + version + "\"";
	}

	/** {@code "3"} or {@code W/"3"}; a missing header is 428, an unreadable one can't match (412). */
	static long version(String ifMatch) {
		if (ifMatch == null || ifMatch.isBlank()) {
			throw new PreconditionRequiredException();
		}
		String tag = ifMatch.strip();
		if (tag.startsWith("W/")) {
			tag = tag.substring(2);
		}
		try {
			return Long.parseLong(tag.replace("\"", ""));
		}
		catch (NumberFormatException e) {
			throw new StaleCaseException("If-Match " + ifMatch + " isn't a version of this case");
		}
	}

	static class PreconditionRequiredException extends RuntimeException {

		private static final long serialVersionUID = 1L;

		PreconditionRequiredException() {
			super("If-Match with the case's ETag is required");
		}
	}
}
