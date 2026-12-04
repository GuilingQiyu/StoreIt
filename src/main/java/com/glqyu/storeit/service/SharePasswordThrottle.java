package com.glqyu.storeit.service;

import com.glqyu.storeit.util.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 分享提取码防暴力破解限流：同一 IP + token 错误 3 次后锁定半小时（1800 秒）。
 */
@Component
public class SharePasswordThrottle {
    public static final int MAX_FAILURES = 3;
    public static final long WINDOW_SECONDS = 30 * 60L;
    public static final String TOO_MANY_ATTEMPTS = "提取码错误次数过多，请半小时后再试";

    private final ConcurrentHashMap<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    public static String key(HttpServletRequest request, String token) {
        return ClientIpResolver.resolve(request) + "\n" + (token == null ? "" : token);
    }

    public boolean isBlocked(String key, long nowEpochSeconds) {
        Deque<Long> attempts = failures.get(key);
        if (attempts == null) {
            return false;
        }
        synchronized (attempts) {
            evict(attempts, nowEpochSeconds);
            if (attempts.isEmpty()) {
                failures.remove(key, attempts);
                return false;
            }
            return attempts.size() >= MAX_FAILURES;
        }
    }

    public void recordFailure(String key, long nowEpochSeconds) {
        if (failures.size() > 4096) {
            purgeExpired(nowEpochSeconds);
        }
        Deque<Long> attempts = failures.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (attempts) {
            evict(attempts, nowEpochSeconds);
            attempts.addLast(nowEpochSeconds);
        }
    }

    public void clear(String key) {
        failures.remove(key);
    }

    public void purgeExpired(long nowEpochSeconds) {
        for (Map.Entry<String, Deque<Long>> entry : failures.entrySet()) {
            Deque<Long> attempts = entry.getValue();
            synchronized (attempts) {
                evict(attempts, nowEpochSeconds);
                if (attempts.isEmpty()) {
                    failures.remove(entry.getKey(), attempts);
                }
            }
        }
    }

    private void evict(Deque<Long> attempts, long nowEpochSeconds) {
        long cutoff = nowEpochSeconds - WINDOW_SECONDS;
        while (!attempts.isEmpty() && attempts.peekFirst() <= cutoff) {
            attempts.removeFirst();
        }
    }
}
