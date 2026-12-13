package io.github.nyzeep.orchestella.runtime.network.download;

import java.io.IOException;

/** The publisher's pinned URL answered 404 or 410 and no configured mirror supplied the file. */
public final class PublishedArtifactUnavailableException extends IOException {
    private static final long serialVersionUID = 1L;

    public PublishedArtifactUnavailableException(String fileName, Throwable cause) {
        super("Publisher does not serve pinned artifact " + fileName, cause);
    }
}
