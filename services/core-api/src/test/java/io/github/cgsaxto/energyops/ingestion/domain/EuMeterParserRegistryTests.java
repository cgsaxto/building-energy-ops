package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.StringReader;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import static io.github.cgsaxto.energyops.ingestion.domain.CupsTests.validCups;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EuMeterParserRegistryTests {

	private final EuMeterParserRegistry registry = EuMeterParserRegistry.withDefaults();

	@Test
	void dispatchesIrishEsbHdfGenericAndSpainDatadisSideBySide() throws IOException {
		String irishHdf = """
				MPRN,Meter Serial Number,Read Value,Read Type,Read Date and End Time
				10000000201,SIM-CRK-1,0.500,Active Import Interval (kWh),05-01-2026 10:30
				""";
		EuParseResult ieResult = registry.parse(new StringReader(irishHdf));
		assertThat(ieResult.formatCode()).isEqualTo(EsbHdfAdapterParser.FORMAT_CODE);
		assertThat(ieResult.readings()).singleElement().satisfies(r -> {
			assertThat(r.countryCode()).isEqualTo("IE");
			assertThat(r.meterPointId()).isEqualTo("10000000201");
			assertThat(r.intervalStart()).isEqualTo(Instant.parse("2026-01-05T10:00:00Z"));
			assertThat(r.kwh()).isEqualByComparingTo("0.500");
		});

		String genericCsv = """
				mprn,interval_start,kwh,quality
				10000000201,2026-01-05T10:30:00Z,1.25,ACTUAL
				""";
		EuParseResult genResult = registry.parse(new StringReader(genericCsv));
		assertThat(genResult.formatCode()).isEqualTo("GENERIC");
		assertThat(genResult.readings()).hasSize(1);

		String spainCups = validCups("0021000000000001", "0F");
		String spainDatadis = """
				CUPS;Fecha;Hora;Consumo_kWh;Metodo_obtencion
				%s;2026/01/05;12:00;1,750;Real
				""".formatted(spainCups);
		EuParseResult esResult = registry.parse(new StringReader(spainDatadis));
		assertThat(esResult.formatCode()).isEqualTo(DatadisCupsCsvParser.FORMAT_CODE);
		assertThat(esResult.marketZone()).isEqualTo(DatadisCupsCsvParser.MADRID_ZONE);
		assertThat(esResult.readings()).singleElement().satisfies(r -> {
			assertThat(r.countryCode()).isEqualTo("ES");
			assertThat(r.meterPointId()).isEqualTo(spainCups);
			assertThat(r.intervalStart()).isEqualTo(Instant.parse("2026-01-05T10:00:00Z"));
			assertThat(r.kwh()).isEqualByComparingTo("1.750");
			assertThat(r.quality()).isEqualTo(ReadingQuality.ACTUAL);
		});
	}

	@Test
	void rejectsUnknownHeaderWithSupportedFormatList() {
		assertThatThrownBy(() -> registry.parse(new StringReader("col_a;col_b\n1;2\n")))
			.isInstanceOf(UnsupportedMeterFileException.class)
			.hasMessageContaining(EsbHdfAdapterParser.FORMAT_CODE)
			.hasMessageContaining(DatadisCupsCsvParser.FORMAT_CODE);
	}
}
