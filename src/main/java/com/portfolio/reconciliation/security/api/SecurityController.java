package com.portfolio.reconciliation.security.api;

import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SecurityController {

    @GetMapping("/api/session")
    Session session(Principal principal, HttpServletRequest request) {
        return new Session(principal.getName(), request.isUserInRole("REVIEWER") ? "REVIEWER" : "OPERATOR");
    }

    @GetMapping("/api/csrf")
    Token csrf(CsrfToken token) {
        return new Token(token.getHeaderName(), token.getToken());
    }

    record Token(String headerName, String token) {}
    record Session(String username, String role) {}
}
