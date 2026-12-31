package com.appsmith.server.controllers.ce;

import com.appsmith.external.views.Views;
import com.appsmith.server.constants.Url;
import com.appsmith.server.dtos.BannerDTO;
import com.appsmith.server.dtos.ResponseDTO;
import com.appsmith.server.services.BannerService;
import com.fasterxml.jackson.annotation.JsonView;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import reactor.core.publisher.Mono;

import java.util.List;

@RequestMapping(Url.BANNER_URL)
public class BannerControllerCE {

    private final BannerService bannerService;

    public BannerControllerCE(BannerService bannerService) {
        this.bannerService = bannerService;
    }

    @JsonView(Views.Public.class)
    @GetMapping
    public Mono<ResponseDTO<List<BannerDTO>>> getBanners() {
        return bannerService.getBanners().map(banners -> new ResponseDTO<>(HttpStatus.OK, banners));
    }
}
