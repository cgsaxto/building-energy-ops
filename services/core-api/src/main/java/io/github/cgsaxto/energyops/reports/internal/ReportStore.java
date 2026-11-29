package io.github.cgsaxto.energyops.reports.internal;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Report PDFs in S3 under {@code reports/} (ADR-0024), with their SHA-256 as object metadata too. Nothing is
 * deleted or overwritten with other content: keys end in the file's SHA-256.
 */
@Component
class ReportStore {

	private final S3Client s3;

	private final String bucket;

	ReportStore(S3Client s3, @Value("${energyops.storage.bucket}") String bucket) {
		this.s3 = s3;
		this.bucket = bucket;
	}

	void put(String key, byte[] pdf, String sha256) {
		s3.putObject(r -> r.bucket(bucket).key(key).contentType("application/pdf").metadata(Map.of("sha256", sha256)),
				RequestBody.fromBytes(pdf));
	}

	byte[] get(String key) {
		return s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asByteArray();
	}
}
