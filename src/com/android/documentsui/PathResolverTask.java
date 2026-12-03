/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.android.documentsui;

import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.FileUtils;
import android.os.RemoteException;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.documentsui.base.DocumentInfo;
import com.android.documentsui.base.DocumentStack;
import com.android.documentsui.base.PairedTask;
import com.android.documentsui.base.Providers;
import com.android.documentsui.base.RootInfo;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Resolves a user typed path into a {@link DocumentStack}.
 *
 * <p>The typed path is first interpreted <b>relative to the current root</b> (the first segment is
 * a direct child of the root folder), walking the children of each folder through the
 * corresponding {@link android.provider.DocumentsProvider}. Only container folders are accepted as
 * intermediate hops, the last segment may be any navigable folder. The special segment "." is
 * ignored and ".." moves one level up (bounded by the root folder).
 *
 * <p>Because folder display names are localized (for example "Pictures" is shown as "图片" on a
 * Chinese device) while the underlying names kept in the provider's document id are the English
 * on-disk names, both spellings are accepted for every segment. In addition, the well-known
 * top-level storage folders (Desktop, Documents, Download, Movies, Music, Pictures / 桌面, 文档,
 * 下载, 视频, 音乐, 图片) may be typed in either language and are resolved to their physical
 * {@code /mnt/sdcard/} folder, no matter where the user currently is. As a last resort the typed
 * path may name another storage root directly (e.g. "最近").
 *
 * <p>If any segment cannot be resolved, or the provider cannot be reached, the task completes with
 * {@code null} so the caller can show an error and keep the user's current location.
 */
public class PathResolverTask extends PairedTask<BaseActivity, String[], DocumentStack> {

    private static final String TAG = "PathResolverTask";

    /**
     * The well known physical top-level folders of the primary storage, one group per folder. Each
     * entry pairs the physical on-disk name with the aliases users may type (other spellings and
     * the localized Chinese names). {@link #FOLDER_RES_IDS} holds the UI title string of each group
     * so the current locale's spelling is accepted as well.
     */
    private static final String[][] FOLDER_ALIASES = {
        {"Desktop", "桌面"},
        {"Pictures", "图片"},
        {"Movies", "Videos", "视频"},
        {"Music", "音乐", "音频"},
        {"Documents", "文档"},
        {"Download", "Downloads", "下载"},
    };

    private static final int[] FOLDER_RES_IDS = {
        R.string.fde_desktop,
        R.string.fde_pictures,
        R.string.fde_videos,
        R.string.fde_music,
        R.string.fde_documents,
        R.string.fde_downloads,
    };

    private final RootInfo mRoot;
    private final DocumentInfo mRootDocument;
    private final PathResolvedCallback mCallback;

    public PathResolverTask(
            BaseActivity owner, RootInfo root, DocumentInfo rootDocument,
            PathResolvedCallback callback) {
        super(owner);
        mRoot = root;
        mRootDocument = rootDocument;
        mCallback = callback;
    }

    @Override
    @Nullable
    public DocumentStack run(String[]... inputs) {
        final String[] segments = inputs.length > 0 ? inputs[0] : new String[0];

        final ContentResolver resolver = mRoot.userId.getContentResolver(mOwner);
        ContentProviderClient client = null;
        try {
            client = DocumentsApplication.acquireUnstableProviderOrThrow(
                    resolver, mRoot.authority);

            // First try resolving within the current root (keeps the existing relative-path
            // behavior, including the leading root name being accepted and skipped).
            final DocumentStack inRoot = resolveWithinRoot(client, segments);
            if (inRoot != null) {
                return inRoot;
            }

            // Next, interpret the typed path as a path below the primary storage root, i.e. under
            // /mnt/sdcard/. This makes the well known physical folders (Desktop, Documents,
            // Download, Movies, Music, Pictures and their localized spellings) reachable from
            // anywhere, always showing exactly the physical folder contents.
            final DocumentStack physical = resolveOnPrimaryStorage(segments);
            if (physical != null) {
                return physical;
            }

            // Last, the typed path may name another storage root directly (e.g. "最近").
            return resolveFromRoot(segments);
        } catch (Exception e) {
            Log.e(TAG, "Failed to resolve path", e);
            return null;
        } finally {
            FileUtils.closeQuietly(client);
        }
    }

    @Override
    public void finish(@Nullable DocumentStack stack) {
        mCallback.onPathResolved(stack);
    }

    /**
     * Resolves {@code segments} relative to the current root. A leading segment that names the
     * current root itself (localized title, display name, or raw on-disk name) is skipped.
     */
    @Nullable
    private DocumentStack resolveWithinRoot(ContentProviderClient client, String[] segments)
            throws RemoteException {
        int firstSegment = 0;
        if (segments.length > 0 && mRootDocument != null) {
            final String first = segments[0];
            if (matchesName(first, mRoot.title)
                    || matchesName(first, mRootDocument.displayName)
                    || matchesName(first, rawName(mRootDocument.documentId))) {
                firstSegment = 1;
            }
        }
        return resolvePathBelow(client, mRoot, mRootDocument, segments, firstSegment);
    }

    /**
     * Resolves {@code segments}, starting at {@code startIndex}, as a path that begins just below
     * {@code rootDocument}. The resolved stack always contains the root document itself as its
     * first entry.
     */
    @Nullable
    private DocumentStack resolvePathBelow(ContentProviderClient client, RootInfo root,
            @Nullable DocumentInfo rootDocument, String[] segments, int startIndex)
            throws RemoteException {
        final List<DocumentInfo> docs = new ArrayList<>();
        if (rootDocument != null) {
            docs.add(rootDocument);
        }
        DocumentInfo current = rootDocument;
        for (int i = startIndex; i < segments.length; i++) {
            final String segment = segments[i];
            if (".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                // Move one level up, but never above the root folder.
                if (docs.size() > 1) {
                    docs.remove(docs.size() - 1);
                    current = docs.get(docs.size() - 1);
                }
                continue;
            }
            if (current == null) {
                return null;
            }
            final DocumentInfo child = findChild(client, current, segment);
            if (child == null) {
                Log.i(TAG, "Path segment not found in current folder: " + segment);
                return null;
            }
            docs.add(child);
            current = child;
        }
        return new DocumentStack(root, docs);
    }

    /**
     * Interprets the whole typed path as a path below the primary (internal) storage root, i.e.
     * relative to {@code /mnt/sdcard/}. This is how the well known physical top-level folders
     * (Desktop, Documents, Download, Movies, Music, Pictures, …) are reachable from any other
     * location, and it guarantees the target folder shows exactly the physical contents.
     */
    @Nullable
    private DocumentStack resolveOnPrimaryStorage(String[] segments) {
        if (segments == null || segments.length == 0 || mOwner == null) {
            return null;
        }
        final Collection<RootInfo> roots = mOwner.getProvidersAccess().getRootsBlocking();
        final RootInfo primary = findPrimaryStorageRoot(roots);
        if (primary == null || isSameRoot(primary, mRoot)) {
            // No primary storage, or we are already resolving below it (the in-root step already
            // covered that case and failed).
            return null;
        }

        final ContentResolver resolver = primary.userId.getContentResolver(mOwner);
        ContentProviderClient client = null;
        try {
            client = DocumentsApplication.acquireUnstableProviderOrThrow(
                    resolver, primary.authority);
            final DocumentInfo rootDoc =
                    getDocument(client, primary, primary.authority, primary.documentId);
            if (rootDoc == null) {
                return null;
            }
            return resolvePathBelow(client, primary, rootDoc, segments, 0);
        } catch (Exception e) {
            Log.e(TAG, "Failed to resolve path on primary storage", e);
            return null;
        } finally {
            FileUtils.closeQuietly(client);
        }
    }

    /** Returns the internal (primary) storage root, or {@code null} if it is not available. */
    @Nullable
    private static RootInfo findPrimaryStorageRoot(@Nullable Collection<RootInfo> roots) {
        if (roots == null) {
            return null;
        }
        for (RootInfo root : roots) {
            if (root != null
                    && Providers.AUTHORITY_STORAGE.equals(root.authority)
                    && (Providers.ROOT_ID_DEVICE.equals(root.documentId)
                            || Providers.ROOT_ID_DEVICE.equals(root.rootId))) {
                return root;
            }
        }
        return null;
    }

    private static boolean isSameRoot(@Nullable RootInfo a, @Nullable RootInfo b) {
        return a != null
                && b != null
                && a.authority != null
                && a.authority.equals(b.authority)
                && a.documentId != null
                && a.documentId.equals(b.documentId);
    }

    /**
     * Treats the first segment as the name (localized title or raw on-disk name) of a storage root
     * and resolves the remaining segments below that root.
     */
    @Nullable
    private DocumentStack resolveFromRoot(String[] segments) {
        if (segments == null || segments.length == 0 || mOwner == null) {
            return null;
        }
        final String name = segments[0];

        final Collection<RootInfo> roots = mOwner.getProvidersAccess().getRootsBlocking();
        if (roots == null) {
            return null;
        }
        RootInfo matched = null;
        // Prefer an exact match over a case-insensitive one.
        for (RootInfo root : roots) {
            if (root != null && matchesNameExact(name, root.title)) {
                matched = root;
                break;
            }
        }
        if (matched == null) {
            for (RootInfo root : roots) {
                if (root != null && matchesNameExact(name, rawName(root.documentId))) {
                    matched = root;
                    break;
                }
            }
        }
        if (matched == null) {
            for (RootInfo root : roots) {
                if (root != null && matchesNameFuzzy(name, root.title)) {
                    matched = root;
                    break;
                }
            }
        }
        if (matched == null) {
            for (RootInfo root : roots) {
                if (root != null && matchesNameFuzzy(name, rawName(root.documentId))) {
                    matched = root;
                    break;
                }
            }
        }
        if (matched == null) {
            return null;
        }

        final ContentResolver resolver = matched.userId.getContentResolver(mOwner);
        ContentProviderClient rootClient = null;
        try {
            rootClient = DocumentsApplication.acquireUnstableProviderOrThrow(
                    resolver, matched.authority);
            final DocumentInfo rootDoc =
                    getDocument(rootClient, matched, matched.authority, matched.documentId);
            if (rootDoc == null) {
                return null;
            }
            return resolvePathBelow(rootClient, matched, rootDoc, segments, 1);
        } catch (Exception e) {
            Log.e(TAG, "Failed to resolve path against root " + matched, e);
            return null;
        } finally {
            FileUtils.closeQuietly(rootClient);
        }
    }

    /**
     * Finds a container child of {@code directory} whose name matches {@code name}. Both the
     * localized display name and the raw (usually English) on-disk name are checked, since storage
     * providers keep the real folder name in the document id. Well known top-level folders can also
     * be named by an alias (e.g. "图片" or "Pictures" both describe the physical "Pictures" folder).
     * An exact, case-sensitive match is preferred; if none exists a case-insensitive match is used.
     *
     * @return the matching child, or {@code null} if there is none.
     */
    @Nullable
    private DocumentInfo findChild(ContentProviderClient client, DocumentInfo directory,
            String name) throws RemoteException {
        if (directory == null || name == null) {
            return null;
        }
        final List<String> names = nameCandidates(name);
        final Uri childrenUri = DocumentsContract.buildChildDocumentsUri(
                directory.authority, directory.documentId);
        Cursor cursor = null;
        try {
            cursor = client.query(childrenUri, null, null, null, null);
            DocumentInfo fallback = null;
            while (cursor != null && cursor.moveToNext()) {
                final DocumentInfo child =
                        DocumentInfo.fromCursor(cursor, mRoot.userId, directory.authority);
                if (child == null || child.displayName == null || !child.isContainer()) {
                    continue;
                }
                if (exactMatchAny(child, names)) {
                    return child;
                }
                if (fallback == null && fuzzyMatchAny(child, names)) {
                    fallback = child;
                }
            }
            return fallback;
        } finally {
            FileUtils.closeQuietly(cursor);
        }
    }

    /** Equivalent spellings for a typed folder name (physical + localized aliases). */
    @NonNull
    private List<String> nameCandidates(String name) {
        final List<String> candidates = new ArrayList<>();
        if (name == null) {
            return candidates;
        }
        candidates.add(name);
        for (int g = 0; g < FOLDER_ALIASES.length; g++) {
            final String[] group = FOLDER_ALIASES[g];
            boolean inGroup = false;
            for (String alias : group) {
                if (alias.equalsIgnoreCase(name) || equalsTrimmed(alias, name)) {
                    inGroup = true;
                    break;
                }
            }
            if (!inGroup) {
                continue;
            }
            for (String alias : group) {
                candidates.add(alias);
            }
            // Accept the current locale's UI title (e.g. the Chinese 桌面 / 图片 / …) as well.
            final String localized = mOwner != null ? mOwner.getString(FOLDER_RES_IDS[g]) : null;
            if (!TextUtils.isEmpty(localized)) {
                candidates.add(localized);
            }
            break;
        }
        return candidates;
    }

    private static boolean equalsTrimmed(String a, String b) {
        return a != null
                && b != null
                && a.trim().toLowerCase(Locale.ROOT)
                        .equals(b.trim().toLowerCase(Locale.ROOT));
    }

    private boolean exactMatchAny(DocumentInfo child, List<String> names) {
        for (String n : names) {
            if (matchesNameExact(child.displayName, n)
                    || matchesNameExact(rawName(child.documentId), n)) {
                return true;
            }
        }
        return false;
    }

    private boolean fuzzyMatchAny(DocumentInfo child, List<String> names) {
        for (String n : names) {
            if (matchesNameFuzzy(child.displayName, n)
                    || matchesNameFuzzy(rawName(child.documentId), n)) {
                return true;
            }
        }
        return false;
    }

    /** Queries the document identified by {@code documentId} on {@code authority}. */
    @Nullable
    private DocumentInfo getDocument(ContentProviderClient client, RootInfo root,
            String authority, String documentId) {
        if (client == null || documentId == null) {
            return null;
        }
        final Uri uri = DocumentsContract.buildDocumentUri(authority, documentId);
        Cursor cursor = null;
        try {
            cursor = client.query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                return DocumentInfo.fromCursor(cursor, root.userId, authority);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to query document " + documentId, e);
        } finally {
            FileUtils.closeQuietly(cursor);
        }
        return null;
    }

    /**
     * Extracts the raw folder name from a provider document id. Storage providers keep the real
     * (usually English) on-disk name in the id, e.g. {@code primary:Pictures/Album} or
     * {@code 1D21-0000:Pictures}, while the display name is localized. Returns {@code null} when
     * the id is empty or does not look like a path.
     */
    @Nullable
    private static String rawName(@Nullable String documentId) {
        if (TextUtils.isEmpty(documentId) || documentId.indexOf('/') < 0
                && documentId.indexOf(':') < 0) {
            return null;
        }
        // Everything after the last '/' is the leaf; ids without '/' use the whole id as the leaf.
        String leaf = documentId.substring(documentId.lastIndexOf('/') + 1);
        // A volume/authority prefix such as "primary:" or "msf:" is not part of the folder name.
        final int colon = leaf.lastIndexOf(':');
        if (colon != -1) {
            leaf = leaf.substring(colon + 1);
        }
        return TextUtils.isEmpty(leaf) ? null : leaf;
    }

    private static boolean matchesNameExact(@Nullable String a, @Nullable String b) {
        return a != null && b != null && a.equals(b);
    }

    private static boolean matchesNameFuzzy(@Nullable String a, @Nullable String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private static boolean matchesName(@Nullable String a, @Nullable String b) {
        return matchesNameExact(a, b) || matchesNameFuzzy(a, b);
    }

    @FunctionalInterface
    public interface PathResolvedCallback {
        /**
         * Called on the main thread when resolution finishes.
         *
         * @param stack the resolved stack, or {@code null} if the typed path could not be resolved.
         */
        void onPathResolved(@Nullable DocumentStack stack);
    }
}
