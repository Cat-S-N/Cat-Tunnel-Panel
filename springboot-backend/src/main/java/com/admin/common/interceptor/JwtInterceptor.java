package com.admin.common.interceptor;


import com.admin.common.exception.UnauthorizedException;
import com.admin.common.utils.AccountLimits;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;


/**
 * JWT拦截器，验证用户是否登录且账号处于启用状态
 */
public class JwtInterceptor implements HandlerInterceptor {

    @Autowired(required = false)
    private UserMapper userMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = request.getHeader("Authorization");

        if (!StringUtils.hasText(token)) {
            throw new UnauthorizedException("未登录或token已过期");
        }

        if (!JwtUtil.validateToken(token)) {
            throw new UnauthorizedException("无效的token或token已过期");
        }

        if (userMapper != null) {
            Long userId = JwtUtil.getUserIdFromToken(token);
            if (userId == null) {
                throw new UnauthorizedException("无效的token或token已过期");
            }
            User user = userMapper.selectById(userId);
            if (user == null || AccountLimits.disabled(user.getStatus())) {
                throw new UnauthorizedException("账户已停用或不存在，请重新登录");
            }
        }

        return true;
    }
} 