package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.Serial;

/** The file as a whole can't be parsed (empty, or a header that matches no known format). */
public class UnsupportedMeterFileException extends RuntimeException {

	@Serial
	private static final long serialVersionUID = 1L;

	public UnsupportedMeterFileException(String message) {
		super(message);
	}
}
