package io.github.cgsaxto.energyops.reports.internal;

import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

/**
 * Layout primitives over PDFBox for A4 reports: a cursor that moves down the page, wrapped text, page breaks,
 * rules and filled shapes. Text is set in Atkinson Hyperlegible (embedded, subset); characters the font lacks
 * (user-entered emoji, other scripts) become "?" instead of failing the whole report.
 */
final class PdfCanvas implements AutoCloseable {

	static final PDRectangle SIZE = PDRectangle.A4;

	static final float MARGIN = 56;

	static final float BOTTOM = 64; // room for the footer

	static final Color INK = new Color(0x1c2630);

	static final Color MUTED = new Color(0x5b6874);

	static final Color LINE = new Color(0xd8dee3);

	static final Color GRID = new Color(0xe6eaed);

	static final Color SERIES = new Color(0x257de0);

	static final Color GOOD = new Color(0x1b7a3d);

	static final Color WARNING = new Color(0x9a6700);

	static final Color CRITICAL = new Color(0xc62828);

	final PDDocument doc;

	final PDFont regular;

	final PDFont bold;

	private final Map<PDFont, Map<Integer, Boolean>> glyphs = new HashMap<>();

	private PDPageContentStream cs;

	float y;

	PdfCanvas() {
		doc = new PDDocument();
		regular = font("reports/fonts/AtkinsonHyperlegible-Regular.ttf");
		bold = font("reports/fonts/AtkinsonHyperlegible-Bold.ttf");
		newPage();
	}

	static float width() {
		return SIZE.getWidth() - 2 * MARGIN;
	}

	private PDFont font(String resource) {
		try (InputStream in = PdfCanvas.class.getClassLoader().getResourceAsStream(resource)) {
			if (in == null) {
				throw new IllegalStateException("Missing font " + resource);
			}
			return PDType0Font.load(doc, in, true);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void newPage() {
		try {
			if (cs != null) {
				cs.close();
			}
			PDPage page = new PDPage(SIZE);
			doc.addPage(page);
			cs = new PDPageContentStream(doc, page);
			y = SIZE.getHeight() - MARGIN;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Starts a new page unless {@code height} still fits above the footer. */
	void ensure(float height) {
		if (y - height < BOTTOM) {
			newPage();
		}
	}

	/** The text with every character the font can't draw replaced by "?". */
	String safe(PDFont font, String text) {
		Map<Integer, Boolean> known = glyphs.computeIfAbsent(font, f -> new HashMap<>());
		StringBuilder out = new StringBuilder(text.length());
		text.codePoints().forEach(cp -> {
			boolean ok = known.computeIfAbsent(cp, c -> {
				if (Character.isISOControl(c)) {
					return false;
				}
				try {
					font.encode(new String(Character.toChars(c)));
					return true;
				}
				catch (IllegalArgumentException | IOException e) {
					return false;
				}
			});
			out.append(ok ? new String(Character.toChars(cp)) : Character.isWhitespace(cp) ? " " : "?");
		});
		return out.toString();
	}

	float textWidth(PDFont font, float size, String text) {
		try {
			return font.getStringWidth(safe(font, text)) / 1000 * size;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Text with its baseline at {@code baseline}. */
	void text(float x, float baseline, PDFont font, float size, Color color, String text) {
		try {
			cs.beginText();
			cs.setFont(font, size);
			cs.setNonStrokingColor(color);
			cs.newLineAtOffset(x, baseline);
			cs.showText(safe(font, text));
			cs.endText();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void textRight(float right, float baseline, PDFont font, float size, Color color, String text) {
		text(right - textWidth(font, size, text), baseline, font, size, color, text);
	}

	void textCentre(float centre, float baseline, PDFont font, float size, Color color, String text) {
		text(centre - textWidth(font, size, text) / 2, baseline, font, size, color, text);
	}

	/**
	 * "kg CO2" with the 2 set as a subscript (the font has no ₂); returns the width drawn.
	 */
	float co2(float x, float baseline, PDFont font, float size, Color color) {
		String co = "kg CO";
		text(x, baseline, font, size, color, co);
		float w = textWidth(font, size, co);
		text(x + w, baseline - size * 0.18f, font, size * 0.7f, color, "2");
		return w + textWidth(font, size * 0.7f, "2");
	}

	/** Lines of {@code text} that fit {@code maxWidth}, breaking at spaces (and inside overlong words). */
	List<String> wrap(PDFont font, float size, String text, float maxWidth) {
		List<String> lines = new ArrayList<>();
		for (String paragraph : text.split("\\R", -1)) {
			StringBuilder line = new StringBuilder();
			for (String word : paragraph.split(" ")) {
				String candidate = line.isEmpty() ? word : line + " " + word;
				if (textWidth(font, size, candidate) <= maxWidth) {
					line.setLength(0);
					line.append(candidate);
					continue;
				}
				if (!line.isEmpty()) {
					lines.add(line.toString());
					line.setLength(0);
				}
				String rest = word;
				while (textWidth(font, size, rest) > maxWidth && rest.length() > 1) {
					int cut = rest.length() - 1;
					while (cut > 1 && textWidth(font, size, rest.substring(0, cut)) > maxWidth) {
						cut--;
					}
					lines.add(rest.substring(0, cut));
					rest = rest.substring(cut);
				}
				line.append(rest);
			}
			lines.add(line.toString());
		}
		return lines;
	}

	/** A wrapped paragraph at the cursor, breaking pages as needed; the cursor ends below it. */
	void paragraph(float x, float maxWidth, PDFont font, float size, Color color, String text) {
		float leading = size * 1.4f;
		for (String line : wrap(font, size, text, maxWidth)) {
			ensure(leading);
			y -= leading;
			text(x, y + size * 0.3f, font, size, color, line);
		}
	}

	void rule(float x1, float x2, float at, Color color, float lineWidth) {
		line(x1, at, x2, at, color, lineWidth);
	}

	void line(float x1, float y1, float x2, float y2, Color color, float lineWidth) {
		try {
			cs.setStrokingColor(color);
			cs.setLineWidth(lineWidth);
			cs.setLineCapStyle(1);
			cs.moveTo(x1, y1);
			cs.lineTo(x2, y2);
			cs.stroke();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void fillRect(float x, float bottom, float w, float h, Color color) {
		try {
			cs.setNonStrokingColor(color);
			cs.addRect(x, bottom, w, h);
			cs.fill();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void strokeRect(float x, float bottom, float w, float h, Color color, float lineWidth) {
		try {
			cs.setStrokingColor(color);
			cs.setLineWidth(lineWidth);
			cs.addRect(x, bottom, w, h);
			cs.stroke();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** A column with a rounded top, square at the baseline. */
	void column(float x, float bottom, float w, float h, Color color) {
		float r = Math.min(3, Math.min(w / 2, h / 2));
		try {
			cs.setNonStrokingColor(color);
			cs.moveTo(x, bottom);
			cs.lineTo(x, bottom + h - r);
			cs.curveTo(x, bottom + h, x, bottom + h, x + r, bottom + h);
			cs.lineTo(x + w - r, bottom + h);
			cs.curveTo(x + w, bottom + h, x + w, bottom + h, x + w, bottom + h - r);
			cs.lineTo(x + w, bottom);
			cs.closePath();
			cs.fill();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Footers once every page exists: "page n of N" needs the count. */
	void footers(String left) {
		try {
			cs.close();
			cs = null;
			int n = doc.getNumberOfPages();
			for (int i = 0; i < n; i++) {
				try (PDPageContentStream footer = new PDPageContentStream(doc, doc.getPage(i),
						PDPageContentStream.AppendMode.APPEND, true, true)) {
					PDPageContentStream main = cs;
					cs = footer;
					rule(MARGIN, SIZE.getWidth() - MARGIN, BOTTOM - 22, LINE, 0.5f);
					text(MARGIN, BOTTOM - 36, regular, 8, MUTED, left);
					textRight(SIZE.getWidth() - MARGIN, BOTTOM - 36, regular, 8, MUTED, "Page " + (i + 1) + " of " + n);
					cs = main;
				}
			}
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Override
	public void close() throws IOException {
		if (cs != null) {
			cs.close();
		}
		doc.close();
	}
}
