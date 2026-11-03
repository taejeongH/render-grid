package io.rendergrid.server.common.config;

import io.rendergrid.server.common.exception.CommonErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class InternalApiAuthenticationFilter extends OncePerRequestFilter {
    private final byte[] expectedAuthorization;

    public InternalApiAuthenticationFilter(WorkerProperties workerProperties) {
        expectedAuthorization = ("Bearer " + workerProperties.apiToken()).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 내부 API 경로에만 공통 Bearer 인증을 적용하고 실패 응답은 고정 오류 코드로 반환한다.
     * 서블릿 경로 매개변수를 제거한 경로로 판정해 MVC의 실제 요청 해석과 맞춘다.
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        // MVC가 무시하는 경로 매개변수로 내부 API 인증을 우회하지 못하게 한다.
        String path = request.getServletPath().replaceAll(";[^/]*", "");
        if (path.equals("/api/v1/internal") || path.startsWith("/api/v1/internal/")) {
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !MessageDigest.isEqual(expectedAuthorization, authorization.getBytes(StandardCharsets.UTF_8))) {
                CommonErrorCode errorCode = CommonErrorCode.INTERNAL_API_UNAUTHORIZED;
                response.setStatus(errorCode.getStatus().value());
                response.setHeader("WWW-Authenticate", "Bearer");
                response.setContentType("application/json");
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write("{\"code\":\"" + errorCode.getCode() + "\",\"message\":\"" + errorCode.getMessage() + "\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
