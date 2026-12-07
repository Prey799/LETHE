package app.lethe.android;

import hev.htproxy.TProxyService;

/** HEV owns its worker thread; the caller retains ownership of the TUN fd. */
public final class TunnelBridge {
    private TunnelBridge() { }

    public static boolean start(String configPath, int tunFd) {
        if (configPath == null || configPath.isEmpty() || tunFd < 0) {
            throw new IllegalArgumentException("Не удалось открыть VPN-интерфейс.");
        }
        return TProxyService.TProxyStartService(configPath, tunFd);
    }

    /** Waits for the native worker to stop. Call off the Android main thread. */
    public static void stop() {
        TProxyService.TProxyStopService();
    }

    public static boolean isRunning() {
        return TProxyService.TProxyIsRunning();
    }

    /** txPackets, txBytes, rxPackets, rxBytes; counts are reset each tunnel run. */
    public static long[] stats() {
        return TProxyService.TProxyGetStats();
    }
}
