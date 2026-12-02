package org.demarzo.f2livescoring.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "f2")
public class F2Properties {

    private Security security = new Security();
    private Cors cors = new Cors();
    private Error error = new Error();

    @Data
    public static class Security {
        private boolean enabled = true;
        private String adminKey = "f2-admin-dev-key";
        private String headJudgeKey = "f2-head-judge-dev-key";
        private String judgeKey = "f2-judge-dev-key";
    }

    @Data
    public static class Cors {
        private String allowedOrigins = "*";

        public List<String> getAllowedOriginList() {
            if (allowedOrigins == null || allowedOrigins.isBlank()) {
                return List.of("*");
            }
            return Arrays.stream(allowedOrigins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
    }

    @Data
    public static class Error {
        private boolean includeStacktrace = false;
    }
}
