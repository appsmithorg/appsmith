package com.external.plugins;

import com.external.plugins.exceptions.FirestoreErrorMessages;
import com.google.api.client.json.GenericJson;
import com.google.api.client.json.gson.GsonFactory;
import com.google.auth.oauth2.ServiceAccountCredentials;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Reads the Service account credentials field. The field accepts only the JSON key of a Google service account.
 *
 * <p>The credentials are built from the key's email, private key, key ID and client ID. Other fields in the JSON,
 * such as {@code token_uri}, {@code universe_domain} and {@code quota_project_id}, never reach the credential loader.
 * The credentials use Google's default endpoints.
 *
 * <p>A key whose {@code token_uri} or {@code universe_domain} names anything other than Google's public endpoints is
 * rejected, not silently changed, so that the user learns the key will not be used as written.
 */
final class FirestoreServiceAccountKey {

    private static final String SERVICE_ACCOUNT_TYPE = "service_account";

    // The token endpoints that Google Cloud writes into service account keys.
    private static final Set<String> GOOGLE_TOKEN_URIS = Set.of(
            "https://oauth2.googleapis.com/token",
            "https://accounts.google.com/o/oauth2/token",
            "https://www.googleapis.com/oauth2/v4/token");

    private static final String GOOGLE_UNIVERSE_DOMAIN = "googleapis.com";

    private FirestoreServiceAccountKey() {}

    /**
     * Builds service account credentials from the key.
     *
     * @throws RejectedKeyException with a message for the user. The message never contains text from the key or from
     *     the Google client libraries.
     */
    static ServiceAccountCredentials toCredentials(String keyJson) throws RejectedKeyException {
        final GenericJson key = parse(keyJson);

        if (!SERVICE_ACCOUNT_TYPE.equals(key.get("type"))) {
            throw new RejectedKeyException(FirestoreErrorMessages.DS_UNSUPPORTED_CREDENTIAL_TYPE_ERROR_MSG);
        }

        final String clientEmail = requiredText(key, "client_email");
        final String privateKey = requiredText(key, "private_key");
        final String privateKeyId = requiredText(key, "private_key_id");
        final String clientId = key.get("client_id") instanceof String text ? text : null;

        if (key.containsKey("token_uri") && !GOOGLE_TOKEN_URIS.contains(key.get("token_uri"))) {
            throw new RejectedKeyException(FirestoreErrorMessages.DS_NON_GOOGLE_ENDPOINT_ERROR_MSG);
        }
        if (key.containsKey("universe_domain") && !GOOGLE_UNIVERSE_DOMAIN.equals(key.get("universe_domain"))) {
            throw new RejectedKeyException(FirestoreErrorMessages.DS_NON_GOOGLE_ENDPOINT_ERROR_MSG);
        }

        try {
            return ServiceAccountCredentials.fromPkcs8(clientId, clientEmail, privateKey, privateKeyId, null);
        } catch (IOException | RuntimeException e) {
            throw new RejectedKeyException(
                    FirestoreErrorMessages.DS_VALIDATION_FAILED_FOR_SERVICE_ACC_CREDENTIALS_ERROR_MSG);
        }
    }

    // Uses the parser of GoogleCredentials.fromStream, so that a key that loaded before still loads. That parser
    // accepts line breaks inside strings, which a key pasted from some editors contains.
    private static GenericJson parse(String keyJson) throws RejectedKeyException {
        try {
            return GsonFactory.getDefaultInstance()
                    .createJsonParser(new ByteArrayInputStream(keyJson.getBytes(StandardCharsets.UTF_8)))
                    .parseAndClose(GenericJson.class);
        } catch (IOException | RuntimeException e) {
            throw new RejectedKeyException(
                    FirestoreErrorMessages.DS_VALIDATION_FAILED_FOR_SERVICE_ACC_CREDENTIALS_ERROR_MSG);
        }
    }

    private static String requiredText(GenericJson key, String field) throws RejectedKeyException {
        if (key.get(field) instanceof String text && !text.isBlank()) {
            return text;
        }
        throw new RejectedKeyException(
                FirestoreErrorMessages.DS_VALIDATION_FAILED_FOR_SERVICE_ACC_CREDENTIALS_ERROR_MSG);
    }

    /** The key cannot be used. The message is meant for the user. */
    static final class RejectedKeyException extends Exception {
        RejectedKeyException(String message) {
            super(message, null, false, false);
        }
    }
}
