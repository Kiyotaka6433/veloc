package io.velocache.proxy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Proxy settings, bound from {@code velocache.*}.
 *
 * @param originBaseUrl    where misses are fetched from, e.g. {@code http://localhost:8081}
 * @param originTimeout    longest wait for the origin before answering 504
 * @param redisTimeout     longest wait for a Redis lookup before the request goes to the origin instead
 * @param redisWriteTimeout longest wait for a Redis store or delete
 * @param redisConnections connections per arm for reads, and the same number again for writes
 * @param redisRetryAfter  how long to leave Redis alone after it fails
 * @param ttl              lifetime of a stored response
 * @param defaultArm       arm used when a request has no {@code X-Velo-Arm} header
 * @param adminToken       value required in {@code X-Admin-Token}; blank disables admin writes
 * @param cacheBytes       cache size of each arm; sizes the request history, not Redis itself
 * @param meanObjectBytes  typical object size, from {@code tools stats}
 * @param maxObjectBytes   responses larger than this are never stored
 * @param routeClasses     content sub-types in the order the training trace numbered them
 * @param modelDir         directory holding one sub-directory per trained model version
 * @param modelVersion     version loaded at start-up; blank starts without a model
 * @param scoreBudget      a score slower than this is discarded in favour of the fallback rule
 * @param goldenTolerance  how far a model's scores may differ from its recorded reference scores
 * @param prefetch         session prefetching; off unless a journey model is named
 * @param arms             the experiment arms by name
 */
@ConfigurationProperties("velocache")
public record ProxyProperties(
        @DefaultValue("http://localhost:8081") String originBaseUrl,
        @DefaultValue("2s") Duration originTimeout,
        @DefaultValue("50ms") Duration redisTimeout,
        @DefaultValue("500ms") Duration redisWriteTimeout,
        @DefaultValue("4") int redisConnections,
        @DefaultValue("1s") Duration redisRetryAfter,
        @DefaultValue("10m") Duration ttl,
        @DefaultValue("velo") String defaultArm,
        @DefaultValue("") String adminToken,
        @DefaultValue("67108864") long cacheBytes,
        @DefaultValue("16384") long meanObjectBytes,
        @DefaultValue("8388608") int maxObjectBytes,
        @DefaultValue({}) List<String> routeClasses,
        @DefaultValue("ml/models") String modelDir,
        @DefaultValue("") String modelVersion,
        @DefaultValue("2ms") Duration scoreBudget,
        @DefaultValue("0.0001") double goldenTolerance,
        @DefaultValue Prefetch prefetch,
        @DefaultValue Map<String, ArmProperties> arms) {

    /**
     * Session prefetching, for arms that set {@code prefetch=true}.
     *
     * @param model             journey model file written by {@code tools journey-train}; blank turns prefetching off
     * @param minProbability    how likely the next route must be before it is fetched ahead
     * @param ttl               lifetime of a prefetched response
     * @param originConcurrency requests the origin handles at once comfortably; prefetching may
     *                          use 15 % of it and stops while more than 70 % is in use
     * @param maxSessions       sessions remembered at once
     */
    public record Prefetch(
            @DefaultValue("") String model,
            @DefaultValue("0.7") double minProbability,
            @DefaultValue("30s") Duration ttl,
            @DefaultValue("100") int originConcurrency,
            @DefaultValue("100000") int maxSessions) {}

    /**
     * One arm: a Redis instance plus the rule that decides what gets stored in it.
     *
     * @param redisUri   e.g. {@code redis://localhost:6381}
     * @param policy     {@code always}, {@code second-hit}, {@code sketch} or {@code learned}
     * @param threshold  for {@code sketch} and {@code learned}: the score a miss must reach to be stored
     * @param alpha      for {@code sketch} and {@code learned}: size weighting, 0 (ignore size) to 1 (per byte)
     * @param redisCost  for {@code sketch} and {@code learned}: weigh by cost in Redis memory, not by body size
     * @param adaptive   use the rule only while it earns more hits than storing every miss would
     * @param prefetch   warm the likely next response of each session (needs {@code velocache.prefetch.model})
     */
    public record ArmProperties(
            String redisUri,
            @DefaultValue("always") String policy,
            @DefaultValue("2") float threshold,
            @DefaultValue("0") double alpha,
            @DefaultValue("false") boolean prefetch,
            @DefaultValue("false") boolean redisCost,
            @DefaultValue("false") boolean adaptive) {}
}
