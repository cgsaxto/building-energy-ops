package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.Reader;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

import io.github.cgsaxto.energyops.shared.time.DublinTime;

/**
 * Adapter wrapping the existing Irish ESB Networks HDF / generic {@link MeterFileParser} behind the
 * EU-portable {@link EuMeterCsvParser} port (ADR-0027), keeping Ireland's empirically validated
 * reference parser untouched.
 */
public final class EsbHdfAdapterParser implements EuMeterCsvParser {

	public static final String FORMAT_CODE = "ESB_HDF";

	private final MeterFileParser delegate;

	public EsbHdfAdapterParser() {
		this(new MeterFileParser());
	}

	public EsbHdfAdapterParser(MeterFileParser delegate) {
		this.delegate = Objects.requireNonNull(delegate);
	}

	@Override
	public String formatCode() {
		return FORMAT_CODE;
	}

	@Override
	public char delimiter() {
		return ',';
	}

	@Override
	public ZoneId marketZone() {
		return DublinTime.ZONE;
	}

	@Override
	public boolean supportsHeader(List<String> headerColumns) {
		return headerColumns != null && MeterFileFormat.detect(headerColumns).isPresent();
	}

	@Override
	public EuParseResult parse(Reader source) throws IOException {
		ParseResult raw = delegate.parse(source);
		List<EuMeterReading> readings = raw.readings()
			.stream()
			.map(r -> new EuMeterReading(r.mprn().value(), "IE", r.intervalStart(), r.interval(), r.kwh(), r.quality(),
					r.line()))
			.toList();
		String format = raw.format() == MeterFileFormat.HDF ? FORMAT_CODE : MeterFileFormat.GENERIC.name();
		return new EuParseResult(format, marketZone(), readings, raw.rejections(), raw.dataRows(), raw.ignoredExport(),
				raw.duplicateIdentical(), raw.exemptAmbiguous());
	}
}
