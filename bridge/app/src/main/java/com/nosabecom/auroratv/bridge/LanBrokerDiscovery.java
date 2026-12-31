package com.nosabecom.auroratv.bridge;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fallback LAN broker discovery via Android's built-in {@link NsdManager}.
 *
 * Home Assistant runs alongside Mosquitto on the same host and broadcasts
 * {@code _home-assistant._tcp.} over LAN mDNS. If all configured static broker hosts fail
 * (for example, the broker host received a new DHCP lease while Tailscale is unavailable),
 * this lookup recovers the broker's current LAN IPv4 address automatically.
 */
final class LanBrokerDiscovery {

    private static final String TAG = "AuroraBridgeNsd";
    private static final String SERVICE_TYPE = "_home-assistant._tcp.";

    private LanBrokerDiscovery() {
    }

    static String discoverHomeAssistantHost(Context context, long timeoutMs) {
        if (context == null || timeoutMs <= 0L) {
            return null;
        }
        NsdManager nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsdManager == null) {
            return null;
        }

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> discoveredIp = new AtomicReference<>(null);
        AtomicBoolean resolveStarted = new AtomicBoolean(false);
        AtomicBoolean discoveryStarted = new AtomicBoolean(false);

        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "NSD start failed: code=" + errorCode);
                latch.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                // Ignored; teardown path.
            }

            @Override
            public void onDiscoveryStarted(String serviceType) {
                discoveryStarted.set(true);
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                // Ignored.
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null || !resolveStarted.compareAndSet(false, true)) {
                    return;
                }
                resolveServiceCompat(nsdManager, serviceInfo, discoveredIp, latch);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                // Ignored.
            }
        };

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            Log.w(TAG, "NSD discovery error", e);
        } finally {
            if (discoveryStarted.get()) {
                try {
                    nsdManager.stopServiceDiscovery(listener);
                } catch (RuntimeException ignored) {
                }
            }
        }
        return discoveredIp.get();
    }

    @SuppressWarnings("deprecation")
    private static void resolveServiceCompat(
            NsdManager nsdManager,
            NsdServiceInfo serviceInfo,
            AtomicReference<String> discoveredIp,
            CountDownLatch latch) {
        try {
            nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    Log.w(TAG, "NSD resolve failed: code=" + errorCode);
                    latch.countDown();
                }

                @Override
                public void onServiceResolved(NsdServiceInfo info) {
                    InetAddress host = info != null ? info.getHost() : null;
                    if (host instanceof Inet4Address
                            && !host.isLoopbackAddress()
                            && !host.isLinkLocalAddress()) {
                        String ip = host.getHostAddress();
                        if (ip != null && !ip.isEmpty()) {
                            Log.i(TAG, "Discovered LAN broker host via mDNS: " + ip);
                            discoveredIp.compareAndSet(null, ip);
                        }
                    }
                    latch.countDown();
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "NSD resolve threw", e);
            latch.countDown();
        }
    }
}
