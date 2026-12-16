package org.matrix.vector.daemon.data;

import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.XmlResourceParser;
import org.xmlpull.v1.XmlPullParser;

/** Minimal system_server bootstrap metadata until PackageManager supplies the full record. */
public final class BootstrapManifest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";

    private BootstrapManifest() {}

    /** Reads through the global namespace when possible, exposing the APK's normal path to clients. */
    public static ApplicationInfo readWithFallback(
            String primaryPath, String apkPath, String expected)
            throws Exception {
        ApplicationInfo info;
        try {
            info = read(primaryPath, expected);
        } catch (Exception primaryFailure) {
            if (primaryPath.equals(apkPath)) throw primaryFailure;
            try {
                info = read(apkPath, expected);
            } catch (Exception localFailure) {
                primaryFailure.addSuppressed(localFailure);
                throw primaryFailure;
            }
        }
        info.sourceDir = info.publicSourceDir = apkPath;
        return info;
    }

    public static ApplicationInfo read(String path, String expected) throws Exception {
        try (AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance()) {
            int cookie = (Integer) AssetManager.class.getMethod("addAssetPath", String.class)
                    .invoke(assets, path);
            if (cookie == 0) throw new IllegalArgumentException("Cannot open " + path);
            try (XmlResourceParser xml = assets.openXmlResourceParser(cookie, "AndroidManifest.xml")) {
                int event;
                do {
                    event = xml.next();
                } while (event != XmlPullParser.START_TAG && event != XmlPullParser.END_DOCUMENT);
                if (event != XmlPullParser.START_TAG
                        || xml.getDepth() != 1
                        || !"manifest".equals(xml.getName())
                        || !expected.equals(xml.getAttributeValue(null, "package"))) {
                    throw new IllegalArgumentException("Unexpected manifest for " + expected + " in " + path);
                }
                ApplicationInfo info = new ApplicationInfo();
                info.packageName = expected;
                info.minSdkVersion = info.targetSdkVersion = 1;
                for (event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
                    if (event == XmlPullParser.START_TAG
                            && xml.getDepth() == 2
                            && "uses-sdk".equals(xml.getName())) {
                        info.minSdkVersion =
                                Math.max(1, xml.getAttributeIntValue(ANDROID, "minSdkVersion", 1));
                        int target =
                                xml.getAttributeIntValue(ANDROID, "targetSdkVersion", info.minSdkVersion);
                        info.targetSdkVersion = target > 0 ? target : info.minSdkVersion;
                    }
                }
                info.sourceDir = info.publicSourceDir = path;
                return info;
            }
        }
    }
}
