package com.yangbin.yangbinaiagent.browser;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/** Fail-closed configuration for controlled Browser Use / Web Action Agent. */
@Component
@ConfigurationProperties(prefix = "app.browser-agent")
public class BrowserAgentProperties {
    private boolean enabled = false;
    private List<String> allowedHosts = List.of();
    private int maxSteps = 8;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public List<String> getAllowedHosts() { return allowedHosts; }
    public void setAllowedHosts(List<String> allowedHosts) { this.allowedHosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts); }
    public int getMaxSteps() { return maxSteps; }
    public void setMaxSteps(int maxSteps) { this.maxSteps = Math.max(1, Math.min(maxSteps, 20)); }
}
