package net.skyexplorewt.rootmys22;

import org.json.JSONObject;
import java.io.*;

/** Verified LKM & Manager setup using dynamic ksu-manifest.json with offline cache fallback. */
final class KernelSetup {
    static final String RELEASE = "5.10.237-android12-9-31999025-abS901BXXSNGZD7";
    static final String MANIFEST_URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/latest/download/ksu-manifest.json";

    // Fallback defaults used only when offline or manifest is unreachable.
    static volatile String URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/download/v3.4.2-r0s/kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko";
    static volatile String SHA = "928ec7cab854ab24b752be92fba3dc1bf7ae5612e51bc72d4adce33d231ace54";
    static volatile long SIZE = 557424L;

    static final String OLD_MANAGER_PKG = "com.rifsxd.ksunext";
    static volatile String MANAGER_PKG = "net.skyexplorewt.ksunext";
    static volatile String MANAGER_URL = "https://github.com/SkyExploreWasTaken/KernelSU-Next-S22/releases/download/v3.4.2-r0s/KernelSU_Next_v3.4.2-r0s_33361-release.apk";
    static volatile String MANAGER_SHA = "d6f41b5b5bf1017bf2544922333686537d2d1eec643e1b520a95c84d506be940";
    static volatile long MANAGER_SIZE = 7511001L;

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
        return new File(persistentDir(dir), "kernelsu-latest.ko");
    }

    /**
     * Fetches ksu-manifest.json from KernelSU-Next-S22 releases/latest and updates
     * the active LKM/Manager metadata in memory. Silently keeps current defaults if offline.
     */
    static boolean refreshManifest(Log log) {
        try {
            JSONObject root = new JSONObject(Network.text(MANIFEST_URL));
            String pkg = root.optString("managerPackage", "").trim();
            if (!pkg.isEmpty()) MANAGER_PKG = pkg;

            JSONObject lkm = root.optJSONObject("lkm");
            if (lkm != null) {
                String url = Network.validate(lkm.getString("url")).toString();
                long size = lkm.getLong("size");
                String sha = lkm.getString("sha256").trim();
                if (size > 0 && sha.matches("[a-fA-F0-9]{64}")) {
                    URL = url;
                    SIZE = size;
                    SHA = sha;
                }
            }

            JSONObject mgr = root.optJSONObject("manager");
            if (mgr != null) {
                String url = Network.validate(mgr.getString("url")).toString();
                long size = mgr.getLong("size");
                String sha = mgr.getString("sha256").trim();
                if (size > 0 && sha.matches("[a-fA-F0-9]{64}")) {
                    MANAGER_URL = url;
                    MANAGER_SIZE = size;
                    MANAGER_SHA = sha;
                }
            }
            if (log != null) log.line("[KSU] Refreshed manifest (" + root.optString("tag", "latest") + ")");
            return true;
        } catch (Exception e) {
            if (log != null) log.line("[KSU] Manifest unreachable; using pinned/cached defaults");
            return false;
        }
    }

    /**
     * Refreshes manifest when online, updates the cached LKM if its SHA-256 changed,
     * and falls back to the existing cached LKM if offline. Never prefetches Manager APK.
     */
    static File ensureCachedModule(File dir, Log log) throws Exception {
        refreshManifest(log);
        File storeDir = persistentDir(dir);
        File cached = new File(storeDir, "kernelsu-latest.ko");
        File legacy = new File(storeDir, "kernelsu-v3.4.2-r0s-S901BXXSNGZD7-kdp.ko");
        if (!cached.isFile() && legacy.isFile()) {
            legacy.renameTo(cached);
        }
        if (cached.isFile()) {
            try {
                PayloadStore.verify(cached, SIZE, SHA);
                if (log != null) log.line("[KSU] Cached LKM matches latest SHA-256");
                return cached;
            } catch (Exception stale) {
                if (log != null) log.line("[KSU] Cached LKM outdated; downloading update");
            }
        }
        File tmp = new File(storeDir, "kernelsu.ko.part");
        try {
            Network.download(URL, tmp, null);
            PayloadStore.verify(tmp, SIZE, SHA);
            PayloadStore.replace(tmp, cached);
            if (log != null) log.line("[KSU] Downloaded and cached LKM from release");
            return cached;
        } catch (Exception netErr) {
            tmp.delete();
            if (cached.isFile() && cached.length() > 0) {
                if (log != null) log.line("[KSU] Offline; keeping existing cached LKM");
                return cached;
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

    static boolean isOldManagerInstalled(android.content.pm.PackageManager pm) {
        if (OLD_MANAGER_PKG.equals(MANAGER_PKG)) return false;
        try {
            pm.getPackageInfo(OLD_MANAGER_PKG, 0);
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
                String activeSha = PayloadStore.hash(module);
                String staged = DEVICE_MODULE + ".s22-stage";
                if (transport instanceof Shell.Su)
                    transport.run("set -e; cp " + Shell.quote(module.getAbsolutePath()) + " " + Shell.quote(staged)
                            + "; chmod 644 " + Shell.quote(staged), scratch);
                else transport.writeFile(module, staged, "644");
                transport.run("set -e; actual=$(sha256sum " + Shell.quote(staged) + "); [ \"${actual%% *}\" = '"
                        + activeSha + "' ]; mv -f " + Shell.quote(staged) + " " + Shell.quote(DEVICE_MODULE), scratch);
                if (probe() == KernelSuController.Presence.PRESENT)
                    return new CommandResult(0, "", "", false, null);
                String command = "insmod " + Shell.quote(DEVICE_MODULE);
                if (helper != null && !helper.isEmpty()) command = Shell.quote(helper) + " -c " + Shell.quote(command);
                log.line("[KSU] Running insmod via " + (helper == null ? transport.name() : "root helper"));
                CommandResult r = transport.execute(command, scratch, 30000);
                log.line("[KSU] " + r.diagnostic());
                if (!r.succeeded() || probe() != KernelSuController.Presence.PRESENT) {
                    String dmesgCmd = "dmesg 2>/dev/null | tail -n 30";
                    if (helper != null && !helper.isEmpty()) dmesgCmd = Shell.quote(helper) + " -c " + Shell.quote(dmesgCmd);
                    CommandResult d = transport.execute(dmesgCmd, scratch, 5000);
                    if (!d.stdout.isEmpty()) {
                        log.line("[DMESG]\n" + d.stdout);
                        String extraStderr = (r.stderr == null || r.stderr.isEmpty() ? "" : r.stderr + "\n")
                                + "--- dmesg (last 30 lines) ---\n" + d.stdout;
                        return new CommandResult(r.exitCode, r.stdout, extraStderr, r.timedOut, null);
                    }
                }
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
