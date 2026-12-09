package io.github.cgsaxto.energyops.ingestion.domain;

import java.util.ArrayList;
import java.util.List;

/** Minimal RFC 4180 field splitter: commas, optional double quotes, {@code ""} as an escaped quote. */
final class CsvLines {

	private static final char BOM = '﻿';

	private CsvLines() {
	}

	/** Splits one comma-delimited line; returns {@code null} if quotes are unbalanced. Fields are trimmed. */
	static List<String> split(String line) {
		return split(line, ',');
	}

	/** Splits one line using {@code delimiter}; returns {@code null} if quotes are unbalanced. Fields are trimmed. */
	static List<String> split(String line, char delimiter) {
		String text = !line.isEmpty() && line.charAt(0) == BOM ? line.substring(1) : line;
		List<String> fields = new ArrayList<>();
		StringBuilder field = new StringBuilder();
		boolean quoted = false;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (quoted) {
				if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
					field.append('"');
					i++;
				}
				else if (c == '"') {
					quoted = false;
				}
				else {
					field.append(c);
				}
			}
			else if (c == '"') {
				quoted = true;
			}
			else if (c == delimiter) {
				fields.add(field.toString().trim());
				field.setLength(0);
			}
			else {
				field.append(c);
			}
		}
		if (quoted) {
			return null;
		}
		fields.add(field.toString().trim());
		return fields;
	}
}
