package io.velocache.proxy;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.velocache.core.admission.Adaptive;
import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.HistorySizing;
import io.velocache.proxy.ProxyProperties.ArmProperties;
import io.velocache.proxy.cache.CacheStore;
import io.velocache.proxy.cache.FailOpenStore;
import io.velocache.proxy.cache.LettuceCacheStore;
import io.velocache.proxy.model.LearnedPolicy;
import io.velocache.proxy.prefetch.JourneyModel;
import java.io.IOException;
import io.velocache.proxy.model.ModelHolder;
import io.velocache.proxy.model.ModelRegistry;
import io.velocache.proxy.model.ModelRegistry.ModelLoadException;
import io.velocache.proxy.origin.HttpOriginClient;
import io.velocache.proxy.origin.OriginClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ProxyConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ProxyConfiguration.class);

    /**
     * The model store. A model that is missing or fails its check at start-up is not an
     * error: learned arms decide by the second-hit rule until a good one is loaded.
     */
    @Bean
    ModelRegistry modelRegistry(ProxyProperties properties) {
        ModelRegistry registry = new ModelRegistry(Path.of(properties.modelDir()), properties.goldenTolerance(),
                new ModelHolder());
        if (!properties.modelVersion().isBlank()) {
            try {
                ModelRegistry.Loaded loaded = registry.load(properties.modelVersion());
                log.info("admission model '{}' loaded (reference scores reproduced to {})",
                        loaded.version(), loaded.maxGoldenDifference());
            } catch (ModelLoadException e) {
                log.warn("admission model not loaded, learned arms fall back to second-hit: {}", e.getMessage());
            }
        }
        return registry;
    }

    /** Opens the cache for an arm. Replaced in tests to run without Redis. */
    interface CacheStoreFactory {
        CacheStore open(String armName, ArmProperties arm);
    }

    @Bean
    CacheStoreFactory cacheStoreFactory(ProxyProperties properties) {
        return (name, arm) -> {
            if (arm.redisUri() == null || arm.redisUri().isBlank()) {
                throw new IllegalStateException("velocache.arms." + name + ".redis-uri is not set");
            }
            return new LettuceCacheStore(arm.redisUri(), properties.redisTimeout(), properties.redisWriteTimeout(),
                    properties.redisConnections());
        };
    }

    @Bean
    OriginClient originClient(ProxyProperties properties) {
        return new HttpOriginClient(properties.originBaseUrl(), properties.originTimeout());
    }

    @Bean
    ProxyService proxyService(ProxyProperties properties, CacheStoreFactory stores, OriginClient origin,
            ModelRegistry models, ObjectProvider<MeterRegistry> registry) {
        if (properties.arms().isEmpty()) {
            throw new IllegalStateException("no arms configured: set velocache.arms.<name>.redis-uri");
        }
        HistorySizing sizing = HistorySizing.forCache(properties.cacheBytes(), properties.meanObjectBytes(),
                HistorySizing.DEFAULT_GHOST_FACTOR);
        List<Arm> arms = new ArrayList<>();
        properties.arms().forEach((name, arm) -> arms.add(new Arm(name,
                new FailOpenStore(stores.open(name, arm), properties.redisRetryAfter().toNanos()),
                policy(name, arm, properties, models.holder()), sizing.newExtractor(), arm.prefetch())));
        registry.ifAvailable(r -> arms.forEach(arm -> register(r, arm)));
        // An object larger than the whole cache can never be stored, exactly as in the simulator.
        int maxObjectBytes = (int) Math.min(properties.maxObjectBytes(), properties.cacheBytes());
        return new ProxyService(arms, properties.defaultArm(), origin, properties.ttl().toMillis(),
                maxObjectBytes, properties.routeClasses(), prefetcher(properties.prefetch()));
    }

    /** Null when no journey model is configured or it cannot be read; the proxy then runs without prefetching. */
    static Prefetcher prefetcher(ProxyProperties.Prefetch settings) {
        if (settings.model().isBlank()) {
            return null;
        }
        try {
            JourneyModel model = JourneyModel.load(Path.of(settings.model()));
            log.info("journey model '{}' loaded: {} routes", settings.model(), model.routeCount());
            return new Prefetcher(model, settings.maxSessions(), settings.minProbability(), settings.ttl().toMillis(),
                    Math.max(1, settings.originConcurrency() * 15 / 100), settings.originConcurrency() * 70 / 100,
                    Thread::startVirtualThread);
        } catch (IOException | RuntimeException e) {
            log.warn("journey model not loaded, prefetching is off: {}", e.toString());
            return null;
        }
    }

    /** Closes the Redis connections on shutdown. */
    @Bean
    DisposableBean cacheCloser(ProxyService service, ModelRegistry models) {
        return () -> {
            service.arms().forEach(arm -> arm.store().close());
            models.holder().close();
        };
    }

    static AdmissionPolicy policy(String armName, ArmProperties arm, ProxyProperties properties, ModelHolder model) {
        long meanObjectBytes = properties.meanObjectBytes();
        AdmissionPolicy rule = switch (arm.policy()) {
            case "always" -> AdmissionPolicy.always();
            case "second-hit" -> AdmissionPolicy.secondHit();
            case "sketch" -> AdmissionPolicy.sketchDensity(arm.threshold(), arm.alpha(), meanObjectBytes,
                    arm.redisCost());
            case "learned" -> new LearnedPolicy(model, arm.threshold(), arm.alpha(), meanObjectBytes,
                    properties.scoreBudget().toNanos(), arm.redisCost());
            default -> throw new IllegalStateException("velocache.arms." + armName + ".policy: unknown policy '"
                    + arm.policy() + "' (use always, second-hit, sketch or learned)");
        };
        return arm.adaptive() ? new Adaptive(rule, properties.cacheBytes(), meanObjectBytes, true) : rule;
    }

    private static void register(MeterRegistry registry, Arm arm) {
        counter(registry, "velocache.requests", arm, arm.requests);
        counter(registry, "velocache.hits", arm, arm.hits);
        counter(registry, "velocache.coalesced", arm, arm.coalesced);
        counter(registry, "velocache.origin.fetches", arm, arm.originFetches);
        counter(registry, "velocache.origin.errors", arm, arm.originErrors);
        counter(registry, "velocache.admitted", arm, arm.admitted);
        counter(registry, "velocache.rejected", arm, arm.rejected);
        counter(registry, "velocache.request.bytes", arm, arm.requestBytes);
        counter(registry, "velocache.hit.bytes", arm, arm.hitBytes);
        FunctionCounter.builder("velocache.cache.errors", arm, a -> a.store().errors())
                .tag("arm", arm.name()).register(registry);
    }

    private static void counter(MeterRegistry registry, String name, Arm arm, LongAdder value) {
        FunctionCounter.builder(name, value, LongAdder::sum).tag("arm", arm.name()).register(registry);
    }
}
