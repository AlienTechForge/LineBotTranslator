package com.linetranslate.bot.service.ai;

import java.util.Set;

/**
 * Provider seam. Implementations translate a provider-neutral request into one
 * remote provider request and either return provider facts or throw a typed failure.
 */
public interface AiProviderAdapter {

    String providerName();

    String defaultModel();

    Set<String> availableModels();

    Set<AiProviderOperation> capabilities();

    AiProviderResponse execute(AiProviderRequest request);

    /** Whether a user may newly choose this model; one already in use keeps working either way. */
    default boolean selectable(String model) {
        return true;
    }

    default boolean supports(AiProviderRequest request) {
        return request != null
                && capabilities().contains(request.operation())
                && availableModels().contains(request.model());
    }
}
