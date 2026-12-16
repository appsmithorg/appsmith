package com.appsmith.server.configurations.mongo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.appsmith.external.annotations.documenttype.DocumentType;
import com.appsmith.external.dtos.DslExecutableDTO;
import com.appsmith.external.models.ActionDTO;
import com.appsmith.external.models.AuthenticationDTO;
import com.appsmith.server.configurations.MongoConfig;
import com.appsmith.server.domains.Theme;
import com.appsmith.server.dtos.PageDTO;
import org.apache.commons.lang3.mutable.MutableInt;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.core.type.filter.TypeFilter;
import org.springframework.data.convert.DefaultTypeMapper;
import org.springframework.data.mapping.Alias;
import org.springframework.data.mongodb.core.convert.DefaultMongoTypeMapper;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.util.TypeInformation;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GHSA-4px3-4h35-rxqg: mapper for stored type keys")
class PersistedTypeInformationMapperTest {

    private static final String TYPE_KEY = DefaultMongoTypeMapper.DEFAULT_TYPE_KEY;

    /** The name of an Appsmith class that is not a persisted type. */
    private static final String UNLISTED_APPSMITH_CLASS = PersistedTypeInformationMapperTest.class.getName();

    private final MutableClock clock = new MutableClock();

    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

    private PersistedTypeInformationMapper mapper;

    /** A clock that moves only when the test moves it. */
    private static class MutableClock extends Clock {
        private long millis = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();

        void advanceMillis(long amount) {
            millis += amount;
        }

        @Override
        public long millis() {
            return millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /** A document class outside the packages that hold persisted types. */
    @Document
    static class DocumentOutsidePersistedPackages {}

    @BeforeEach
    void setUp() {
        mapper = new PersistedTypeInformationMapper(clock);
        logAppender.start();
        mapperLogger().addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        mapperLogger().detachAppender(logAppender);
        logAppender.stop();
    }

    private static Logger mapperLogger() {
        return (Logger) LoggerFactory.getLogger(PersistedTypeInformationMapper.class);
    }

    private List<ILoggingEvent> warnings() {
        return logAppender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .toList();
    }

    private List<ILoggingEvent> warningsThatNameAType() {
        return warnings().stream()
                .filter(warning -> warning.getArgumentArray() != null && warning.getArgumentArray().length > 0)
                .toList();
    }

    private static Stream<Class<?>> persistedTypes() {
        return Stream.of(
                Theme.class,
                ActionDTO.class,
                PageDTO.class,
                DslExecutableDTO.class,
                Theme.Colors.class,
                DocumentOutsidePersistedPackages.class);
    }

    @ParameterizedTest
    @MethodSource("persistedTypes")
    void should_resolveType_when_classIsPersistedType(Class<?> persistedType) {
        // Given
        Alias alias = Alias.of(persistedType.getName());

        // When
        TypeInformation<?> resolved = mapper.resolveTypeFrom(alias);

        // Then
        assertThat(resolved).isNotNull();
        assertThat(resolved.getType()).isEqualTo(persistedType);
        assertThat(warnings()).isEmpty();
    }

    private static Stream<String> valuesThatAreNotPersistedTypes() {
        return Stream.of(
                StringBuilder.class.getName(),
                MutableInt.class.getName(),
                UNLISTED_APPSMITH_CLASS,
                Theme[].class.getName(),
                Theme.class.getName() + "[]",
                Theme.class.getName() + " ",
                "");
    }

    @ParameterizedTest
    @MethodSource("valuesThatAreNotPersistedTypes")
    void should_resolveNoType_when_valueIsNotPersistedType(String storedValue) {
        // Given
        Alias alias = Alias.of(storedValue);

        // When
        TypeInformation<?> resolved = mapper.resolveTypeFrom(alias);

        // Then
        assertThat(resolved).isNull();
        // The warning shows that the rule refused the value. A class that cannot be loaded writes no warning.
        assertThat(warnings()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "com.appsmith.server.domains.RemovedDomain",
                "com.appsmith.server.removed.RemovedType",
                "com.appsmith.server.domains"
            })
    void should_resolveNoTypeWithoutWarning_when_appsmithClassDoesNotExist(String className) {
        // Given
        Alias alias = Alias.of(className);

        // When
        TypeInformation<?> resolved = mapper.resolveTypeFrom(alias);

        // Then
        assertThat(resolved).isNull();
        assertThat(warnings()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"extra.Theme", ""})
    void should_matchNoPersistedPackage_when_nameOnlySharesPackagePrefix(String suffix) {
        // Given
        String typeName = "com.appsmith.server.domains" + suffix;

        // When
        boolean isInPersistedPackage = PersistedTypeInformationMapper.isInPersistedPackage(typeName);

        // Then
        assertThat(isInPersistedPackage).isFalse();
    }

    @Test
    void should_resolveNoType_when_aliasIsNotAString() {
        // Given
        Alias alias = Alias.of(42);

        // When
        TypeInformation<?> resolved = mapper.resolveTypeFrom(alias);

        // Then
        assertThat(resolved).isNull();
        assertThat(warnings()).isEmpty();
    }

    @Test
    void should_writeClassName_when_typeIsNotPersistedType() {
        // Given
        TypeInformation<?> type = TypeInformation.of(MutableInt.class);

        // When
        Alias alias = mapper.createAliasFor(type);

        // Then
        assertThat(alias).isEqualTo(Alias.of(MutableInt.class.getName()));
    }

    @Test
    void should_loadTypesWithGivenClassLoader_when_classLoaderIsSetOnConfiguredTypeMapper() {
        // Given
        DefaultTypeMapper<Bson> typeMapper = new MongoConfig().typeMapper();
        ClassLoader loaderWithoutAppsmithClasses = new ClassLoader(null) {};
        typeMapper.setBeanClassLoader(loaderWithoutAppsmithClasses);

        // When
        TypeInformation<?> resolved = typeMapper.readType(new org.bson.Document(TYPE_KEY, Theme.class.getName()));

        // Then
        assertThat(resolved).isNull();
    }

    @Test
    void should_resolveEveryDocumentClass_when_classpathIsScanned() {
        // Given
        List<String> documentClassNames = findClassNames(new AnnotationTypeFilter(Document.class), "com.appsmith");

        // When
        List<String> unresolved = documentClassNames.stream()
                .filter(className -> mapper.resolveTypeFrom(Alias.of(className)) == null)
                .toList();

        // Then
        assertThat(documentClassNames).contains(Theme.class.getName());
        assertThat(unresolved).isEmpty();
    }

    private static Stream<Class<?>> authenticationTypes() throws ClassNotFoundException {
        List<String> classNames =
                findClassNames(new AnnotationTypeFilter(DocumentType.class), AuthenticationDTO.class.getPackageName());
        assertThat(classNames).isNotEmpty();
        Stream.Builder<Class<?>> types = Stream.builder();
        for (String className : classNames) {
            types.add(Class.forName(className));
        }
        return types.build();
    }

    @ParameterizedTest
    @MethodSource("authenticationTypes")
    void should_resolveAuthenticationAlias_when_configuredTypeMapperReadsIt(Class<?> authenticationType) {
        // Given
        DefaultTypeMapper<Bson> typeMapper = new MongoConfig().typeMapper();
        String alias = authenticationType.getAnnotation(DocumentType.class).value();

        // When
        TypeInformation<?> resolved = typeMapper.readType(new org.bson.Document(TYPE_KEY, alias));

        // Then
        assertThat(resolved).isNotNull();
        assertThat(resolved.getType()).isEqualTo(authenticationType);
    }

    @Test
    void should_logNameOnce_when_unlistedAppsmithTypeIsRefused() {
        // Given
        Alias alias = Alias.of(UNLISTED_APPSMITH_CLASS);

        // When
        mapper.resolveTypeFrom(alias);
        mapper.resolveTypeFrom(alias);

        // Then
        assertThat(warnings()).singleElement().satisfies(warning -> assertThat(warning.getFormattedMessage())
                .contains(UNLISTED_APPSMITH_CLASS));
    }

    private static Stream<String> valuesThatAreNotAppsmithClassNames() {
        return Stream.of(
                MutableInt.class.getName(),
                UNLISTED_APPSMITH_CLASS + "\nsecond line",
                "com.appsmith.server.unlisted." + "A".repeat(PersistedTypeInformationMapper.MAX_CLASS_NAME_LENGTH));
    }

    @ParameterizedTest
    @MethodSource("valuesThatAreNotAppsmithClassNames")
    void should_logFixedMessage_when_refusedValueIsNotAnAppsmithClassName(String storedValue) {
        // Given
        Alias alias = Alias.of(storedValue);

        // When
        mapper.resolveTypeFrom(alias);

        // Then
        assertThat(warningsThatNameAType()).isEmpty();
        assertThat(warnings()).singleElement().satisfies(warning -> assertThat(warning.getFormattedMessage())
                .doesNotContain(storedValue));
    }

    @Test
    void should_stopLoggingFixedMessage_when_refusalsExceedWindowLimit() {
        // Given
        int refusals = PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW + 5;

        // When
        for (int i = 0; i < refusals; i++) {
            mapper.resolveTypeFrom(Alias.of("org.example.Type" + i));
        }

        // Then
        assertThat(warnings()).hasSize(PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW);
    }

    @Test
    void should_logFixedMessageAgain_when_nextWindowStarts() {
        // Given
        for (int i = 0; i <= PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW; i++) {
            mapper.resolveTypeFrom(Alias.of("org.example.Type" + i));
        }

        // When
        clock.advanceMillis(PersistedTypeInformationMapper.WINDOW_MILLIS);
        mapper.resolveTypeFrom(Alias.of("org.example.TypeInNextWindow"));

        // Then
        assertThat(warnings()).hasSize(PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW + 1);
    }

    @Test
    void should_logName_when_windowLimitIsReachedBeforeAppsmithTypeIsRefused() {
        // Given
        DefaultTypeMapper<Bson> typeMapper = new MongoConfig().typeMapper();
        for (int i = 0; i <= PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW; i++) {
            typeMapper.readType(new org.bson.Document(TYPE_KEY, "org.example.Type" + i));
        }

        // When
        typeMapper.readType(new org.bson.Document(TYPE_KEY, UNLISTED_APPSMITH_CLASS));
        typeMapper.readType(new org.bson.Document(TYPE_KEY, UNLISTED_APPSMITH_CLASS));

        // Then
        assertThat(warningsThatNameAType())
                .singleElement()
                .satisfies(warning -> assertThat(warning.getFormattedMessage()).contains(UNLISTED_APPSMITH_CLASS));
    }

    @Test
    void should_logFixedMessageWithinWindowLimit_when_namedTypeLimitIsReached() {
        // Given
        int refusalsAfterLimit = PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW + 5;
        List<String> unlistedClassNames =
                findClassNames((reader, factory) -> true, "com.appsmith.server.helpers").stream()
                        .limit(PersistedTypeInformationMapper.MAX_REPORTED_NAMES + refusalsAfterLimit)
                        .toList();
        assertThat(unlistedClassNames).hasSize(PersistedTypeInformationMapper.MAX_REPORTED_NAMES + refusalsAfterLimit);

        // When
        for (String className : unlistedClassNames) {
            mapper.resolveTypeFrom(Alias.of(className));
        }

        // Then
        assertThat(warningsThatNameAType()).hasSize(PersistedTypeInformationMapper.MAX_REPORTED_NAMES);
        assertThat(warnings())
                .hasSize(PersistedTypeInformationMapper.MAX_REPORTED_NAMES
                        + PersistedTypeInformationMapper.MAX_FIXED_WARNINGS_PER_WINDOW);
    }

    private static List<String> findClassNames(TypeFilter filter, String basePackage) {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(filter);
        return scanner.findCandidateComponents(basePackage).stream()
                .map(BeanDefinition::getBeanClassName)
                .sorted()
                .toList();
    }
}
