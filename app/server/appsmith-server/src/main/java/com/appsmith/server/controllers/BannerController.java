package com.appsmith.server.controllers;

import com.appsmith.server.constants.Url;
import com.appsmith.server.controllers.ce.BannerControllerCE;
import com.appsmith.server.services.BannerService;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(Url.BANNER_URL)
public class BannerController extends BannerControllerCE {

    public BannerController(BannerService bannerService) {
        super(bannerService);
    }
}
