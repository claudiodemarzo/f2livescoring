package org.demarzo.f2livescoring.controller;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
@RequiredArgsConstructor
public class SpaForwardController {

    private static final String INDEX_LOCATION = "classpath:/static/index.html";

    private final ResourceLoader resourceLoader;

    @GetMapping(
            value = {
                    "/login",
                    "/heats",
                    "/lane/{heatId}/{laneNumber}",
                    "/scorecard/{heatId}/{laneNumber}",
                    "/head/{heatId}",
                    "/settings"
            },
            produces = MediaType.TEXT_HTML_VALUE
    )
    public String forwardSpaRoutes() {
        Resource index = resourceLoader.getResource(INDEX_LOCATION);
        if (!index.exists()) {
            throw new ResourceNotFoundException("Frontend static bundle is not built");
        }
        return "forward:/index.html";
    }
}
