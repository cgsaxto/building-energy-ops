package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.StringReader;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Synthetic files shaped like hly3904.csv (Cork Airport) and hly1875.csv (Athenry, fewer columns). */
class MetEireannHourlyParserTests {

	static final String CORK = """
			Station Name: CORK AIRPORT
			Station Height: 155 M\s
			Latitude:51.847  ,Longitude: -8.486


			date:  -  Date and Time (utc)
			temp:  -  Air Temperature (C)

			date,ind,rain,ind,temp,ind,wetb,dewpt,vappr,rhum,msl,ind,wdsp,ind,wddir,ww,w,sun,vis,clht,clamt
			30-oct-2026 23:00,0,0.0,0,9.9,0,9.6,9.2,11.7,95,1033.0,2,9,2,320,2,11,0.0,20000,6,7
			31-oct-2026 22:00,0,0.0,0,10.9,0,10.5,10.2,12.4,95,1034.1,2,10,2,320,2,11,0.0,20000,6,7
			31-oct-2026 23:00,2,0.0,0,,0,10.5,10.4,12.6,99,1034.3,2,10,2,340,50,52,0.0,7000,2,7
			not-a-date,0,0.0,0,10.0,0,10.0,10.0,12.0,95,1034.0,2,10,2,320,2,11,0.0,20000,6,7
			01-NOV-2026 00:00,0,0.0,0,10.7,0,10.6,10.4,12.7,99,1034.5,2,11,2,340,2,52,0.0,20000,3,7
			""";

	static final String ATHENRY = """
			Station Name: ATHENRY

			date,ind,rain,ind,temp,ind,wetb,dewpt,vappr,rhum,msl,ind,wdsp,ind,wddir
			01-nov-2026 00:00,0,0.0,0,4.2,0,3.9,3.5,7.9,95,1036.0,2,5,2,320
			""";

	@Test
	void parsesUtcObservationsAfterTheCutoffAndCountsUnusableRows() throws IOException {
		MetEireannHourlyParser.Result result = MetEireannHourlyParser.parse(new StringReader(CORK),
				Instant.parse("2026-10-31T00:00:00Z"));

		assertThat(result.observations()).extracting(o -> o.observedAt().toString(), o -> o.airTempC().toPlainString())
			.containsExactly(
					org.assertj.core.groups.Tuple.tuple("2026-10-31T22:00:00Z", "10.9"),
					org.assertj.core.groups.Tuple.tuple("2026-11-01T00:00:00Z", "10.7")); // month case-insensitive
		assertThat(result.skippedRows()).isEqualTo(2); // blank temperature, bad date
	}

	@Test
	void findsTheTemperatureColumnByNameForShorterStationFiles() throws IOException {
		MetEireannHourlyParser.Result result = MetEireannHourlyParser.parse(new StringReader(ATHENRY), Instant.EPOCH);

		assertThat(result.observations()).singleElement()
			.satisfies(o -> assertThat(o.airTempC()).isEqualByComparingTo("4.2"));
	}

	@Test
	void fileWithoutHeaderRowIsRejected() {
		assertThatThrownBy(() -> MetEireannHourlyParser.parse(new StringReader("Station Name: X\n"), Instant.EPOCH))
			.isInstanceOf(UnsupportedMeterFileException.class);
	}
}
