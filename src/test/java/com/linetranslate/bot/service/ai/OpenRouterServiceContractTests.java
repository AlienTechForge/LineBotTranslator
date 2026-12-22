package com.linetranslate.bot.service.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linetranslate.bot.service.translation.TranslationStylePreset;
import com.linetranslate.bot.config.OpenRouterConfig;
import com.sun.net.httpserver.HttpServer;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

class OpenRouterServiceContractTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void adapterSendsSelectedModelWithBearerAuthAndReturnsUsage() throws Exception {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        AtomicReference<Request> captured = new AtomicReference<>();
        when(httpClient.newCall(any(Request.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return call;
        });
        when(call.execute()).thenReturn(response(200, """
                {
                  "model": "anthropic/claude-sonnet-4",
                  "choices": [{"message": {"content": "你好"}, "finish_reason": "stop"}],
                  "usage": {"prompt_tokens": 8, "completion_tokens": 3, "total_tokens": 11}
                }
                """));
        AiModelCatalog catalog = catalog("anthropic/claude-sonnet-4", Set.of("text"));
        OpenRouterService adapter = new OpenRouterService(config, httpClient, objectMapper, catalog);

        AiProviderResponse result = adapter.execute(AiProviderRequest.translate(
                "anthropic/claude-sonnet-4", "hello", "zh-TW",
                "business", "business-v1", "Use concise business terminology."));

        assertThat(captured.get().url().encodedPath()).isEqualTo("/api/v1/chat/completions");
        assertThat(captured.get().header("Authorization")).isEqualTo("Bearer test-key");
        JsonNode body = objectMapper.readTree(requestBody(captured.get()));
        assertThat(body.path("model").asText()).isEqualTo("anthropic/claude-sonnet-4");
        assertThat(body.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(body.path("messages").get(0).path("content").asText())
                .contains("business-v1", TranslationStylePreset.BUSINESS.promptRule());
        assertThat(body.path("messages").get(1).path("content").asText()).isEqualTo("hello");
        assertThat(result.text()).isEqualTo("你好");
        assertThat(result.model()).isEqualTo("anthropic/claude-sonnet-4");
        assertThat(result.tokenUsage()).isEqualTo(new AiTokenUsage(8, 3, 11));
        assertThat(body.has("max_tokens")).as("the model's limit is unknown").isFalse();
    }

    @ParameterizedTest
    @CsvSource({"16384, 128000, 16384", "16384, 4096, 4096", "0, 4096, 0"})
    void textOutputIsCappedByTheSettingAndByWhatTheModelCanAnswer(int setting, int longest, int sent)
            throws Exception {
        OpenRouterConfig config = config();
        when(config.getMaxOutputTokens()).thenReturn(setting);
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        AtomicReference<Request> captured = new AtomicReference<>();
        when(httpClient.newCall(any(Request.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return call;
        });
        when(call.execute()).thenReturn(response(200, """
                {"model":"vendor/model","choices":[{"message":{"content":"你好"}}],
                 "usage":{"prompt_tokens":8,"completion_tokens":3,"total_tokens":11,"cost":0.00001234}}
                """));
        AiModelCatalog catalog = catalog("vendor/model", Set.of("text"));
        when(catalog.find("vendor/model")).thenReturn(Optional.of(new AiModelDescriptor(
                "vendor/model", "Model", Set.of("text"), Set.of("text"), null, null, longest)));

        AiProviderResponse result = new OpenRouterService(config, httpClient, objectMapper, catalog)
                .execute(AiProviderRequest.translate("vendor/model", "hello", "zh-TW"));

        assertThat(objectMapper.readTree(requestBody(captured.get())).path("max_tokens").asInt(0)).isEqualTo(sent);
        assertThat(result.tokenUsage().costUsd()).isEqualByComparingTo("0.00001234");
    }

    @ParameterizedTest
    @CsvSource({
            "0.000005, 0.000025, true",
            "0, 0, true",
            "0.0000051, 0.000001, false",
            "0.000001, 0.0000251, false",
            "-1, -1, false",
            ", , false"})
    void onlyModelsWithAKnownPriceUnderTheLimitCanBeNewlyChosen(
            BigDecimal prompt, BigDecimal completion, boolean selectable) {
        OpenRouterConfig config = config();
        AiModelCatalog catalog = catalog("vendor/model", Set.of("text"));
        when(catalog.find("vendor/model")).thenReturn(Optional.of(new AiModelDescriptor(
                "vendor/model", "Model", Set.of("text"), Set.of("text"), prompt, completion)));
        OpenRouterService adapter = new OpenRouterService(
                config, mock(OkHttpClient.class), objectMapper, catalog);

        assertThat(adapter.selectable("vendor/model")).as("without limits").isTrue();
        when(config.getMaxPromptPricePerMillion()).thenReturn(new BigDecimal("5"));
        when(config.getMaxCompletionPricePerMillion()).thenReturn(new BigDecimal("25"));
        assertThat(adapter.selectable("vendor/model")).isEqualTo(selectable);
    }

    @Test
    void imageRequestUsesOpenRouterMultimodalContentContract() throws Exception {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        AtomicReference<Request> captured = new AtomicReference<>();
        when(httpClient.newCall(any(Request.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return call;
        });
        when(call.execute()).thenReturn(response(200, """
                {"model":"openai/gpt-4o-mini","choices":[{"message":{"content":"文字"}}]}
                """));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-4o-mini", Set.of("text", "image")));

        adapter.execute(AiProviderRequest.image(
                "openai/gpt-4o-mini", "讀取圖片", "data:image/jpeg;base64,AA=="));

        JsonNode content = objectMapper.readTree(requestBody(captured.get()))
                .path("messages").get(1).path("content");
        JsonNode systemMessage = objectMapper.readTree(requestBody(captured.get()))
                .path("messages").get(0);
        assertThat(systemMessage.path("content").asText())
                .contains("OCR Extraction Contract", "image-ocr-v2");
        assertThat(content.get(0).path("type").asText()).isEqualTo("text");
        assertThat(content.get(1).path("type").asText()).isEqualTo("image_url");
        assertThat(content.get(1).path("image_url").path("url").asText())
                .isEqualTo("data:image/jpeg;base64,AA==");
    }

    @Test
    void structuredImageTranslationUsesStrictJsonSchemaResponseFormat() throws Exception {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        AtomicReference<Request> captured = new AtomicReference<>();
        when(httpClient.newCall(any(Request.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return call;
        });
        when(call.execute()).thenReturn(response(200, """
                {"model":"openai/gpt-4o-mini","choices":[{"message":{"content":"{\\\"schemaVersion\\\":\\\"image-regions-v3\\\",\\\"regions\\\":[{\\\"regionId\\\":\\\"r1\\\",\\\"translatedText\\\":\\\"你好\\\"}]}"}}]}
                """));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-5.5", Set.of("text")));
        String wire = "{\"schemaVersion\":\"image-regions-v3\",\"targetLocale\":\"zh-TW\",\"regions\":[]}";

        adapter.execute(AiProviderRequest.translate("openai/gpt-5.5", wire, "zh-TW"));

        JsonNode body = objectMapper.readTree(requestBody(captured.get()));
        assertThat(body.path("response_format").path("type").asText()).isEqualTo("json_schema");
        JsonNode schema = body.path("response_format").path("json_schema");
        assertThat(schema.path("strict").asBoolean()).isTrue();
        assertThat(schema.path("schema").path("properties").path("regions").path("type").asText())
                .isEqualTo("array");
        assertThat(body.path("temperature").asDouble()).isZero();
        assertThat(body.path("max_tokens").asInt()).isEqualTo(8192);
        assertThat(body.path("reasoning").path("effort").asText()).isEqualTo("minimal");
        assertThat(body.path("reasoning").path("exclude").asBoolean()).isTrue();
        assertThat(body.path("messages").get(0).path("content").asText())
                .contains("Image Translation Contract", "zh-TW", "Traditional Chinese", "regionId", "protectedTokens");
    }

    @Test
    void structuredRepairDropsJsonSchemaSoPromptOnlyModelsCanStillAnswer() throws Exception {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        AtomicReference<Request> captured = new AtomicReference<>();
        when(httpClient.newCall(any(Request.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return call;
        });
        when(call.execute()).thenReturn(response(200, """
                {"model":"openai/gpt-4o-mini","choices":[{"message":{"content":"{\\\"schemaVersion\\\":\\\"image-regions-v3\\\",\\\"regions\\\":[]}"}}]}
                """));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-5.5", Set.of("text")));
        String wire = "{\"schemaVersion\":\"image-regions-v3\",\"targetLocale\":\"zh-TW\","
                + "\"repair\":true,\"regions\":[]}";

        adapter.execute(AiProviderRequest.translate("openai/gpt-5.5", wire, "zh-TW"));

        JsonNode body = objectMapper.readTree(requestBody(captured.get()));
        assertThat(body.has("response_format")).isFalse();
        assertThat(body.path("max_tokens").asInt()).isEqualTo(8192);
        assertThat(body.path("messages").get(0).path("content").asText())
                .contains("exactly two keys", "image-regions-v3");
    }

    @Test
    void providerErrorsBecomeTypedFailuresWithoutLeakingResponseText() throws IOException {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        when(httpClient.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(402, """
                {"error":{"code":402,"message":"secret billing detail",
                "metadata":{"error_type":"payment_required"}}}
                """));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-4o-mini", Set.of("text")));

        assertThatThrownBy(() -> adapter.execute(
                AiProviderRequest.generate("openai/gpt-4o-mini", "hello")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.QUOTA_EXCEEDED);
                    assertThat(failure.getHttpStatus()).isEqualTo(402);
                    assertThat(failure.getReason()).isEqualTo("payment_required");
                    assertThat(failure.getMessage()).doesNotContain("secret billing detail");
                });
    }

    @Test
    void aResponseThatOnlyDribblesEndsAtTheCallTimeoutAndIsATimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        // One blank every 100 ms: the read timeout never fires, as with OpenRouter's keep-alive.
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream body = exchange.getResponseBody()) {
                for (int index = 0; index < 100; index++) {
                    body.write(' ');
                    body.flush();
                    Thread.sleep(100);
                }
            } catch (IOException | InterruptedException clientLeft) {
                // the client gave up, which is the point
            }
        });
        server.start();
        try {
            OpenRouterConfig config = config();
            when(config.normalizedApiUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            OkHttpClient httpClient = new OkHttpClient.Builder()
                    .readTimeout(2, TimeUnit.SECONDS)
                    .callTimeout(600, TimeUnit.MILLISECONDS)
                    .build();
            OpenRouterService adapter = new OpenRouterService(
                    config, httpClient, objectMapper, catalog("openai/gpt-4o-mini", Set.of("text")));

            long startedAt = System.nanoTime();
            assertThatThrownBy(() -> adapter.execute(
                    AiProviderRequest.translate("openai/gpt-4o-mini", "hello", "zh-TW")))
                    .isInstanceOfSatisfying(AiProviderException.class, failure ->
                            assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.TIMEOUT));
            assertThat((System.nanoTime() - startedAt) / 1_000_000).isBetween(500L, 5_000L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void authenticationAndRateLimitStatusesRemainDistinct() throws IOException {
        assertFailure(401, "authentication", AiProviderException.Outcome.AUTHENTICATION_FAILED);
        assertFailure(429, "rate_limit_exceeded", AiProviderException.Outcome.RATE_LIMITED);
    }

    @Test
    void malformedSuccessfulPayloadIsRejectedAsProviderDataFailure() throws IOException {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        when(httpClient.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(200, "not-json"));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-4o-mini", Set.of("text")));

        assertThatThrownBy(() -> adapter.execute(
                AiProviderRequest.generate("openai/gpt-4o-mini", "hello")))
                .isInstanceOfSatisfying(AiProviderException.class,
                        failure -> assertThat(failure.getOutcome())
                                .isEqualTo(AiProviderException.Outcome.MALFORMED_RESPONSE));
    }

    @Test
    void truncatedImageRecognitionIsAFailureThatKeepsTheBilledUsage() throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":"partial-ocr-text"},
                             "finish_reason":"length","native_finish_reason":"length"}],
                 "usage":{"prompt_tokens":900,"completion_tokens":1024,"total_tokens":1924}}
                """, Set.of("text", "image"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.image(
                "openai/gpt-4o-mini", "讀取圖片", "data:image/jpeg;base64,AA==")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome())
                            .isEqualTo(AiProviderException.Outcome.MALFORMED_RESPONSE);
                    assertThat(failure.getReason()).isEqualTo("TRUNCATED_OUTPUT");
                    assertThat(failure.getModel()).isEqualTo("openai/gpt-4o-mini");
                    assertThat(failure.getTokenUsage()).isEqualTo(new AiTokenUsage(900, 1024, 1924));
                    assertThat(failure.getMessage()).doesNotContain("partial-ocr-text");
                });
    }

    @Test
    void contentFilterFinishReasonIsSafetyBlocked() throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":"partial-filtered-text"},
                             "finish_reason":"content_filter"}]}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.SAFETY_BLOCKED);
                    assertThat(failure.getReason()).isEqualTo("CONTENT_FILTER");
                    assertThat(failure.getTokenUsage()).isEqualTo(AiTokenUsage.UNKNOWN);
                    assertThat(failure.getMessage()).doesNotContain("partial-filtered-text");
                });
    }

    @Test
    void nativeFinishReasonIsUsedWhenTheNormalizedOneIsMissing() throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":""},"finish_reason":null,
                             "native_finish_reason":"MAX_TOKENS"}]}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome())
                            .isEqualTo(AiProviderException.Outcome.MALFORMED_RESPONSE);
                    assertThat(failure.getReason()).isEqualTo("TRUNCATED_OUTPUT");
                });
    }

    @Test
    void stopAndMissingFinishReasonsRemainSuccessful() throws IOException {
        OpenRouterService stopped = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":"你好"},"finish_reason":"stop","native_finish_reason":"stop"}]}
                """, Set.of("text"));
        OpenRouterService unreported = adapterReturning("""
                {"model":"openai/gpt-4o-mini","choices":[{"message":{"content":"你好"}}]}
                """, Set.of("text"));

        assertThat(stopped.execute(AiProviderRequest.translate("openai/gpt-4o-mini", "hello", "zh-TW")).text())
                .isEqualTo("你好");
        assertThat(unreported.execute(AiProviderRequest.translate("openai/gpt-4o-mini", "hello", "zh-TW")).text())
                .isEqualTo("你好");
    }

    @Test
    void errorFinishReasonWithoutChoiceErrorIsAProviderFailureEvenWhenContentIsPresent()
            throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":"partial-upstream-text"},
                             "finish_reason":"error","native_finish_reason":"error"}],
                 "usage":{"prompt_tokens":40,"completion_tokens":7,"total_tokens":47}}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.HTTP_ERROR);
                    assertThat(failure.getReason()).isEqualTo("PROVIDER_ERROR");
                    assertThat(failure.getModel()).isEqualTo("openai/gpt-4o-mini");
                    assertThat(failure.getTokenUsage()).isEqualTo(new AiTokenUsage(40, 7, 47));
                    assertThat(failure.getMessage()).doesNotContain("partial-upstream-text");
                });
    }

    @Test
    void errorFinishReasonWithoutContentIsReportedAsProviderErrorNotEmptyResponse()
            throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":""},"finish_reason":"error"}]}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.HTTP_ERROR);
                    assertThat(failure.getReason()).isEqualTo("PROVIDER_ERROR");
                });
    }

    @Test
    void nativeErrorFinishReasonIsUsedWhenTheNormalizedOneIsMissing() throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":"partial-upstream-text"},"finish_reason":null,
                             "native_finish_reason":"ERROR"}]}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.HTTP_ERROR);
                    assertThat(failure.getReason()).isEqualTo("PROVIDER_ERROR");
                });
    }

    @Test
    void errorFinishReasonWithChoiceErrorKeepsTheEmbeddedFailureClassification() throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"model":"openai/gpt-4o-mini",
                 "choices":[{"message":{"content":""},"finish_reason":"error",
                             "error":{"code":429,"message":"upstream secret detail",
                                      "metadata":{"error_type":"rate_limit_exceeded"}}}]}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.RATE_LIMITED);
                    assertThat(failure.getHttpStatus()).isEqualTo(429);
                    assertThat(failure.getReason()).isEqualTo("rate_limit_exceeded");
                    assertThat(failure.getMessage()).doesNotContain("upstream secret detail");
                });
    }

    @Test
    void errorFinishReasonOfARoutedRequestIsPricedUnderTheModelThatRan() throws IOException {
        OpenRouterService adapter = adapterReturning("openrouter/auto", """
                {"model":"anthropic/claude-3.5-haiku",
                 "choices":[{"message":{"content":"partial-upstream-text"},"finish_reason":"error"}],
                 "usage":{"prompt_tokens":40,"completion_tokens":7,"total_tokens":47}}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openrouter/auto", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getOutcome()).isEqualTo(AiProviderException.Outcome.HTTP_ERROR);
                    assertThat(failure.getReason()).isEqualTo("PROVIDER_ERROR");
                    assertThat(failure.getModel()).isEqualTo("anthropic/claude-3.5-haiku");
                    assertThat(failure.getTokenUsage()).isEqualTo(new AiTokenUsage(40, 7, 47));
                });
    }

    @Test
    void truncatedCompletionOfARoutedRequestIsPricedUnderTheModelThatRan() throws IOException {
        OpenRouterService adapter = adapterReturning("openrouter/auto", """
                {"model":"anthropic/claude-3.5-haiku",
                 "choices":[{"message":{"content":"partial-text"},"finish_reason":"length"}],
                 "usage":{"prompt_tokens":900,"completion_tokens":1024,"total_tokens":1924}}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openrouter/auto", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class, failure -> {
                    assertThat(failure.getReason()).isEqualTo("TRUNCATED_OUTPUT");
                    assertThat(failure.getModel()).isEqualTo("anthropic/claude-3.5-haiku");
                    assertThat(failure.getTokenUsage()).isEqualTo(new AiTokenUsage(900, 1024, 1924));
                });
    }

    @Test
    void finishReasonFailureFallsBackToTheRequestedModelWhenTheResponseNamesNone() throws IOException {
        OpenRouterService adapter = adapterReturning("""
                {"choices":[{"message":{"content":""},"finish_reason":"error"}]}
                """, Set.of("text"));

        assertThatThrownBy(() -> adapter.execute(AiProviderRequest.translate(
                "openai/gpt-4o-mini", "hello", "zh-TW")))
                .isInstanceOfSatisfying(AiProviderException.class,
                        failure -> assertThat(failure.getModel()).isEqualTo("openai/gpt-4o-mini"));
    }

    @Test
    void attributionHeadersAreSentWhenConfigured() throws Exception {
        Request sent = requestSentWith("https://example.com/app", "My App");

        assertThat(sent.header("HTTP-Referer")).isEqualTo("https://example.com/app");
        assertThat(sent.header("X-OpenRouter-Title")).isEqualTo("My App");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "none", "NONE", "None", "  none  "})
    void blankOrNoneOptsOutOfTheAttributionHeader(String optOut) throws Exception {
        Request refererOptedOut = requestSentWith(optOut, "My App");
        Request titleOptedOut = requestSentWith("https://example.com/app", optOut);

        assertThat(refererOptedOut.header("HTTP-Referer")).isNull();
        assertThat(refererOptedOut.header("X-OpenRouter-Title")).isEqualTo("My App");
        assertThat(titleOptedOut.header("HTTP-Referer")).isEqualTo("https://example.com/app");
        assertThat(titleOptedOut.header("X-OpenRouter-Title")).isNull();
    }

    @Test
    void noneIsOnlyAnOptOutWhenItIsTheWholeValue() throws Exception {
        Request sent = requestSentWith("https://example.com/none", "none of the above");

        assertThat(sent.header("HTTP-Referer")).isEqualTo("https://example.com/none");
        assertThat(sent.header("X-OpenRouter-Title")).isEqualTo("none of the above");
    }

    @Test
    void optingOutOfAttributionHeadersKeepsAuthenticationAndContentType() throws Exception {
        Request sent = requestSentWith("none", "none");

        assertThat(sent.header("HTTP-Referer")).isNull();
        assertThat(sent.header("X-OpenRouter-Title")).isNull();
        assertThat(sent.header("Authorization")).isEqualTo("Bearer test-key");
        assertThat(sent.header("Content-Type")).isEqualTo("application/json");
    }

    private Request requestSentWith(String httpReferer, String appTitle) throws Exception {
        OpenRouterConfig config = config();
        when(config.getHttpReferer()).thenReturn(httpReferer);
        when(config.getAppTitle()).thenReturn(appTitle);
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        AtomicReference<Request> captured = new AtomicReference<>();
        when(httpClient.newCall(any(Request.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return call;
        });
        when(call.execute()).thenReturn(response(200, """
                {"model":"openai/gpt-4o-mini","choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}
                """));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-4o-mini", Set.of("text")));

        adapter.execute(AiProviderRequest.generate("openai/gpt-4o-mini", "hello"));

        return captured.get();
    }

    private OpenRouterService adapterReturning(String body, Set<String> inputModalities) throws IOException {
        return adapterReturning("openai/gpt-4o-mini", body, inputModalities);
    }

    private OpenRouterService adapterReturning(
            String requestedModel, String body, Set<String> inputModalities) throws IOException {
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        when(httpClient.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(200, body));
        return new OpenRouterService(
                config(), httpClient, objectMapper, catalog(requestedModel, inputModalities));
    }

    private void assertFailure(
            int status,
            String errorType,
            AiProviderException.Outcome expected) throws IOException {
        OpenRouterConfig config = config();
        OkHttpClient httpClient = mock(OkHttpClient.class);
        Call call = mock(Call.class);
        when(httpClient.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(status,
                "{\"error\":{\"code\":" + status
                        + ",\"metadata\":{\"error_type\":\"" + errorType + "\"}}}"));
        OpenRouterService adapter = new OpenRouterService(
                config, httpClient, objectMapper, catalog("openai/gpt-4o-mini", Set.of("text")));

        assertThatThrownBy(() -> adapter.execute(
                AiProviderRequest.generate("openai/gpt-4o-mini", "hello")))
                .isInstanceOfSatisfying(AiProviderException.class,
                        failure -> assertThat(failure.getOutcome()).isEqualTo(expected));
    }

    private OpenRouterConfig config() {
        OpenRouterConfig config = mock(OpenRouterConfig.class);
        when(config.getApiKey()).thenReturn("test-key");
        when(config.getModelName()).thenReturn("openai/gpt-4o-mini");
        when(config.getApiUrl()).thenReturn("https://openrouter.ai/api/v1");
        when(config.normalizedApiUrl()).thenReturn("https://openrouter.ai/api/v1");
        when(config.getHttpReferer()).thenReturn("https://github.com/AlienTechForge/LineBotTranslator");
        when(config.getAppTitle()).thenReturn("LineBotTranslator");
        return config;
    }

    private static AiModelCatalog catalog(String model, Set<String> inputModalities) {
        AiModelCatalog catalog = mock(AiModelCatalog.class);
        AiModelDescriptor descriptor = new AiModelDescriptor(
                model, model, inputModalities, Set.of("text"), null, null);
        when(catalog.find(model)).thenReturn(Optional.of(descriptor));
        when(catalog.contains(model)).thenReturn(true);
        return catalog;
    }

    private static Response response(int code, String body) {
        Request request = new Request.Builder().url("https://openrouter.ai/api/v1/chat/completions").build();
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(code >= 200 && code < 300 ? "OK" : "Error")
                .body(ResponseBody.create(body, MediaType.get("application/json")))
                .build();
    }

    private static String requestBody(Request request) throws IOException {
        okio.Buffer buffer = new okio.Buffer();
        request.body().writeTo(buffer);
        return buffer.readUtf8();
    }
}
