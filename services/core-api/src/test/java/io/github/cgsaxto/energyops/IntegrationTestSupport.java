package io.github.cgsaxto.energyops;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base class for integration tests: starts the real dependencies once per JVM (singleton containers)
 * using the same configuration files as Docker Compose (Postgres roles script, Keycloak realm,
 * ElasticMQ queues), so tests and local development can't drift apart.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTestSupport {

	static final String OWNER_PASSWORD = "owner_test";
	static final String APP_PASSWORD = "app_test";
	static final String KEYCLOAK_DB_PASSWORD = "keycloak_test";
	protected static final String BUCKET = "energyops";

	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
		.withDatabaseName("energyops")
		.withEnv("ENERGYOPS_OWNER_PASSWORD", OWNER_PASSWORD)
		.withEnv("ENERGYOPS_APP_PASSWORD", APP_PASSWORD)
		.withEnv("KEYCLOAK_DB_PASSWORD", KEYCLOAK_DB_PASSWORD)
		.withCopyFileToContainer(MountableFile.forClasspathResource("compose/postgres/01-roles.sh", 0755),
				"/docker-entrypoint-initdb.d/01-roles.sh");

	static final KeycloakContainer KEYCLOAK = new KeycloakContainer("quay.io/keycloak/keycloak:26.8.2")
		.withRealmImportFile("compose/keycloak/realm-energyops.json");

	static final GenericContainer<?> SQS = new GenericContainer<>("softwaremill/elasticmq-native:1.7.1")
		.withExposedPorts(9324)
		.withCopyFileToContainer(MountableFile.forClasspathResource("compose/sqs/elasticmq.conf"), "/opt/elasticmq.conf")
		.waitingFor(Wait.forLogMessage(".*Creating queue CreateQueueData\\(analysis-results,.*", 1));

	/** Catches notification emails; tests read them through its REST API (port 8025). */
	protected static final GenericContainer<?> MAILPIT = new GenericContainer<>("axllent/mailpit:v1.33.1")
		.withExposedPorts(1025, 8025)
		.waitingFor(Wait.forHttp("/api/v1/info").forPort(8025));

	static final GenericContainer<?> S3 = new GenericContainer<>("adobe/s3mock:5.2.3")
		.withExposedPorts(9090)
		.withEnv("COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS", BUCKET)
		.waitingFor(Wait.forHttp("/").forPort(9090));

	static {
		POSTGRES.start();
		KEYCLOAK.start();
		SQS.start();
		S3.start();
		MAILPIT.start();
	}

	static final HttpClient HTTP = HttpClient.newHttpClient();

	protected static final JsonMapper JSON = JsonMapper.builder().build();

	@LocalServerPort
	protected int port;

	/** Actuator's own port (management.server.port), random in tests. */
	@Value("${local.management.port}")
	protected int managementPort;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		String jdbcUrl = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=energyops";
		registry.add("spring.datasource.url", () -> jdbcUrl);
		registry.add("spring.datasource.username", () -> "energyops_app");
		registry.add("spring.datasource.password", () -> APP_PASSWORD);
		registry.add("spring.flyway.user", () -> "energyops_owner");
		registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
		registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
		registry.add("energyops.scheduling.enabled", () -> "false"); // tests drive the import worker directly
		registry.add("management.server.port", () -> "0");
		// Short visibility so redelivery scenarios (ADR-0005) take seconds, not a minute.
		registry.add("energyops.analysis.pipeline.result-visibility-seconds", () -> "2");

		String realm = KEYCLOAK.getAuthServerUrl() + "/realms/energyops";
		registry.add("energyops.security.issuer", () -> realm);
		registry.add("energyops.security.jwk-set-uri", () -> realm + "/protocol/openid-connect/certs");

		registry.add("spring.cloud.aws.credentials.access-key", () -> "test");
		registry.add("spring.cloud.aws.credentials.secret-key", () -> "test");
		registry.add("spring.cloud.aws.sqs.endpoint", () -> "http://" + SQS.getHost() + ":" + SQS.getMappedPort(9324));
		registry.add("spring.cloud.aws.s3.endpoint", () -> "http://" + S3.getHost() + ":" + S3.getMappedPort(9090));
		registry.add("spring.cloud.aws.s3.path-style-access-enabled", () -> "true");

		registry.add("spring.mail.host", MAILPIT::getHost);
		registry.add("spring.mail.port", () -> MAILPIT.getMappedPort(1025));
		registry.add("energyops.notification.case-link", () -> "http://localhost/api/v1/cases/{reference}");
	}

	/** Mailpit's REST API, e.g. {@code /api/v1/messages}. */
	protected static String mailpitUrl(String path) {
		return "http://" + MAILPIT.getHost() + ":" + MAILPIT.getMappedPort(8025) + path;
	}

	/** Password grant for a demo user via the dev console client. */
	protected static String userToken(String username) {
		return token(Map.of("grant_type", "password", "client_id", "energyops-console",
				"username", username, "password", "demo"));
	}

	/** Client-credentials grant for the machine uploader, optionally requesting a scope. */
	protected static String ingestionToken(String scope) {
		Map<String, String> form = new java.util.HashMap<>(Map.of("grant_type", "client_credentials",
				"client_id", "meter-ingestion", "client_secret", "meter-ingestion-dev-secret"));
		if (scope != null) {
			form.put("scope", scope);
		}
		return token(form);
	}

	protected static String token(Map<String, String> form) {
		String body = form.entrySet().stream()
			.map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
			.collect(Collectors.joining("&"));
		HttpRequest request = HttpRequest.newBuilder(
				URI.create(KEYCLOAK.getAuthServerUrl() + "/realms/energyops/protocol/openid-connect/token"))
			.header("Content-Type", "application/x-www-form-urlencoded")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		JsonNode response = JSON.readTree(send(request).body());
		if (!response.has("access_token")) {
			throw new IllegalStateException("No token from Keycloak: " + response);
		}
		return response.get("access_token").asString();
	}

	protected HttpResponse<String> get(String path, String bearerToken) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
		if (bearerToken != null) {
			request.header("Authorization", "Bearer " + bearerToken);
		}
		return send(request.build());
	}

	/** GET on the management port, where health and metrics are served (no token). */
	protected HttpResponse<String> getManagement(String path) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).GET().build());
	}

	protected HttpResponse<String> postJson(String path, String bearerToken, String json) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + bearerToken)
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json)).build());
	}

	protected HttpResponse<String> postEmpty(String path, String bearerToken) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + bearerToken)
			.POST(HttpRequest.BodyPublishers.noBody()).build());
	}

	/** multipart/form-data with one file part and optional text fields. */
	protected HttpResponse<String> upload(String path, String bearerToken, String filename, String content,
			Map<String, String> fields) {
		String boundary = "----energyops" + System.nanoTime();
		StringBuilder body = new StringBuilder();
		fields.forEach((name, value) -> body.append("--").append(boundary).append("\r\n")
			.append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
			.append(value).append("\r\n"));
		body.append("--").append(boundary).append("\r\n")
			.append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(filename).append("\"\r\n")
			.append("Content-Type: text/csv\r\n\r\n").append(content).append("\r\n")
			.append("--").append(boundary).append("--\r\n");
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + bearerToken)
			.header("Content-Type", "multipart/form-data; boundary=" + boundary)
			.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build());
	}

	protected static HttpResponse<String> send(HttpRequest request) {
		try {
			return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
