package io.github.cgsaxto.energyops.buildings;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;

import static org.assertj.core.api.Assertions.assertThat;

/** Building and meter configuration (BLD-01, BLD-02) with role checks and Problem Details; scoping: BuildingAccessIT. */
class BuildingsIT extends IntegrationTestSupport {

	@Test
	void energyManagerSeesTheDemoBuildingsWithTheirMeters() {
		HttpResponse<String> response = get("/api/v1/buildings", userToken("energy.manager"));

		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode buildings = JSON.readTree(response.body());
		assertThat(buildings.valueStream().map(b -> b.get("code").asString())).contains("CRK-01", "DUB-01", "GWY-01");
		JsonNode cork = buildings.valueStream().filter(b -> b.get("code").asString().equals("CRK-01")).findFirst().orElseThrow();
		assertThat(cork.get("stationId").asString()).isEqualTo("cork-airport");
		assertThat(cork.get("meters").valueStream().map(m -> m.get("mprn").asString())).containsExactly("10000000201");
		assertThat(cork.get("facilityManagers").valueStream().map(JsonNode::asString)).containsExactly("fm.cork");
	}

	@Test
	void viewerReadsEveryBuildingAndAFacilityManagerOnlyTheirOwn() {
		assertThat(get("/api/v1/buildings/CRK-01", userToken("viewer")).statusCode()).isEqualTo(200);
		assertThat(get("/api/v1/buildings/CRK-01", userToken("fm.cork")).statusCode()).isEqualTo(200);
		assertThat(get("/api/v1/buildings/DUB-01", userToken("fm.cork")).statusCode()).isEqualTo(403);
	}

	@Test
	void duplicateMprnIsAConflictWithProblemDetails() {
		HttpResponse<String> response = postJson("/api/v1/buildings/GWY-01/meters", userToken("energy.manager"),
				"{\"mprn\":\"10000000201\"}");

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(JSON.readTree(response.body()).get("detail").asString()).contains("already registered");
	}

	@Test
	void invalidInputIsRejected() {
		assertThat(postJson("/api/v1/buildings/GWY-01/meters", userToken("energy.manager"), "{\"mprn\":\"123\"}")
			.statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/buildings/XXX-99", userToken("energy.manager")).statusCode()).isEqualTo(404);
		assertThat(postJson("/api/v1/buildings", userToken("viewer"),
				"{\"code\":\"LIM-01\",\"name\":\"x\",\"latitude\":52.6,\"longitude\":-8.6,\"stationId\":\"athenry\"}")
			.statusCode()).isEqualTo(403);
	}

	@Test
	void energyManagerCanRegisterABuilding() {
		HttpResponse<String> response = postJson("/api/v1/buildings", userToken("energy.manager"),
				"{\"code\":\"LIM-01\",\"name\":\"Limerick test\",\"latitude\":52.66,\"longitude\":-8.63,\"stationId\":\"athenry\"}");

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Location")).hasValue("/api/v1/buildings/LIM-01");
	}
}
