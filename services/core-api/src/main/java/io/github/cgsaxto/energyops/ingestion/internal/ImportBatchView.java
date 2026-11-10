package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.cgsaxto.energyops.ingestion.domain.Rejection;

/** API representation of an import batch and its report (ING-07). */
record ImportBatchView(UUID id, long batchSeq, String source, String originalFilename, String fileSha256,
		long sizeBytes, String status, String format, Instant sourceAsOf, boolean sourceAsOfExplicit,
		Instant receivedAt, Instant finishedAt,
		int attempts, UUID duplicateOf, String failureReason, Map<String, Integer> rows,
		Map<String, Long> rejectionsByReason, List<Rejection> rejections) {

	ImportBatchView withoutRejectionDetails() {
		return new ImportBatchView(id, batchSeq, source, originalFilename, fileSha256, sizeBytes, status, format,
				sourceAsOf, sourceAsOfExplicit, receivedAt, finishedAt, attempts, duplicateOf, failureReason, rows,
				rejectionsByReason, null);
	}
}
