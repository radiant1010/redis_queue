package com.test.redis.demo.queue.operations;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

@Component
public class OperationsTokenFilter extends OncePerRequestFilter {
    private static final Set<String> PUBLIC_PATHS = Set.of("/", "/index.html", "/actuator/health");
    private final String token;

    public OperationsTokenFilter(@Value("${queue.ops.token:}") String token) { this.token = token; }

    // 정확히 일치하는 공개 경로만 허용한다 (대시보드 정적 화면과 UP/DOWN 헬스 체크).
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) && PUBLIC_PATHS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (token.isBlank()) {
            response.sendError(503, "Operations API disabled; configure QUEUE_OPS_TOKEN");
            return;
        }
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !MessageDigest.isEqual(
                ("Bearer " + token).getBytes(StandardCharsets.UTF_8), authorization.getBytes(StandardCharsets.UTF_8))) {
            response.sendError(401, "Bearer token required");
            return;
        }
        chain.doFilter(request, response);
    }
}
