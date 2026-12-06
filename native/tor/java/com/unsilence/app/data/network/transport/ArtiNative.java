package com.unsilence.app.data.network.transport;

/** Blocking JNI entry points for an app-owned Tor runtime. Invoke on background threads. */
public final class ArtiNative {
    static {
        System.loadLibrary("unsilence_tor");
    }

    private ArtiNative() {}

    public static native int create(long generation, String stateDirectory, String cacheDirectory);
    public static native int bootstrap(long generation);
    public static native int selectScopes(long generation, long contentEpoch, long walletEpoch);

    /** The caller owns the connected descriptor and holds it open until this method returns. */
    public static native int open(
            long generation, long epoch, boolean wallet, String host, int port, int fd, int timeoutMillis);

    public static native int stop(long generation);
}
