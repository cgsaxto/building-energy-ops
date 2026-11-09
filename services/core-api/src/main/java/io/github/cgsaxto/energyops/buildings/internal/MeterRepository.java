package io.github.cgsaxto.energyops.buildings.internal;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface MeterRepository extends JpaRepository<Meter, UUID> {

	List<Meter> findByMprnIn(Collection<String> mprns);

	List<Meter> findByBuildingIdOrderByMprn(UUID buildingId);

	List<Meter> findByBuildingIdIn(Collection<UUID> buildingIds);

	boolean existsByMprn(String mprn);
}
