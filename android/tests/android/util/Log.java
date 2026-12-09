package android.util;

/**
 * Test stand-in for the platform logger, so classes that only log (GameVfs) compile in the
 * host tests, which have no `android.jar`. Compiled into the tests' own class directory.
 */
public final class Log {
    private Log() {
    }

    public static int w(String tag, String message, Throwable error) {
        return 0;
    }
}
