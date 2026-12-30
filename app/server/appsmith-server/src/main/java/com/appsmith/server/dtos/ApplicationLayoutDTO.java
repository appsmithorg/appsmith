package com.appsmith.server.dtos;

import com.appsmith.external.views.Views;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonView;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * The request and the response of the route that sets the layout type of an application
 * (the canvas size in the editor).
 * It has one property, {@code type}. The route refuses a request that has any other property.
 * Every route that binds this class as a request body must call {@link #hasUnknownProperty()}
 * and refuse the request when it returns true.
 */
@NoArgsConstructor
public class ApplicationLayoutDTO {

    @Getter
    @JsonView(Views.Public.class)
    private String type;

    private boolean unknownPropertyPresent;

    /**
     * For server code only. JSON reading does not use this constructor, so a request body that is
     * a JSON string and not a JSON object is refused.
     */
    @JsonCreator(mode = JsonCreator.Mode.DISABLED)
    public ApplicationLayoutDTO(String type) {
        this.type = type;
    }

    /**
     * Keeps the value only when it is a JSON string. A number, an object, an array or a boolean
     * is stored as null, so the service refuses it in the same way as a missing value.
     */
    public void setType(Object type) {
        this.type = type instanceof String text ? text : null;
    }

    /**
     * Records that the request has a property other than {@code type}. It keeps neither the name
     * nor the value, so neither can reach an error message or a log line.
     */
    @JsonAnySetter
    public void markUnknownProperty(String name, Object value) {
        this.unknownPropertyPresent = true;
    }

    public boolean hasUnknownProperty() {
        return unknownPropertyPresent;
    }
}
