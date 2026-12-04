package com.glqyu.storeit.service;

import com.glqyu.storeit.mapper.SessionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * 周期性清理过期会话与失效（过期/达上限）的分享记录。
 * 依赖 {@code @EnableScheduling}（见 StoreitApplication）。
 */
@Component
public class CleanupTask {
    private static final Logger log = LoggerFactory.getLogger(CleanupTask.class);

    private final SessionMapper sessionMapper;
    private final ShareService shareService;
    private final FileService fileService;
    private final LoginThrottle loginThrottle;
    private final SharePasswordThrottle sharePasswordThrottle;

    public CleanupTask(SessionMapper sessionMapper,
                       ShareService shareService,
                       FileService fileService,
                       LoginThrottle loginThrottle,
                       SharePasswordThrottle sharePasswordThrottle) {
        this.sessionMapper = sessionMapper;
        this.shareService = shareService;
        this.fileService = fileService;
        this.loginThrottle = loginThrottle;
        this.sharePasswordThrottle = sharePasswordThrottle;
    }

    // 每小时整点执行一次
    @Scheduled(cron = "0 0 * * * *")
    public void cleanup() {
        try {
            long now = Instant.now().getEpochSecond();
            int sessions = sessionMapper.deleteExpired(now);
            int shares = shareService.cleanup();
            fileService.cleanStaleChunks();
            loginThrottle.purgeExpired(now);
            sharePasswordThrottle.purgeExpired(now);
            shareService.purgeExpiredRangeLeases(now);
            if (sessions > 0 || shares > 0) {
                log.info("Cleanup done: removed {} expired sessions, {} expired/maxed shares", sessions, shares);
            }
        } catch (Exception e) {
            log.warn("Scheduled cleanup failed: {}", e.toString());
        }
    }
}
