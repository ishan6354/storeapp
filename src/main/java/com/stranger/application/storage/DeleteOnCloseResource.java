package com.stranger.application.storage;

import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

// A temporary downloaded object that cleans up its files
// when the response finishes reading the resource.
public class DeleteOnCloseResource extends FileSystemResource {

    private final Path temporaryDirectory;

    public DeleteOnCloseResource(
            Path objectFile,
            Path temporaryDirectory
    ) {
        super(objectFile);
        this.temporaryDirectory = temporaryDirectory;
    }

    @Override
    public InputStream getInputStream() throws IOException {

        // Open the assembled object file.
        InputStream input = super.getInputStream();

        // Wrap the stream so cleanup happens when the caller closes it.
        return new FilterInputStream(input) {

            @Override
            public void close() throws IOException {

                IOException failure = null;

                try {
                    super.close();
                } catch (IOException exception) {
                    failure = exception;
                }

                try {
                    deleteTemporaryDirectory();
                } catch (IOException exception) {

                    if (failure == null) {
                        failure = exception;
                    } else {
                        failure.addSuppressed(exception);
                    }
                }

                if (failure != null) {
                    throw failure;
                }
            }
        };
    }

    private void deleteTemporaryDirectory() throws IOException {

        if (!Files.exists(temporaryDirectory)) {
            return;
        }

        // Collect paths in reverse order so files are deleted
        // before their parent directories.
        List<Path> paths;

        try (Stream<Path> stream = Files.walk(temporaryDirectory)) {
            paths = stream
                    .sorted(Comparator.reverseOrder())
                    .toList();
        }

        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }
}
