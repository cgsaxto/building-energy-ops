package io.github.cgsaxto.energyops;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies {@code infra/compose/postgres/01-roles.sh} when executed by a non-superuser RDS-like master user on
 * PostgreSQL 17 ({@code NOSUPERUSER CREATEROLE CREATEDB}): temporary INHERIT/SET grants work and are revoked
 * afterwards, re-running is idempotent, the runtime app role gets DML without DDL, and Keycloak gets its own
 * isolated database and role.
 */
@Testcontainers
class RdsDatabaseInitIT {

	static final String MASTER_USER = "rds_master";

	static final String MASTER_PASSWORD = "rds_master_test_pw";

	static final String OWNER_PASSWORD = "owner_rds_test_pw";

	static final String APP_PASSWORD = "app_rds_test_pw";

	static final String KEYCLOAK_PASSWORD = "kc_rds_test_pw";

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
		.withDatabaseName("postgres")
		.withUsername("postgres")
		.withPassword("postgres")
		.withCopyFileToContainer(MountableFile.forClasspathResource("compose/postgres/01-roles.sh", 0755),
				"/tmp/01-roles.sh");

	@Test
	void initScriptWorksForNonSuperuserRdsMasterIsIdempotentAndIsolatesKeycloakDb() throws Exception {
		// Set up an RDS-like non-superuser master role that owns the initial energyops database.
		try (Connection superConn = connect("postgres", "postgres", "postgres");
				Statement st = superConn.createStatement()) {
			st.execute("CREATE ROLE " + MASTER_USER + " LOGIN NOSUPERUSER CREATEROLE CREATEDB INHERIT PASSWORD '"
					+ MASTER_PASSWORD + "'");
			st.execute("CREATE DATABASE energyops OWNER " + MASTER_USER);
		}

		// Run 01-roles.sh twice as the non-superuser master user to verify both first-run and idempotency.
		for (int run = 1; run <= 2; run++) {
			ExecResult res = POSTGRES.execInContainer("env",
					"PGHOST=127.0.0.1",
					"PGPORT=5432",
					"PGUSER=" + MASTER_USER,
					"PGPASSWORD=" + MASTER_PASSWORD,
					"PGDATABASE=energyops",
					"ENERGYOPS_OWNER_PASSWORD=" + OWNER_PASSWORD,
					"ENERGYOPS_APP_PASSWORD=" + APP_PASSWORD,
					"KEYCLOAK_DB_PASSWORD=" + KEYCLOAK_PASSWORD,
					"/tmp/01-roles.sh");
			assertThat(res.getExitCode())
				.as("run %d stdout=%s stderr=%s", run, res.getStdout(), res.getStderr())
				.isZero();
		}

		// Master user is non-superuser and cannot SET ROLE to energyops_owner or keycloak after init finishes.
		try (Connection masterConn = connect("energyops", MASTER_USER, MASTER_PASSWORD);
				Statement st = masterConn.createStatement()) {
			assertThat(scalarBoolean(st, "SELECT rolsuper FROM pg_roles WHERE rolname = current_user")).isFalse();
			assertThat(scalarBoolean(st, "SELECT has_schema_privilege(current_user, 'energyops', 'CREATE')")).isFalse();
			assertThatThrownBy(() -> st.execute("SET ROLE energyops_owner"))
				.isInstanceOf(SQLException.class)
				.hasMessageContaining("permission denied");
			assertThatThrownBy(() -> st.execute("SET ROLE keycloak"))
				.isInstanceOf(SQLException.class)
				.hasMessageContaining("permission denied");
		}

		// energyops_owner owns the energyops schema and creates tables + sequences (Flyway).
		try (Connection ownerConn = connect("energyops", "energyops_owner", OWNER_PASSWORD);
				Statement st = ownerConn.createStatement()) {
			assertThat(scalarString(st, "SHOW search_path")).isEqualTo("energyops");
			st.execute("CREATE TABLE probe (id serial PRIMARY KEY, note text NOT NULL)");
		}

		// energyops_app has DML on tables/sequences created by energyops_owner, no DDL, and no access to keycloak DB.
		try (Connection appConn = connect("energyops", "energyops_app", APP_PASSWORD);
				Statement st = appConn.createStatement()) {
			assertThat(scalarString(st, "SHOW search_path")).isEqualTo("energyops");
			st.execute("INSERT INTO probe (note) VALUES ('ok')");
			assertThat(scalarString(st, "SELECT note FROM probe")).isEqualTo("ok");
			assertThatThrownBy(() -> st.execute("CREATE TABLE nope (id int)"))
				.isInstanceOf(SQLException.class)
				.hasMessageContaining("permission denied");
		}
		assertThatThrownBy(() -> connect("keycloak", "energyops_app", APP_PASSWORD))
			.isInstanceOf(SQLException.class)
			.hasMessageContaining("permission denied for database");

		// keycloak owns the keycloak database, can create tables there, and cannot connect to energyops DB.
		try (Connection kcConn = connect("keycloak", "keycloak", KEYCLOAK_PASSWORD);
				Statement st = kcConn.createStatement()) {
			st.execute("CREATE TABLE kc_probe (id int PRIMARY KEY)");
			st.execute("INSERT INTO kc_probe VALUES (1)");
			assertThat(scalarString(st, "SELECT id::text FROM kc_probe")).isEqualTo("1");
		}
		assertThatThrownBy(() -> connect("energyops", "keycloak", KEYCLOAK_PASSWORD))
			.isInstanceOf(SQLException.class)
			.hasMessageContaining("permission denied for database");

		// Clean up the ad-hoc probe table so the energyops schema is empty before Flyway runs.
		try (Connection ownerConn = connect("energyops", "energyops_owner", OWNER_PASSWORD);
				Statement st = ownerConn.createStatement()) {
			st.execute("DROP TABLE probe");
		}

		// AWS Flyway migration + demo + demo-aws overrides the 5 seeded staff emails to SES simulator addresses.
		String jdbcUrl = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
				+ "/energyops?currentSchema=energyops";
		Flyway.configure()
			.dataSource(jdbcUrl, "energyops_owner", OWNER_PASSWORD)
			.schemas("energyops")
			.defaultSchema("energyops")
			.createSchemas(false)
			.locations("classpath:db/migration", "classpath:db/demo", "classpath:db/demo-aws")
			.load()
			.migrate();

		try (Connection appConn = connect("energyops", "energyops_app", APP_PASSWORD);
				Statement st = appConn.createStatement();
				ResultSet rs = st.executeQuery("SELECT username, email FROM staff_member ORDER BY username")) {
			Map<String, String> emails = new LinkedHashMap<>();
			while (rs.next()) {
				emails.put(rs.getString(1), rs.getString(2));
			}
			assertThat(emails).containsOnly(
					Map.entry("energy.manager", "success+energy.manager@simulator.amazonses.com"),
					Map.entry("fm.cork", "success+fm.cork@simulator.amazonses.com"),
					Map.entry("fm.dublin", "success+fm.dublin@simulator.amazonses.com"),
					Map.entry("fm.galway", "success+fm.galway@simulator.amazonses.com"),
					Map.entry("viewer", "success+viewer@simulator.amazonses.com"));
		}
	}

	private static Connection connect(String db, String user, String password) throws SQLException {
		String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + db;
		return DriverManager.getConnection(url, user, password);
	}

	private static boolean scalarBoolean(Statement st, String sql) throws SQLException {
		try (ResultSet rs = st.executeQuery(sql)) {
			assertThat(rs.next()).isTrue();
			return rs.getBoolean(1);
		}
	}

	private static String scalarString(Statement st, String sql) throws SQLException {
		try (ResultSet rs = st.executeQuery(sql)) {
			assertThat(rs.next()).isTrue();
			return rs.getString(1);
		}
	}
}
