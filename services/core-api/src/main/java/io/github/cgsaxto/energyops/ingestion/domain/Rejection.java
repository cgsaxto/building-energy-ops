package io.github.cgsaxto.energyops.ingestion.domain;

/**
 * A rejected row.
 *
 * @param line   1-based line number (the header is line 1)
 * @param detail short, PII-free explanation; never echoes the whole row
 */
public record Rejection(int line, RejectionReason reason, String detail) {
}
