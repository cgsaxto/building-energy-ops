package io.github.cgsaxto.energyops.ingestion.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CupsTests {

	static String validCups(String digits16, String suffix) {
		return "ES" + digits16 + Cups.computeControlLetters(digits16) + suffix;
	}

	@Test
	void acceptsValid20And22CharSpanishCupsAndExposesDistributorCode() {
		String base20 = validCups("0021000000000001", "");
		String withSuffix = validCups("0031405000123456", "0F");

		Cups ide = new Cups(base20);
		Cups endesa = new Cups(withSuffix);

		assertThat(ide.value()).hasSize(20);
		assertThat(ide.distributorCode()).isEqualTo("0021");
		assertThat(ide.base20()).isEqualTo(base20);

		assertThat(endesa.value()).hasSize(22);
		assertThat(endesa.distributorCode()).isEqualTo("0031");
		assertThat(endesa.base20()).isEqualTo(withSuffix.substring(0, 20));
	}

	@Test
	void detectsSingleDigitOrControlLetterCorruptionViaMod529() {
		String valid = validCups("0022000012345678", "1P");
		// Flip one digit in the 16-digit payload
		String mutatedDigit = valid.substring(0, 17) + (valid.charAt(17) == '8' ? '9' : '8') + valid.substring(18);
		// Flip one control letter
		char wrongLetter = valid.charAt(18) == 'T' ? 'R' : 'T';
		String mutatedLetter = valid.substring(0, 18) + wrongLetter + valid.substring(19);

		assertThat(Cups.isValid(valid)).isTrue();
		assertThat(Cups.isValid(mutatedDigit)).isFalse();
		assertThat(Cups.isValid(mutatedLetter)).isFalse();
		assertThatThrownBy(() -> new Cups(mutatedLetter)).isInstanceOf(IllegalArgumentException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "10000000201", "IE0021000000000001AA", "es0021000000000001TT", "ES002100000000001TT",
			"ES0021000000000001TT0", "ES0021000000000001TTAA" })
	void rejectsMalformedIdentifiers(String candidate) {
		assertThat(Cups.isValid(candidate)).isFalse();
	}

	@Test
	void rejectsNullCandidate() {
		assertThat(Cups.isValid(null)).isFalse();
	}
}
