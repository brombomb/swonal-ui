package com.swonal.mcbbridge;

/**
 * Minimal logging abstraction so {@link McbBridgeCore} and {@link LocalWsServer}
 * have zero Android framework imports and run cleanly under JVM JUnit 5 tests.
 */
public interface BridgeLogger {
    void info(String message);
    void warn(String message);
    void error(String message, Throwable error);

    BridgeLogger NOOP = new BridgeLogger() {
        @Override
        public void info(String message) {}

        @Override
        public void warn(String message) {}

        @Override
        public void error(String message, Throwable error) {}
    };
}
