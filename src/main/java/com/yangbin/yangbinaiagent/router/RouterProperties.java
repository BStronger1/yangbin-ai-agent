package com.yangbin.yangbinaiagent.router;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.util.*;

/** Administrator supplied settings. Never stringify tier credentials. */
@Component
@ConfigurationProperties(prefix = "app.router")
public class RouterProperties {
    public static final List<String> BUDGET_MODES = List.of("economy", "balanced", "quality");
    static final List<String> TIER_NAMES = List.of("local", "flash", "pro", "mm_ocr_text", "mm_local_vlm", "mm_cloud_vlm");
    private boolean enabled, shadowOnly, multimodalEnabled;
    private boolean cascadeEnabled = false;
    private double cascadeMinFaithfulness = 0.70, cascadeConfidenceReviewFloor = 0.65;
    private int cascadeMaxEscalations = 1;
    private String baseUrl = "http://127.0.0.1:18129", defaultBudgetMode = "balanced", canaryUsers = "";
    private Set<String> canaryUserIds = Set.of();
    private int timeoutMs = 250, circuitFailureThreshold = 3;
    private long circuitCooldownMs = 30000;
    private Map<String,Tier> tiers = new LinkedHashMap<>();
    public RouterProperties() {
        for (String tier : TIER_NAMES) tiers.put(tier, new Tier());
    }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public boolean isCascadeEnabled() { return cascadeEnabled; }
    public void setCascadeEnabled(boolean value) { cascadeEnabled = value; }
    public double getCascadeMinFaithfulness() { return cascadeMinFaithfulness; }
    public void setCascadeMinFaithfulness(double value) { cascadeMinFaithfulness = threshold(value, 0.70); }
    public double getCascadeConfidenceReviewFloor() { return cascadeConfidenceReviewFloor; }
    public void setCascadeConfidenceReviewFloor(double value) { cascadeConfidenceReviewFloor = threshold(value, 0.65); }
    public int getCascadeMaxEscalations() { return cascadeMaxEscalations; }
    public void setCascadeMaxEscalations(int value) { cascadeMaxEscalations = Math.max(0, Math.min(1, value)); }
    private static double threshold(double value, double fallback) {
        return Double.isFinite(value) ? Math.max(0, Math.min(1, value)) : fallback;
    }
    public boolean isMultimodalEnabled() { return multimodalEnabled; }
    public void setMultimodalEnabled(boolean value) { multimodalEnabled = value; }
    public boolean isShadowOnly() { return shadowOnly; }
    public void setShadowOnly(boolean value) { shadowOnly = value; }
    public String getCanaryUsers() { return canaryUsers; }
    public void setCanaryUsers(String value) {
        canaryUsers = value == null ? "" : value;
        Set<String> parsed = new LinkedHashSet<>();
        for (String token : canaryUsers.split("[,;]+")) {
            String trimmed = token.strip();
            if (!trimmed.isEmpty() && trimmed.matches("[a-zA-Z0-9_-]{1,64}") && parsed.size() < 256) {
                parsed.add(trimmed);
            }
        }
        canaryUserIds = Collections.unmodifiableSet(parsed);
    }
    public Set<String> getCanaryUserIds() { return canaryUserIds; }
    public boolean isCanaryUser(String userId) { return userId != null && canaryUserIds.contains(userId); }
    public boolean effectiveShadowOnly(String userId) { return shadowOnly && !isCanaryUser(userId); }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String value) { baseUrl = normalizeUrl(value); }
    public int getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(int value) { timeoutMs = Math.max(50, Math.min(5000, value)); }
    public String getDefaultBudgetMode() { return defaultBudgetMode; }
    public void setDefaultBudgetMode(String value) { defaultBudgetMode = normalizeBudgetMode(value); }
    public int getCircuitFailureThreshold() { return circuitFailureThreshold; }
    public void setCircuitFailureThreshold(int value) { circuitFailureThreshold = Math.max(1, Math.min(1000, value)); }
    public long getCircuitCooldownMs() { return circuitCooldownMs; }
    public void setCircuitCooldownMs(long value) { circuitCooldownMs = Math.max(1, Math.min(3600000, value)); }
    public Map<String,Tier> getTiers() { return tiers; }
    public void setTiers(Map<String,Tier> value) { tiers = value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value); }
    public static String normalizeBudgetMode(String value) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return BUDGET_MODES.contains(normalized) ? normalized : "balanced";
    }
    public static String normalizeUrl(String value) {
        try {
            if (value == null || value.isBlank() || value.length() > 2048) throw new IllegalArgumentException();
            URI uri = URI.create(value.strip());
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() < -1 || uri.getPort() > 65535) throw new IllegalArgumentException();
            String path = Objects.toString(uri.getRawPath(), "").toLowerCase(Locale.ROOT);
            if (path.contains("..") || path.contains("%2e") || path.contains("%2f") || path.contains("\\")) throw new IllegalArgumentException();
            return uri.toASCIIString().replaceAll("/+$", "");
        } catch (IllegalArgumentException ex) { throw new IllegalArgumentException("Invalid router HTTP(S) endpoint"); }
    }
    public static class Tier {
        private String model = "", baseUrl = "", apiKey = "";
        public String getModel() { return model; }
        public void setModel(String value) { model = value == null ? "" : value.strip(); }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String value) { baseUrl = value == null || value.isBlank() ? "" : normalizeUrl(value); }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String value) { apiKey = value == null ? "" : value; }
        public boolean configured() { return !model.isBlank() && !baseUrl.isBlank(); }
        @Override public String toString() { return "RouterTier[credentials=REDACTED]"; }
    }
}
