package com.stranger.application.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;


/**
 * Configures independent scheduling pools for StoreApp.
 *
 * Regular maintenance tasks and long-running AI inference
 * must not compete for the same scheduler thread.
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {

    /**
     * Default scheduler for StoreApp maintenance workers.
     *
     * Used by existing @Scheduled methods that do not
     * explicitly specify a scheduler.
     */
    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() {

        ThreadPoolTaskScheduler scheduler =
                new ThreadPoolTaskScheduler();

        // Allow multiple maintenance workers to execute independently.
        scheduler.setPoolSize(10);

        scheduler.setThreadNamePrefix("storeapp-scheduler-");

        scheduler.setWaitForTasksToCompleteOnShutdown(true);

        scheduler.setAwaitTerminationSeconds(60);

        return scheduler;
    }

    /**
     * Dedicated scheduler for PaliGemma inference.
     *
     * Only one inference request executes at a time,
     * protecting the limited available RAM and VRAM.
     */
    @Bean(name = "vlmTaskScheduler")
    public ThreadPoolTaskScheduler vlmTaskScheduler() {

        ThreadPoolTaskScheduler scheduler =
                new ThreadPoolTaskScheduler();

        scheduler.setPoolSize(1);

        scheduler.setThreadNamePrefix("storeapp-vlm-");

        scheduler.setWaitForTasksToCompleteOnShutdown(true);

        // FastAPI read timeout is configured to 180 seconds.
        scheduler.setAwaitTerminationSeconds(240);

        return scheduler;
    }

    /**
     * Dedicated scheduler for RAG question-answering requests.
     *
     * A slow LLM request must not occupy the schedulers
     * used by document indexing and regular maintenance.
     */
    @Bean(name = "ragQuestionTaskScheduler")
    public ThreadPoolTaskScheduler ragQuestionTaskScheduler() {

        ThreadPoolTaskScheduler scheduler =
                new ThreadPoolTaskScheduler();

        scheduler.setPoolSize(1);

        scheduler.setThreadNamePrefix(
                "storeapp-rag-question-"
        );

        scheduler.setWaitForTasksToCompleteOnShutdown(true);

        // Allows the default 180-second answer request to finish.
        scheduler.setAwaitTerminationSeconds(240);

        return scheduler;
    }
}