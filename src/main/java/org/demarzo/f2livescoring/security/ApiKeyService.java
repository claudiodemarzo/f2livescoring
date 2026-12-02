package org.demarzo.f2livescoring.security;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.config.F2Properties;
import org.demarzo.f2livescoring.exception.UnauthorizedException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Service
@RequiredArgsConstructor
public class ApiKeyService {

    public static final String HEADER_API_KEY = "X-API-Key";
    public static final String HEADER_AUTHORIZATION = "Authorization";
    public static final String HEADER_JUDGE_CODE = "X-Judge-Code";
    public static final String HEADER_ACTOR = "X-Actor";

    private final F2Properties properties;

    public AuthPrincipal resolve(String apiKeyHeader, String authorizationHeader, String judgeCodeHeader, String actorHeader) {
        String judgeCode = clean(judgeCodeHeader);
        String explicitActor = clean(actorHeader);

        if (!properties.getSecurity().isEnabled()) {
            String actor = explicitActor != null ? explicitActor : (judgeCode != null ? "Judge:" + judgeCode : "local-admin");
            return new AuthPrincipal(Role.ADMIN, actor, judgeCode);
        }

        String token = extractToken(apiKeyHeader, authorizationHeader);
        if (token == null) {
            return new AuthPrincipal(Role.PUBLIC, explicitActor != null ? explicitActor : "public", judgeCode);
        }

        F2Properties.Security sec = properties.getSecurity();
        if (matches(token, sec.getAdminKey())) {
            return new AuthPrincipal(Role.ADMIN, explicitActor != null ? explicitActor : "admin", judgeCode);
        }
        if (matches(token, sec.getHeadJudgeKey())) {
            String actor = explicitActor != null ? explicitActor : (judgeCode != null ? "HeadJudge:" + judgeCode : "head-judge");
            return new AuthPrincipal(Role.HEAD_JUDGE, actor, judgeCode);
        }
        if (matches(token, sec.getJudgeKey())) {
            String actor = explicitActor != null ? explicitActor : (judgeCode != null ? "Judge:" + judgeCode : "judge");
            return new AuthPrincipal(Role.JUDGE, actor, judgeCode);
        }

        throw new UnauthorizedException("Invalid API key");
    }

    private String extractToken(String apiKeyHeader, String authorizationHeader) {
        String key = clean(apiKeyHeader);
        if (key != null) {
            return key;
        }
        String auth = clean(authorizationHeader);
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return clean(auth.substring(7));
        }
        return null;
    }

    private boolean matches(String provided, String configured) {
        if (provided == null || configured == null || configured.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                configured.getBytes(StandardCharsets.UTF_8)
        );
    }

    private String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
