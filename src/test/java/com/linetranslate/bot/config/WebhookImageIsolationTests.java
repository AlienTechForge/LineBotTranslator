package com.linetranslate.bot.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.linecorp.bot.webhook.model.DeliveryContext;
import com.linecorp.bot.webhook.model.Event;
import com.linecorp.bot.webhook.model.ImageMessageContent;
import com.linecorp.bot.webhook.model.MessageContent;
import com.linecorp.bot.webhook.model.MessageEvent;
import com.linecorp.bot.webhook.model.TextMessageContent;
import com.linecorp.bot.webhook.model.UserSource;
import com.linetranslate.bot.service.webhook.WebhookClaim;
import com.linetranslate.bot.service.webhook.WebhookEventEnvelope;
import com.linetranslate.bot.service.webhook.WebhookEventProcessor;
import com.linetranslate.bot.service.webhook.WebhookEventReceiptStore;
import com.linetranslate.bot.service.webhook.WebhookIngestionModule;
import com.linetranslate.bot.service.webhook.WebhookIngestionProperties;
import com.linetranslate.bot.service.webhook.WebhookIngestionResult;
import com.linetranslate.bot.service.webhook.WebhookReply;
import com.linetranslate.bot.service.webhook.WebhookReplySender;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Runs the production executors with pictures that do not finish, and measures what text sees of it. */
class WebhookImageIsolationTests {

    private final WebhookIngestionProperties properties = new WebhookIngestionProperties();
    private final CountDownLatch releaseImages = new CountDownLatch(1);
    private final StubProcessor processor = new StubProcessor();
    private ThreadPoolTaskExecutor textExecutor;
    private ThreadPoolTaskExecutor imageExecutor;

    @BeforeEach
    void setUp() {
        WebhookIngestionConfiguration configuration = new WebhookIngestionConfiguration();
        textExecutor = configuration.webhookIngestionExecutor(properties);
        textExecutor.initialize();
        properties.setImageQueueCapacity(6);
        imageExecutor = configuration.webhookImageExecutor(properties);
        imageExecutor.initialize();
    }

    @AfterEach
    void tearDown() {
        releaseImages.countDown();
        textExecutor.shutdown();
        imageExecutor.shutdown();
    }

    @Test
    void textIsAnsweredWhileEveryImageWorkerIsBusyAndTheImageQueueIsFull() throws Exception {
        WebhookIngestionModule module = module();
        for (int index = 0; index < 8; index++) {
            assertThat(module.ingest(image("image-" + index))).isEqualTo(WebhookIngestionResult.ACCEPTED);
        }
        assertThat(processor.twoImagesRunning.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(module.ingest(image("image-too-many"))).isEqualTo(WebhookIngestionResult.REJECTED);

        List<Long> latenciesMillis = new ArrayList<>();
        for (int index = 0; index < 20; index++) {
            processor.textDone = new CountDownLatch(1);
            long startedAt = System.nanoTime();
            assertThat(module.ingest(text("text-" + index))).isEqualTo(WebhookIngestionResult.ACCEPTED);
            assertThat(processor.textDone.await(5, TimeUnit.SECONDS)).isTrue();
            latenciesMillis.add((System.nanoTime() - startedAt) / 1_000_000);
        }

        assertThat(latenciesMillis).allMatch(millis -> millis < 1_000);
        assertThat(processor.imagesStarted).hasValue(2);
        assertThat(processor.maxImagesAtOnce).hasValue(2);
    }

    @Test
    void anImageThatWaitedTooLongIsAnsweredInsteadOfTranslated() throws Exception {
        properties.setImageMaxQueueWait(Duration.ofMillis(200));
        WebhookIngestionModule module = module();
        module.ingest(image("image-1"));
        module.ingest(image("image-2"));
        assertThat(processor.twoImagesRunning.await(5, TimeUnit.SECONDS)).isTrue();
        module.ingest(image("image-late"));

        Thread.sleep(300);
        releaseImages.countDown();

        assertThat(processor.expiredAnswered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(processor.imagesStarted).hasValue(2);
    }

    private WebhookIngestionModule module() {
        WebhookEventReceiptStore receipts = mock(WebhookEventReceiptStore.class);
        when(receipts.claim(any())).thenAnswer(call ->
                WebhookClaim.claimed(((WebhookEventEnvelope) call.getArgument(0)).eventId(), "claim"));
        return new WebhookIngestionModule(receipts, processor, mock(WebhookReplySender.class),
                textExecutor, imageExecutor, properties, new SimpleMeterRegistry());
    }

    private static Event image(String id) {
        return event(id, new ImageMessageContent(id, null, null, null, null));
    }

    private static Event text(String id) {
        return event(id, new TextMessageContent(id, "hello", null, null, null, null, null));
    }

    private static Event event(String id, MessageContent content) {
        return new MessageEvent(new UserSource("U-1"), 1L, null, id, new DeliveryContext(false), "reply", content);
    }

    private final class StubProcessor implements WebhookEventProcessor {

        private final AtomicInteger imagesStarted = new AtomicInteger();
        private final AtomicInteger imagesRunning = new AtomicInteger();
        private final AtomicInteger maxImagesAtOnce = new AtomicInteger();
        private final CountDownLatch twoImagesRunning = new CountDownLatch(2);
        private final CountDownLatch expiredAnswered = new CountDownLatch(1);
        private volatile CountDownLatch textDone = new CountDownLatch(1);

        @Override
        public Optional<WebhookReply> process(Event event) {
            if (((MessageEvent) event).message() instanceof TextMessageContent) {
                textDone.countDown();
                return Optional.empty();
            }
            imagesStarted.incrementAndGet();
            maxImagesAtOnce.accumulateAndGet(imagesRunning.incrementAndGet(), Math::max);
            twoImagesRunning.countDown();
            try {
                releaseImages.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            imagesRunning.decrementAndGet();
            return Optional.empty();
        }

        @Override
        public Optional<WebhookReply> expired(Event event) {
            expiredAnswered.countDown();
            return Optional.empty();
        }
    }
}
