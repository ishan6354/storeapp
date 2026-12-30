package com.stranger.application.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/**
 * Deletes temporary directories without following symbolic links.
 */
public final class TemporaryDirectoryCleanup {

    private TemporaryDirectoryCleanup() {
    }

    public static void deleteRecursively(Path directory)
            throws IOException {

        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        List<Path> paths;

        try (var stream = Files.walk(directory)) {

            paths = stream
                    .sorted(Comparator.reverseOrder())
                    .toList();
        }

        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }
}