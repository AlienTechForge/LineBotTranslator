package com.linetranslate.bot.service.usage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.linecorp.bot.webhook.model.GroupSource;
import com.linecorp.bot.webhook.model.RoomSource;
import com.linecorp.bot.webhook.model.Source;
import com.linetranslate.bot.logging.SafeLog;

import lombok.extern.slf4j.Slf4j;

/**
 * Daily AI cost limits per user and per group or room, counted per Asia/Taipei day in MongoDB so a
 * restart does not reset them. The cost of a translation is only known afterwards, so a limit is
 * checked before and charged after: it can be passed by the translations already running. When
 * MongoDB does not answer, translation goes on and the failure is logged.
 */
@Service
@Slf4j
public class DailyUsageLimits {

    static final String COLLECTION = "daily_usage";
    private static final String TTL_INDEX_NAME = "daily_usage_ttl";
    private static final String MICRO_USD = "microUsd";
    private static final ZoneId ZONE = ZoneId.of("Asia/Taipei");
    private static final Duration KEPT_AFTER_THE_DAY = Duration.ofDays(2);

    public enum Kind {
        TEXT, IMAGE
    }

    public enum Scope {
        USER, GROUP
    }

    private record Counter(Scope scope, String id, long limitMicroUsd) {
    }

    private final MongoTemplate mongoTemplate;
    private final DailyUsageLimitProperties properties;
    private final Clock clock;
    private final AtomicBoolean ttlIndexReady = new AtomicBoolean();

    @Autowired
    public DailyUsageLimits(MongoTemplate mongoTemplate, DailyUsageLimitProperties properties) {
        this(mongoTemplate, properties, Clock.systemUTC());
    }

    DailyUsageLimits(MongoTemplate mongoTemplate, DailyUsageLimitProperties properties, Clock clock) {
        this.mongoTemplate = mongoTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    /** Whose limit for today is used up, if any; the group's is named before the user's. */
    public Optional<Scope> exhausted(Kind kind, Source source) {
        try {
            for (Counter counter : counters(kind, source, today())) {
                Document used = mongoTemplate.findById(counter.id(), Document.class, COLLECTION);
                if (used != null && used.get(MICRO_USD) instanceof Number spent
                        && spent.longValue() >= counter.limitMicroUsd()) {
                    log.info("Daily usage limit reached: kind={}, scope={}, user={}",
                            kind, counter.scope(), SafeLog.user(source.userId()));
                    return Optional.of(counter.scope());
                }
            }
        } catch (RuntimeException failure) {
            log.warn("Daily usage limit not checked: kind={}, failure={}", kind, SafeLog.failure(failure));
        }
        return Optional.empty();
    }

    /** Runs one translation and charges what it cost to its user and, in a group or room, to that too. */
    public <T> T charge(Kind kind, Source source, Supplier<T> translation) {
        return EventCost.measure(translation, usd -> add(kind, source, usd));
    }

    private void add(Kind kind, Source source, BigDecimal usd) {
        try {
            LocalDate today = today();
            List<Counter> counters = counters(kind, source, today);
            if (counters.isEmpty()) {
                return;
            }
            ensureTtlIndex();
            long microUsd = usd.movePointRight(6).setScale(0, RoundingMode.CEILING).longValueExact();
            Update update = new Update()
                    .inc(MICRO_USD, microUsd)
                    .setOnInsert("expiresAt",
                            today.plusDays(1).atStartOfDay(ZONE).toInstant().plus(KEPT_AFTER_THE_DAY));
            for (Counter counter : counters) {
                mongoTemplate.upsert(Query.query(Criteria.where("_id").is(counter.id())), update, COLLECTION);
            }
        } catch (RuntimeException failure) {
            log.warn("Daily usage not recorded: kind={}, failure={}", kind, SafeLog.failure(failure));
        }
    }

    private List<Counter> counters(Kind kind, Source source, LocalDate day) {
        boolean image = kind == Kind.IMAGE;
        List<Counter> counters = new ArrayList<>(2);
        String chat = source instanceof GroupSource group ? group.groupId()
                : source instanceof RoomSource room ? room.roomId() : null;
        addCounter(counters, kind, Scope.GROUP, chat, day,
                image ? properties.getGroupImageUsd() : properties.getGroupTextUsd());
        addCounter(counters, kind, Scope.USER, source.userId(), day,
                image ? properties.getUserImageUsd() : properties.getUserTextUsd());
        return counters;
    }

    private static void addCounter(
            List<Counter> counters, Kind kind, Scope scope, String id, LocalDate day, BigDecimal limitUsd) {
        if (id != null && !id.isBlank() && limitUsd.signum() > 0) {
            counters.add(new Counter(scope, day + "|" + kind + "|" + scope + "|" + id,
                    limitUsd.movePointRight(6).longValue()));
        }
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZONE);
    }

    private void ensureTtlIndex() {
        if (ttlIndexReady.get()) {
            return;
        }
        mongoTemplate.indexOps(COLLECTION).createIndex(new Index()
                .named(TTL_INDEX_NAME)
                .on("expiresAt", Sort.Direction.ASC)
                .expire(Duration.ZERO));
        ttlIndexReady.set(true);
    }
}
