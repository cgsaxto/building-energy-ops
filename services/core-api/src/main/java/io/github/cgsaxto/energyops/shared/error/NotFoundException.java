package io.github.cgsaxto.energyops.shared.error;

import java.io.Serial;

/** A requested resource doesn't exist (mapped to 404 Problem Details). */
public class NotFoundException extends RuntimeException {

	@Serial
	private static final long serialVersionUID = 1L;

	public NotFoundException(String message) {
		super(message);
	}
}
