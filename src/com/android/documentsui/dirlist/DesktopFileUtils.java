/*
 * Copyright (C) 2015 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.documentsui.dirlist;

import static com.android.documentsui.base.SharedMinimal.DEBUG;
import static com.android.documentsui.util.FlagUtils.isDesktopFileHandlingFlagEnabled;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import com.android.documentsui.base.DocumentInfo;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Renders well-known Linux {@code .desktop} files the same way a desktop launcher does:
 *
 * <ul>
 *   <li>The item label becomes the file's {@code Name} (preferring a localized variant such as
 *       {@code Name[zh_CN]} that matches the current locale).
 *   <li>The item icon (thumbnail) is the image declared by the {@code Icon} key.
 * </ul>
 *
 * <p>Both the parsed entry and the decoded icon are cached per process so that repeated binds
 * during scrolling stay cheap.
 */
public final class DesktopFileUtils {
    private static final String TAG = "DesktopFileUtils";
    private static final String SECTION_DESKTOP_ENTRY = "Desktop Entry";
    private static final String KEY_NAME = "Name";
    private static final String KEY_ICON = "Icon";

    private static final int MAX_ENTRY_CACHE_SIZE = 128;
    private static final int MAX_BITMAP_CACHE_SIZE = 96;

    /** Parsed metadata of a single {@code .desktop} file. */
    public static final class Entry {
        @Nullable public final String name;
        @Nullable public final String iconValue;

        Entry(@Nullable String name, @Nullable String iconValue) {
            this.name = name;
            this.iconValue = iconValue;
        }
    }

    /** Cache entry: the parsed {@link Entry} plus the last-modified stamp used for invalidation. */
    private static final class CacheItem {
        final long lastModified;
        final Entry entry;

        CacheItem(long lastModified, Entry entry) {
            this.lastModified = lastModified;
            this.entry = entry;
        }
    }

    // documentId (a file path) -> CacheItem. LRU eviction, oldest-first on overflow.
    private static final Map<String, CacheItem> sEntryCache =
            new LinkedHashMap<String, CacheItem>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheItem> eldest) {
                    return size() > MAX_ENTRY_CACHE_SIZE;
                }
            };

    // "iconPath@sizeHint" -> decoded bitmap. LRU eviction.
    private static final Map<String, Bitmap> sBitmapCache =
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
                    return size() > MAX_BITMAP_CACHE_SIZE;
                }
            };

    private DesktopFileUtils() {}

    /**
     * Returns {@code true} if {@code doc} looks like a {@code .desktop} launcher file.
     */
    public static boolean isDesktopFile(DocumentInfo doc) {
        if (!isDesktopFileHandlingFlagEnabled() || doc == null || doc.isDirectory()) {
            return false;
        }
        return isDesktopFileName(doc.documentId);
    }

    /**
     * Returns {@code true} if {@code documentId} (a file path) points to a {@code .desktop} file.
     *
     * <p>Used from {@link IconHelper} where only the raw document id is available.
     */
    public static boolean isDesktopFileName(@Nullable String documentId) {
        if (TextUtils.isEmpty(documentId)) {
            return false;
        }
        String lower = documentId.toLowerCase(Locale.US);
        // Do not treat hidden files (".foo.desktop") as launcher entries.
        if (lower.contains("/.") || lower.startsWith(".")) {
            return false;
        }
        return lower.endsWith(".desktop");
    }

    /**
     * Returns the label that should be shown for this file: the localized name declared inside the
     * {@code .desktop} file, or {@code null} when the file isn't a usable desktop entry.
     */
    @Nullable
    public static String getDisplayName(Context context, DocumentInfo doc) {
        Entry entry = getEntry(context, doc);
        return entry != null ? entry.name : null;
    }

    /**
     * Loads the launcher icon declared by this file's {@code Icon} key, decoded/upsampled to at
     * most {@code sizeHint} pixels. Returns {@code null} when the file isn't a desktop entry or its
     * icon cannot be resolved.
     */
    @Nullable
    public static Bitmap loadIcon(Context context, DocumentInfo doc, int sizeHint) {
        if (!isDesktopFile(doc)) {
            return null;
        }
        Entry entry = getEntry(context, doc);
        if (entry == null || TextUtils.isEmpty(entry.iconValue)) {
            return null;
        }
        String iconValue = entry.iconValue.trim();
        if (TextUtils.isEmpty(iconValue) || "none".equalsIgnoreCase(iconValue)) {
            return null;
        }
        String iconPath = resolveIconPath(doc, iconValue);
        if (iconPath == null) {
            return null;
        }

        String cacheKey = iconPath + "@" + sizeHint;
        Bitmap cached = sBitmapCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        Bitmap bitmap = decodeSampledBitmap(iconPath, sizeHint);
        if (bitmap != null) {
            sBitmapCache.put(cacheKey, bitmap);
        } else if (DEBUG) {
            Log.w(TAG, "Failed to decode launcher icon: " + iconPath);
        }
        return bitmap;
    }

    /**
     * Returns the cached (or freshly parsed) desktop entry honoring file modification time, or
     * {@code null} if {@code doc} is not a desktop entry.
     */
    @Nullable
    private static Entry getEntry(Context context, DocumentInfo doc) {
        if (!isDesktopFile(doc) || doc.derivedUri == null) {
            return null;
        }
        final String documentId = doc.documentId;
        CacheItem cached = sEntryCache.get(documentId);
        if (cached != null && cached.lastModified == doc.lastModified) {
            return cached.entry;
        }

        Entry entry = parseEntry(context, doc);
        if (entry != null) {
            sEntryCache.put(documentId, new CacheItem(doc.lastModified, entry));
        }
        return entry;
    }

    @Nullable
    private static Entry parseEntry(Context context, DocumentInfo doc) {
        String name = null;
        String icon = null;
        try (InputStream in = context.getContentResolver().openInputStream(doc.derivedUri)) {
            if (in == null) {
                return null;
            }
            Map<String, Map<String, String>> ini = parseIni(in);
            Map<String, String> section = ini.get(SECTION_DESKTOP_ENTRY);
            if (section == null) {
                return null;
            }
            name = pickName(section, context);
            icon = section.get(KEY_ICON);
        } catch (IOException | SecurityException e) {
            if (DEBUG) {
                Log.w(TAG, "Failed to read desktop entry: " + doc.derivedUri, e);
            }
        }
        if (name == null && icon == null) {
            return null;
        }
        return new Entry(name, icon);
    }

    /** Parses a simple {@code .desktop} (INI-like) file into sections of key/value pairs. */
    private static Map<String, Map<String, String>> parseIni(InputStream inputStream)
            throws IOException {
        Map<String, Map<String, String>> ini = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String currentSection = null;
            Map<String, String> currentMap = null;
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                    continue; // Skip blank lines and comments.
                }
                if (line.startsWith("[") && line.endsWith("]")) {
                    currentSection = line.substring(1, line.length() - 1);
                    currentMap = new HashMap<>();
                    ini.put(currentSection, currentMap);
                    continue;
                }
                int equalsIndex = line.indexOf('=');
                if (equalsIndex > 0 && currentMap != null) {
                    String key = line.substring(0, equalsIndex).trim();
                    String value = line.substring(equalsIndex + 1).trim();
                    currentMap.put(key, value);
                }
            }
        }
        return ini;
    }

    /**
     * Picks the most appropriate display name: a localized {@code Name[<locale>]} matching the
     * current configuration first, then the generic {@code Name}.
     */
    @Nullable
    private static String pickName(Map<String, String> section, Context context) {
        Configuration config = context.getResources().getConfiguration();
        Locale locale = config.locale != null ? config.locale : Locale.getDefault();
        String language = locale.getLanguage();   // e.g. "zh"
        String country = locale.getCountry();     // e.g. "CN"
        if (!TextUtils.isEmpty(country)) {
            String exact = section.get(KEY_NAME + "[" + language + "_" + country + "]");
            if (!TextUtils.isEmpty(exact)) {
                return exact;
            }
        }
        if (!TextUtils.isEmpty(language)) {
            String lang = section.get(KEY_NAME + "[" + language + "]");
            if (!TextUtils.isEmpty(lang)) {
                return lang;
            }
        }
        String plain = section.get(KEY_NAME);
        return TextUtils.isEmpty(plain) ? null : plain;
    }

    /**
     * Resolves the {@code Icon} value (an absolute path, a path relative to the desktop file, or a
     * bare icon name) to an absolute image path in this process' filesystem, or {@code null}.
     *
     * <p>Desktop entries written by the launcher carry host-style paths such as
     * {@code /home/<user>/.local/share/icons/<app>.png}, but host files are only reachable from
     * this process under the {@code /volumes/<uuid>/} mount. So on top of the direct lookup we
     * also try translating host paths into that namespace.
     */
    @Nullable
    private static String resolveIconPath(DocumentInfo doc, String iconValue) {
        if (iconValue.indexOf('/') >= 0) {
            // Container-namespace absolute path, e.g. /volumes/<uuid>/..../icon.png.
            File file = new File(iconValue);
            if (file.isFile()) {
                return file.getAbsolutePath();
            }
            // A path relative to the folder that contains the desktop file.
            File parent = parentOf(doc);
            if (parent != null) {
                File relative = new File(parent, iconValue);
                if (relative.isFile()) {
                    return relative.getAbsolutePath();
                }
            }
            // Host-style absolute path: prepend the volume on which this desktop file lives.
            if (iconValue.startsWith("/")) {
                String volumePrefix = volumePrefixOf(doc);
                if (volumePrefix != null) {
                    File translated = new File(volumePrefix, iconValue.substring(1));
                    if (translated.isFile()) {
                        return translated.getAbsolutePath();
                    }
                }
                // Fall back to the Linux root volume (covers e.g. sdcard Desktop files that
                // reference icons living on the Linux home volume).
                String rootPrefix = rootVolumePrefix();
                if (rootPrefix != null && !rootPrefix.equals(volumePrefix)) {
                    File translated = new File(rootPrefix, iconValue.substring(1));
                    if (translated.isFile()) {
                        return translated.getAbsolutePath();
                    }
                }
            }
            // The directory written into Icon= may not exist verbatim in this process' namespace
            // (e.g. a home-dir segment mismatch). As a last resort, look the file's basename up in
            // the same icon directories as a bare icon name.
            String resolved = searchIconDirs(collectIconDirs(doc), new File(iconValue).getName());
            if (resolved != null) {
                return resolved;
            }
            return null;
        }

        // A bare icon name: look it up in a few common icon directories.
        return searchIconDirs(collectIconDirs(doc), iconValue);
    }

    /**
     * Collects the icon directories worth searching for a given desktop document: the folder
     * containing the file itself, its {@code icons}/{@code .icons} subfolders, the
     * {@code ~/.local/share/icons} style directories a few levels up (which land in the user's
     * home where the launcher stores its icons), and the well-known system icon locations on each
     * relevant volume.
     */
    private static List<File> collectIconDirs(DocumentInfo doc) {
        List<File> dirs = new ArrayList<>();
        File parent = parentOf(doc);
        if (parent != null) {
            dirs.add(parent);
            dirs.add(new File(parent, "icons"));
            dirs.add(new File(parent, ".icons"));
            // Climb a couple of levels to reach ~/.local/share/icons and similar.
            File cur = parent;
            for (int i = 0; i < 3 && cur != null; i++) {
                try {
                    dirs.add(new File(cur, ".local/share/icons"));
                    dirs.add(new File(cur, "share/icons"));
                } catch (Exception ignore) {
                }
                cur = cur.getParentFile();
            }
        }
        // Volume-prefixed system icon locations (host /usr/share/... is mounted under /volumes/).
        addSystemIconDirs(dirs, volumePrefixOf(doc));
        addSystemIconDirs(dirs, rootVolumePrefix());
        return dirs;
    }

    @Nullable
    private static String searchIconDirs(List<File> dirs, String iconName) {
        String[] extensions = {"", ".png", ".svg", ".xpm", ".jpg", ".jpeg", ".webp", ".gif"};
        // The launcher's desktop shows the rounded-corner "<pkg>_fde.png" copy (see Launcher3's
        // pngToBitmap), so prefer it when present to match the desktop look exactly.
        String fdeName = iconName.endsWith(".png")
                ? iconName.substring(0, iconName.length() - 4) + "_fde.png" : null;
        if (fdeName != null) {
            for (File dir : dirs) {
                File candidate = new File(dir, fdeName);
                if (candidate.isFile()) {
                    return candidate.getAbsolutePath();
                }
            }
        }
        for (File dir : dirs) {
            for (String extension : extensions) {
                File candidate = new File(dir, iconName + extension);
                if (candidate.isFile()) {
                    return candidate.getAbsolutePath();
                }
            }
        }
        return null;
    }

    /**
     * Adds the well-known system icon directories rooted at {@code base} (may be {@code null}).
     * {@code base} is a volume mount such as {@code /volumes/<uuid>}, otherwise everything the
     * host keeps directly under {@code /usr/share} won't be reachable.
     */
    private static void addSystemIconDirs(List<File> dirs, @Nullable String base) {
        if (base == null) {
            return;
        }
        dirs.add(new File(base, "usr/share/pixmaps"));
        dirs.add(new File(base, "usr/local/share/pixmaps"));
        dirs.add(new File(base, "usr/share/icons"));
        // Hicolor (and a few common themes'), per-pixel-size apps directories.
        String[] sizes = {
            "16x16", "22x22", "24x24", "32x32", "48x48", "64x64",
            "96x96", "128x128", "256x256", "512x512", "scalable"
        };
        for (String size : sizes) {
            dirs.add(new File(base, "usr/share/icons/hicolor/" + size + "/apps"));
            dirs.add(new File(base, "usr/share/icons/Adwaita/" + size + "/apps"));
        }
    }

    /**
     * The container mount prefix of the volume on which {@code doc} lives, e.g.
     * {@code /volumes/<uuid>}, or {@code null} when the document id doesn't map to a volume.
     */
    @Nullable
    private static String volumePrefixOf(DocumentInfo doc) {
        if (doc == null || doc.documentId == null) {
            return null;
        }
        return volumePrefix(doc.documentId);
    }

    @Nullable
    private static String volumePrefix(String documentId) {
        final String marker = "/volumes/";
        if (documentId.startsWith(marker)) {
            int end = documentId.indexOf('/', marker.length());
            if (end > 0) {
                return documentId.substring(0, end);
            }
        }
        return null;
    }

    /** Mount prefix of the Linux root volume (host {@code /}), or {@code null}. */
    @Nullable
    private static String rootVolumePrefix() {
        try {
            String uuid = com.android.documentsui.provider.FileUtils.getLinuxUUID();
            if (!TextUtils.isEmpty(uuid)) {
                return "/volumes/" + uuid;
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    @Nullable
    private static File parentOf(DocumentInfo doc) {
        if (doc == null || doc.documentId == null) {
            return null;
        }
        File parent = new File(doc.documentId).getParentFile();
        return parent != null && parent.isDirectory() ? parent : null;
    }

    /** Decodes an image file, sampling it down so its largest edge is near {@code sizeHint}. */
    @Nullable
    private static Bitmap decodeSampledBitmap(String path, int sizeHint) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null; // Not a decodable (raster) image, e.g. an SVG.
        }
        int sampleSize = 1;
        while (bounds.outWidth / (sampleSize * 2) >= sizeHint
                && bounds.outHeight / (sampleSize * 2) >= sizeHint) {
            sampleSize *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize;
        return BitmapFactory.decodeFile(path, options);
    }
}
