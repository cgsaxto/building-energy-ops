package io.github.cgsaxto.energyops;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The application starts against real PostgreSQL 17, Flyway migrates as the owner role, and the
 * runtime role has DML but no DDL rights (ADR-0008).
 */
class ApplicationStartupIT extends IntegrationTestSupport {

	@Autowired
	JdbcClient jdbc;

	@Test
	void healthIsUpWithoutAuthenticationOnTheManagementPortOnly() {
		HttpResponse<String> response = getManagement("/actuator/health");

		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode body = JSON.readTree(response.body());
		assertThat(body.get("status").asString()).isEqualTo("UP");
		assertThat(get("/actuator/health", null).statusCode()).isEqualTo(404); // not on the API's port
	}

	@Test
	void flywayCreatedTheOutboxTableOwnedBySchemaOwner() {
		String owner = jdbc.sql("""
				SELECT tableowner FROM pg_tables
				WHERE schemaname = 'energyops' AND tablename = 'event_publication'
				""").query(String.class).single();

		assertThat(owner).isEqualTo("energyops_owner");
	}

	@Test
	void runtimeConnectionUsesLeastPrivilegeRole() {
		assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("energyops_app");
		assertThat(jdbc.sql("SELECT rolsuper FROM pg_roles WHERE rolname = current_user").query(Boolean.class).single())
			.isFalse();
	}

	@Test
	void runtimeRoleCanWriteDataButCannotChangeSchema() {
		assertThat(jdbc.sql("""
				SELECT has_table_privilege('energyops.event_publication', 'INSERT')
				   AND has_table_privilege('energyops.event_publication', 'DELETE')
				""").query(Boolean.class).single()).isTrue();

		assertThatThrownBy(() -> jdbc.sql("CREATE TABLE energyops.should_fail (id int)").update())
			.rootCause().hasMessageContaining("permission denied for schema energyops");
		assertThatThrownBy(() -> jdbc.sql("ALTER TABLE energyops.event_publication ADD COLUMN x int").update())
			.rootCause().hasMessageContaining("must be owner of table event_publication");
	}

	@Test
	void openApiDocumentIsPublished() {
		HttpResponse<String> response = get("/v3/api-docs", null);

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JSON.readTree(response.body()).at("/paths").has("/api/v1/me")).isTrue();
	}
}
