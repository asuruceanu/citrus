/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.citrusframework.distribution.scheduler;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.ToIntFunction;

import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.WorkUnitSpec;

/**
 * Splits submitted work units into partitions.
 * <ul>
 *     <li>{@link PartitionPolicy#LPT} (default): grouped by capability constraints; within a group, units are taken
 *     longest historical duration first and each is placed in the least loaded partition that still has room.
 *     Each group starts with {@code ceil(n / maxPartitionSize)} partitions, which optional duration and wave
 *     limits can consolidate.</li>
 * </ul>
 */
public class LptPartitionScheduler {

    public List<PartitionRecord> schedule(
            String sessionId,
            List<WorkUnitSpec> units,
            Map<String, Long> historicalDurationsMs,
            long defaultDurationMs,
            int maxPartitionSize) {
        return schedule(sessionId, units, historicalDurationsMs, defaultDurationMs, maxPartitionSize, PartitionPolicy.LPT);
    }

    /**
     * Schedules {@code units} with the given {@code policy} ({@code null} means {@link PartitionPolicy#LPT}).
     */
    public List<PartitionRecord> schedule(
            String sessionId,
            List<WorkUnitSpec> units,
            Map<String, Long> historicalDurationsMs,
            long defaultDurationMs,
            int maxPartitionSize,
            PartitionPolicy policy) {
        return schedule(sessionId, units, historicalDurationsMs, defaultDurationMs, maxPartitionSize, policy, 0L, 0,
                null);
    }

    /**
     * Schedules units with optional duration and worker-wave limits on each LPT capability group.
     * A non-positive duration or wave limit disables that limit.
     */
    public List<PartitionRecord> schedule(
            String sessionId,
            List<WorkUnitSpec> units,
            Map<String, Long> historicalDurationsMs,
            long defaultDurationMs,
            int maxPartitionSize,
            PartitionPolicy policy,
            long minPartitionDurationMs,
            int maxWavesPerWorker,
            ToIntFunction<Map<String, String>> eligibleWorkerCounter) {

        return schedule(sessionId, units, historicalDurationsMs, defaultDurationMs, maxPartitionSize, policy,
                minPartitionDurationMs, maxWavesPerWorker, eligibleWorkerCounter, null);
    }

    /** A positive measured width supplies the worker limit for adaptive LPT packing. Zero leaves the ordinary sizing rules in effect. */
    public List<PartitionRecord> schedule(String sessionId, List<WorkUnitSpec> units, Map<String, Long> historicalDurationsMs,
            long defaultDurationMs, int maxPartitionSize, PartitionPolicy policy, long minPartitionDurationMs,
            int maxWavesPerWorker, ToIntFunction<Map<String, String>> eligibleWorkerCounter,
            ToIntFunction<List<WorkUnitSpec>> measuredWidth) {
        if (units == null || units.isEmpty()) {
            return List.of();
        }

        List<WorkUnitSpec> enriched = resolveDurations(units, historicalDurationsMs, defaultDurationMs);
        return lptPartitions(sessionId, enriched, Math.max(1, maxPartitionSize), minPartitionDurationMs,
                maxWavesPerWorker, eligibleWorkerCounter, policy == PartitionPolicy.AVAILABLE_WORKERS, measuredWidth);
    }

    /** Keep shared output files in one workspace, in submission order. */
    public List<PartitionRecord> scheduleSharedOutputs(String sessionId, List<WorkUnitSpec> units,
            Map<String, Long> history, long defaultDurationMs) {
        return units.isEmpty() ? List.of()
                : List.of(singlePartition(sessionId, resolveDurations(units, history, defaultDurationMs)));
    }

    private static List<WorkUnitSpec> resolveDurations(List<WorkUnitSpec> units, Map<String, Long> historicalDurationsMs,
            long defaultDurationMs) {
        long fallbackDuration = Math.max(1L, defaultDurationMs);
        Map<String, Long> history = historicalDurationsMs != null ? historicalDurationsMs : Map.of();
        return units.stream()
                .map(unit -> withResolvedDuration(unit, history, fallbackDuration))
                .toList();
    }

    private static WorkUnitSpec withResolvedDuration(WorkUnitSpec raw, Map<String, Long> history, long fallbackDuration) {
        long defaultDuration = raw.estimatedDurationMs() > 0 ? raw.estimatedDurationMs() : fallbackDuration;
        Long historicalDuration = history.get(raw.key());
        long resolvedDuration = historicalDuration != null && historicalDuration >= 0
                ? historicalDuration : defaultDuration;
        Map<String, String> normalizedCaps = raw.requiredCapabilities() == null || raw.requiredCapabilities().isEmpty()
                ? Map.of()
                : new TreeMap<>(raw.requiredCapabilities());
        return new WorkUnitSpec(
                raw.key(),
                raw.className(),
                raw.methodName(),
                raw.dynamicSourceName(),
                normalizedCaps,
                resolvedDuration,
                raw.enclosingClassNames(), raw.isolated()
        );
    }

    private static PartitionRecord singlePartition(String sessionId, List<WorkUnitSpec> units) {
        Map<String, String> capabilities = new TreeMap<>();
        for (WorkUnitSpec unit : units) {
            for (Map.Entry<String, String> required : unit.requiredCapabilities().entrySet()) {
                String existing = capabilities.putIfAbsent(required.getKey(), required.getValue());
                if (existing != null && !existing.equalsIgnoreCase(required.getValue())) {
                    throw new IllegalArgumentException("A shared output workspace cannot co-schedule work units requiring "
                            + "different values for capability '" + required.getKey() + "': '" + existing + "' and '"
                            + required.getValue() + "' (" + unit.key() + ")");
                }
            }
        }
        long sumDuration = units.stream().mapToLong(WorkUnitSpec::estimatedDurationMs)
                .reduce(0L, LptPartitionScheduler::addDurations);
        return newPartition(sessionId, capabilities, List.copyOf(units), sumDuration);
    }

    private static List<PartitionRecord> lptPartitions(String sessionId, List<WorkUnitSpec> units, int capSize,
            long minPartitionDurationMs, int maxWavesPerWorker,
            ToIntFunction<Map<String, String>> eligibleWorkerCounter, boolean spread, ToIntFunction<List<WorkUnitSpec>> measuredWidth) {
        Map<Map<String, String>, List<WorkUnitSpec>> byCapabilities = new LinkedHashMap<>();
        for (WorkUnitSpec unit : units) {
            byCapabilities.computeIfAbsent(unit.requiredCapabilities(), k -> new ArrayList<>()).add(unit);
        }

        List<PartitionRecord> partitions = new ArrayList<>();
        for (Map.Entry<Map<String, String>, List<WorkUnitSpec>> group : byCapabilities.entrySet()) {
            List<WorkUnitSpec> submitted = group.getValue();
            int width = !spread && minPartitionDurationMs > 0 && submitted.size() > 1 && measuredWidth != null
                    ? measuredWidth.applyAsInt(submitted) : 0;
            if (width == 1) {
                partitions.add(singlePartition(sessionId, submitted));
                continue;
            }
            List<WorkUnitSpec> groupUnits = width > 1 ? new ArrayList<>(submitted) : submitted;
            groupUnits.sort(Comparator.comparingLong(WorkUnitSpec::estimatedDurationMs).reversed()
                    .thenComparing(WorkUnitSpec::key));

            int maxBinsFromSize = Math.ceilDiv(groupUnits.size(), capSize);
            int binCount = maxBinsFromSize;
            if (spread) {
                int available = eligibleWorkerCounter == null ? 0 : eligibleWorkerCounter.applyAsInt(group.getKey());
                binCount = Math.max(maxBinsFromSize, Math.min(available, groupUnits.size()));
            } else if (minPartitionDurationMs > 0) {
                binCount = limitBinsByDuration(groupUnits, binCount, minPartitionDurationMs);
            }
            if (!spread && maxWavesPerWorker > 0 && eligibleWorkerCounter != null) {
                int eligibleWorkers = eligibleWorkerCounter.applyAsInt(group.getKey());
                if (eligibleWorkers > 0) {
                    binCount = (int) Math.min(binCount, (long) eligibleWorkers * maxWavesPerWorker);
                }
            }

            if (width > 0) {
                // An indivisible slow class alone cannot justify starting another fork.
                long otherWorkMs = groupUnits.stream().skip(1).mapToLong(WorkUnitSpec::estimatedDurationMs)
                        .reduce(0L, LptPartitionScheduler::addDurations);
                int workerLimit = Math.min(groupUnits.size(), width);
                binCount = 1 + (int) Math.min(workerLimit - 1, otherWorkMs / minPartitionDurationMs);
                if (binCount == 1) {
                    partitions.add(singlePartition(sessionId, submitted));
                    continue;
                }
            }
            boolean packedAdaptively = spread || binCount < maxBinsFromSize;
            int effectiveCapSize = packedAdaptively ? Math.ceilDiv(groupUnits.size(), binCount) : capSize;
            if (width > 0) {
                // Adaptive limits govern elapsed time. A slow class can occupy a bin by itself.
                effectiveCapSize = groupUnits.size();
            }
            // Prefer an empty bin on a tie when packing adaptively, so zero-duration units use all planned bins.
            List<List<WorkUnitSpec>> bins = new ArrayList<>();
            long[] binDurations = new long[binCount];
            for (int i = 0; i < binCount; i++) {
                bins.add(new ArrayList<>());
            }
            for (WorkUnitSpec unit : groupUnits) {
                int target = -1;
                for (int i = 0; i < binCount; i++) {
                    List<WorkUnitSpec> bin = bins.get(i);
                    if (bin.size() < effectiveCapSize && (target < 0 || binDurations[i] < binDurations[target]
                            || ((packedAdaptively || width > 0) && binDurations[i] == binDurations[target]
                            && bin.isEmpty() && !bins.get(target).isEmpty()))) {
                        target = i;
                    }
                }
                bins.get(target).add(unit);
                binDurations[target] = addDurations(binDurations[target], unit.estimatedDurationMs());
            }
            for (int i = 0; i < binCount; i++) {
                partitions.add(newPartition(sessionId, group.getKey(), List.copyOf(bins.get(i)), binDurations[i]));
            }
        }

        partitions.sort(Comparator.comparingLong(PartitionRecord::estimatedDurationMs).reversed()
                .thenComparing(p -> p.workUnits().get(0).key()));
        return partitions;
    }

    private static int limitBinsByDuration(List<WorkUnitSpec> units, int binCount, long minPartitionDurationMs) {
        try {
            long total = units.stream().mapToLong(WorkUnitSpec::estimatedDurationMs).reduce(0L, Math::addExact);
            return (int) Math.min(binCount, Math.ceilDiv(Math.max(1L, total), minPartitionDurationMs));
        } catch (ArithmeticException overflow) {
            // A saturated total can underestimate the bin count when the minimum duration is also large.
            BigInteger total = units.stream()
                    .map(unit -> BigInteger.valueOf(unit.estimatedDurationMs()))
                    .reduce(BigInteger.ZERO, BigInteger::add);
            BigInteger durationBins = total.subtract(BigInteger.ONE)
                    .divide(BigInteger.valueOf(minPartitionDurationMs))
                    .add(BigInteger.ONE);
            return durationBins.min(BigInteger.valueOf(binCount)).intValueExact();
        }
    }

    /** Adds two non-negative durations while keeping the projected partition duration representable. */
    /** Borrow idle capacity only when LPT predicts enough wall-time savings to pay for the extra forks. */
    public static int borrowedWidth(List<WorkUnitSpec> units, int fairWidth, int limit, long wallMs, long forkBudgetMs) {
        limit = Math.min(units.size(), limit);
        if (limit <= fairWidth) {
            return fairWidth;
        }
        long[] weights = units.stream().mapToLong(WorkUnitSpec::estimatedDurationMs).sorted().toArray();
        double total = java.util.Arrays.stream(weights).asDoubleStream().sum();
        int best = fairWidth;
        double bestCost = Double.POSITIVE_INFINITY;
        if (total > 0) {
            for (int width = fairWidth; width <= limit; width++) {
                var loads = new PriorityQueue<Long>(width);
                for (int i = 0; i < width; i++) {
                    loads.add(0L);
                }
                long longest = 0;
                for (int i = weights.length - 1; i >= 0; i--) {
                    long load = addDurations(loads.remove(), weights[i]);
                    loads.add(load);
                    longest = Math.max(longest, load);
                }
                double cost = wallMs * (longest / total) + (double) (width - fairWidth) * forkBudgetMs;
                if (cost < bestCost) {
                    best = width;
                    bestCost = cost;
                }
            }
        }
        return best;
    }

    private static long addDurations(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static PartitionRecord newPartition(String sessionId, Map<String, String> capabilities,
                                                List<WorkUnitSpec> units, long estimatedDurationMs) {
        return new PartitionRecord(
                "part-" + UUID.randomUUID().toString().substring(0, 12),
                sessionId,
                null,
                PartitionState.PENDING,
                1,
                estimatedDurationMs,
                0L,
                0L,
                capabilities,
                units
        );
    }
}
