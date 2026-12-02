package org.demarzo.f2livescoring.security;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.demarzo.f2livescoring.exception.ForbiddenException;
import org.demarzo.f2livescoring.exception.UnauthorizedException;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

import java.security.Principal;

@Slf4j
@Component
@RequiredArgsConstructor
public class StompAuthChannelInterceptor implements ChannelInterceptor {

    private final ApiKeyService apiKeyService;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }

        StompCommand command = accessor.getCommand();
        if (StompCommand.CONNECT.equals(command)) {
            AuthPrincipal principal = apiKeyService.resolve(
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_API_KEY),
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_AUTHORIZATION),
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_JUDGE_CODE),
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_ACTOR)
            );
            accessor.setUser(new StompPrincipal(principal));
            log.debug("STOMP CONNECT authenticated as role={}, actor={}", principal.role(), principal.actor());
        } else if (StompCommand.SUBSCRIBE.equals(command)) {
            String destination = accessor.getDestination();
            if (destination != null && destination.startsWith("/topic/judge-notes")) {
                requireRole(accessor.getUser(), Role.JUDGE, "Subscribing to judge-notes requires JUDGE role");
            }
        } else if (StompCommand.SEND.equals(command)) {
            String destination = accessor.getDestination();
            if (destination != null) {
                if (destination.contains("/timer")) {
                    requireRole(accessor.getUser(), Role.HEAD_JUDGE, "Timer control requires HEAD_JUDGE role");
                } else if (destination.startsWith("/app/heats/") || destination.startsWith("/app/judge-notes")) {
                    requireRole(accessor.getUser(), Role.JUDGE, "Live judging requires JUDGE role");
                }
            }
        }

        return message;
    }

    private void requireRole(Principal user, Role required, String reason) {
        AuthPrincipal principal = (user instanceof StompPrincipal sp)
                ? sp.getAuthPrincipal()
                : AuthPrincipal.ANONYMOUS;
        if (!principal.atLeast(required)) {
            if (principal.role() == Role.PUBLIC) {
                throw new UnauthorizedException(reason);
            }
            throw new ForbiddenException(reason);
        }
    }
}
