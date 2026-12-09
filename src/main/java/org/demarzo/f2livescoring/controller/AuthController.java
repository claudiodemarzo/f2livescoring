package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.config.F2Properties;
import org.demarzo.f2livescoring.dto.AuthDtos.AuthMeResponse;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.AuthPrincipal;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Tag(name = "Authentication", description = "Inspect effective LAN API key role and security configuration")
public class AuthController {

    private final F2Properties properties;

    @GetMapping("/me")
    @Operation(summary = "Resolve the current caller role, actor identity, judge code, and security mode")
    public ResponseEntity<AuthMeResponse> me() {
        AuthPrincipal principal = AuthContext.current();
        return ResponseEntity.ok(new AuthMeResponse(
                principal.role(),
                principal.actor(),
                principal.judgeCode(),
                properties.getSecurity().isEnabled(),
                principal.atLeast(Role.JUDGE),
                principal.atLeast(Role.HEAD_JUDGE),
                principal.atLeast(Role.ADMIN)
        ));
    }
}
