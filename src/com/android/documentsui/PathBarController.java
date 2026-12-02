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

import static com.android.documentsui.util.Material3Config.getRes;

import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import android.util.Log;
import java.util.Arrays;
/**
 * Drives a Windows-explorer style path bar.
 *
 * <p>The path bar has two modes:
 * <ul>
 *   <li><b>Breadcrumb mode</b> (default): the current location is shown as clickable segments
 *       separated by "/". Tapping a segment navigates to it.
 *   <li><b>Edit mode</b>: tapping the breadcrumb area (the current folder or the empty part of the
 *       bar) replaces it with an editable text box containing the full path. Typing a path and
 *       pressing Enter jumps to it; pressing Esc or tapping away restores the breadcrumb.
 * </ul>
 */
public class PathBarController {

    /** Callbacks used by the controller to talk back to the activity. */
    public interface Callbacks {
        /** Returns the path segments of the current location (root title first). */
        String[] getCurrentPath();

        /**
         * Starts navigating to the given path, which is interpreted relative to the current root.
         *
         * <p>Navigation happens asynchronously: the implementation resolves the path in the
         * background and, once done, either navigates or surfaces an error on its own. This only
         * returns whether the request was accepted (e.g. it is {@code false} when there is no
         * navigable root to resolve against).
         *
         * @return whether the request was accepted.
         */
        boolean navigateToPath(String[] segments);
    }

    private final BaseActivity mActivity;
    private final Callbacks mCallbacks;
    private final HorizontalBreadcrumb mBreadcrumb;
    private final EditText mInput;
    private boolean mEditing = false;

    public PathBarController(BaseActivity activity, Callbacks callbacks) {
        mActivity = activity;
        mCallbacks = callbacks;

        final HorizontalBreadcrumb breadcrumb =
                activity.findViewById(getRes(R.id.horizontal_breadcrumb));
        final View inputView = activity.findViewById(getRes(R.id.path_bar_input));
        if (breadcrumb == null || !(inputView instanceof EditText)) {
            // This layout has no path bar (e.g. drawer/nav-rail). Nothing to control.
            mBreadcrumb = null;
            mInput = null;
            return;
        }
        mBreadcrumb = breadcrumb;
        mInput = (EditText) inputView;
        setup();
    }

    private void setup() {
        mBreadcrumb.setEditPathListener(this::enterEditMode);

        // Soft keyboard "Go" / IME action.
        mInput.setOnEditorActionListener((TextView v, int actionId, KeyEvent event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null
                            && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && event.getAction() == KeyEvent.ACTION_DOWN)) {
                commitInput();
                return true;
            }
            return false;
        });

        // Physical keyboard handling.
        mInput.setOnKeyListener((View v, int keyCode, KeyEvent event) -> {
            if (event.getAction() != KeyEvent.ACTION_UP) {
                return false;
            }
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                commitInput();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
                // Esc leaves edit mode without navigating.
                exitEditMode();
                return true;
            }
            return false;
        });

        // Tapping elsewhere restores the breadcrumb (no navigation).
        mInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus && mEditing) {
                exitEditMode();
            }
        });
    }

    private void enterEditMode() {
        if (mInput == null || mEditing) {
            return;
        }
        final String[] path = mCallbacks.getCurrentPath();
        mInput.setText(path == null ? "" : TextUtils.join("/", (Object[]) path));
        // The breadcrumb is suppressed (forced GONE) so the input fully replaces it: exactly one of
        // the two is visible at all times.
        mBreadcrumb.setPathBarEditing(true);
        mInput.setVisibility(View.VISIBLE);
        mEditing = true;
        mInput.requestFocus();
        // Select the whole path so the user can immediately retype it.
        mInput.setSelection(0, mInput.getText().length());
    }

    private void commitInput() {
        if (!mEditing) {
            return;
        }
        Log.d("PathBarController"," commitInput: " + mInput.getText());
        final String[] segments = parsePath(mInput.getText().toString());
        final boolean accepted = mCallbacks.navigateToPath(segments);
        Log.d("PathBarController"," accepted: " + accepted + ",segments " +Arrays.toString(segments));
        exitEditMode();
        if (!accepted) {
            // The request could not even be started (e.g. no navigable root). A resolution
            // failure after the request was accepted is reported by the activity itself.
            Toast.makeText(mActivity, R.string.path_bar_invalid_path, Toast.LENGTH_SHORT).show();
        }
    }

    private void exitEditMode() {
        exitEditMode(true);
    }

    /**
     * Ends the current editing session: the input is hidden and the breadcrumb suppression is
     * lifted. If {@code restoreBreadcrumb} is set, the v1 breadcrumb is made visible again;
     * otherwise its visibility is left to whoever performed the location change (e.g. the
     * navigation controller may have replaced it with the search/recents v2 breadcrumb).
     */
    private void exitEditMode(boolean restoreBreadcrumb) {
        if (!mEditing) {
            return;
        }
        mEditing = false;
        mInput.clearFocus();
        mInput.setVisibility(View.GONE);
        // Restore the breadcrumb (it may be hidden again by the breadcrumb controller if search is
        // active on the next update, but at this point exactly one of the two is visible again).
        mBreadcrumb.setPathBarEditing(false);
        if (restoreBreadcrumb) {
            mBreadcrumb.setVisibility(View.VISIBLE);
        }
    }

    /**
     * Called whenever the app's location changed from anywhere (left sidebar, breadcrumb, history,
     * path jump, ...). Keeps the path input's prefill in sync with the current path so that it
     * always shows the current location when entered.
     *
     * <p>If the user was typing while the location changed elsewhere (for example tapping the left
     * sidebar to jump to another folder does not always move focus away from the input), the typed
     * text no longer describes the current location. The edit session is therefore cancelled
     * (without navigating) and the input is re-populated with the new breadcrumb path, so the input
     * always stays consistent with the breadcrumb's full path.
     */
    public void onLocationChanged() {
        if (mInput == null) {
            return;
        }
        if (mEditing) {
            // Cancel the editing session. Only bring the v1 breadcrumb back if the app is not in a
            // state where the search/recents v2 breadcrumb replaces it (exactly-one invariant).
            exitEditMode(!mActivity.isSearching() && !mActivity.isInRecents());
        }
        final String[] path = mCallbacks.getCurrentPath();
        mInput.setText(path == null ? "" : TextUtils.join("/", (Object[]) path));
    }

    /**
     * Normalizes user-entered text into path segments, interpreted relative to the current root.
     * Both "/" and "\" separators are accepted, and a leading slash is ignored.
     */
    private static String[] parsePath(String raw) {
        if (raw == null) {
            return new String[0];
        }
        String normalized = raw.replace('\\', '/').trim();
        if (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        final String[] parts = normalized.split("/");
        final List<String> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (!TextUtils.isEmpty(part)) {
                result.add(part);
            }
        }
        return result.toArray(new String[0]);
    }
}
