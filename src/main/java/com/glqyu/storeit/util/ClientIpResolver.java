package com.glqyu.storeit.util;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;

/**
 * 安全解析客户端真实 IP。仅当直连来源为回环或内网反代地址时，才信任 X-Forwarded-For / X-Real-IP。
 */
public final class ClientIpResolver {
    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String remoteAddr = request.getRemoteAddr();
        String base = remoteAddr == null ? "" : remoteAddr.trim();
        if (!isTrustedProxy(base)) {
            return base;
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            String first = (comma >= 0 ? xff.substring(0, comma) : xff).trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String xRealIp = request.getHeader("X-Real-IP");
        if (xRealIp != null && !xRealIp.isBlank()) {
            return xRealIp.trim();
        }
        return base;
    }

    static boolean isTrustedProxy(String addr) {
        if (addr == null || addr.isEmpty()) {
            return false;
        }
        String lower = addr.toLowerCase();
        if (lower.startsWith("127.")
                || "0:0:0:0:0:0:0:1".equals(lower)
                || "::1".equals(lower)
                || lower.startsWith("10.")
                || lower.startsWith("192.168.")
                || lower.startsWith("fc")
                || lower.startsWith("fd")
                || lower.startsWith("fe80:")) {
            return true;
        }
        try {
            InetAddress inet = InetAddress.getByName(addr);
            return inet.isLoopbackAddress() || inet.isSiteLocalAddress() || inet.isLinkLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }
}
