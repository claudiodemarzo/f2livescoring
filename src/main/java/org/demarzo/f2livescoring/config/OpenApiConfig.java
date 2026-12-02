package org.demarzo.f2livescoring.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.demarzo.f2livescoring.security.ApiKeyService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI f2OpenApi() {
        final String apiKeyScheme = "ApiKeyAuth";
        final String judgeCodeScheme = "JudgeCodeHeader";

        return new OpenAPI()
                .info(new Info()
                        .title("F2LiveScoring API")
                        .version("v1")
                        .description("FOSS, self-hostable Live Scoring & Functional Fitness Competition Management Backend (Circle21 open-source alternative). "
                                + "Supports REST /api/v1 endpoints and real-time STOMP WebSocket at /ws (/topic/heats/{heatId}, /topic/leaderboard/{divisionId}, /topic/broadcast, /topic/announcements, /topic/judge-notes).")
                        .license(new License().name("GPL-3.0").url("https://www.gnu.org/licenses/gpl-3.0.html")))
                .addSecurityItem(new SecurityRequirement().addList(apiKeyScheme))
                .components(new Components()
                        .addSecuritySchemes(apiKeyScheme, new SecurityScheme()
                                .name(ApiKeyService.HEADER_API_KEY)
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .description("Role-based shared API Key (ADMIN, HEAD_JUDGE, or JUDGE). Alternatively use Authorization: Bearer <key>."))
                        .addSecuritySchemes(judgeCodeScheme, new SecurityScheme()
                                .name(ApiKeyService.HEADER_JUDGE_CODE)
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .description("Optional judge roster code to identify which judge performs live scoring or writes judge notes.")));
    }
}
