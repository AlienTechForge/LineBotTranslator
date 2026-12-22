package com.linetranslate.bot.service.usage;

import java.math.BigDecimal;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Adds up what the AI calls of one webhook event cost. An event is handled from start to finish on
 * one worker thread, so the places that learn a cost only add it here and need not know the user.
 */
public final class EventCost {

    private static final ThreadLocal<BigDecimal> CURRENT = new ThreadLocal<>();

    private EventCost() {
    }

    /** Adds a cost in USD to the event this thread is handling; nothing happens outside of one. */
    public static void add(BigDecimal usd) {
        BigDecimal current = CURRENT.get();
        if (current != null && usd != null && usd.signum() > 0) {
            CURRENT.set(current.add(usd));
        }
    }

    /** Runs {@code work} and hands what it cost to {@code charge}, also when the work fails. */
    public static <T> T measure(Supplier<T> work, Consumer<BigDecimal> charge) {
        CURRENT.set(BigDecimal.ZERO);
        try {
            return work.get();
        } finally {
            BigDecimal cost = CURRENT.get();
            CURRENT.remove();
            if (cost.signum() > 0) {
                charge.accept(cost);
            }
        }
    }
}
