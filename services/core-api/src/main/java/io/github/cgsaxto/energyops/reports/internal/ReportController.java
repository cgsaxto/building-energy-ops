package io.github.cgsaxto.energyops.reports.internal;

import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.buildings.BuildingAccess;
import io.github.cgsaxto.energyops.cases.CaseRecords;
import io.github.cgsaxto.energyops.cases.CaseRecords.CaseRecord;
import io.github.cgsaxto.energyops.reports.internal.ReportService.ReportIntegrityException;
import io.github.cgsaxto.energyops.reports.internal.ReportService.StoredReport;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * A case's verification reports (VER-07): the list, and each PDF as stored when its verification completed. Same
 * readers and building scope as the case itself (ADR-0007).
 */
@RestController
class ReportController {

	static final String READERS = "hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER', 'VIEWER')";

	private final ReportService reports;

	private final CaseRecords cases;

	private final BuildingAccess access;

	ReportController(ReportService reports, CaseRecords cases, BuildingAccess access) {
		this.reports = reports;
		this.cases = cases;
		this.access = access;
	}

	record ReportView(UUID verificationId, Instant generatedAt, String sha256, int sizeBytes, String href) {
	}

	@GetMapping("/api/v1/cases/{reference}/reports")
	@PreAuthorize(READERS)
	@Operation(summary = "The case's verification reports, newest first")
	List<ReportView> list(@PathVariable String reference, Authentication caller) {
		CaseRecord c = visible(reference, caller);
		return reports.forCase(c.id()).stream()
			.map(r -> new ReportView(r.verificationId(), r.generatedAt(), r.sha256(), r.sizeBytes(),
					"/api/v1/cases/" + c.reference() + "/reports/" + r.verificationId()))
			.toList();
	}

	@GetMapping(path = "/api/v1/cases/{reference}/reports/{verificationId}", produces = MediaType.APPLICATION_PDF_VALUE)
	@PreAuthorize(READERS)
	@Operation(summary = "A verification report as stored, checked against its SHA-256 (also in Repr-Digest)")
	ResponseEntity<byte[]> download(@PathVariable String reference, @PathVariable UUID verificationId,
			Authentication caller) {
		CaseRecord c = visible(reference, caller);
		StoredReport report = reports.find(verificationId)
			.filter(r -> r.caseId().equals(c.id()))
			.orElseThrow(() -> new NotFoundException("No report for verification " + verificationId + " of case "
					+ reference + " (yet)"));
		byte[] pdf = reports.read(report);
		String digest = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(report.sha256()));
		return ResponseEntity.ok()
			.contentType(MediaType.APPLICATION_PDF)
			.eTag("\"" + report.sha256() + "\"")
			.header("Repr-Digest", "sha-256=:" + digest + ":")
			.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
				.filename(c.reference() + "-verification-" + report.generatedAt().toString().substring(0, 10) + ".pdf")
				.build()
				.toString())
			.body(pdf);
	}

	@ExceptionHandler(ReportIntegrityException.class)
	ProblemDetail integrity(ReportIntegrityException e) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
		problem.setTitle("Report failed its integrity check");
		return problem;
	}

	private CaseRecord visible(String reference, Authentication caller) {
		CaseRecord c = cases.findByReference(reference)
			.orElseThrow(() -> new NotFoundException("No case " + reference));
		if (!access.scopeOf(caller).includes(c.buildingId())) {
			throw new AccessDeniedException("Not assigned to the building of case " + reference);
		}
		return c;
	}
}
