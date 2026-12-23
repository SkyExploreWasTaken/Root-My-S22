package net.skyexplorewt.rootmys22;

import java.io.*;

/** Verified LKM setup with persistent offline cache and helper-first loading. */
final class KernelSetup {
    static final String RELEASE = "5.10.237-android12-9-31999025-abS901BXXSNGZD7";
    static final String URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/download/v3.4.2-r0s/kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko";
    static final String SHA = "928ec7cab854ab24b752be92fba3dc1bf7ae5612e51bc72d4adce33d231ace54";
    static final long SIZE = 557424L;
    static final String MANAGER_PKG = "net.skyexplorewt.ksunext";
    static final String MANAGER_URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/download/v3.4.2-r0s/KernelSU_Next_v3.4.2-r0s-arm64-release.apk";
    static final String MANAGER_SHA = "ee680d107c2a68704e32e5a2565b2ab12685a7594e08c431158e0f099072c3cf";
    static final long MANAGER_SIZE = 7511001L;
    static final String DEVICE_MODULE = "/data/local/tmp/kernelsu.ko";
    static final String PROBE = "if [ -d /sys/module/kernelsu ]; then echo S22_KSU_PRESENT; "
            + "elif [ -r /proc/modules ]; then "
            + "if grep -q '^kernelsu ' /proc/modules; then echo S22_KSU_PRESENT; else echo S22_KSU_ABSENT; fi; "
            + "elif [ -r /sys/module ]; then echo S22_KSU_ABSENT; else echo S22_KSU_UNKNOWN; fi";
    interface Log { void line(String line); }

    private static File persistentDir(File dir) {
        if (dir != null && "cache".equals(dir.getName()) && dir.getParentFile() != null) {
            File files = new File(dir.getParentFile(), "files");
            if (files.isDirectory() || files.mkdirs()) return files;
        }
        return dir;
    }

    static File cachedModule(File dir) {
        return new File(persistentDir(dir), "kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko");
    }

    /**
     * Uses the verified persistent cached LKM immediately if already present and matching SIZE + SHA
     * (100% offline-capable), or downloads and atomically caches it when missing/outdated.
     * Does NOT prefetch the Manager APK.
     */
    static File ensureCachedModule(File dir, Log log) throws Exception {
        File storeDir = persistentDir(dir);
        File cached = new File(storeDir, "kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko");
        if (cached.isFile()) {
            try {
                PayloadStore.verify(cached, SIZE, SHA);
                if (log != null) log.line("[KSU] Using verified cached LKM");
                return cached;
            } catch (Exception stale) {
                cached.delete();
            }
        }
        File tmp = new File(storeDir, "kernelsu.ko.part");
        try {
            Network.download(URL, tmp, null);
            PayloadStore.verify(tmp, SIZE, SHA);
            PayloadStore.replace(tmp, cached);
            if (log != null) log.line("[KSU] Downloaded and cached LKM from release");
            return cached;
        } finally {
            tmp.delete();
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
                PayloadStore.verify(module, SIZE, SHA);
                String staged = DEVICE_MODULE + ".s22-stage";
                if (transport instanceof Shell.Su)
                    transport.run("set -e; cp " + Shell.quote(module.getAbsolutePath()) + " " + Shell.quote(staged)
                            + "; chmod 644 " + Shell.quote(staged), scratch);
                else transport.writeFile(module, staged, "644");
                transport.run("set -e; actual=$(sha256sum " + Shell.quote(staged) + "); [ \"${actual%% *}\" = '"
                        + SHA + "' ]; mv -f " + Shell.quote(staged) + " " + Shell.quote(DEVICE_MODULE), scratch);
                if (probe() == KernelSuController.Presence.PRESENT)
                    return new CommandResult(0, "", "", false, null);
                String command = "insmod " + Shell.quote(DEVICE_MODULE);
                if (helper != null && !helper.isEmpty()) command = Shell.quote(helper) + " -c " + Shell.quote(command);
                log.line("[KSU] Running insmod via " + (helper == null ? transport.name() : "root helper"));
                CommandResult r = transport.execute(command, scratch, 30000);
                log.line("[KSU] " + r.diagnostic());
                if (r.stdout.isEmpty()) log.line("[KSU] Empty stdout is normal; verifying module state");
                return r;
            }
        });
    }
    static String load(String model, Shell.Transport transport, File scratch, String helper) throws Exception {
        KernelSuController.Result result = loadVerified(model, transport, scratch, helper, line -> { });
        if (!result.loaded()) throw new IOException(result.message());
        return result.message();
    }
}
