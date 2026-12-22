package com.linetranslate.bot.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.linetranslate.bot.service.webhook.WebhookIngestionProperties;

class OpenRouterConfigTests {

    @Test
    void theTwoCallsOfOneTextMessageEndInsideTheProcessingLease() {
        long callTimeoutMillis = new OpenRouterConfig().openRouterHttpClient().callTimeoutMillis();

        assertThat(callTimeoutMillis).isPositive();
        assertThat(2 * callTimeoutMillis)
                .isLessThan(new WebhookIngestionProperties().getProcessingLease().toMillis());
    }
}
