package com.appsmith.external.helpers;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.helpers.restApiUtils.helpers.DataUtils;
import com.appsmith.external.models.Property;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.codec.ByteArrayEncoder;
import org.springframework.core.codec.ByteBufferEncoder;
import org.springframework.core.codec.CharSequenceEncoder;
import org.springframework.core.codec.DataBufferEncoder;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.codec.EncoderHttpMessageWriter;
import org.springframework.http.codec.FormHttpMessageWriter;
import org.springframework.http.codec.HttpMessageWriter;
import org.springframework.http.codec.ResourceHttpMessageWriter;
import org.springframework.http.codec.ServerSentEventHttpMessageWriter;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.http.codec.multipart.MultipartHttpMessageWriter;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.BodyInserter;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DataUtilsTest {

    private DataUtils dataUtils;

    private BodyInserter.Context context;

    private Map<String, Object> hints;

    @BeforeEach
    public void createContext() {
        final List<HttpMessageWriter<?>> messageWriters = new ArrayList<>();
        messageWriters.add(new EncoderHttpMessageWriter<>(new ByteBufferEncoder()));
        messageWriters.add(new EncoderHttpMessageWriter<>(new ByteArrayEncoder()));
        messageWriters.add(new EncoderHttpMessageWriter<>(CharSequenceEncoder.textPlainOnly()));
        messageWriters.add(new ResourceHttpMessageWriter());
        Jackson2JsonEncoder jsonEncoder = new Jackson2JsonEncoder();
        messageWriters.add(new EncoderHttpMessageWriter<>(jsonEncoder));
        messageWriters.add(new EncoderHttpMessageWriter<>(new DataBufferEncoder()));
        messageWriters.add(new ServerSentEventHttpMessageWriter(jsonEncoder));
        messageWriters.add(new FormHttpMessageWriter());
        messageWriters.add(new EncoderHttpMessageWriter<>(CharSequenceEncoder.allMimeTypes()));
        messageWriters.add(new MultipartHttpMessageWriter(messageWriters));

        this.context = new BodyInserter.Context() {
            @Override
            public List<HttpMessageWriter<?>> messageWriters() {
                return messageWriters;
            }

            @Override
            public Optional<ServerHttpRequest> serverRequest() {
                return Optional.empty();
            }

            @Override
            public Map<String, Object> hints() {
                return hints;
            }
        };
        this.hints = new HashMap<>();
    }

    @BeforeEach
    public void setUp() {
        dataUtils = new DataUtils();
    }

    @Test
    public void testParseMultipartFileData_withEmptyList_returnsEmptyByteArray() {
        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(List.of());

        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("https://example.com"));
        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(request.getBodyAsString())
                .expectNext("")
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartFileData_withValidTextList_returnsExpectedBody() {
        List<Property> properties = new ArrayList<>();
        final Property p1 = new Property("nullType", "textData");
        properties.add(p1);
        final Property p2 = new Property("textType", "textData");
        p2.setType("text");
        properties.add(p2);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    assertTrue(content.contains("Content-Disposition: form-data; name=\"nullType\"\r\n"
                            + "Content-Type: text/plain;charset=UTF-8\r\n"
                            + "Content-Length: 8\r\n"
                            + "\r\n"
                            + "textData"));
                    assertTrue(content.contains("Content-Type: text/plain"));
                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"textType\"\r\n" + "Content-Length: 8\r\n"
                                    + "\r\n"
                                    + "textData"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartFileData_withValidFileList_returnsExpectedBody() {
        List<Property> properties = new ArrayList<>();
        final Property p1 =
                new Property("fileType", "{\"name\": \"test.json\", \"type\": \"application/json\", \"data\" : {}}");
        p1.setType("file");
        properties.add(p1);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"fileType\"; filename=\"test.json\"\r\n"
                                    + "Content-Type: application/json\r\n"
                                    + "\r\n"
                                    + "{}"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartFileData_withValidMultipleFileList_returnsExpectedBody() {
        List<Property> properties = new ArrayList<>();
        final Property p1 = new Property(
                "fileType",
                "[{\"name\": \"test1.json\", \"type\": \"application/json\", \"data\" : {}}, {\"name\": \"test2.json\", \"type\": \"application/json\", \"data\" : {}}]");
        p1.setType("file");
        properties.add(p1);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"fileType\"; filename=\"test1.json\"\r\n"
                                    + "Content-Type: application/json\r\n"
                                    + "\r\n"
                                    + "{}"));

                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"fileType\"; filename=\"test2.json\"\r\n"
                                    + "Content-Type: application/json\r\n"
                                    + "\r\n"
                                    + "{}"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseFormData_withEncodingParamsToggleTrue_returnsEncodedString()
            throws UnsupportedEncodingException {
        final String encoded_value = dataUtils.parseFormData(List.of(new Property("key", "valüe")), true);
        String expected_value = null;
        try {
            expected_value = "key=" + URLEncoder.encode("valüe", StandardCharsets.UTF_8.toString());
        } catch (UnsupportedEncodingException e) {
            throw e;
        }
        assertEquals(expected_value, encoded_value);
    }

    @Test
    public void testParseFormData_withoutEncodingParamsToggleTrue_returnsEncodedString()
            throws UnsupportedEncodingException {
        final String encoded_value = dataUtils.parseFormData(List.of(new Property("key", "valüe")), false);
        String expected_value;
        try {
            expected_value = "key=" + URLEncoder.encode("valüe", StandardCharsets.UTF_8.toString());
        } catch (UnsupportedEncodingException e) {
            throw e;
        }
        assertNotEquals(expected_value, encoded_value);
    }

    @Test
    public void testParseFormData_withNullKeys_skipsNullProperty() {
        final String encoded_value =
                dataUtils.parseFormData(List.of(new Property(null, "v1"), new Property("k2", "v2")), false);
        assertEquals("k2=v2", encoded_value);
    }

    @Test
    public void testParseMultipartFileData_withNullKeys_skipsNullProperty() {
        List<Property> properties = new ArrayList<>();
        final Property p1 = new Property(null, "irrelevantValue");
        properties.add(p1);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    // Expect to not have any part
                    assertFalse(content.contains("Content-Disposition: form-data"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartArrayDataWorks() {
        List<Property> properties = new ArrayList<>();
        final String arrayOne = "[\"1\", \"2\", \"3\"]";
        final Property p1 = new Property("arrayOne", arrayOne);
        p1.setType("array");
        properties.add(p1);
        final String listOne = "[\"four\", \"five\"]";
        final Property p2 = new Property("listOne", listOne);
        p2.setType("array");
        properties.add(p2);
        final String listTwo = "[6, 7]";
        final Property p3 = new Property("listTwo", listTwo);
        p3.setType("array");
        properties.add(p3);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    Assertions.assertThat(content)
                            .containsSubsequence(
                                    "Content-Disposition: form-data; name=\"arrayOne\"",
                                    "1",
                                    "Content-Disposition: form-data; name=\"arrayOne\"",
                                    "2",
                                    "Content-Disposition: form-data; name=\"arrayOne\"",
                                    "3",
                                    "Content-Disposition: form-data; name=\"listOne\"",
                                    "four",
                                    "Content-Disposition: form-data; name=\"listOne\"",
                                    "five",
                                    "Content-Disposition: form-data; name=\"listTwo\"",
                                    "6",
                                    "Content-Disposition: form-data; name=\"listTwo\"",
                                    "7");
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartFileData_withBase64FileArray_returnsExpectedBody() {
        List<Property> properties = new ArrayList<>();
        String base64DataUrl = "data:application/pdf;base64,JVBERi0xLjQKMSAwIG9iago=";
        final Property p1 = new Property(
                "fileField",
                "[{\"name\": \"test.pdf\", \"type\": \"application/pdf\", \"data\": \"" + base64DataUrl + "\"}]");
        p1.setType("file");
        properties.add(p1);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"fileField\"; filename=\"test.pdf\""));
                    assertTrue(content.contains("Content-Type: application/pdf"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartFileData_withBinaryFileContainingHtmlEntityBytes_succeeds() {
        List<Property> properties = new ArrayList<>();
        final Property p1 = new Property(
                "fileField",
                "[{\"name\": \"test.pdf\", \"type\": \"application/pdf\", "
                        + "\"data\": \"binary-prefix\u0026#xA;binary-suffix\"}]");
        p1.setType("file");
        properties.add(p1);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"fileField\"; filename=\"test.pdf\""));
                    assertTrue(content.contains("Content-Type: application/pdf"));
                    assertTrue(content.contains("&#xA;"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    public void testParseMultipartFileData_withLeadingWhitespaceJsonArray_routesAsMultipart() {
        List<Property> properties = new ArrayList<>();
        String base64DataUrl = "data:application/pdf;base64,JVBERi0xLjQKMSAwIG9iago=";
        final Property p1 = new Property(
                "fileField",
                "   \n[{\"name\": \"test.pdf\", \"type\": \"application/pdf\", \"data\": \"" + base64DataUrl + "\"}]");
        p1.setType("file");
        properties.add(p1);

        final BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        Mono<Void> result = bodyInserter.insert(request, this.context);
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);
                    assertTrue(content.contains(
                            "Content-Disposition: form-data; name=\"fileField\"; filename=\"test.pdf\""));
                    assertTrue(content.contains("Content-Type: application/pdf"));
                })
                .expectComplete()
                .verify();
    }

    @Test
    void should_preserveCyrillicTextAsUtf8_when_parsingMultipartFormData() {
        // Given
        List<Property> properties = new ArrayList<>();
        Property textPart = new Property("greeting", "Привет мир");
        textPart.setType("text");
        properties.add(textPart);

        Property filePart = new Property(
                "notes", "{\"name\": \"notes.txt\", \"type\": \"text/plain\", \"data\": \"Кириллица в файле\"}");
        filePart.setType("file");
        properties.add(filePart);

        BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        // When
        Mono<Void> result = bodyInserter.insert(request, this.context);

        // Then
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String content = new String(resultBytes, StandardCharsets.UTF_8);

                    Assertions.assertThat(content)
                            .contains("Content-Type: text/plain;charset=UTF-8")
                            .contains("Content-Disposition: form-data; name=\"greeting\"")
                            .contains("Привет мир")
                            .contains("Кириллица в файле");
                })
                .expectComplete()
                .verify();
    }

    @Test
    void should_preserveRawBytes_when_parsingBinaryFileDtoWithoutBase64() {
        // Given
        List<Property> properties = new ArrayList<>();
        Property binaryFilePart = new Property(
                "upload", "{\"name\": \"blob.bin\", \"type\": \"application/octet-stream\", \"data\": \"a\\u00e9b\"}");
        binaryFilePart.setType("file");
        properties.add(binaryFilePart);

        BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        // When
        Mono<Void> result = bodyInserter.insert(request, this.context);

        // Then
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String latin1Content = new String(resultBytes, StandardCharsets.ISO_8859_1);

                    Assertions.assertThat(latin1Content).contains("a\u00e9b");
                    Assertions.assertThat(latin1Content).doesNotContain("a\u00c3\u00a9b");
                })
                .expectComplete()
                .verify();
    }

    @Test
    void should_useDeclaredCharset_when_fileContentTypeSpecifiesCharset() {
        // Given
        List<Property> properties = new ArrayList<>();
        Property filePart = new Property(
                "notes",
                "{\"name\": \"notes.txt\", \"type\": \"text/plain;charset=ISO-8859-1\", \"data\": \"caf\\u00e9\"}");
        filePart.setType("file");
        properties.add(filePart);

        BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        // When
        Mono<Void> result = bodyInserter.insert(request, this.context);

        // Then
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String latin1Content = new String(resultBytes, StandardCharsets.ISO_8859_1);

                    Assertions.assertThat(latin1Content)
                            .contains("Content-Type: text/plain;charset=ISO-8859-1")
                            .contains("caf\u00e9")
                            .doesNotContain("caf\u00c3\u00a9");
                })
                .expectComplete()
                .verify();
    }

    @Test
    void should_throwPluginException_when_fileContentTypeSpecifiesUnsupportedCharset() {
        // Given
        List<Property> properties = new ArrayList<>();
        Property filePart = new Property(
                "notes",
                "{\"name\": \"notes.txt\", \"type\": \"text/plain;charset=NO_SUCH_CHARSET\", \"data\": \"hello\"}");
        filePart.setType("file");
        properties.add(filePart);

        BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        // When
        Mono<Void> result = bodyInserter.insert(request, this.context);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> Assertions.assertThat(error)
                        .isInstanceOf(AppsmithPluginException.class)
                        .hasMessage(
                                "Unsupported charset in multipart file Content-Type: text/plain;charset=NO_SUCH_CHARSET")
                        .extracting(e -> ((AppsmithPluginException) e).getError())
                        .isEqualTo(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR))
                .verify();
    }

    @Test
    void should_preserveRawBytes_when_binaryDataFormatUsesTextMediaType() {
        // Given
        List<Property> properties = new ArrayList<>();
        Property binaryTextFilePart = new Property(
                "upload",
                "{\"name\": \"notes.txt\", \"type\": \"text/plain\", \"dataFormat\": \"Binary\", \"data\": \"a\\u00e9b\"}");
        binaryTextFilePart.setType("file");
        properties.add(binaryTextFilePart);

        BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        // When
        Mono<Void> result = bodyInserter.insert(request, this.context);

        // Then
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String latin1Content = new String(resultBytes, StandardCharsets.ISO_8859_1);

                    Assertions.assertThat(latin1Content).contains("a\u00e9b");
                    Assertions.assertThat(latin1Content).doesNotContain("a\u00c3\u00a9b");
                })
                .expectComplete()
                .verify();
    }

    @Test
    void should_encodeUtf8_when_textDataFormatUsesOctetStreamMediaType() {
        // Given
        List<Property> properties = new ArrayList<>();
        Property textFilePart = new Property(
                "notes",
                "{\"name\": \"notes.bin\", \"type\": \"application/octet-stream\", \"dataFormat\": \"Text\", \"data\": \"caf\\u00e9\"}");
        textFilePart.setType("file");
        properties.add(textFilePart);

        BodyInserter<Object, MockClientHttpRequest> bodyInserter =
                (BodyInserter<Object, MockClientHttpRequest>) dataUtils.parseMultipartFileData(properties);
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.com"));

        // When
        Mono<Void> result = bodyInserter.insert(request, this.context);

        // Then
        StepVerifier.create(result).expectComplete().verify();
        StepVerifier.create(DataBufferUtils.join(request.getBody()))
                .consumeNextWith(dataBuffer -> {
                    byte[] resultBytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(resultBytes);
                    DataBufferUtils.release(dataBuffer);
                    String utf8Content = new String(resultBytes, StandardCharsets.UTF_8);

                    Assertions.assertThat(utf8Content).contains("caf\u00e9");
                })
                .expectComplete()
                .verify();
    }
}
