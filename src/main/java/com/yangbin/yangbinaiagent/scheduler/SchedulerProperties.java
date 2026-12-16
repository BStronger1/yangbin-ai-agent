package com.yangbin.yangbinaiagent.scheduler;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Fail-closed configuration for background Cron & Webhook autonomous execution. */
@Component
@ConfigurationProperties(prefix = "app.scheduler")
public class SchedulerProperties {
    private boolean enabled = false;
    private long webhookReplayWindowSec = 300;
    private double maxUsdPerRunCap = 2.0;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getWebhookReplayWindowSec() { return webhookReplayWindowSec; }
    public void setWebhookReplayWindowSec(long webhookReplayWindowSec) { this.webhookReplayWindowSec = webhookReplayWindowSec; }
    public double getMaxUsdPerRunCap() { return maxUsdPerRunCap; }
    public void setMaxUsdPerRunCap(double maxUsdPerRunCap) { this.maxUsdPerRunCap = maxUsdPerRunCap; }
}
