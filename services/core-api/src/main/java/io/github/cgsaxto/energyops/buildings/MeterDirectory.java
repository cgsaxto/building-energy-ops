package io.github.cgsaxto.energyops.buildings;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Published API of the buildings module: resolve meters by MPRN (used by ingestion). */
public interface MeterDirectory {

	/** Known meters among the given MPRNs; unknown ones are simply absent from the result. */
	Map<Mprn, MeterRef> findByMprns(Collection<Mprn> mprns);

	java.util.Optional<MeterRef> byId(UUID meterId);

	record MeterRef(UUID meterId, UUID buildingId, String buildingCode, Mprn mprn) {
	}
}
