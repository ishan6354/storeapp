package com.stranger.application.storage;

import org.springframework.core.io.FileSystemResource;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

/**
 * A reconstructed download that cleans up its temporary directory
 * when either the input stream closes or the HTTP request completes.
 */
public class DeleteOnCloseResource
        extends FileSystemResource
        implements RequestCompletionCleanup {

    private final Path temporaryDirectory;

    private final TemporaryDirectoryLease directoryLease;

    private boolean cleaned;

    public DeleteOnCloseResource(
            Path objectFile,
            Path temporaryDirectory,
            TemporaryDirectoryLease directoryLease
    ) {

        super(objectFile);

        this.temporaryDirectory = temporaryDirectory;
        this.directoryLease = directoryLease;
    }

    /**
     * Retained for compatibility with existing callers and tests.
     */
    public DeleteOnCloseResource(
            Path objectFile,
            Path temporaryDirectory
    ) {

        this(objectFile, temporaryDirectory, null);
    }

    @Override
    public InputStream getInputStream() throws IOException {

        InputStream input = super.getInputStream();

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
                    cleanup();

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

    /**
     * Idempotently removes the temporary directory and releases
     * its cross-coordinator filesystem lease.
     */
    @Override
    public synchronized void cleanup() throws IOException {

        if (cleaned) {
            return;
        }

        IOException failure = null;

        try {

            TemporaryDirectoryCleanup.deleteRecursively(
                    temporaryDirectory
            );

        } catch (IOException exception) {
            failure = exception;
        }

        if (directoryLease != null) {

            try {
                directoryLease.close();

            } catch (IOException exception) {

                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }

        if (failure == null) {
            cleaned = true;
        }

        if (failure != null) {
            throw failure;
        }
    }
}