package com.linetranslate.bot.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import com.linecorp.bot.messaging.model.TextMessage;
import com.linecorp.bot.webhook.model.ImageMessageContent;
import com.linecorp.bot.webhook.model.MessageEvent;
import com.linecorp.bot.webhook.model.PostbackContent;
import com.linecorp.bot.webhook.model.PostbackEvent;
import com.linecorp.bot.webhook.model.TextMessageContent;
import com.linecorp.bot.webhook.model.UserSource;
import com.linetranslate.bot.service.line.LineInteractionModule;
import com.linetranslate.bot.service.line.LineLoadingFeedback;
import com.linetranslate.bot.service.line.LineLoadingSession;
import com.linetranslate.bot.service.line.LineMessageRenderer;
import com.linetranslate.bot.service.line.intent.LineIntent;
import com.linetranslate.bot.service.line.intent.LineIntentParser;
import com.linetranslate.bot.service.usage.DailyUsageLimitProperties;
import com.linetranslate.bot.service.usage.DailyUsageLimits;

class LineBotControllerLoadingTests {

    @Test
    void textLoadingStartsBeforeTranslationExecution() {
        LineIntentParser parser = mock(LineIntentParser.class);
        LineInteractionModule interaction = mock(LineInteractionModule.class);
        LineLoadingFeedback loading = mock(LineLoadingFeedback.class);
        MessageEvent event = mock(MessageEvent.class);
        TextMessageContent content = mock(TextMessageContent.class);
        UserSource source = new UserSource("user-1");
        LineIntent intent = new LineIntent.TranslateText("hello");
        TextMessage response = new TextMessage("translated");
        when(event.source()).thenReturn(source);
        when(content.text()).thenReturn("hello");
        when(parser.parseText("hello")).thenReturn(intent);
        when(interaction.execute("user-1", intent)).thenReturn(response);
        var controller = new LineBotController(
                parser, interaction, loading, mock(LineMessageRenderer.class),
                new DailyUsageLimits(mock(MongoTemplate.class), new DailyUsageLimitProperties()));

        assertThat(controller.handleTextMessageEvent(event, content)).isSameAs(response);

        var order = inOrder(loading, interaction);
        order.verify(loading).beforeText(source, intent);
        order.verify(interaction).execute("user-1", intent);
    }

    @Test
    void imageLoadingStartsBeforeOcrExecution() {
        LineIntentParser parser = mock(LineIntentParser.class);
        LineInteractionModule interaction = mock(LineInteractionModule.class);
        LineLoadingFeedback loading = mock(LineLoadingFeedback.class);
        MessageEvent event = mock(MessageEvent.class);
        ImageMessageContent content = mock(ImageMessageContent.class);
        UserSource source = new UserSource("user-1");
        TextMessage response = new TextMessage("translated");
        LineLoadingSession session = mock(LineLoadingSession.class);
        when(event.source()).thenReturn(source);
        when(content.id()).thenReturn("message-1");
        when(loading.startImage(source)).thenReturn(session);
        when(interaction.executeImage("user-1", "message-1")).thenReturn(List.of(response));
        var controller = new LineBotController(
                parser, interaction, loading, mock(LineMessageRenderer.class),
                new DailyUsageLimits(mock(MongoTemplate.class), new DailyUsageLimitProperties()));

        assertThat(controller.handleImageMessageEvent(event, content)).containsExactly(response);

        var order = inOrder(loading, interaction);
        order.verify(loading).startImage(source);
        order.verify(interaction).executeImage("user-1", "message-1");
        verify(session).close();
    }

    @Test
    void imageLoadingRenewalStopsWhenImageExecutionFails() {
        LineIntentParser parser = mock(LineIntentParser.class);
        LineInteractionModule interaction = mock(LineInteractionModule.class);
        LineLoadingFeedback loading = mock(LineLoadingFeedback.class);
        MessageEvent event = mock(MessageEvent.class);
        ImageMessageContent content = mock(ImageMessageContent.class);
        UserSource source = new UserSource("user-1");
        LineLoadingSession session = mock(LineLoadingSession.class);
        when(event.source()).thenReturn(source);
        when(content.id()).thenReturn("message-1");
        when(loading.startImage(source)).thenReturn(session);
        when(interaction.executeImage("user-1", "message-1"))
                .thenThrow(new IllegalStateException("processing failed"));
        var controller = new LineBotController(
                parser, interaction, loading, mock(LineMessageRenderer.class),
                new DailyUsageLimits(mock(MongoTemplate.class), new DailyUsageLimitProperties()));

        assertThatThrownBy(() -> controller.handleImageMessageEvent(event, content))
                .isInstanceOf(IllegalStateException.class);

        verify(session).close();
    }

    @Test
    void retranslationPostbackStartsLoadingBeforeExecution() {
        LineIntentParser parser = mock(LineIntentParser.class);
        LineInteractionModule interaction = mock(LineInteractionModule.class);
        LineLoadingFeedback loading = mock(LineLoadingFeedback.class);
        PostbackEvent event = mock(PostbackEvent.class);
        PostbackContent content = mock(PostbackContent.class);
        UserSource source = new UserSource("user-1");
        LineIntent intent = new LineIntent.Retranslate(
                "507f1f77bcf86cd799439011", "ja");
        TextMessage response = new TextMessage("translated");
        when(event.source()).thenReturn(source);
        when(event.postback()).thenReturn(content);
        when(content.data()).thenReturn("safe-postback");
        when(parser.parsePostback("safe-postback")).thenReturn(intent);
        when(interaction.execute("user-1", intent)).thenReturn(response);
        var controller = new LineBotController(
                parser, interaction, loading, mock(LineMessageRenderer.class),
                new DailyUsageLimits(mock(MongoTemplate.class), new DailyUsageLimitProperties()));

        assertThat(controller.handlePostbackEvent(event)).isSameAs(response);

        var order = inOrder(loading, interaction);
        order.verify(loading).beforeText(source, intent);
        order.verify(interaction).execute("user-1", intent);
    }
}
