package edu.cwru.openbench.members;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class PasswordLengthTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void closeFactory() {
        FACTORY.close();
    }

    @ParameterizedTest
    @MethodSource("acceptedPasswords")
    void acceptsTheUtf8ByteBoundaries(String password) {
        assertThat(VALIDATOR.validateValue(NewMember.class, "password", password)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("refusedPasswords")
    void refusesMissingBlankShortOrLongPasswords(String password) {
        assertThat(VALIDATOR.validateValue(NewMember.class, "password", password)).isNotEmpty();
    }

    @Test
    void credentialRecordsNeverPrintThePassword() {
        assertThat(new InitialAdminProperties("first", "secret-value", "Office", "Admin", null).toString())
                .doesNotContain("secret-value");
        assertThat(new NewMember("Admin", "admin@localhost", "first", "secret-value", null).toString())
                .doesNotContain("secret-value");
    }

    private static List<String> acceptedPasswords() {
        return List.of("a".repeat(8), "a".repeat(72), "é".repeat(4), "é".repeat(36));
    }

    private static String[] refusedPasswords() {
        return new String[] {null, "", "        ", "a".repeat(7), "a".repeat(73), "é".repeat(3), "é".repeat(37)};
    }
}
