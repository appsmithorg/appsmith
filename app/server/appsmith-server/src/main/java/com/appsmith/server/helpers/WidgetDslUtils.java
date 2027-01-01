package com.appsmith.server.helpers;

import com.appsmith.server.constants.FieldName;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the list fields of a widget in a page DSL. The DSL comes from API clients, so a field can hold any JSON type.
 */
public class WidgetDslUtils {

    private static final int MAX_NAME_LENGTH = 100;

    private WidgetDslUtils() {}

    /**
     * Returns the list that a widget field holds.
     * <ul>
     *   <li>A missing or null field returns null.</li>
     *   <li>An empty object is replaced in the widget with an empty list, and that list is returned.</li>
     *   <li>Any other type gives a bad request error that names the widget and the field.</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    public static ArrayList<Object> getListField(Map<String, Object> widget, String fieldName) {
        Object value = widget.get(fieldName);
        if (value == null) {
            return null;
        }
        if (value instanceof ArrayList) {
            return (ArrayList<Object>) value;
        }
        ArrayList<Object> list;
        if (value instanceof List<?> otherList) {
            list = new ArrayList<>(otherList);
        } else if (value instanceof Map<?, ?> map && map.isEmpty()) {
            list = new ArrayList<>();
        } else {
            throw badRequest(widget, fieldName, "must be a list");
        }
        widget.put(fieldName, list);
        return list;
    }

    /**
     * Returns an entry of a list field as an object. An entry of another type, or a null entry, gives a bad request
     * error that names the widget and the field.
     */
    public static Map<String, Object> getObjectEntry(Map<String, Object> widget, String fieldName, Object entry) {
        if (entry instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> object = (Map<String, Object>) entry;
            return object;
        }
        throw badRequest(widget, fieldName, "must hold only objects");
    }

    /**
     * Checks the types of {@code dynamicBindingPathList} and {@code children} in a DSL, with the same rules as the
     * layout save. Empty objects in these fields are replaced with empty lists.
     * <ul>
     *   <li>The {@code children} of the root widget are always checked.</li>
     *   <li>Nothing else is checked in a widget that has no name. The layout save does not look inside it.</li>
     * </ul>
     */
    public static void checkListFields(Map<String, Object> rootWidget) {
        if (rootWidget == null) {
            return;
        }
        getListField(rootWidget, FieldName.CHILDREN);
        checkWidget(rootWidget);
    }

    private static void checkWidget(Map<String, Object> widget) {
        if (widget.get(FieldName.WIDGET_NAME) == null) {
            return;
        }

        ArrayList<Object> bindingPaths = getListField(widget, FieldName.DYNAMIC_BINDING_PATH_LIST);
        if (bindingPaths != null) {
            bindingPaths.forEach(entry -> getObjectEntry(widget, FieldName.DYNAMIC_BINDING_PATH_LIST, entry));
        }

        ArrayList<Object> children = getListField(widget, FieldName.CHILDREN);
        if (children == null) {
            return;
        }
        for (Object child : children) {
            // The layout save drops a null child.
            if (child != null) {
                checkWidget(getObjectEntry(widget, FieldName.CHILDREN, child));
            }
        }
    }

    private static AppsmithException badRequest(Map<String, Object> widget, String fieldName, String rule) {
        return new AppsmithException(
                AppsmithError.GENERIC_BAD_REQUEST,
                String.format("%s of %s %s.", fieldName, describe(widget.get(FieldName.WIDGET_NAME)), rule));
    }

    /**
     * Names the widget for an error message. The name comes from the client, and the message is also logged. So only a
     * text name is used, cut to {@link #MAX_NAME_LENGTH} characters. Control characters, line breaks and characters
     * that change the text direction become spaces.
     */
    private static String describe(Object widgetName) {
        if (!(widgetName instanceof String name)) {
            return "a widget without a valid name";
        }
        String shortName = name.length() > MAX_NAME_LENGTH ? name.substring(0, MAX_NAME_LENGTH) + "..." : name;
        return "the widget " + shortName.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
    }
}
