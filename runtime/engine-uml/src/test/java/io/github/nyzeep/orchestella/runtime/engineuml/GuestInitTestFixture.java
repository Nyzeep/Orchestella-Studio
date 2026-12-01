package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.io.InputStream;

final class GuestInitTestFixture {
    private GuestInitTestFixture() {
    }

    static GuestFeatureBundleExtractor.Bundle loadFeatureBundle() throws IOException {
        try (InputStream in = GuestInitTestFixture.class.getResourceAsStream("/guest_init")) {
            if (in == null) {
                throw new IOException("Missing guest_init on the test classpath");
            }
            return GuestFeatureBundleExtractor.extract(in);
        }
    }
}
