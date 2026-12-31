package io.cloudweave.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** An unreachable identity service must not cause clients to discard valid credentials. */
final class IdentityAvailability extends OncePerRequestFilter {
    private final ObjectMapper json;

    IdentityAvailability(ObjectMapper json) {
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        try {
            chain.doFilter(request, response);
        } catch (AuthenticationServiceException unavailable) {
            if (response.isCommitted()) throw unavailable;
            response.setStatus(503);
            response.setContentType("application/json");
            json.writeValue(response.getOutputStream(),
                    new Fault(503, "IDENTITY_UNAVAILABLE", "身份服务暂不可用").problem());
        }
    }
}
