package com.linetranslate.bot.config;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import lombok.Getter;
import okhttp3.OkHttpClient;

@Configuration
@Getter
public class OpenRouterConfig {

    private static final String DEFAULT_API_URL = "https://openrouter.ai/api/v1";

    @Value("${openrouter.api.key:${OPEN_ROUTE_API_KEY:}}")
    private String apiKey;

    @Value("${openrouter.model.name:${OPEN_ROUTE_MODEL_NAME:openai/gpt-4o-mini}}")
    private String modelName;

    @Value("${openrouter.api.url:${OPEN_ROUTE_API_URL:https://openrouter.ai/api/v1}}")
    private String apiUrl;

    @Value("${openrouter.http-referer:${OPEN_ROUTE_HTTP_REFERER:https://github.com/AlienTechForge/LineBotTranslator}}")
    private String httpReferer;

    @Value("${openrouter.app-title:${OPEN_ROUTE_APP_TITLE:LineBotTranslator}}")
    private String appTitle;

    @Value("${openrouter.catalog.ttl:${OPEN_ROUTE_CATALOG_TTL:PT15M}}")
    private Duration catalogTtl;

    /** Longest answer to one text request, reasoning included; 0 leaves it to the model. */
    @Value("${openrouter.max-output-tokens:${OPEN_ROUTE_MAX_OUTPUT_TOKENS:16384}}")
    private int maxOutputTokens;

    /** Highest catalog price (USD per million tokens) of a model a user can newly choose; 0 = no limit. */
    @Value("${openrouter.max-prompt-price:${OPEN_ROUTE_MAX_PROMPT_PRICE_PER_MILLION:5}}")
    private BigDecimal maxPromptPricePerMillion;

    @Value("${openrouter.max-completion-price:${OPEN_ROUTE_MAX_COMPLETION_PRICE_PER_MILLION:25}}")
    private BigDecimal maxCompletionPricePerMillion;

    @Bean(name = "openRouterHttpClient")
    OkHttpClient openRouterHttpClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                // OpenRouter keeps a slow request alive with blanks, so the read timeout alone never
                // ends it. A text message makes at most two calls (language, translation); two of
                // these still fit inside the webhook processing lease (5 minutes).
                .callTimeout(120, TimeUnit.SECONDS)
                .build();
    }

    public String normalizedApiUrl() {
        String value = apiUrl == null || apiUrl.isBlank() ? DEFAULT_API_URL : apiUrl.trim();
        return value.replaceFirst("/+$", "");
    }
}
