package com.appsmith.external.dtos;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class MultipartFormDataDTO {
    String name;
    String type;
    Object data;
    String dataFormat;

    public MultipartFormDataDTO(String name, String type, Object data) {
        this.name = name;
        this.type = type;
        this.data = data;
    }
}
