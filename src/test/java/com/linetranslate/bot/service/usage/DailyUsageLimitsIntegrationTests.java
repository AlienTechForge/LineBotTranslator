package com.linetranslate.bot.service.usage;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.linecorp.bot.webhook.model.GroupSource;
import com.linecorp.bot.webhook.model.Source;
import com.linecorp.bot.webhook.model.UserSource;
import com.linetranslate.bot.service.usage.DailyUsageLimits.Kind;
import com.linetranslate.bot.service.usage.DailyUsageLimits.Scope;

@SpringBootTest
@ActiveProfiles("test")
class DailyUsageLimitsIntegrationTests {

    /** 23:59 in Taipei. */
    private static final Instant BEFORE_MIDNIGHT = Instant.parse("2026-12-22T15:59:00Z");
    private static final Source USER = new UserSource("U-1");

    @Autowired
    private MongoTemplate mongoTemplate;

    private final DailyUsageLimitProperties properties = new DailyUsageLimitProperties();

    @BeforeEach
    void setUp() {
        mongoTemplate.dropCollection(DailyUsageLimits.COLLECTION);
    }

    @Test
    void aUserIsStoppedAtTheLimitAndStartsAgainAtMidnightInTaipei() {
        DailyUsageLimits limits = at(BEFORE_MIDNIGHT);
        spend(limits, Kind.TEXT, USER, "0.999999");
        assertThat(limits.exhausted(Kind.TEXT, USER)).isEmpty();

        spend(limits, Kind.TEXT, USER, "0.0000001");

        assertThat(limits.exhausted(Kind.TEXT, USER)).contains(Scope.USER);
        assertThat(limits.exhausted(Kind.IMAGE, USER)).isEmpty();
        assertThat(limits.exhausted(Kind.TEXT, new UserSource("U-2"))).isEmpty();
        assertThat(at(BEFORE_MIDNIGHT).exhausted(Kind.TEXT, USER)).as("after a restart").contains(Scope.USER);
        assertThat(at(BEFORE_MIDNIGHT.plusSeconds(60)).exhausted(Kind.TEXT, USER)).isEmpty();
    }

    @Test
    void aGroupAddsUpItsMembersAndIsNamedFirst() {
        DailyUsageLimits limits = at(BEFORE_MIDNIGHT);
        for (int member = 0; member < 4; member++) {
            spend(limits, Kind.TEXT, new GroupSource("C-1", "U-" + member), "0.75");
        }

        assertThat(limits.exhausted(Kind.TEXT, new GroupSource("C-1", "U-new"))).contains(Scope.GROUP);
        assertThat(limits.exhausted(Kind.TEXT, new UserSource("U-1"))).isEmpty();
    }

    @Test
    void concurrentChargesAreAllCountedAndTheRecordExpires() throws Exception {
        DailyUsageLimits limits = at(BEFORE_MIDNIGHT);
        ExecutorService workers = Executors.newFixedThreadPool(6);
        for (int index = 0; index < 60; index++) {
            workers.execute(() -> spend(limits, Kind.IMAGE, USER, "0.08"));
        }
        workers.shutdown();
        assertThat(workers.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        List<Document> stored = mongoTemplate.findAll(Document.class, DailyUsageLimits.COLLECTION);
        assertThat(stored).singleElement().satisfies(document -> {
            assertThat(((Number) document.get("microUsd")).longValue()).isEqualTo(4_800_000L);
            assertThat(document.getDate("expiresAt").toInstant()).isEqualTo(Instant.parse("2026-12-24T16:00:00Z"));
        });
        assertThat(mongoTemplate.indexOps(DailyUsageLimits.COLLECTION).getIndexInfo())
                .anySatisfy(index -> assertThat(index.getExpireAfter()).hasValue(java.time.Duration.ZERO));
    }

    private DailyUsageLimits at(Instant now) {
        return new DailyUsageLimits(mongoTemplate, properties, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static void spend(DailyUsageLimits limits, Kind kind, Source source, String usd) {
        limits.charge(kind, source, () -> {
            EventCost.add(new BigDecimal(usd));
            return null;
        });
    }
}
