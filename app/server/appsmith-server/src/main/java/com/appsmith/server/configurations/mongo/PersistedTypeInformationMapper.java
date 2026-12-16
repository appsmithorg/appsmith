package com.appsmith.server.configurations.mongo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.BeanClassLoaderAware;
import org.springframework.data.convert.SimpleTypeInformationMapper;
import org.springframework.data.convert.TypeInformationMapper;
import org.springframework.data.mapping.Alias;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.util.TypeInformation;

import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Resolves a stored type key to a class only when the class is a type that Appsmith persists. Any other value resolves
 * to no type, and the converter reads the document as its declared type.
 *
 * <p>A persisted type is a class in one of the {@link #PERSISTED_PACKAGES}, or an Appsmith class that carries the
 * {@link Document} annotation.
 *
 * <p>The rule applies to reads only. A write stores the class name of every type.
 *
 * <p>A class that is stored in a field of a supertype or of an untyped type must be a persisted type. Otherwise the
 * converter reads the value as the declared type of the field. When that read succeeds, the next save of the document
 * stores the value as the declared type.
 */
@Slf4j
public final class PersistedTypeInformationMapper implements TypeInformationMapper, BeanClassLoaderAware {

    /** Packages that hold persisted types. Each entry ends with a dot, so a match covers the package and below. */
    private static final List<String> PERSISTED_PACKAGES = List.of(
            "com.appsmith.external.models.",
            "com.appsmith.external.dtos.",
            "com.appsmith.server.domains.",
            "com.appsmith.server.dtos.");

    private static final String APPSMITH_PACKAGE = "com.appsmith.";

    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    static final int MAX_CLASS_NAME_LENGTH = 200;

    static final int MAX_REPORTED_NAMES = 64;

    static final int MAX_FIXED_WARNINGS_PER_WINDOW = 10;

    static final long WINDOW_MILLIS = 60_000;

    private final SimpleTypeInformationMapper delegate = new SimpleTypeInformationMapper();

    private final Clock clock;

    private final Object reportLock = new Object();

    private final Set<String> reportedNames = new HashSet<>();

    private long windowStartMillis;

    private int fixedWarningsInWindow;

    public PersistedTypeInformationMapper() {
        this(Clock.systemUTC());
    }

    PersistedTypeInformationMapper(Clock clock) {
        this.clock = clock;
    }

    @Override
    public TypeInformation<?> resolveTypeFrom(Alias alias) {
        String typeName = alias.mapTyped(String.class);
        if (typeName == null) {
            return null;
        }
        if (!isClassName(typeName)) {
            reportRefusal();
            return null;
        }
        if (isInPersistedPackage(typeName)) {
            return delegate.resolveTypeFrom(alias);
        }
        if (!typeName.startsWith(APPSMITH_PACKAGE)) {
            reportRefusal();
            return null;
        }
        TypeInformation<?> type = delegate.resolveTypeFrom(alias);
        if (type == null || type.getType().isAnnotationPresent(Document.class)) {
            return type;
        }
        reportRefusalOfAppsmithClass(typeName);
        return null;
    }

    @Override
    public Alias createAliasFor(TypeInformation<?> type) {
        return delegate.createAliasFor(type);
    }

    @Override
    public void setBeanClassLoader(ClassLoader classLoader) {
        delegate.setBeanClassLoader(classLoader);
    }

    static boolean isInPersistedPackage(String typeName) {
        for (String persistedPackage : PERSISTED_PACKAGES) {
            if (typeName.startsWith(persistedPackage)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isClassName(String typeName) {
        return typeName.length() <= MAX_CLASS_NAME_LENGTH
                && CLASS_NAME.matcher(typeName).matches();
    }

    /**
     * Writes a warning that names a refused Appsmith class. Each class is named once, and at most
     * {@link #MAX_REPORTED_NAMES} classes are named. After that limit, the warning has the fixed text.
     */
    private void reportRefusalOfAppsmithClass(String className) {
        boolean isFirstReport;
        synchronized (reportLock) {
            if (reportedNames.contains(className)) {
                return;
            }
            isFirstReport = reportedNames.size() < MAX_REPORTED_NAMES && reportedNames.add(className);
        }
        if (isFirstReport) {
            log.warn(
                    "The stored type {} is not a persisted type. The value is read as its declared type. "
                            + "If this class is stored in a field of another type, add it to the persisted types.",
                    className);
        } else {
            reportRefusal();
        }
    }

    /**
     * Writes a warning with a fixed text that holds no stored value. At most {@link #MAX_FIXED_WARNINGS_PER_WINDOW}
     * such warnings are written in one time window.
     */
    private void reportRefusal() {
        synchronized (reportLock) {
            long now = clock.millis();
            if (fixedWarningsInWindow == 0 || now - windowStartMillis >= WINDOW_MILLIS || now < windowStartMillis) {
                windowStartMillis = now;
                fixedWarningsInWindow = 0;
            }
            if (fixedWarningsInWindow >= MAX_FIXED_WARNINGS_PER_WINDOW) {
                return;
            }
            fixedWarningsInWindow++;
        }
        log.warn("A stored type key does not name a persisted type. The value is read as its declared type.");
    }
}
