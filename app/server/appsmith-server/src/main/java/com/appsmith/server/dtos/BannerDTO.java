package com.appsmith.server.dtos;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class BannerDTO {
    String key;
    String title;
    String body;
    // tone, icon and dismissMode are strings, so a value this version does not know still parses.
    String tone;
    String icon;
    String ctaLabel;
    String ctaUrl;
    String dismissMode;
}
