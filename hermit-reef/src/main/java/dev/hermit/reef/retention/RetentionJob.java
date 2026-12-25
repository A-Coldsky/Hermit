package dev.hermit.reef.retention;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final RetentionService retentionService;

    public RetentionJob(RetentionService retentionService) {
        this.retentionService = retentionService;
    }

    @Scheduled(cron = "${hermit.reef.retention-cron:0 0 3 * * *}", zone = "UTC")
    public void purgeExpiredReports() {
        PurgeCounts counts = retentionService.purge();
        if (counts.total() > 0) {
            log.info("retention purge completed: {}", RetentionController.auditDetail(counts));
        }
    }
}
