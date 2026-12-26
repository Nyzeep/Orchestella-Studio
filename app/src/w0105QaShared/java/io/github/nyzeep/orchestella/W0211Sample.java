package io.github.nyzeep.orchestella;

final class W0211Sample {
    interface Check {
        void run() throws Exception;
    }

    static void run(Check check, AutoCloseable shutdown) throws Exception {
        // Keep the guest failure primary if the verified UI stop also fails.
        try (shutdown) {
            check.run();
        }
    }
}
