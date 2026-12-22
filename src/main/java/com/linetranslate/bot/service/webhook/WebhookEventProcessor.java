package com.linetranslate.bot.service.webhook;

import java.util.Optional;

import com.linecorp.bot.webhook.model.Event;

@FunctionalInterface
public interface WebhookEventProcessor {

    Optional<WebhookReply> process(Event event);

    /** The answer to an event that waited too long in the queue and is not processed. */
    default Optional<WebhookReply> expired(Event event) {
        return Optional.empty();
    }
}
