package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.Reader;
import java.time.ZoneId;
import java.util.List;

/**
 * Pluggable EU smart-meter CSV parser port (ADR-0027).
 *
 * <p>Allows national distributor formats (such as Ireland's ESB Networks HDF and Spain's Datadis CUPS CSV)
 * to coexist side by side without coupling core parsing logic to a single country's identifier or time zone.
 */
public interface EuMeterCsvParser {

	/** Stable format identifier (e.g. {@code ESB_HDF}, {@code SPAIN_DATADIS_CUPS}). */
	String formatCode();

	/** Field delimiter used by this market's CSV exports (e.g. {@code ','} or {@code ';'}). */
	char delimiter();

	/** Market local time zone used to resolve wall-clock timestamps and DST transitions. */
	ZoneId marketZone();

	/** Returns {@code true} if the parsed header columns match this parser's format. */
	boolean supportsHeader(List<String> headerColumns);

	/** Parses a full meter CSV stream into normalised UTC readings and per-line rejections. */
	EuParseResult parse(Reader source) throws IOException;
}
