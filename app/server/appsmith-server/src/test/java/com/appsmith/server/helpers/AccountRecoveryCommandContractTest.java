package com.appsmith.server.helpers;

import com.appsmith.server.constants.Url;
import com.appsmith.server.domains.AccountRecoveryLinkType;
import com.appsmith.server.exceptions.AppsmithErrorCode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The server and {@code appsmithctl recover-account} share a contract that no compiler checks: the server is Java and
 * the command is TypeScript. This test reads the source of the command as text and checks that it still holds the
 * values the server uses. It fails when one side changes a value and the other side does not.
 * <p>
 * The command is in the same repository, in CE and in EE.
 */
class AccountRecoveryCommandContractTest {

    private static final String COMMAND_SOURCE = "app/client/packages/rts/src/ctl/recover_account.ts";

    private static final String HEADING_BY_LINK_TYPE = "HEADING_BY_LINK_TYPE";

    /** The body of the object, from its opening brace to the first closing brace. A heading holds no brace. */
    private static final Pattern HEADING_OBJECT =
            Pattern.compile("\\bconst\\s+" + HEADING_BY_LINK_TYPE + "\\b[^=]*=\\s*\\{([^}]*)}");

    private static final Pattern HEADING_KEY = Pattern.compile("(?m)^\\s*[\"']?([A-Za-z_][A-Za-z0-9_]*)[\"']?\\s*:");

    private static String command;

    @BeforeAll
    static void readCommandSource() throws IOException {
        command = Files.readString(findCommandSource(), StandardCharsets.UTF_8);
    }

    @Test
    void should_callTheRecoveryRouteOfTheServer_when_commandAsksForALink() {
        // Given
        String route = Url.INTERNAL_ACCOUNT_RECOVERY_URL;

        // When
        boolean commandUsesRoute = command.contains("\"" + route + "\"");

        // Then
        assertThat(commandUsesRoute)
                .as("%s must call the route %s", COMMAND_SOURCE, route)
                .isTrue();
    }

    @Test
    void should_writeTheProofFileTheServerReads_when_commandCreatesAProof() {
        // Given
        String fileName = AccountRecoveryProofVerifier.PROOF_FILE_NAME;

        // When
        boolean commandUsesFileName = command.contains("\"" + fileName + "\"");

        // Then
        assertThat(commandUsesFileName)
                .as("%s must write the proof file %s", COMMAND_SOURCE, fileName)
                .isTrue();
    }

    @ParameterizedTest(name = "JSON key {0}")
    @ValueSource(strings = {"sha256", "expiresAt", "email", "proof", "allowSsoLocalPassword"})
    void should_useTheJsonKeysOfTheServer_when_commandWritesTheProofFileAndTheRequest(String key) {
        // Given
        // The keys of the proof file are sha256 and expiresAt. The keys of the request are the other three.

        // When
        boolean commandUsesKey = command.matches("(?s).*\\b" + key + "\\b.*");

        // Then
        assertThat(commandUsesKey)
                .as("%s must use the JSON key %s", COMMAND_SOURCE, key)
                .isTrue();
    }

    @ParameterizedTest(name = "error {0}")
    @EnumSource(
            value = AppsmithErrorCode.class,
            names = {
                "ACCOUNT_RECOVERY_ACCOUNT_NOT_ELIGIBLE",
                "ACCOUNT_RECOVERY_FORM_LOGIN_DISABLED",
                "ACCOUNT_RECOVERY_BASE_URL_NOT_SET",
                "ACCOUNT_RECOVERY_PROOF_REJECTED",
                "ACCOUNT_RECOVERY_SSO_CONFIRMATION_REQUIRED"
            })
    void should_knowTheErrorCodeOfTheServer_when_commandExplainsARefusal(AppsmithErrorCode error) {
        // Given
        String code = error.getCode();

        // When
        boolean commandKnowsCode = command.contains("\"" + code + "\"");

        // Then
        assertThat(commandKnowsCode)
                .as("%s must handle the error code %s", COMMAND_SOURCE, code)
                .isTrue();
    }

    @ParameterizedTest(name = "link type {0}")
    @EnumSource(AccountRecoveryLinkType.class)
    void should_haveAHeadingForEveryLinkTypeOfTheServer_when_commandPrintsALink(AccountRecoveryLinkType type) {
        // Given
        String name = type.name();

        // When
        Set<String> linkTypesWithHeading = keysOfHeadingByLinkType(command);

        // Then
        assertThat(linkTypesWithHeading)
                .as("%s in %s must have the key %s", HEADING_BY_LINK_TYPE, COMMAND_SOURCE, name)
                .contains(name);
    }

    @Test
    void should_notReadALinkTypeAsAKey_when_itIsOnlyNamedOutsideTheHeadingObject() {
        // Given
        String source = String.join(
                "\n",
                "// ACTIVATION links are printed below.",
                "const HEADING_BY_LINK_TYPE: Record<string, string> = {",
                "  RECOVERY: \"Recovery link:\",",
                "  // ACTIVATION: \"Activation link:\",",
                "  /* ACTIVATION: \"Activation link:\", */",
                "  /*",
                "  ACTIVATION: \"Activation link:\",",
                "  */",
                "  \"SSO_LOCAL_PASSWORD\": \"ACTIVATION: a local password\",",
                "};",
                "const OTHER = { ACTIVATION: 1 };");

        // When
        Set<String> linkTypesWithHeading = keysOfHeadingByLinkType(source);

        // Then
        assertThat(linkTypesWithHeading).containsExactlyInAnyOrder("RECOVERY", "SSO_LOCAL_PASSWORD");
    }

    @Test
    void should_setADeadlineTheServerAccepts_when_commandWritesTheProofFile() {
        // Given
        // The server refuses a deadline that is further ahead than this. A shorter lifetime in the command is safe,
        // but then the server could lower its limit too, so the two values are kept equal.
        long limitInMilliseconds = AccountRecoveryProofVerifier.MAX_TIME_TO_DEADLINE.toMillis();
        long seconds = limitInMilliseconds / 1000;

        // When
        // TypeScript may write 60000 as 60_000.
        boolean commandUsesLimit = command.matches("(?s).*PROOF_LIFETIME_MS\\s*=\\s*" + seconds + "_?000\\s*;.*");

        // Then
        assertThat(limitInMilliseconds % 1000).isZero();
        assertThat(commandUsesLimit)
                .as("%s must set PROOF_LIFETIME_MS to %d milliseconds", COMMAND_SOURCE, limitInMilliseconds)
                .isTrue();
    }

    /**
     * Returns the keys of the object {@code HEADING_BY_LINK_TYPE} in the source of the command. The command prints
     * the heading of a link type only when the type is a key of that object.
     * <ul>
     *   <li>Each entry is on its own line, as Prettier writes it. A key is the first word of a line, with or
     *       without quotes, and a colon follows it.</li>
     *   <li>A link type in a comment, in a value or in another part of the source is not a key.</li>
     * </ul>
     */
    private static Set<String> keysOfHeadingByLinkType(String source) {
        Matcher object = HEADING_OBJECT.matcher(source);
        assertThat(object.find())
                .as("%s must define the object %s", COMMAND_SOURCE, HEADING_BY_LINK_TYPE)
                .isTrue();
        Set<String> keys = new LinkedHashSet<>();
        // A key inside a block comment is no key.
        String properties = object.group(1).replaceAll("(?s)/\\*.*?\\*/", "");
        Matcher key = HEADING_KEY.matcher(properties);
        while (key.find()) {
            keys.add(key.group(1));
        }
        return keys;
    }

    /**
     * Finds the source of the command from the folder the tests run in. Maven runs them in the module folder, and an
     * IDE may run them in the repository root, so every parent folder is tried.
     */
    private static Path findCommandSource() {
        Path start = Path.of("").toAbsolutePath();
        for (Path folder = start; folder != null; folder = folder.getParent()) {
            Path candidate = folder.resolve(COMMAND_SOURCE);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("Cannot find " + COMMAND_SOURCE + " in " + start
                + " or a parent folder. This test needs the source of appsmithctl recover-account. If the command"
                + " moved, change COMMAND_SOURCE in this test.");
    }
}
