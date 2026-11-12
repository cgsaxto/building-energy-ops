package io.github.cgsaxto.energyops.analysis.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.stereotype.Component;

/**
 * Validates documents against contracts/analysis (packaged into the jar) with {@code format} asserted, so a
 * malformed UUID or date fails here as it does in Python (ADR-0021). Results come from another service and are
 * untrusted input (threat model T3).
 */
@Component
class ContractValidator {

	private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

	private final JsonMapper json;

	private final Map<String, Schema> schemas = new ConcurrentHashMap<>();

	ContractValidator(JsonMapper json) {
		this.json = json;
	}

	List<Error> errors(JsonNode document, String schemaName) {
		return schema(schemaName).validate(document,
				context -> context.executionConfig(config -> config.formatAssertionsEnabled(true)));
	}

	void require(JsonNode document, String schemaName) {
		List<Error> errors = errors(document, schemaName);
		if (!errors.isEmpty()) {
			throw new InvalidAnalysisResultException(schemaName + ": " + errors.stream()
				.limit(5).map(e -> e.getInstanceLocation() + " " + e.getMessage()).toList());
		}
	}

	private Schema schema(String name) {
		return schemas.computeIfAbsent(name, n -> {
			try (InputStream in = ContractValidator.class.getResourceAsStream("/contracts/analysis/" + n)) {
				if (in == null) {
					throw new IllegalStateException("contract not packaged: " + n);
				}
				return REGISTRY.getSchema(json.readTree(in).toString());
			}
			catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		});
	}
}
