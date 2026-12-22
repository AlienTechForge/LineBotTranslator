package com.linetranslate.bot.service.ai;

import java.math.BigDecimal;

/** Tokens of one call and, when the provider reports it, what it charged in USD (else null). */
public record AiTokenUsage(long inputTokens, long outputTokens, long totalTokens, BigDecimal costUsd) {

    public static final AiTokenUsage UNKNOWN = new AiTokenUsage(-1, -1, -1);

    public AiTokenUsage {
        if (inputTokens < -1 || outputTokens < -1 || totalTokens < -1) {
            throw new IllegalArgumentException("Token counts must be non-negative or -1 when unavailable");
        }
    }

    public AiTokenUsage(long inputTokens, long outputTokens, long totalTokens) {
        this(inputTokens, outputTokens, totalTokens, null);
    }
}
