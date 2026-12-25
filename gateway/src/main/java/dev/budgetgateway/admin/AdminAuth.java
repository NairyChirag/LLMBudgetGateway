package dev.budgetgateway.admin;

import dev.budgetgateway.auth.Hashes;
import dev.budgetgateway.config.GatewayProperties;
import dev.budgetgateway.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class AdminAuth implements WebMvcConfigurer, HandlerInterceptor {
    private final byte[] expected;

    AdminAuth(GatewayProperties properties) {
        this.expected = hash("Bearer " + properties.adminToken());
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String given = request.getHeader("Authorization");
        if (given == null || !MessageDigest.isEqual(expected, hash(given))) {
            throw new ApiException(401, "invalid_admin_token", "Admin token missing or wrong");
        }
        return true;
    }

    private static byte[] hash(String value) {
        return Hashes.sha256(value.getBytes(StandardCharsets.UTF_8));
    }
}
