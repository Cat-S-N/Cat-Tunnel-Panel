package com.admin.common.filter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpFilter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import java.io.IOException;

/** Prevent clients and intermediary caches from retaining token-protected subscription responses. */
@Component
public class SubscriptionNoStoreFilter extends HttpFilter {
    private static final String[] PATHS = {
            "/api/v1/open_api/sub",
            "/api/v1/open_api/clash",
            "/api/v1/open_api/clash/google-chatgpt",
            "/api/v1/open_api/quanx-source"
    };

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String path = request.getRequestURI();
        for (String candidate : PATHS) {
            if (candidate.equals(path)) {
                response.setHeader("Cache-Control", "no-store");
                response.setHeader("Pragma", "no-cache");
                response.setHeader("Expires", "0");
                break;
            }
        }
        chain.doFilter(request, response);
    }
}
