package com.skyexplore.rootmys22;

import java.io.*;

/** Exact v5.0 module, helper-first loading; explicit post-condition verification. */
final class KernelSetup {
    static final String RELEASE = "5.10.237-android12-9-31999025-abS901BXXSNGZD7";
    static final String URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/download/v3.4.2-r0s/kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko";
    static final String SHA = "69bbf29f88093321dfba788b6dc322e845286b97d247593dd7e5d27949f2e124";
    static final long SIZE = 754064;
    static final String MANAGER_PKG = "com.rifsxd.ksunext";
    static final String MANAGER_URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/download/v3.4.2-r0s/KernelSU_Next_v3.4.2-r0s-arm64-release.apk";
    static final String DEVICE_MODULE = "/data/local/tmp/kernelsu.ko";
    static final String PROBE = "if [ -d /sys/module/kernelsu ]; then echo S22_KSU_PRESENT; "
            + "elif [ -r /proc/modules ]; then "
            + "if grep -q '^kernelsu ' /proc/modules; then echo S22_KSU_PRESENT; else echo S22_KSU_ABSENT; fi; "
            + "elif [ -r /sys/module ]; then echo S22_KSU_ABSENT; else echo S22_KSU_UNKNOWN; fi";
    interface Log { void line(String line); }

    static File cachedModule(File cacheDir) {
        return new File(cacheDir, "kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko");
    }

    /**
     * Fetches the LKM into cacheDir if online, or falls back to the verified cached copy
     * when the network is unavailable. Does NOT prefetch the Manager APK.
     */
    static File ensureCachedModule(File cacheDir, Log log) throws IOException {
        File cached = cachedModule(cacheDir);
        File tmp = File.createTempFile("kernelsu-", ".ko.tmp", cacheDir);
        try {
            Network.download(URL, tmp, null);
            PayloadStore.verify(tmp, SIZE, SHA);
            if (!tmp.renameTo(cached)) {
                throw new IOException("Failed to move downloaded LKM into cache");
            }
            if (log != null) log.line("[KSU] Updated cached LKM from release");
            return cached;
        } catch (IOException netErr) {
            tmp.delete();
            if (cached.exists()) {
                try {
                    PayloadStore.verify(cached, SIZE, SHA);
                    if (log != null) log.line("[KSU] Network unavailable; using cached LKM");
                    return cached;
                } catch (IOException verifyErr) {
                    cached.delete();
                }
            }
            throw netErr;
        }
    }

    static boolean isManagerInstalled(android.content.pm.PackageManager pm) {
        try {
            pm.getPackageInfo(MANAGER_PKG, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static KernelSuController.Presence presence(Shell.Transport transport, File scratch) throws InterruptedException {
        CommandResult result = transport == null
                ? CommandRunner.local(new String[]{"/system/bin/sh", "-c", PROBE}, scratch, 5000)
                : transport.execute(PROBE, scratch, 5000);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (result.succeeded()) for (String line : result.stdout.split("\\n")) {
            if (line.trim().equals("S22_KSU_PRESENT")) return KernelSuController.Presence.PRESENT;
            if (line.trim().equals("S22_KSU_ABSENT")) return KernelSuController.Presence.ABSENT;
        }
        return KernelSuController.Presence.UNKNOWN;
    }
    static boolean isLoaded(Shell.Transport transport, File scratch) throws InterruptedException {
        return presence(transport, scratch) == KernelSuController.Presence.PRESENT;
    }
    static KernelSuController.Result loadVerified(String model, Shell.Transport transport, File scratch,
                                                   String helper, Log log) throws Exception {
        log.line("[KSU] Checking existing module");
        return KernelSuController.load(new KernelSuController.Operations() {
            public KernelSuController.Presence probe() throws Exception {
                KernelSuController.Presence state = presence(transport, scratch);
                if (state == KernelSuController.Presence.UNKNOWN && helper != null) {
                    CommandResult r = transport.execute(Shell.quote(helper) + " -c " + Shell.quote(PROBE), scratch, 5000);
                    if (r.succeeded() && r.stdout.trim().equals("S22_KSU_PRESENT")) state = KernelSuController.Presence.PRESENT;
                }
                log.line("[KSU] Module verification=" + state);
                return state;
            }
            public void pause() throws InterruptedException { Thread.sleep(250); }
            public CommandResult insmod() throws Exception {
                String release = transport.execute("uname -r", scratch, 5000).requireSuccess();
                if (!"SM-S901B".equals(model) || !RELEASE.equals(release))
                    throw new IOException("Unsupported KernelSU target: " + model + " / " + release);
                File module = ensureCachedModule(scratch, log);
                try {
                    PayloadStore.verify(module, SIZE, SHA);
                    String staged = DEVICE_MODULE + ".s22-stage";
                    if (transport instanceof Shell.Su)
                        transport.run("set -e; cp " + Shell.quote(module.getAbsolutePath()) + " " + Shell.quote(staged)
                                + "; chmod 644 " + Shell.quote(staged), scratch);
                    else transport.writeFile(module, staged, "644");
                    transport.run("set -e; actual=$(sha256sum " + Shell.quote(staged) + "); [ \"${actual%% *}\" = '"
                            + SHA + "' ]; mv -f " + Shell.quote(staged) + " " + Shell.quote(DEVICE_MODULE), scratch);
                    // Recheck after download/staging to avoid a concurrent duplicate load.
                    if (probe() == KernelSuController.Presence.PRESENT)
                        return new CommandResult(0, "", "", false, null);
                    String command = "insmod " + Shell.quote(DEVICE_MODULE);
                    if (helper != null && !helper.isEmpty()) command = Shell.quote(helper) + " -c " + Shell.quote(command);
                    log.line("[KSU] Running insmod via " + (helper == null ? transport.name() : "v5.0 helper"));
                    CommandResult r = transport.execute(command, scratch, 30000);
                    log.line("[KSU] " + r.diagnostic());
                    if (r.stdout.isEmpty()) log.line("[KSU] Empty stdout is normal; verifying module state");
                    return r;
                } finally { /* keep verified LKM cached for offline fallback */ }
            }
        });
    }
    static String load(String model, Shell.Transport transport, File scratch, String helper) throws Exception {
        KernelSuController.Result result = loadVerified(model, transport, scratch, helper, line -> { });
        if (!result.loaded()) throw new IOException(result.message());
        return result.message();
    }
}
