package com.yangbin.yangbinaiagent.voice;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/** Fail-closed configuration for optional voice STT/TTS gateway endpoints. */
@Component
@ConfigurationProperties(prefix = "app.voice")
public class VoiceProperties {
    private boolean enabled = false;
    private List<String> allowedHosts = List.of();
    private int maxChars = 4000;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public List<String> getAllowedHosts() { return allowedHosts; }
    public void setAllowedHosts(List<String> allowedHosts) { this.allowedHosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts); }
    public int getMaxChars() { return maxChars; }
    public void setMaxChars(int maxChars) { this.maxChars = maxChars; }
}
