package com.admin.common.utils;

import javax.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;

public class IpUtils {

    public static String getIpAddr(HttpServletRequest request) {
        String ipAddress = null;
        try {
            ipAddress = request.getHeader("x-forwarded-for");
            if (ipAddress == null || ipAddress.length() == 0 || "unknown".equalsIgnoreCase(ipAddress)) {
                ipAddress = request.getHeader("Proxy-Client-IP");
            }
            if (ipAddress == null || ipAddress.length() == 0 || "unknown".equalsIgnoreCase(ipAddress)) {
                ipAddress = request.getHeader("WL-Proxy-Client-IP");
            }
            if (ipAddress == null || ipAddress.length() == 0 || "unknown".equalsIgnoreCase(ipAddress)) {
                ipAddress = request.getRemoteAddr();
                if ("127.0.0.1".equals(ipAddress)) {
                    try {
                        InetAddress inet = InetAddress.getLocalHost();
                        if (inet != null && inet.getHostAddress() != null) {
                            ipAddress = inet.getHostAddress();
                        }
                    } catch (UnknownHostException ignored) {
                    }
                }
            }
            // 对于通过多个代理的情况，第一个非 unknown 的 IP 为客户端真实 IP，多个 IP 按 ',' 分割（短 IP 串如 "1.1.1.1,2.2.2.2" 长度仅 15 同样必须分割）
            if (ipAddress != null && ipAddress.indexOf(',') >= 0) {
                for (String part : ipAddress.split(",")) {
                    String candidate = part.trim();
                    if (!candidate.isEmpty() && !"unknown".equalsIgnoreCase(candidate)) {
                        ipAddress = candidate;
                        break;
                    }
                }
            } else if (ipAddress != null) {
                ipAddress = ipAddress.trim();
            }
        } catch (Exception e) {
            ipAddress="";
        }
        return ipAddress;
    }


}
