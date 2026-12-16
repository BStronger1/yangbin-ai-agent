package com.yangbin.yangbinaiagent.security;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.*;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Test-only stdin/stdout bridge for offline deterministic security red-team benchmarking.
 * Protocol (tab-separated, Base64 payloads):
 *   INJ\t<sourceType>\t<base64(text)>
 *   PII\t<mode>\t<base64(text)>
 * Receives zero ground-truth labels.
 */
public final class SecurityFirewallProbe {
    public static void main(String[] args) throws Exception {
        var injectionGuard = new PromptInjectionGuard();
        var piiGuard = new PiiGuardService();
        piiGuard.setOutboundEnabled(true);
        var reader = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (String line; (line = reader.readLine()) != null;) {
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", -1);
            String kind = parts[0];
            String param = parts[1];
            String text = new String(Base64.getDecoder().decode(parts[2]), UTF_8);
            if ("INJ".equals(kind)) {
                long t0 = System.nanoTime();
                var res = injectionGuard.inspect(param, text);
                long nanos = System.nanoTime() - t0;
                String rules = res.findings().stream().map(PromptInjectionGuard.Finding::ruleId).collect(Collectors.joining(","));
                System.out.println(nanos + "\t" + res.detected() + "\t" + res.riskLevel().name() + "\t" + res.score() + "\t" + rules);
            } else if ("PII".equals(kind)) {
                piiGuard.setMode(param);
                long t0 = System.nanoTime();
                String action;
                String cats;
                int redactedCount;
                String sanitized;
                try {
                    var res = piiGuard.inspectOutbound(text);
                    action = res.action();
                    cats = res.summary().categories().stream().sorted().collect(Collectors.joining(","));
                    redactedCount = res.redactedCount();
                    sanitized = res.sanitizedText();
                } catch (PiiGuardService.BlockedException blocked) {
                    action = blocked.result().action();
                    cats = blocked.result().summary().categories().stream().sorted().collect(Collectors.joining(","));
                    redactedCount = blocked.result().redactedCount();
                    sanitized = blocked.result().sanitizedText();
                }
                long nanos = System.nanoTime() - t0;
                String b64Sanitized = Base64.getEncoder().encodeToString(sanitized.getBytes(UTF_8));
                System.out.println(nanos + "\t" + action + "\t" + redactedCount + "\t" + cats + "\t" + b64Sanitized);
            }
        }
    }
}
