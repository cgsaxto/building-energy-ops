package io.github.cgsaxto.energyops.analysis.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The shared contracts (contracts/analysis, copied to test resources) as seen from Java (ADR-0021). */
final class Contracts {

	static final JsonMapper JSON = JsonMapper.builder().build();

	private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

	private Contracts() {
	}

	static JsonNode load(String name) {
		try (InputStream in = Contracts.class.getResourceAsStream("/contracts/analysis/" + name)) {
			if (in == null) {
				throw new IllegalStateException("missing contract " + name);
			}
			return JSON.readTree(in);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Validation errors, with {@code format} asserted (uuid, date), as Python's FormatChecker does. */
	static List<Error> validate(JsonNode document, String schemaName) {
		Schema schema = REGISTRY.getSchema(load(schemaName).toString());
		return schema.validate(document, context -> context.executionConfig(c -> c.formatAssertionsEnabled(true)));
	}

	static List<String> extractColumns() {
		return load("extract-columns.json").get("columns").valueStream().map(c -> c.get("name").asString()).toList();
	}
}
