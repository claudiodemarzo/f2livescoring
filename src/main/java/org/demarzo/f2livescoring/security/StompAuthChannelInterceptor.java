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
import org.springframework.util.AntPathMatcher;

import java.security.Principal;
import java.util.ArrayDeque;
import java.util.Deque;

@Slf4j
@Component
@RequiredArgsConstructor
public class StompAuthChannelInterceptor implements ChannelInterceptor {

    private static final String PRIVATE_JUDGE_NOTES_TOPIC = "/topic/judge-notes";
    private static final AntPathMatcher ANT_PATH_MATCHER = new AntPathMatcher();

    private final ApiKeyService apiKeyService;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }

        StompCommand command = accessor.getCommand();
        if (StompCommand.CONNECT.equals(command) || StompCommand.STOMP.equals(command)) {
            AuthPrincipal principal = apiKeyService.resolve(
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_API_KEY),
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_AUTHORIZATION),
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_JUDGE_CODE),
                    accessor.getFirstNativeHeader(ApiKeyService.HEADER_ACTOR)
            );
            accessor.setUser(new StompPrincipal(principal));
            log.debug("STOMP {} authenticated as role={}, actor={}", command, principal.role(), principal.actor());
        } else if (StompCommand.SUBSCRIBE.equals(command)) {
            String raw = accessor.getDestination() != null ? accessor.getDestination().trim() : null;
            String normalized = normalizeDestination(raw);
            if (raw != null && isRestrictedSubscription(raw, normalized)) {
                requireRole(accessor.getUser(), Role.JUDGE, "Subscribing to judge-notes or wildcard topics requires JUDGE role");
            }
        } else if (StompCommand.SEND.equals(command)) {
            String raw = accessor.getDestination() != null ? accessor.getDestination().trim() : null;
            String normalized = normalizeDestination(raw);
            if (raw == null
                    || !raw.startsWith("/app/")
                    || containsDotDotSegment(raw)
                    || normalized == null
                    || !normalized.startsWith("/app/")) {
                rejectDirectBrokerSend(accessor.getUser(), raw);
            }
            if (normalized.endsWith("/timer") || normalized.contains("/timer/")) {
                requireRole(accessor.getUser(), Role.HEAD_JUDGE, "Timer control requires HEAD_JUDGE role");
            } else if (normalized.startsWith("/app/heats/")
                    || normalized.equals("/app/judge-notes")
                    || normalized.startsWith("/app/judge-notes/")) {
                requireRole(accessor.getUser(), Role.JUDGE, "Live judging requires JUDGE role");
            } else {
                requireRole(accessor.getUser(), Role.JUDGE, "STOMP commands require JUDGE role");
            }
        }

        return message;
    }

    private boolean isRestrictedSubscription(String rawDestination, String normalizedDestination) {
        if (rawDestination.equals(PRIVATE_JUDGE_NOTES_TOPIC)
                || rawDestination.startsWith(PRIVATE_JUDGE_NOTES_TOPIC + "/")) {
            return true;
        }
        if (normalizedDestination != null
                && (normalizedDestination.equals(PRIVATE_JUDGE_NOTES_TOPIC)
                || normalizedDestination.startsWith(PRIVATE_JUDGE_NOTES_TOPIC + "/"))) {
            return true;
        }
        // DefaultSubscriptionRegistry evaluates raw destinations with AntPathMatcher (*, **, ?, {var})
        if (containsAntWildcardOrTraversal(rawDestination)
                || (normalizedDestination != null && containsAntWildcardOrTraversal(normalizedDestination))) {
            return true;
        }
        return ANT_PATH_MATCHER.isPattern(rawDestination)
                || ANT_PATH_MATCHER.match(rawDestination, PRIVATE_JUDGE_NOTES_TOPIC)
                || (normalizedDestination != null
                && (ANT_PATH_MATCHER.isPattern(normalizedDestination)
                || ANT_PATH_MATCHER.match(normalizedDestination, PRIVATE_JUDGE_NOTES_TOPIC)));
    }

    private boolean containsAntWildcardOrTraversal(String destination) {
        return destination.contains("*")
                || destination.contains("?")
                || destination.contains("{")
                || destination.contains("}")
                || containsDotDotSegment(destination);
    }

    private boolean containsDotDotSegment(String destination) {
        for (String segment : destination.split("/")) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private void rejectDirectBrokerSend(Principal user, String destination) {
        AuthPrincipal principal = (user instanceof StompPrincipal sp)
                ? sp.getAuthPrincipal()
                : AuthPrincipal.ANONYMOUS;
        String reason = "Direct client SEND to destination '" + destination + "' is not permitted";
        if (principal.role() == Role.PUBLIC) {
            throw new UnauthorizedException(reason);
        }
        throw new ForbiddenException(reason);
    }

    static String normalizeDestination(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] segments = trimmed.split("/");
        Deque<String> stack = new ArrayDeque<>();
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!stack.isEmpty()) {
                    stack.removeLast();
                }
            } else {
                stack.addLast(segment);
            }
        }
        return "/" + String.join("/", stack);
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
