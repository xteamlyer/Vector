package org.matrix.vector.daemon.data;

import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.XmlResourceParser;
import org.xmlpull.v1.XmlPullParser;

/** Minimal system_server bootstrap metadata until PackageManager supplies the full record. */
public final class BootstrapManifest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";

    private BootstrapManifest() {}

    public static ApplicationInfo read(String path, String expected) throws Exception {
        try (AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance()) {
            int cookie = (Integer) AssetManager.class.getMethod("addAssetPath", String.class)
                    .invoke(assets, path);
            if (cookie == 0) throw new IllegalArgumentException("Cannot open " + path);
            try (XmlResourceParser xml = assets.openXmlResourceParser(cookie, "AndroidManifest.xml")) {
                ApplicationInfo info = new ApplicationInfo();
                info.minSdkVersion = 1;
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.getEventType() != XmlPullParser.START_TAG) continue;
                    if (xml.getDepth() == 1) {
                        if (!"manifest".equals(xml.getName())
                                || !expected.equals(xml.getAttributeValue(null, "package"))) {
                            throw new IllegalArgumentException("Unexpected manifest in " + path);
                        }
                        info.packageName = expected;
                    } else if (xml.getDepth() == 2 && "uses-sdk".equals(xml.getName())) {
                        info.minSdkVersion = xml.getAttributeIntValue(ANDROID, "minSdkVersion", 1);
                        info.targetSdkVersion = xml.getAttributeIntValue(
                                ANDROID, "targetSdkVersion", info.minSdkVersion);
                    }
                }
                if (info.packageName == null) throw new IllegalArgumentException("Missing manifest");
                if (info.targetSdkVersion == 0) info.targetSdkVersion = info.minSdkVersion;
                info.sourceDir = info.publicSourceDir = path;
                return info;
            }
        }
    }
}
