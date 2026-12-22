package com.linetranslate.bot.service.ai;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linetranslate.bot.config.OpenRouterConfig;
import com.linetranslate.bot.logging.SafeLog;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Deep Module for OpenRouter model discovery. Owns wire parsing, capability
 * filtering, bounded search and stale-cache fallback.
 *
 * <p>An expired snapshot is served as-is while one background refresh runs, so
 * callers never wait on the provider once a snapshot exists. Only lookups made
 * before any snapshot exists wait, and they all share a single fetch. {@link #warmUp()}
 * starts that first fetch in the background once the application is ready, so the
 * first lookup normally finds the snapshot already loaded.
 */
@Service
@Slf4j
public class OpenRouterModelCatalog implements AiModelCatalog {

    private static final int MAX_LIST_LIMIT = 5000;

    private final OpenRouterConfig config;
    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ExecutorService refreshExecutor;
    private final AtomicReference<CompletableFuture<Snapshot>> inFlight = new AtomicReference<>();
    private volatile Snapshot snapshot;

    @Autowired
    public OpenRouterModelCatalog(
            OpenRouterConfig config,
            @Qualifier("openRouterHttpClient") OkHttpClient httpClient,
            ObjectMapper objectMapper) {
        this(config, httpClient, objectMapper, Clock.systemUTC());
    }

    OpenRouterModelCatalog(
            OpenRouterConfig config,
            OkHttpClient httpClient,
            ObjectMapper objectMapper,
            Clock clock) {
        this(config, httpClient, objectMapper, clock, newRefreshExecutor());
    }

    OpenRouterModelCatalog(
            OpenRouterConfig config,
            OkHttpClient httpClient,
            ObjectMapper objectMapper,
            Clock clock,
            ExecutorService refreshExecutor) {
        this.config = config;
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.refreshExecutor = refreshExecutor;
    }

    @PreDestroy
    void shutdown() {
        refreshExecutor.shutdownNow();
    }

    /**
     * Hands one refresh to the refresh executor and returns without waiting for it. It goes
     * through the same single-flight path as a lookup: a refresh that is already running is
     * joined, and a snapshot that is still fresh is left alone, so repeated calls never start
     * a second fetch. A failed fetch is handled and logged by that path and leaves the
     * fallback snapshot, exactly as a failed first lookup would. Unlike a lookup, a warm-up
     * the executor refuses (it is shut down) never runs the fetch on the calling thread. A
     * failure of the hand-off itself leaves the catalog lazy as well; it throws no
     * {@link RuntimeException}, and only an {@link Error} from it (the worker thread could not
     * be started) propagates, after the slot is freed.
     */
    @Override
    public void warmUp() {
        refresh(false);
    }

    @Override
    public AiModelPage list(String query, int limit) {
        Snapshot current = currentSnapshot();
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<AiModelDescriptor> matches = current.models().values().stream()
                .filter(model -> normalizedQuery.isEmpty()
                        || model.id().toLowerCase(Locale.ROOT).contains(normalizedQuery)
                        || model.displayName().toLowerCase(Locale.ROOT).contains(normalizedQuery))
                .toList();
        int boundedLimit = Math.max(0, Math.min(limit, MAX_LIST_LIMIT));
        return new AiModelPage(
                matches.stream().limit(boundedLimit).toList(),
                matches.size(),
                current.stale());
    }

    @Override
    public Optional<AiModelDescriptor> find(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(currentSnapshot().models().get(modelId.trim()));
    }

    private Snapshot currentSnapshot() {
        Snapshot current = snapshot;
        if (current == null) {
            return refresh().join();
        }
        if (!clock.instant().isBefore(current.expiresAt())) {
            refresh();
        }
        return current;
    }

    /** Single-flight: joins the running refresh or starts exactly one. */
    private CompletableFuture<Snapshot> refresh() {
        return refresh(true);
    }

    /**
     * @param runInlineWhenRejected a lookup needs an answer, so when the executor refuses the task
     *        (it is shut down) the fetch runs on the calling thread; a warm-up must never block its
     *        caller and gives the slot up instead. Any other failure of the submit itself (a wrapping
     *        executor's {@link RuntimeException}, an {@link Error} from starting the worker thread)
     *        gives the slot up for both, and an {@link Error} is rethrown after that
     */
    private CompletableFuture<Snapshot> refresh(boolean runInlineWhenRejected) {
        while (true) {
            CompletableFuture<Snapshot> running = inFlight.get();
            if (running != null) {
                return running;
            }
            CompletableFuture<Snapshot> flight = new CompletableFuture<>();
            if (!inFlight.compareAndSet(null, flight)) {
                continue;
            }
            Snapshot latest = snapshot;
            if (latest != null && clock.instant().isBefore(latest.expiresAt())) {
                // Another refresh finished between the caller's expiry check and this claim.
                inFlight.compareAndSet(flight, null);
                flight.complete(latest);
                return flight;
            }
            try {
                refreshExecutor.execute(() -> runRefresh(flight));
            } catch (RejectedExecutionException shutDown) {
                if (runInlineWhenRejected) {
                    runRefresh(flight);
                } else {
                    abandon(flight, shutDown);
                }
            } catch (RuntimeException | Error unexpected) {
                // The task was never handed over, so nothing will ever finish this flight. Anyone who
                // joined it, and every later lookup, would wait for it forever and the catalog would
                // never refresh again. A lookup is answered from what is known instead of being
                // retried inline: the executor is misbehaving, not shut down.
                abandonUnscheduled(flight, unexpected);
                if (unexpected instanceof Error error) {
                    throw error;
                }
            }
            return flight;
        }
    }

    /** Gives up a claimed refresh that never started, without fetching. */
    private void abandon(CompletableFuture<Snapshot> flight, RejectedExecutionException shutDown) {
        log.info("OpenRouter model catalog warm-up skipped, the refresh executor is shut down: failure={}",
                SafeLog.failure(shutDown));
        release(flight);
    }

    /** Gives up a claimed refresh the executor failed to accept for a reason other than a shutdown. */
    private void abandonUnscheduled(CompletableFuture<Snapshot> flight, Throwable failure) {
        try {
            log.warn("OpenRouter model catalog refresh could not be scheduled, serving what is known: failure={}",
                    SafeLog.failure(failure));
        } finally {
            release(flight);
        }
    }

    private void release(CompletableFuture<Snapshot> flight) {
        // Same order as runRefresh: free the slot first, then wake whoever joined the flight with
        // what is known now. Nothing is stored, so the next lookup starts a refresh of its own.
        inFlight.compareAndSet(flight, null);
        try {
            Snapshot current = snapshot;
            flight.complete(current != null ? current : fallback(clock.instant()));
        } catch (RuntimeException | Error unbuildable) {
            // The default page cannot be built (an invalid configured model id). Whoever joined the
            // flight is still woken, with that failure, so nobody waits on a flight nothing finishes.
            // A lookup sees it through the flight; a warm-up has no caller to hand it to.
            flight.completeExceptionally(unbuildable);
            if (unbuildable instanceof Error error) {
                throw error;
            }
        }
    }

    private void runRefresh(CompletableFuture<Snapshot> flight) {
        Snapshot refreshed = null;
        try {
            refreshed = refreshNow();
        } finally {
            // Release the slot before completing the flight. Completing first wakes the callers
            // waiting on it, and one of them can look up the snapshot again before this thread
            // clears the slot; if that snapshot is already expired the lookup would join this
            // finished flight instead of starting the next refresh, and that refresh is lost.
            inFlight.compareAndSet(flight, null);
            if (refreshed != null) {
                flight.complete(refreshed);
            } else {
                flight.completeExceptionally(new IllegalStateException("OpenRouter model catalog refresh aborted"));
            }
        }
    }

    private Snapshot refreshNow() {
        Snapshot previous = snapshot;
        long startedAt = System.nanoTime();
        Snapshot next;
        try {
            next = fetch(clock.instant());
            log.info("OpenRouter model catalog refreshed: models={}, latencyMs={}",
                    next.models().size(), elapsedMillis(startedAt));
        } catch (RuntimeException failure) {
            Instant now = clock.instant();
            next = previous != null
                    ? new Snapshot(previous.models(), retryAt(now), true)
                    : fallback(now);
            log.warn("OpenRouter model catalog refresh failed: failure={}, latencyMs={}, serving={}",
                    SafeLog.failure(failure),
                    elapsedMillis(startedAt),
                    previous != null ? "stale" : "default");
        }
        snapshot = next;
        return next;
    }

    private Snapshot fetch(Instant now) {
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new IllegalStateException("OpenRouter API key is unavailable");
        }
        Request.Builder builder = new Request.Builder()
                .url(config.normalizedApiUrl() + "/models?output_modalities=text")
                .get();
        addAuthorization(builder);
        try (Response response = httpClient.newCall(builder.build()).execute()) {
            ResponseBody body = response.body();
            String json = body == null ? "" : body.string();
            if (!response.isSuccessful() || json.isBlank()) {
                throw new IllegalStateException("OpenRouter model catalog HTTP " + response.code());
            }
            Map<String, AiModelDescriptor> models = parse(json);
            if (models.isEmpty()) {
                throw new IllegalStateException("OpenRouter model catalog returned no text models");
            }
            return new Snapshot(Map.copyOf(models), now.plus(ttl()), false);
        } catch (IOException failure) {
            throw new IllegalStateException("OpenRouter model catalog transport failure", failure);
        }
    }

    private Map<String, AiModelDescriptor> parse(String json) throws IOException {
        Map<String, AiModelDescriptor> models = new LinkedHashMap<>();
        JsonNode data = objectMapper.readTree(json).path("data");
        if (!data.isArray()) {
            return models;
        }
        for (JsonNode item : data) {
            String id = item.path("id").asText("").trim();
            Set<String> inputs = strings(item.path("architecture").path("input_modalities"));
            Set<String> outputs = strings(item.path("architecture").path("output_modalities"));
            if (id.isEmpty() || !inputs.contains("text") || !outputs.contains("text")) {
                continue;
            }
            try {
                models.put(id, new AiModelDescriptor(
                        id,
                        item.path("name").asText(id),
                        inputs,
                        outputs,
                        decimal(item.path("pricing").path("prompt")),
                        decimal(item.path("pricing").path("completion")),
                        maxOutputTokens(item)));
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed remote catalog entries; never reflect them into LINE output.
            }
        }
        return models;
    }

    private Snapshot fallback(Instant now) {
        String model = config.getModelName();
        AiModelDescriptor descriptor = new AiModelDescriptor(
                model,
                model,
                Set.of("text", "image"),
                Set.of("text"),
                null,
                null);
        return new Snapshot(Map.of(model, descriptor), retryAt(now), true);
    }

    private void addAuthorization(Request.Builder builder) {
        String apiKey = config.getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.trim());
        }
    }

    private Duration ttl() {
        Duration configured = config.getCatalogTtl();
        return configured == null || configured.isNegative() || configured.isZero()
                ? Duration.ofMinutes(15)
                : configured;
    }

    private Instant retryAt(Instant now) {
        return now.plus(Duration.ofSeconds(Math.min(60, Math.max(1, ttl().toSeconds()))));
    }

    private static long elapsedMillis(long startedAt) {
        return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000);
    }

    private static ExecutorService newRefreshExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "openrouter-catalog-refresh");
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> values = new LinkedHashSet<>();
        if (array.isArray()) {
            for (JsonNode value : array) {
                String normalized = value.asText("").trim().toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty()) {
                    values.add(normalized);
                }
            }
        }
        return Set.copyOf(values);
    }

    /**
     * The longest answer the model can give. Without a stated limit, half of the context window:
     * the other half is for the question.
     */
    private static Integer maxOutputTokens(JsonNode item) {
        int stated = item.path("top_provider").path("max_completion_tokens").asInt(0);
        int limit = stated > 0 ? stated : item.path("context_length").asInt(0) / 2;
        return limit > 0 ? limit : null;
    }

    private static BigDecimal decimal(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return null;
        }
        try {
            return new BigDecimal(value.asText());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private record Snapshot(Map<String, AiModelDescriptor> models, Instant expiresAt, boolean stale) {
    }
}
