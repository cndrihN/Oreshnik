package hev.htproxy;

/**
 * JNI binding for the upstream Hev SOCKS5 tunnel Android release.
 * Keep this package/class/method contract in sync with the upstream release.
 */
public final class TProxyService {
    private TProxyService() { }

    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    public static native boolean TProxyStartService(String config_path, int fd);
    public static native boolean TProxyStopService();
    public static native boolean TProxyIsRunning();
    public static native long[] TProxyGetStats();
}
