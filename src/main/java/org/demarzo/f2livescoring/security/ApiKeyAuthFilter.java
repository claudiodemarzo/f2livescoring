package org.demarzo.f2livescoring.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.ErrorDto;
import org.demarzo.f2livescoring.exception.UnauthorizedException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private final ApiKeyService apiKeyService;
    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            AuthPrincipal principal = apiKeyService.resolve(
                    request.getHeader(ApiKeyService.HEADER_API_KEY),
                    request.getHeader(ApiKeyService.HEADER_AUTHORIZATION),
                    request.getHeader(ApiKeyService.HEADER_JUDGE_CODE),
                    request.getHeader(ApiKeyService.HEADER_ACTOR)
            );
            AuthContext.set(principal);
            filterChain.doFilter(request, response);
        } catch (UnauthorizedException ex) {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            ErrorDto error = new ErrorDto(
                    Instant.now(),
                    HttpStatus.UNAUTHORIZED.value(),
                    HttpStatus.UNAUTHORIZED.getReasonPhrase(),
                    ex.getMessage(),
                    request.getRequestURI(),
                    Map.of(),
                    null
            );
            objectMapper.writeValue(response.getWriter(), error);
        } finally {
            AuthContext.clear();
        }
    }
}
