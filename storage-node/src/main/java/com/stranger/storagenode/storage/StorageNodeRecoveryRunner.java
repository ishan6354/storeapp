package com.stranger.storagenode.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StorageNodeRecoveryRunner implements ApplicationRunner {

    private static final Logger log =
            LoggerFactory.getLogger(StorageNodeRecoveryRunner.class);

    private final NodeStorageService nodeStorageService;

    public StorageNodeRecoveryRunner(
            NodeStorageService nodeStorageService
    ) {
        this.nodeStorageService = nodeStorageService;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        // Remove temporary files left behind by a previous process.
        int removedFiles =
                nodeStorageService.recoverTemporaryFiles();

        // Record the result of startup recovery.
        log.info(
                "Storage-node startup recovery completed. Removed {} abandoned temporary files.",
                removedFiles
        );
    }
}