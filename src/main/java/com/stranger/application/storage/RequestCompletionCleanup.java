package com.stranger.application.storage;

import java.io.IOException;

@FunctionalInterface
public interface RequestCompletionCleanup {

    void cleanup() throws IOException;
}