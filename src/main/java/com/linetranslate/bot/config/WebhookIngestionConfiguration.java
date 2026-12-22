package com.linetranslate.bot.config;

import java.util.concurrent.ThreadPoolExecutor;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.linetranslate.bot.service.webhook.WebhookIngestionProperties;

@Configuration
public class WebhookIngestionConfiguration {

    @Bean(name = "webhookIngestionExecutor")
    ThreadPoolTaskExecutor webhookIngestionExecutor(WebhookIngestionProperties properties) {
        if (properties.getCoreThreads() > properties.getMaxThreads()) {
            throw new IllegalArgumentException(
                    "Webhook core thread count must not exceed max thread count");
        }

        return executor("webhook-ingestion-",
                properties.getCoreThreads(), properties.getMaxThreads(), properties.getQueueCapacity());
    }

    /**
     * Images only. One picture holds its thread for minutes, so on a shared pool two of them would
     * keep every text message waiting. The size also bounds how many pictures are in memory at once.
     */
    @Bean(name = "webhookImageExecutor")
    ThreadPoolTaskExecutor webhookImageExecutor(WebhookIngestionProperties properties) {
        return executor("webhook-image-",
                properties.getImageThreads(), properties.getImageThreads(), properties.getImageQueueCapacity());
    }

    private static ThreadPoolTaskExecutor executor(String threadNamePrefix, int core, int max, int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        return executor;
    }
}
