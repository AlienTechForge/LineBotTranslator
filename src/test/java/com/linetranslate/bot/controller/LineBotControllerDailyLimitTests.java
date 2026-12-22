package com.linetranslate.bot.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import com.linecorp.bot.messaging.model.Message;
import com.linecorp.bot.messaging.model.TextMessage;
import com.linecorp.bot.webhook.model.GroupSource;
import com.linecorp.bot.webhook.model.ImageMessageContent;
import com.linecorp.bot.webhook.model.MessageContent;
import com.linecorp.bot.webhook.model.MessageEvent;
import com.linecorp.bot.webhook.model.Source;
import com.linecorp.bot.webhook.model.TextMessageContent;
import com.linecorp.bot.webhook.model.UserSource;
import com.linetranslate.bot.service.ai.AiModelCatalog;
import com.linetranslate.bot.service.line.LineInteractionModule;
import com.linetranslate.bot.service.line.LineLoadingFeedback;
import com.linetranslate.bot.service.line.LineMessageRenderer;
import com.linetranslate.bot.service.line.intent.LineIntent;
import com.linetranslate.bot.service.line.intent.LineIntentParser;
import com.linetranslate.bot.service.usage.DailyUsageLimitProperties;
import com.linetranslate.bot.service.usage.DailyUsageLimits;
import com.linetranslate.bot.service.usage.EventCost;

/** Plays messages whose AI answers have a fixed price against the daily limits. */
class LineBotControllerDailyLimitTests {

    private static final Message ANSWER = new TextMessage("translated");

    private final Map<String, Long> stored = new HashMap<>();
    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final LineIntentParser parser = mock(LineIntentParser.class);
    private final LineInteractionModule interaction = mock(LineInteractionModule.class);
    private final LineLoadingFeedback loading = mock(LineLoadingFeedback.class);
    private final DailyUsageLimitProperties properties = new DailyUsageLimitProperties();
    private LineBotController controller;

    @BeforeEach
    void setUp() {
        when(mongo.indexOps(anyString())).thenReturn(mock(IndexOperations.class));
        when(mongo.findById(any(), eq(Document.class), anyString())).thenAnswer(call -> {
            Long microUsd = stored.get((String) call.getArgument(0));
            return microUsd == null ? null : new Document("microUsd", microUsd);
        });
        when(mongo.upsert(any(Query.class), any(UpdateDefinition.class), anyString())).thenAnswer(call -> {
            String id = ((Query) call.getArgument(0)).getQueryObject().getString("_id");
            Document increment = ((UpdateDefinition) call.getArgument(1)).getUpdateObject().get("$inc", Document.class);
            stored.merge(id, ((Number) increment.get("microUsd")).longValue(), Long::sum);
            return null;
        });
        when(parser.parseText("hello")).thenReturn(new LineIntent.TranslateText("hello"));
        when(parser.parseText("/status")).thenReturn(
                new LineIntent.UserCommand(LineIntent.UserAction.STATUS, null));
        when(interaction.execute(anyString(), any())).thenAnswer(call -> {
            EventCost.add(new BigDecimal("0.4"));
            return ANSWER;
        });
        when(interaction.executeImage(anyString(), anyString())).thenAnswer(call -> {
            EventCost.add(new BigDecimal("4"));
            return List.of(ANSWER);
        });
        controller = new LineBotController(parser, interaction, loading,
                new LineMessageRenderer(mock(AiModelCatalog.class), () -> null, null, null),
                new DailyUsageLimits(mongo, properties));
    }

    @Test
    void aUserAtTheTextLimitIsToldAndCostsNothingMore() {
        Source user = new UserSource("U-1");
        for (int index = 0; index < 3; index++) {
            assertThat(send(user, "hello")).isSameAs(ANSWER);
        }

        assertThat(((TextMessage) send(user, "hello")).text())
                .contains("您今天的文字翻譯用量已達上限").contains("00:00");
        verify(interaction, org.mockito.Mockito.times(3)).execute(anyString(), any());
        assertThat(send(new UserSource("U-2"), "hello")).isSameAs(ANSWER);
    }

    @Test
    void commandsStillWorkAtTheLimit() {
        properties.setUserTextUsd(new BigDecimal("0.1"));
        Source user = new UserSource("U-1");
        send(user, "hello");

        assertThat(send(user, "hello")).isNotSameAs(ANSWER);
        assertThat(send(user, "/status")).isSameAs(ANSWER);
    }

    @Test
    void aGroupHasItsOwnImageLimit() {
        for (int member = 0; member < 5; member++) {
            assertThat(sendImage(new GroupSource("C-1", "U-" + member))).containsExactly(ANSWER);
        }

        assertThat(((TextMessage) sendImage(new GroupSource("C-1", "U-new")).get(0)).text())
                .contains("這個聊天室今天的圖片翻譯用量已達上限");
        verify(interaction, never()).executeImage(eq("U-new"), anyString());
        assertThat(sendImage(new UserSource("U-new"))).containsExactly(ANSWER);
    }

    @Test
    void zeroTurnsALimitOff() {
        properties.setUserTextUsd(BigDecimal.ZERO);
        for (int index = 0; index < 10; index++) {
            assertThat(send(new UserSource("U-1"), "hello")).isSameAs(ANSWER);
        }
        verifyNoInteractions(mongo);
    }

    @Test
    void translationGoesOnWhenTheDatabaseDoesNotAnswer() {
        when(mongo.findById(any(), eq(Document.class), anyString())).thenThrow(new IllegalStateException("down"));
        when(mongo.upsert(any(Query.class), any(UpdateDefinition.class), anyString()))
                .thenThrow(new IllegalStateException("down"));

        assertThat(send(new UserSource("U-1"), "hello")).isSameAs(ANSWER);
    }

    private Message send(Source source, String text) {
        TextMessageContent content = new TextMessageContent("m", text, null, null, null, null, null);
        return controller.handleTextMessageEvent(event(source, content), content);
    }

    private List<Message> sendImage(Source source) {
        ImageMessageContent content = new ImageMessageContent("m", null, null, null, null);
        return controller.handleImageMessageEvent(event(source, content), content);
    }

    private static MessageEvent event(Source source, MessageContent content) {
        return new MessageEvent(source, 1L, null, "event", null, "reply", content);
    }
}
