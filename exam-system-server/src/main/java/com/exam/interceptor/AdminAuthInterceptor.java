package com.exam.interceptor;

import com.exam.utils.RedisUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 管理员写操作鉴权拦截器
 *
 * 背景：系统此前完全没有服务端权限校验，任何人拿到地址就能直接调用
 * POST/DELETE 接口删题目、改成绩，属于严重安全漏洞。
 *
 * 策略（最小侵入）：
 * 1. 只拦截"管理类"路径的写操作（POST/PUT/DELETE），读操作全部放行，不影响前台浏览；
 * 2. 学生考试链路（/api/exams/**）、视频观看点赞投稿（/api/videos/*）不在拦截范围，避免影响正常使用；
 * 3. 校验登录时写入 Redis 的 token，角色必须是 admin。
 */
@Component
@Slf4j
public class AdminAuthInterceptor implements HandlerInterceptor {

    /** 登录 token 在 Redis 中的键前缀 */
    public static final String TOKEN_KEY_PREFIX = "login:token:";

    @Autowired
    private RedisUtils redisUtils;

    /** 需要管理员权限的接口路径前缀（只对这些路径的写操作生效） */
    private static final String[] PROTECTED_PREFIXES = {
            "/api/questions",
            "/api/papers",
            "/api/categories",
            "/api/video-categories",
            "/api/banners",
            "/api/notices",
            "/api/admin",
            "/api/exam-records"
    };

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String method = request.getMethod();

        // 读操作和预检请求直接放行
        if ("GET".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return true;
        }

        String path = request.getRequestURI();
        boolean needAuth = false;
        for (String prefix : PROTECTED_PREFIXES) {
            if (path.startsWith(prefix)) {
                needAuth = true;
                break;
            }
        }
        if (!needAuth) {
            return true;
        }

        String token = resolveToken(request);
        String role = null;
        if (token != null && !token.isEmpty()) {
            Object cached = redisUtils.get(TOKEN_KEY_PREFIX + token);
            role = cached == null ? null : String.valueOf(cached);
        }

        if (!"admin".equals(role)) {
            log.warn("拦截未授权写操作: {} {}, token={}", method, path, token == null ? "无" : "无效");
            writeUnauthorized(response);
            return false;
        }
        return true;
    }

    /**
     * 从请求头中取出 token，兼容 "Bearer xxx" 和直接传 token 两种写法
     */
    private String resolveToken(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth != null && !auth.trim().isEmpty()) {
            String value = auth.trim();
            return value.startsWith("Bearer ") ? value.substring(7).trim() : value;
        }
        return request.getHeader("X-Admin-Token");
    }

    /**
     * 返回业务层可识别的未授权响应
     * 注意：HTTP 状态码保持 200，body 里用 code=401，这样前端响应拦截器能给出中文提示，
     * 而不是弹出"网络错误"这种让人摸不着头脑的提示
     */
    private void writeUnauthorized(HttpServletResponse response) throws Exception {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"code\":401,\"message\":\"未登录或登录已过期，请重新登录管理员账号\",\"data\":null}");
    }
}
