/*
 * Copyright (C) 2016 The Android Open Source Project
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

package com.android.documentsui.sorting;

import static com.android.documentsui.base.DocumentInfo.getCursorLong;
import static com.android.documentsui.base.DocumentInfo.getCursorString;

import android.database.AbstractCursor;
import android.database.ContentObserver;
import android.database.Cursor;
import android.icu.text.CollationKey;
import android.icu.text.RuleBasedCollator;
import android.os.Bundle;
import android.provider.DocumentsContract.Document;

import com.android.documentsui.base.Lookup;
import com.android.documentsui.base.Shared;

import java.util.HashMap;

/**
 * Cursor wrapper that presents a sorted view of the underlying cursor. Handles
 * common {@link Document} sorting modes, such as ordering directories first.
 */
class SortingCursorWrapper extends AbstractCursor {
    private final Cursor mCursor;

    private final int[] mPosition;

    public SortingCursorWrapper(
            Cursor cursor, SortDimension dimension, Lookup<String, String> fileTypeLookup) {
        mCursor = cursor;

        final int count = cursor.getCount();
        final boolean[] isDirs = new boolean[count];
        final String[] ids = new String[count];

        final int id = dimension.getId();
        final boolean stringy = (id == SortModel.SORT_DIMENSION_ID_TITLE)
                || (id == SortModel.SORT_DIMENSION_ID_FILE_TYPE);
        // Precompute a CollationKey per row so the sort only pays for the (expensive) locale
        // collation once per item instead of once per pairwise comparison. CollationKey.compareTo
        // is a cheap byte-wise comparison and produces exactly the same order as invoking
        // Shared.compareToIgnoreCaseNullable() inside the comparator.
        final CollationKey[] sortKeys = stringy ? new CollationKey[count] : null;
        final long[] longValues = !stringy ? new long[count] : null;
        // Cache the user-facing file type per mime type; fileTypeLookup may hit a system service
        // (e.g. getTypeInfo), so don't call it for every row when many files share a mime.
        final HashMap<String, String> fileTypeCache =
                id == SortModel.SORT_DIMENSION_ID_FILE_TYPE ? new HashMap<>() : null;
        final RuleBasedCollator collator = Shared.getDirectorySortCollator();

        cursor.moveToPosition(-1);
        int lastIndex = 0;
        for (int i = 0; cursor.moveToNext(); i++) {
            lastIndex = i;
            final String mimeType = getCursorString(mCursor, Document.COLUMN_MIME_TYPE);
            isDirs[i] = Document.MIME_TYPE_DIR.equals(mimeType);
            ids[i] = getCursorString(mCursor, Document.COLUMN_DOCUMENT_ID);

            if (id == SortModel.SORT_DIMENSION_ID_TITLE) {
                final String displayName = getCursorString(
                        mCursor, Document.COLUMN_DISPLAY_NAME);
                // Mirror Shared.compareToIgnoreCaseNullable()'s null/empty handling, where an
                // empty string sorts before everything else.
                sortKeys[i] = collator.getCollationKey(displayName != null ? displayName : "");
            } else if (id == SortModel.SORT_DIMENSION_ID_FILE_TYPE) {
                String fileType = fileTypeCache.get(mimeType);
                if (fileType == null && !fileTypeCache.containsKey(mimeType)) {
                    fileType = fileTypeLookup.lookup(mimeType);
                    fileTypeCache.put(mimeType, fileType);
                }
                sortKeys[i] = collator.getCollationKey(fileType != null ? fileType : "");
            } else if (id == SortModel.SORT_DIMENSION_ID_DATE) {
                longValues[i] = getLastModified(mCursor);
            } else if (id == SortModel.SORT_DIMENSION_ID_SIZE) {
                longValues[i] = getCursorLong(mCursor, Document.COLUMN_SIZE);
            }
        }
        final int size = lastIndex + 1;

        final boolean ascending =
                dimension.getSortDirection() == SortDimension.SORT_DIRECTION_ASCENDING;

        final int[] position = new int[size];
        for (int i = 0; i < size; ++i) {
            position[i] = i;
        }

        if (size > 1) {
            final int[] scratch = new int[size];
            mergeSort(position, scratch, 0, size,
                    (i1, i2) -> compareRows(
                            i1, i2, isDirs, ids, sortKeys, longValues, ascending));
        }
        mPosition = position;
    }

    /**
     * Compares two rows of the underlying cursor, preserving the historical semantics: directories
     * always sort before non-directories, and otherwise items are sorted by the precomputed keys
     * (or long values), with the document ID breaking ties for a deterministic, stable order.
     */
    private static int compareRows(int i1, int i2, boolean[] isDirs, String[] ids,
            CollationKey[] sortKeys, long[] longValues, boolean ascending) {
        final boolean isDir1 = isDirs[i1];
        final boolean isDir2 = isDirs[i2];
        final int result;
        if (isDir1 != isDir2) {
            // Directories always go in front of non-directories...
            result = isDir1 ? -1 : +1;
        } else if (sortKeys != null) {
            final CollationKey key1 = sortKeys[i1];
            final CollationKey key2 = sortKeys[i2];
            result = ascending ? key1.compareTo(key2) : key2.compareTo(key1);
        } else {
            // ...otherwise sort by the long values.
            result = ascending
                    ? Long.compare(longValues[i1], longValues[i2])
                    : Long.compare(longValues[i2], longValues[i1]);
        }

        if (result != 0) {
            return result;
        }

        // Use document ID as a tie breaker to achieve a stable sort.
        final String id1 = ids[i1];
        final String id2 = ids[i2];
        if (id1 == null) {
            return id2 == null ? 0 : -1;
        } else if (id2 == null) {
            return 1;
        }
        return id1.compareTo(id2);
    }

    private interface RowComparator {
        int compare(int row1, int row2);
    }

    /**
     * Stable in-place merge sort over an index array. Unlike {@code Arrays.sort} on boxed
     * {@link Integer}s this keeps everything on primitives, avoiding N boxed objects and their
     * repeated auto-unboxing in the comparator.
     */
    private static void mergeSort(int[] index, int[] scratch, int lo, int hi, RowComparator cmp) {
        if (hi - lo < 2) {
            return;
        }
        final int mid = (lo + hi) >>> 1;
        mergeSort(index, scratch, lo, mid, cmp);
        mergeSort(index, scratch, mid, hi, cmp);

        // If both halves are already ordered there is nothing to merge.
        if (cmp.compare(index[mid - 1], index[mid]) <= 0) {
            return;
        }

        System.arraycopy(index, lo, scratch, lo, hi - lo);
        int i = lo;
        int j = mid;
        int k = lo;
        while (i < mid && j < hi) {
            // Take from the left run on ties so the sort stays stable.
            index[k++] = (cmp.compare(scratch[i], scratch[j]) <= 0) ? scratch[i++] : scratch[j++];
        }
        if (i < mid) {
            System.arraycopy(scratch, i, index, k, mid - i);
        }
    }

    @Override
    public void close() {
        super.close();
        mCursor.close();
    }

    @Override
    public boolean onMove(int oldPosition, int newPosition) {
        if (newPosition < 0) {
            return mCursor.moveToPosition(-1);
        }
        if (newPosition < mPosition.length) {
            newPosition = mPosition[newPosition];
        }
        return mCursor.moveToPosition(newPosition);
    }

    @Override
    public String[] getColumnNames() {
        return mCursor.getColumnNames();
    }

    @Override
    public int getCount() {
        return mCursor.getCount();
    }

    @Override
    public double getDouble(int column) {
        return mCursor.getDouble(column);
    }

    @Override
    public float getFloat(int column) {
        return mCursor.getFloat(column);
    }

    @Override
    public int getInt(int column) {
        return mCursor.getInt(column);
    }

    @Override
    public long getLong(int column) {
        return mCursor.getLong(column);
    }

    @Override
    public short getShort(int column) {
        return mCursor.getShort(column);
    }

    @Override
    public String getString(int column) {
        return mCursor.getString(column);
    }

    @Override
    public int getType(int column) {
        return mCursor.getType(column);
    }

    @Override
    public boolean isNull(int column) {
        return mCursor.isNull(column);
    }

    @Override
    public Bundle getExtras() {
        return mCursor.getExtras();
    }

    @Override
    public void registerContentObserver(ContentObserver observer) {
        mCursor.registerContentObserver(observer);
    }

    @Override
    public void unregisterContentObserver(ContentObserver observer) {
        mCursor.unregisterContentObserver(observer);
    }

    /**
     * @return Timestamp for the given document. Some docs (e.g. active downloads) have a null
     * timestamp - these will be replaced with MAX_LONG so that such files get sorted to the top
     * when sorting descending by date.
     */
    private static long getLastModified(Cursor cursor) {
        long l = getCursorLong(cursor, Document.COLUMN_LAST_MODIFIED);
        return (l == -1) ? Long.MAX_VALUE : l;
    }
}
