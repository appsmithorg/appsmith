package com.appsmith.server.services.ce;

import com.appsmith.server.dtos.BannerDTO;
import reactor.core.publisher.Mono;

import java.util.List;

public interface BannerServiceCE {

    /**
     * Returns the in-app banners for the current user. Returns an empty list for an anonymous user and on any
     * failure. Does not signal an error for a signed-in user.
     */
    Mono<List<BannerDTO>> getBanners();
}
