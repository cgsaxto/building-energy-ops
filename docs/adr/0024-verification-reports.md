# ADR-0024: Verification reports as PDFs rendered in core-api with PDFBox, kept in S3

**Status:** Accepted (2026-11-29, after concurrent writers were fixed) · **Date:** 2026-11-28 · **Builds on:** ADR-0014 (savings labels), ADR-0016 (S3 locally)

## Context
VER-07 asks for a verification report per case: something a facility or energy manager can file, forward to a
landlord or attach to an energy audit. It has to say what the console's case page says (did the fix work, the
saving and its label, the days it rests on) in a form that doesn't change afterwards. Two decisions were open:
what draws the PDF, and when it is made.

## Decision
- **A new `reports` module in core-api renders the PDF with Apache PDFBox 3.** It depends on `cases`,
  `verification` and `buildings`, and nothing depends on it, so the module graph stays acyclic. The renderer is a
  pure function of a report model: verdict (recovery and the saving with its label), the case, a before/after
  chart of the days the verification judged (`verification_day`, against the baseline it used), the days as a
  table, and how the figures were worked out. Its wording follows the console's.
- **Made when a verification completes, kept in S3 `reports/` with its SHA-256**, and downloaded from there. A
  report is a fixed record of what was reported at the time; a re-run (extension, revised readings) is a new
  verification with a new report, and earlier ones stay.
  - `VerificationCompleted` is handled after the verification's transaction commits. Verifications without an
    analysis (data-quality meters, deferred creep cases) get no report.
  - The object is written first and the row (`verification_report`: key, SHA-256, size, time) second. **Its key
    ends in its SHA-256** (`reports/{reference}/{verification}/{sha256}.pdf`), so different content never
    overwrites a report. Two writers can make the same report at once (two instances, or the listener and the
    catch-up), and their files differ because their generation times do. Both files are kept, one row wins
    (`ON CONFLICT DO NOTHING`), and it describes the file it points to, whatever the order. *(Until 2026-11-29 the
    key was `{verification}.pdf`: the later upload could replace the file the earlier row described, and that
    report could never be downloaded again. Rows hold the full key, so older reports still work.)*
  - A file no row points to, after such a race or a crash in between, is left in place: a few tens of KB, rarely.
    Nothing deletes reports, so core-api needs no permission to.
  - An hourly job makes any report missing for a verification completed in the last 30 days, so a failed listener
    doesn't lose one.
  - `GET /api/v1/cases/{reference}/reports` lists a case's reports and `…/reports/{verificationId}` returns the
    PDF, to the case's readers within their building scope. Every download is checked against the recorded
    SHA-256 and refused (500) if it doesn't match; the hash is also sent as `Repr-Digest` (RFC 9530) and `ETag`.
- **Reproducible bytes.** Document id, creation date and metadata come from the model, so the same model renders
  to the same bytes. The generation time is part of the model and is kept with the report.
- **Embedded font.** Atkinson Hyperlegible Regular and Bold (SIL Open Font License 1.1, licence file alongside
  the fonts in `src/main/resources/reports/fonts/`), the family the console uses, subset into each PDF. The
  console's "Next" family exists only as a variable font, whose bold weight PDFBox can't instance. Characters
  the font lacks (user-entered emoji or other scripts) print as "?" rather than failing the report; the status
  check and cross are drawn as lines, and CO₂'s 2 as a lowered smaller digit.

## Alternatives considered
- **openhtmltopdf (HTML and CSS to PDF).** The quickest way to lay out a document, but its release history in
  late 2026 (about a hundred versions in fifteen months, seven on one day) made it hard to say which version to
  trust in a service that holds tokens and database credentials.
- **The analytics worker, with matplotlib.** Its charts would match the evaluation report's, but it would need a
  new job kind and an SQS round trip for what is layout of numbers core-api already holds.
- **A database lock held from the upload until the row commits**, for the race above. It would work, but it is held
  during an S3 call, and one writer that doesn't take it can still replace a file. Files named by content are safe
  whoever writes them.
- **Rendering on every download, storing nothing.** Simpler, but an old report would change with the template or
  a renamed building, and there would be no file whose hash can be quoted.

## Checked
On 2026-11-28, after a fresh Cork story against the Compose stack: the report was made when the verification
completed, and a download's SHA-256 matched the recorded one. In a browser, `fm.cork` and `viewer` downloaded it
from the case page ([screenshot](../img/console/case-report.png)); both pages read as intended
([page 1](../img/console/report.png)). `energy.manager` saw no report section on Dublin's data-quality case. No
browser console messages or CSP errors for any of them.

On 2026-11-29, `ReportIT` reproduced the race with two writers in the worst order: the download failed its integrity
check (500). With files named by content, the same test passes: the download matches its row, and every file is
still there.

## Consequences
- Layout is code: cursor, wrapping and page breaks live in `PdfCanvas`; headings move to the next page with
  their content, and a short day table is never split.
- A template change only affects reports made afterwards, which is the intent.
- PDFBox brings `pdfbox-io`, `fontbox` and `commons-logging`, which Spring already uses.
