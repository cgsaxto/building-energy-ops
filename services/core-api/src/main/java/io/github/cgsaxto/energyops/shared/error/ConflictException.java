package io.github.cgsaxto.energyops.shared.error;

import java.io.Serial;

/** The request conflicts with current state, e.g. a duplicate MPRN (mapped to 409 Problem Details). */
public class ConflictException extends RuntimeException {

	@Serial
	private static final long serialVersionUID = 1L;

	public ConflictException(String message) {
		super(message);
	}
}
