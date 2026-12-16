package com.yangbin.yangbinaiagent.channel;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Fail-closed configuration for enterprise IM channel webhook bridges (Feishu / DingTalk / Telegram). */
@Component
@ConfigurationProperties(prefix = "app.channels")
public class ChannelProperties {
    private boolean enabled = false;
    private String feishuSecret = "";
    private String dingtalkSecret = "";
    private String telegramSecret = "";
    private long replayWindowSeconds = 300;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getFeishuSecret() { return feishuSecret; }
    public void setFeishuSecret(String feishuSecret) { this.feishuSecret = feishuSecret == null ? "" : feishuSecret; }

    public String getDingtalkSecret() { return dingtalkSecret; }
    public void setDingtalkSecret(String dingtalkSecret) { this.dingtalkSecret = dingtalkSecret == null ? "" : dingtalkSecret; }

    public String getTelegramSecret() { return telegramSecret; }
    public void setTelegramSecret(String telegramSecret) { this.telegramSecret = telegramSecret == null ? "" : telegramSecret; }

    public long getReplayWindowSeconds() { return replayWindowSeconds; }
    public void setReplayWindowSeconds(long replayWindowSeconds) {
        this.replayWindowSeconds = Math.max(10, Math.min(3600, replayWindowSeconds));
    }

    public String secretForPlatform(String platform) {
        if (platform == null) return "";
        return switch (platform.toLowerCase()) {
            case "feishu" -> feishuSecret;
            case "dingtalk" -> dingtalkSecret;
            case "telegram" -> telegramSecret;
            default -> "";
        };
    }
}
