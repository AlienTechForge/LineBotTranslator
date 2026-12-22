package com.linetranslate.bot.service.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexOperations;

import com.linetranslate.bot.service.ai.AiExecutionOutcome;
import com.linetranslate.bot.service.ai.AiExecutionResult;
import com.linetranslate.bot.service.ai.AiModelCatalog;
import com.linetranslate.bot.service.ai.AiModelDescriptor;
import com.linetranslate.bot.service.ai.AiProviderOperation;
import com.linetranslate.bot.service.ai.AiTokenUsage;

class EventCostTests {

    private final AtomicReference<BigDecimal> charged = new AtomicReference<>();

    @Test
    void whatTheProviderChargedCountsElseTheCatalogPrice() {
        AiModelCatalog catalog = mock(AiModelCatalog.class);
        when(catalog.find(anyString())).thenReturn(Optional.of(new AiModelDescriptor("vendor/model", "Model",
                Set.of("text"), Set.of("text"), new BigDecimal("0.000001"), new BigDecimal("0.000002"))));
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.indexOps(any(Class.class))).thenReturn(mock(IndexOperations.class));
        AiUsageAccountingModule accounting = new AiUsageAccountingModule(mongo, new UsagePricingCatalog(catalog));

        EventCost.measure(() -> {
            accounting.record(AiProviderOperation.GENERATE_TEXT,
                    success(new AiTokenUsage(1_000, 500, 1_500, new BigDecimal("0.5"))));
            accounting.record(AiProviderOperation.TRANSLATE_TEXT, success(new AiTokenUsage(1_000, 500, 1_500)));
            return null;
        }, charged::set);

        assertThat(charged.get()).isEqualByComparingTo("0.502");
    }

    @Test
    void aFailedTranslationIsChargedAndTheNextEventStartsAtZero() {
        assertThatThrownBy(() -> EventCost.measure(() -> {
            EventCost.add(BigDecimal.ONE);
            throw new IllegalStateException("broken");
        }, charged::set)).hasMessage("broken");
        assertThat(charged.get()).isEqualByComparingTo("1");

        charged.set(null);
        EventCost.add(BigDecimal.TEN);
        EventCost.measure(() -> null, charged::set);
        assertThat(charged.get()).isNull();
    }

    private static AiExecutionOutcome success(AiTokenUsage usage) {
        return new AiExecutionOutcome.Success(new AiExecutionResult(
                "translated", "openrouter", "vendor/model", usage, 10, false, List.of()));
    }
}
