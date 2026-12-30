package com.stranger.application.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;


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
     * Dedicated bounded executor for storage-node health checks.
     *
     * Health checks must execute independently so that one
     * unresponsive storage node cannot delay the health updates
     * of other nodes.
     *
     * At most three nodes are checked concurrently.
     * The bounded queue can hold one monitoring cycle's
     * configured nodes.
     */
    @Bean(name = "storageNodeHealthExecutor")
    public ThreadPoolTaskExecutor storageNodeHealthExecutor(
            StorageNodeProperties nodeProperties
    ) {

        int configuredNodeCount = nodeProperties.nodes().size();

        int workerCount = Math.max(
                1,
                Math.min(configuredNodeCount, 3)
        );

        ThreadPoolTaskExecutor executor =
                new ThreadPoolTaskExecutor();

        executor.setCorePoolSize(workerCount);
        executor.setMaxPoolSize(workerCount);

        executor.setQueueCapacity(
                Math.max(1, configuredNodeCount)
        );

        executor.setThreadNamePrefix(
                "storeapp-node-health-"
        );

        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);

        return executor;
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

        scheduler.setThreadNamePrefix("storeapp-ai-inference-");

        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        // Stable Diffusion HTTP requests can take up to 300 seconds.
        scheduler.setAwaitTerminationSeconds(360);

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

    @Bean(name = "ragAdmissionTaskScheduler")
    public ThreadPoolTaskScheduler ragAdmissionTaskScheduler() {

        ThreadPoolTaskScheduler scheduler =
                new ThreadPoolTaskScheduler();

        scheduler.setPoolSize(8);

        scheduler.setThreadNamePrefix(
                "storeapp-rag-admission-"
        );

        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(60);

        return scheduler;
    }
}
