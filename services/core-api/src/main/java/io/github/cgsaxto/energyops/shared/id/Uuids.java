package io.github.cgsaxto.energyops.shared.id;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;

/** Time-ordered UUIDv7 (RFC 9562) primary keys: index-friendly and sortable by creation time. */
public final class Uuids {

	private static final SecureRandom RANDOM = new SecureRandom();

	private Uuids() {
	}

	public static UUID v7() {
		return v7(Clock.systemUTC());
	}

	static UUID v7(Clock clock) {
		long millis = clock.millis();
		long randA = RANDOM.nextInt(1 << 12);
		long randB = RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL;
		long msb = (millis << 16) | (0x7L << 12) | randA;   // 48-bit timestamp, version 7, 12 random bits
		long lsb = randB | 0x8000_0000_0000_0000L;          // variant 0b10, 62 random bits
		return new UUID(msb, lsb);
	}
}
