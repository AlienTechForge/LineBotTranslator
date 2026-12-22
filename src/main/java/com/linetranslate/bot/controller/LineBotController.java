package com.linetranslate.bot.controller;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.linecorp.bot.messaging.model.Message;
import com.linecorp.bot.webhook.model.Event;
import com.linecorp.bot.webhook.model.ImageMessageContent;
import com.linecorp.bot.webhook.model.MessageEvent;
import com.linecorp.bot.webhook.model.PostbackEvent;
import com.linecorp.bot.webhook.model.Source;
import com.linecorp.bot.webhook.model.TextMessageContent;
import com.linetranslate.bot.logging.SafeLog;
import com.linetranslate.bot.service.line.LineInteractionModule;
import com.linetranslate.bot.service.line.LineLoadingFeedback;
import com.linetranslate.bot.service.line.LineLoadingSession;
import com.linetranslate.bot.service.line.LineMessageRenderer;
import com.linetranslate.bot.service.line.intent.LineIntent;
import com.linetranslate.bot.service.line.intent.LineIntentParser;
import com.linetranslate.bot.service.usage.DailyUsageLimits;
import com.linetranslate.bot.service.usage.DailyUsageLimits.Kind;

import lombok.extern.slf4j.Slf4j;

/** Thin LINE SDK Adapter. Parsing, execution and rendering live behind Module seams. */
@Component
@Slf4j
public class LineBotController {

    private final LineIntentParser intentParser;
    private final LineInteractionModule interactionModule;
    private final LineLoadingFeedback loadingFeedback;
    private final LineMessageRenderer renderer;
    private final DailyUsageLimits dailyLimits;

    public LineBotController(
            LineIntentParser intentParser,
            LineInteractionModule interactionModule,
            LineLoadingFeedback loadingFeedback,
            LineMessageRenderer renderer,
            DailyUsageLimits dailyLimits) {
        this.intentParser = intentParser;
        this.interactionModule = interactionModule;
        this.loadingFeedback = loadingFeedback;
        this.renderer = renderer;
        this.dailyLimits = dailyLimits;
    }

    public Message handleTextMessageEvent(MessageEvent event, TextMessageContent content) {
        String userId = event.source().userId();
        if (isUnidentified(userId)) {
            return unidentifiedSender("text", event.source());
        }
        String receivedText = content.text();
        log.info("收到文字訊息: user={}, content={}",
                SafeLog.user(userId), SafeLog.content(receivedText));
        return execute(event.source(), userId, intentParser.parseText(receivedText));
    }

    public List<Message> handleImageMessageEvent(MessageEvent event, ImageMessageContent content) {
        String userId = event.source().userId();
        if (isUnidentified(userId)) {
            return List.of(unidentifiedSender("image", event.source()));
        }
        String messageId = content.id();
        log.info("收到圖片訊息: user={}, message={}",
                SafeLog.user(userId), SafeLog.content(messageId));
        Optional<DailyUsageLimits.Scope> exhausted = dailyLimits.exhausted(Kind.IMAGE, event.source());
        if (exhausted.isPresent()) {
            return List.of(renderer.dailyLimitReached(Kind.IMAGE, exhausted.get()));
        }
        try (LineLoadingSession ignored = loadingFeedback.startImage(event.source())) {
            return dailyLimits.charge(Kind.IMAGE, event.source(),
                    () -> interactionModule.executeImage(userId, messageId));
        }
    }

    /** An image that waited too long for a free worker: say so instead of translating it. */
    public Message handleExpiredImageEvent() {
        return renderer.imageQueueExpired();
    }

    public Message handlePostbackEvent(PostbackEvent event) {
        String userId = event.source().userId();
        if (isUnidentified(userId)) {
            return unidentifiedSender("postback", event.source());
        }
        String data = event.postback() == null ? null : event.postback().data();
        log.info("收到 postback: user={}, data={}",
                SafeLog.user(userId), SafeLog.content(data));
        return execute(event.source(), userId, intentParser.parsePostback(data));
    }

    private Message execute(Source source, String userId, LineIntent intent) {
        if (translates(intent)) {
            Optional<DailyUsageLimits.Scope> exhausted = dailyLimits.exhausted(Kind.TEXT, source);
            if (exhausted.isPresent()) {
                return renderer.dailyLimitReached(Kind.TEXT, exhausted.get());
            }
        }
        loadingFeedback.beforeText(source, intent);
        return dailyLimits.charge(Kind.TEXT, source, () -> interactionModule.execute(userId, intent));
    }

    /** Commands and settings keep working when the day's translations are used up. */
    private static boolean translates(LineIntent intent) {
        return !(intent instanceof LineIntent.UserCommand
                || intent instanceof LineIntent.AdminCommand
                || intent instanceof LineIntent.Invalid);
    }

    public void handleDefaultMessageEvent(Event event) {
        log.info("收到未處理的事件: type={}",
                event == null ? "unknown" : event.getClass().getSimpleName());
    }

    /**
     * LINE omits the sender's user ID in group and room events when the sender has not
     * consented to sharing it. Without an identity there is no profile or preference to
     * translate with, so answer with guidance instead of entering any pipeline.
     */
    private Message unidentifiedSender(String eventType, Source source) {
        log.info("略過無法辨識傳送者的事件: event={}, source={}",
                eventType, source.getClass().getSimpleName());
        return renderer.unidentifiedSender();
    }

    private static boolean isUnidentified(String userId) {
        return userId == null || userId.isBlank();
    }
}
