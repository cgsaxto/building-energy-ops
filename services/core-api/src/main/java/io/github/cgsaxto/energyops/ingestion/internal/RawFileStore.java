package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.Instant;
import java.util.List;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.S3Object;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Meter files in S3: the drop folder, the raw archive and the failed folder (ADR-0009). */
@Component
class RawFileStore {

	private final S3Client s3;

	private final String bucket;

	RawFileStore(S3Client s3, @Value("${energyops.storage.bucket}") String bucket) {
		this.s3 = s3;
		this.bucket = bucket;
	}

	record StoredObject(String key, long size, Instant lastModified) {
	}

	void put(String key, byte[] content) {
		s3.putObject(r -> r.bucket(bucket).key(key).contentType("text/csv"), RequestBody.fromBytes(content));
	}

	byte[] get(String key) {
		return s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asByteArray();
	}

	void copy(String fromKey, String toKey) {
		s3.copyObject(r -> r.sourceBucket(bucket).sourceKey(fromKey).destinationBucket(bucket).destinationKey(toKey));
	}

	void delete(String key) {
		s3.deleteObject(r -> r.bucket(bucket).key(key));
	}

	/** Objects directly under {@code prefix}; sub-folders such as {@code failed/} are not descended into. */
	List<StoredObject> listTopLevel(String prefix) {
		return s3.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).delimiter("/").build())
			.contents().stream()
			.filter(o -> !o.key().endsWith("/"))
			.map(RawFileStore::toStored)
			.toList();
	}

	private static StoredObject toStored(S3Object o) {
		return new StoredObject(o.key(), o.size(), o.lastModified());
	}
}
