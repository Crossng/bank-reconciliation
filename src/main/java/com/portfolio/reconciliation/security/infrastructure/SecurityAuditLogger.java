package com.portfolio.reconciliation.security.infrastructure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.authentication.event.LogoutSuccessEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.stereotype.Component;

@Component
class SecurityAuditLogger {

    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityAuditLogger.class);

    @EventListener
    void onAuthenticationSuccess(AuthenticationSuccessEvent event) {
        Authentication auth = event.getAuthentication();
        LOGGER.info("Security audit: event=LOGIN_SUCCESS user={} authorities={} remoteAddress={}",
                sanitize(auth.getName()), auth.getAuthorities(), remoteAddress(auth));
    }

    @EventListener
    void onAuthenticationFailure(AbstractAuthenticationFailureEvent event) {
        Authentication auth = event.getAuthentication();
        LOGGER.warn("Security audit: event=LOGIN_FAILURE user={} reason={} remoteAddress={}",
                sanitize(auth.getName()), event.getException().getClass().getSimpleName(), remoteAddress(auth));
    }

    @EventListener
    void onLogoutSuccess(LogoutSuccessEvent event) {
        Authentication auth = event.getAuthentication();
        LOGGER.info("Security audit: event=LOGOUT_SUCCESS user={} remoteAddress={}",
                sanitize(auth.getName()), remoteAddress(auth));
    }

    private static String remoteAddress(Authentication auth) {
        if (auth != null && auth.getDetails() instanceof WebAuthenticationDetails details) {
            return sanitize(details.getRemoteAddress());
        }
        return "-";
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ").strip();
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }
}
