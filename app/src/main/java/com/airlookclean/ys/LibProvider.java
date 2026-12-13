package com.airlookclean.ys;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 取流库的来源：本机已经装着的那个 App 的 APK 里就有一份 libmlcamera-2.5.so，
 * 直接在运行时从它的 sourceDir 里解出来，不用用户手动找文件。
 *
 * 只在用户自己的设备上、用用户自己已经安装的包，不下载、不分发。
 */
public final class LibProvider {

    public static final String LIB_NAME = "libmlcamera-2.5.so";

    /** 目标 App 的包名（本机已安装的那一份）。 */
    private static final String[] CANDIDATE_PKGS = {"com.air.airlook"};

    private LibProvider() {
    }

    public static File targetFile(Context c) {
        return new File(c.getFilesDir(), LIB_NAME);
    }

    /** 已安装包的所有 APK 分片（base + split，so 有时在 split_config.<abi>.apk 里）。 */
    public static java.util.List<File> installedArtifacts(Context c) {
        java.util.List<File> out = new java.util.ArrayList<>();
        PackageManager pm = c.getPackageManager();
        for (String pkg : CANDIDATE_PKGS) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                if (ai == null) continue;
                addReadable(out, ai.sourceDir);
                addReadable(out, ai.publicSourceDir);
                if (ai.splitSourceDirs != null) {
                    for (String p : ai.splitSourceDirs) addReadable(out, p);
                }
                if (ai.splitPublicSourceDirs != null) {
                    for (String p : ai.splitPublicSourceDirs) addReadable(out, p);
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static void addReadable(java.util.List<File> out, String path) {
        if (path == null) return;
        File f = new File(path);
        if (!f.exists() || !f.canRead()) return;
        for (File e : out) if (e.getAbsolutePath().equals(f.getAbsolutePath())) return;
        out.add(f);
    }

    /** 从任意 APK/zip 里挑一个跟当前 ABI 匹配的 so 解出来。 */
    public static boolean extractFromZip(File archive, File out) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(archive);
            ZipEntry entry = null;
            if (Build.SUPPORTED_ABIS != null) {
                for (String abi : Build.SUPPORTED_ABIS) {
                    ZipEntry e = zip.getEntry("lib/" + abi + "/" + LIB_NAME);
                    if (e != null) {
                        entry = e;
                        break;
                    }
                }
            }
            if (entry == null) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.getName().endsWith("/" + LIB_NAME)) {
                        entry = e;
                        break;
                    }
                }
            }
            if (entry == null) return false;

            out.getParentFile().mkdirs();
            InputStream in = zip.getInputStream(entry);
            FileOutputStream os = new FileOutputStream(out);
            byte[] buf = new byte[64 * 1024];
            int n;
            try {
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            } finally {
                try { os.close(); } catch (IOException ignored) {}
                try { in.close(); } catch (IOException ignored) {}
            }
            return out.length() > 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (zip != null) try { zip.close(); } catch (IOException ignored) {}
        }
    }

    /** 第一次启动时自动从本机已安装的目标 App 里提取，返回提取到的文件，失败返回 null。 */
    public static File autoExtractFromInstalledApp(Context c) {
        File out = targetFile(c);
        if (out.exists() && out.length() > 0) return out;
        for (File apk : installedArtifacts(c)) {
            if (extractFromZip(apk, out)) return out;
        }
        return null;
    }
}
