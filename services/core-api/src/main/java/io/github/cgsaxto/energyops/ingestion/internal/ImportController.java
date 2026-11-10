package io.github.cgsaxto.energyops.ingestion.internal;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.shared.error.NotFoundException;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Meter file import (ING-02, ING-07). Upload is open to the energy manager and the ingestion client. */
@RestController
@RequestMapping("/api/v1/imports")
class ImportController {

	private static final String UPLOADERS = "hasRole('ENERGY_MANAGER') or hasAuthority('SCOPE_readings:write')";

	private final ImportService service;

	private final ImportBatchRepository batches;

	ImportController(ImportService service, ImportBatchRepository batches) {
		this.service = service;
		this.batches = batches;
	}

	@PostMapping(consumes = "multipart/form-data")
	@PreAuthorize(UPLOADERS)
	@Operation(summary = "Upload a meter file (HDF or generic CSV)",
			description = "202 with a new RECEIVED batch, or 200 with the latest successful batch of this exact file "
					+ "if it is a resend. `sourceAsOf` (ISO-8601 instant) is the source version of the data; it "
					+ "defaults to the receive time. Re-sending identical bytes is only a new import when "
					+ "`sourceAsOf` is given and newer than the last successful import of them (ADR-0020).")
	ResponseEntity<ImportBatchView> upload(@RequestParam("file") MultipartFile file,
			@RequestParam(name = "sourceAsOf", required = false) Instant sourceAsOf, Authentication caller)
			throws IOException {
		ImportService.Submission submission = service.submitUpload(file.getOriginalFilename(), file.getBytes(),
				sourceAsOf, caller.getName());
		ImportBatchView batch = submission.batch();
		if (submission.alreadyImported()) {
			return ResponseEntity.ok(batch);
		}
		return ResponseEntity.status(HttpStatus.ACCEPTED).location(URI.create("/api/v1/imports/" + batch.id())).body(batch);
	}

	@GetMapping("/{id}")
	@PreAuthorize(UPLOADERS)
	@Operation(summary = "Batch status and import report, including rejected lines")
	ImportBatchView get(@PathVariable UUID id) {
		return batches.find(id).orElseThrow(() -> new NotFoundException("No import batch " + id));
	}

	@GetMapping
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Latest batches, newest first")
	List<ImportBatchView> latest(@RequestParam(name = "limit", defaultValue = "50") int limit) {
		return batches.latest(Math.clamp(limit, 1, 200));
	}

	@PostMapping("/scan")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Scan the S3 drop folder now (normally done daily at 06:00 Europe/Dublin)")
	Map<String, Integer> scan() {
		return Map.of("queued", service.scanDropFolder());
	}
}
