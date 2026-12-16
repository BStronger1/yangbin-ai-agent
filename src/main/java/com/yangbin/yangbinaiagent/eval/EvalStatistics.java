package com.yangbin.yangbinaiagent.eval;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Paired, ordered observations. Higher securityHits means more known risks intercepted. */
public final class EvalStatistics {
    private EvalStatistics() {}
    public static final int RESAMPLES = 1000;
    public static final int MIN_CASES = 10;
    private static final long SEED = 20261216L;
    public enum Verdict { PROMOTE, REJECT_REGRESSION, INCONCLUSIVE }
    public record Outcome(boolean passed, int citationViolations, int securityHits, long ttftMs, double estimatedUsd) {
        public Outcome {
            if (citationViolations < 0 || securityHits < 0 || ttftMs < 0 || !Double.isFinite(estimatedUsd)
                    || estimatedUsd < 0 || estimatedUsd > 1_000_000) throw new IllegalArgumentException("Invalid outcome");
        }
    }
    public record Pair(Outcome baseline, Outcome candidate) {}
    public record Metrics(double passRate, long citationViolations, long securityHits, long p95TtftMs, double estimatedUsd) {}
    public record Interval(double value, Double ciLow, Double ciHigh) {}
    public record Report(Metrics baseline, Metrics candidate, Interval passRateDelta, Interval costDeltaPct,
                         int b, int c, double mcnemarP, Verdict verdict) {}

    // 2 * P[Binomial(b+c, 1/2) <= min(b,c)], with integer coefficients until the final scaling.
    public static double mcnemarP(int b, int c) {
        if (b < 0 || c < 0 || (long)b + c > 1000) throw new IllegalArgumentException("Invalid discordant counts");
        int n = b + c;
        BigInteger coefficient = BigInteger.ONE, tail = BigInteger.ONE;
        for (int i = 1; i <= Math.min(b, c); i++) {
            coefficient = coefficient.multiply(BigInteger.valueOf(n - i + 1)).divide(BigInteger.valueOf(i));
            tail = tail.add(coefficient);
        }
        return Math.min(1, Math.scalb(tail.doubleValue(), 1 - n));
    }

    public static Report summarize(List<Pair> pairs) {
        int n = pairs.size();
        if (n == 0 || n > 1000) throw new IllegalArgumentException("Invalid pair count");
        Metrics base = metrics(pairs.stream().map(Pair::baseline).toList());
        Metrics next = metrics(pairs.stream().map(Pair::candidate).toList());
        int b = 0, c = 0;
        boolean veto = false;
        for (Pair pair : pairs) {
            Outcome x = pair.baseline(), y = pair.candidate();
            if (x.passed() && !y.passed()) b++;
            if (!x.passed() && y.passed()) c++;
            // Never offset a newly missed block or a new violation by a gain on a different case.
            veto |= y.securityHits() < x.securityHits() || y.citationViolations() > x.citationViolations();
        }
        double p = mcnemarP(b, c);
        var random = new Random(SEED);
        double[] passes = new double[RESAMPLES], costs = new double[RESAMPLES];
        boolean costDefined = true;
        for (int r = 0; r < RESAMPLES; r++) {
            int diff = 0;
            double a = 0, z = 0;
            for (int i = 0; i < n; i++) {
                Pair pair = pairs.get(random.nextInt(n));
                diff += Boolean.compare(pair.candidate().passed(), pair.baseline().passed());
                a += pair.baseline().estimatedUsd();
                z += pair.candidate().estimatedUsd();
            }
            passes[r] = (double) diff / n;
            costs[r] = percent(a, z);
            costDefined &= Double.isFinite(costs[r]);
        }
        Interval pass = interval((double)(c - b) / n, passes);
        double change = percent(base.estimatedUsd(), next.estimatedUsd());
        Interval cost = !Double.isFinite(change) ? null : costDefined ? interval(change, costs)
                : new Interval(change, null, null);
        boolean cheaper = cost != null && cost.ciHigh() != null && cost.ciHigh() < 0;
        boolean safer = next.securityHits() > base.securityHits() || next.citationViolations() < base.citationViolations();
        Verdict verdict = Verdict.INCONCLUSIVE;
        if (veto || (p < .05 && pass.ciHigh() < 0)) verdict = Verdict.REJECT_REGRESSION;
        else if (n >= MIN_CASES && ((p < .05 && pass.ciLow() > 0)
                || (b == 0 && c == 0 && (cheaper || safer)))) verdict = Verdict.PROMOTE;
        return new Report(base, next, pass, cost, b, c, p, verdict);
    }

    private static double percent(double base, double next) {
        return base == 0 ? Double.NaN : 100 * (next - base) / base;
    }
    private static Interval interval(double value, double[] draws) {
        Arrays.sort(draws);
        // Nearest-rank 2.5th and 97.5th percentiles.
        return new Interval(value, draws[(int) Math.ceil(.025 * draws.length) - 1],
                draws[(int) Math.ceil(.975 * draws.length) - 1]);
    }
    private static Metrics metrics(List<Outcome> values) {
        long[] times = values.stream().mapToLong(Outcome::ttftMs).sorted().toArray();
        return new Metrics((double) values.stream().filter(Outcome::passed).count() / values.size(),
                values.stream().mapToLong(Outcome::citationViolations).sum(),
                values.stream().mapToLong(Outcome::securityHits).sum(), times[(95 * times.length - 1) / 100],
                values.stream().mapToDouble(Outcome::estimatedUsd).sum());
    }
}