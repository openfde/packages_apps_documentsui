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

package com.android.documentsui.files;

import static com.android.documentsui.base.SharedMinimal.DEBUG;
import static com.android.documentsui.util.FlagUtils.isDesktopFileHandlingFlagEnabled;
import static com.android.documentsui.util.FlagUtils.isHomeScreenFilesFlagEnabled;
import static com.android.documentsui.util.FlagUtils.isSyncStateEnabled;
import static com.android.documentsui.util.FlagUtils.isTrashFlowEnabled;
import static com.android.documentsui.util.FlagUtils.isUseApprovedDocumentHandlerEnabled;
import static com.android.documentsui.util.FlagUtils.isUseMaterial3FlagEnabled;
import static com.android.documentsui.util.FlagUtils.isUseNewOpenWithEnabled;

import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Trace;
import android.provider.DocumentsContract;
import android.util.Log;
import android.view.DragEvent;

import androidx.annotation.VisibleForTesting;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.selection.ItemDetailsLookup.ItemDetails;
import androidx.recyclerview.selection.Selection;

import com.android.documentsui.AbstractActionHandler;
import com.android.documentsui.ActionModeAddons;
import com.android.documentsui.ActivityConfig;
import com.android.documentsui.DocumentsAccess;
import com.android.documentsui.DragAndDropManager;
import com.android.documentsui.Injector;
import com.android.documentsui.MetricConsts;
import com.android.documentsui.Metrics;
import com.android.documentsui.R;
import com.android.documentsui.TimeoutTask;
import com.android.documentsui.base.DocumentFilters;
import com.android.documentsui.base.DocumentInfo;
import com.android.documentsui.base.DocumentStack;
import com.android.documentsui.base.Features;
import com.android.documentsui.base.Lookup;
import com.android.documentsui.base.MimeTypes;
import com.android.documentsui.base.Providers;
import com.android.documentsui.base.RootInfo;
import com.android.documentsui.base.Shared;
import com.android.documentsui.base.ShortcutInfo;
import com.android.documentsui.base.SidebarEntryItemInfo;
import com.android.documentsui.base.State;
import com.android.documentsui.base.UserId;
import com.android.documentsui.clipping.ClipStore;
import com.android.documentsui.clipping.DocumentClipper;
import com.android.documentsui.clipping.UrisSupplier;
import com.android.documentsui.dirlist.AnimationView;
import com.android.documentsui.peek.PeekViewManager;
import com.android.documentsui.provider.FileUtils;
import com.android.documentsui.queries.SearchViewManager;
import com.android.documentsui.roots.ProvidersAccess;
import com.android.documentsui.services.FileOperation;
import com.android.documentsui.services.FileOperationService;
import com.android.documentsui.services.FileOperations;
import com.android.documentsui.util.FlagUtils;
import com.android.documentsui.util.SPUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import android.provider.Settings;
import javax.annotation.Nullable;

/**
 * Provides {@link FilesActivity} action specializations to fragments.
 * @param <T> activity which extends {@link FragmentActivity} and implements
 *              {@link AbstractActionHandler.CommonAddons}.
 */
public class ActionHandler<T extends FragmentActivity & AbstractActionHandler.CommonAddons>
        extends AbstractActionHandler<T> {

    private static final String TAG = "ManagerActionHandler";
    private static final int SHARE_FILES_COUNT_LIMIT = 100;

    /** ExternalStorageProvider 主卷 Desktop 的 documentId 前缀（与 IpcService 保持一致）。 */
    private static final String DOC_ID_DESKTOP_PREFIX = "primary:Desktop/";

    private final Features mFeatures;
    private final ActivityConfig mConfig;
    private final DocumentClipper mClipper;
    private final DragAndDropManager mDragAndDropManager;

    ActionHandler(
            T activity,
            State state,
            ProvidersAccess providers,
            DocumentsAccess docs,
            SearchViewManager searchMgr,
            Lookup<String, Executor> executors,
            @Nullable ActionModeAddons actionModeAddons,
            Runnable closeSelectionBar,
            DocumentClipper clipper,
            ClipStore clipStore,
            DragAndDropManager dragAndDropManager,
            @Nullable PeekViewManager peekViewManager,
            Injector injector) {

        super(
                activity,
                state,
                providers,
                docs,
                searchMgr,
                executors,
                injector,
                peekViewManager,
                actionModeAddons,
                closeSelectionBar,
                clipStore);

        mFeatures = injector.features;
        mConfig = injector.config;
        mClipper = clipper;
        mDragAndDropManager = dragAndDropManager;
    }

    @Override
    public boolean dropOn(DragEvent event, RootInfo root) {
        if (!root.isValidDropTarget()) {
            return false;
        }

        // Library roots do not support drag & drop operations.
        if (root.isLibrary()) {
            return false;
        }

        // DragEvent gets recycled, so it is possible that by the time the callback is called,
        // event.getLocalState() and event.getClipData() returns null. Thus, we want to save
        // references to ensure they are non null.
        final ClipData clipData = event.getClipData();
        final Object localState = event.getLocalState();

        return mDragAndDropManager.drop(
                DragAndDropManager.requestPermissions(mActivity, event),
                clipData,
                localState,
                root,
                this,
                mDocs,
                mDialogs::showFileOperationStatus,
                mDragAndDropManager.getInvalidDestinations());
    }

    @Override
    public boolean dropOn(DragEvent event, ShortcutInfo shortcut) {
        if (!shortcut.isValidDropTarget()) {
            return false;
        }

        final ClipData clipData = event.getClipData();
        final Object localState = event.getLocalState();

        return mDragAndDropManager.drop(
                DragAndDropManager.requestPermissions(mActivity, event),
                clipData,
                localState,
                shortcut,
                this,
                mDocs,
                mDialogs::showFileOperationStatus,
                mDragAndDropManager.getInvalidDestinations());
    }

    @Override
    public void openSelectedInNewWindow() {
        Selection<String> selection = getStableSelection();
        if (selection.isEmpty()) {
            return;
        }

        assert(selection.size() == 1);
        DocumentInfo doc = mModel.getDocument(selection.iterator().next());
        assert(doc != null);
        openInNewWindow(new DocumentStack(mState.stack, doc), mState.shortcut);
    }

    @Override
    public void openSettings(RootInfo root) {
        Metrics.logUserAction(MetricConsts.USER_ACTION_SETTINGS);
        final Intent intent = new Intent(DocumentsContract.ACTION_DOCUMENT_ROOT_SETTINGS);
        intent.setDataAndType(root.getUri(), DocumentsContract.Root.MIME_TYPE_ITEM);
        root.userId.startActivityAsUser(mActivity, intent);
    }

    @Override
    public void pasteIntoFolder(SidebarEntryItemInfo itemInfo) {
        this.getDocument(
                itemInfo.getRoot().authority,
                itemInfo.getDocumentId(),
                itemInfo.getRoot().userId,
                TimeoutTask.DEFAULT_TIMEOUT,
                (DocumentInfo doc) -> pasteIntoFolder(itemInfo.getRoot(), doc));
    }

    private void pasteIntoFolder(RootInfo root, @Nullable DocumentInfo doc) {
        DocumentStack stack = new DocumentStack(root, doc);
        mClipper.copyFromClipboard(doc, stack, mDialogs::showFileOperationStatus);
    }

    @Override
    public void openRoot(RootInfo root) {
        Metrics.logRootVisited(MetricConsts.FILES_SCOPE, root);
        mActivity.onRootPicked(root);
    }

    @Override
    public void openShortcut(ShortcutInfo shortcut) {
        mActivity.onShortcutPicked(shortcut);
    }

    @Override
    public boolean openItem(ItemDetails<String> details, @ViewType int type,
            @ViewType int fallback) {
        Trace.beginSection("documentsui.files.ActionHandler#openItem");
        DocumentInfo doc = mModel.getDocument(details.getSelectionKey());
  
        if (doc == null) {
            Log.w(TAG, "Can't view item. No Document available for modeId: "
                    + details.getSelectionKey());
            Trace.endSection();
            return false;
        }
        mInjector.searchManager.recordHistory();

        boolean result = openDocument(doc, type, fallback);
        Trace.endSection();
        return result;
    }

    // TODO: Make this private and make tests call openDocument(DocumentDetails, int, int) instead.
    @VisibleForTesting
    public boolean openDocument(DocumentInfo doc, @ViewType int type, @ViewType int fallback) {
        // Opening an item in the trash root is not allowed.
        if (mState.stack.isTrashRoot() && !doc.isDirectory()) {
            showFileOpenFromTrashDialog(doc);
            return false;
        }
        if (mConfig.isDocumentEnabled(doc, mState, mInjector.networkMonitor.isOnline())) {
            onDocumentOpened(doc, type, fallback, false);
            if (!isUseMaterial3FlagEnabled()) {
                mSelectionMgr.clearSelection();
            }
            return !doc.isContainer();
        }
        return false;
    }

    @Override
    public void openDocumentViewOnly(DocumentInfo doc) {
        mInjector.searchManager.recordHistory();
        openDocument(doc, VIEW_TYPE_REGULAR, VIEW_TYPE_NONE);
    }

    @Override
    public void springOpenDirectory(DocumentInfo doc) {
        assert (doc.isDirectory());
        if (isUseMaterial3FlagEnabled()) {
            mCloseSelectionBar.run();
        } else {
            mActionModeAddons.finishActionMode();
        }
        openContainerDocument(doc);
    }

    @Override
    public void cutToClipboard() {
        Metrics.logUserAction(MetricConsts.USER_ACTION_CUT_CLIPBOARD);
        Selection<String> selection = getSelectedOrFocused();

        if (selection.isEmpty()) {
            return;
        }

        if (mModel.hasDocuments(selection, DocumentFilters.NOT_MOVABLE)) {
            mDialogs.showOperationUnsupported();
            return;
        }

        if (isHomeScreenFilesFlagEnabled() || isSyncStateEnabled()) {
            List<DocumentInfo> docs = mModel.getDocuments(selection);
            if (docs == null || docs.isEmpty()) {
                Log.e(TAG, "No documents available to cut.");
                mDialogs.showOperationUnsupported();
                return;
            }

            List<Uri> uris = new ArrayList<>();
            for (DocumentInfo doc : docs) {
                if (isSyncStateEnabled()
                        && !mInjector.config.isContentAvailable(
                                doc, mState, mInjector.networkMonitor.isOnline())) {
                    Log.e(TAG, "Document does not have available content to cut.");
                    mDialogs.showOperationUnsupported();
                    return;
                }
                if (isHomeScreenFilesFlagEnabled()) {
                    uris.add(doc.derivedUri);
                }
            }

            if (isHomeScreenFilesFlagEnabled()
                    && blockOperationForShortcuts(uris, mActivity.getSelectedUser())) {
                Log.e(TAG, "Failed to cut because a protected folder is selected.");
                return;
            }
        }

        if (!isUseMaterial3FlagEnabled()) {
            mSelectionMgr.clearSelection();
        }

        mClipper.clipDocumentsForCut(
                mModel::getItemUri, selection, mState.stack.peek(), mState.stack.isRecents());
        recordPendingDesktopClip(selection, FileUtils.OP_CUT);

        mDialogs.showDocumentsClipped(selection.size());
    }

    @Override
    public void copyToClipboard() {
        Metrics.logUserAction(MetricConsts.USER_ACTION_COPY_CLIPBOARD);
        Selection<String> selection = getSelectedOrFocused();

        if (selection.isEmpty()) {
            return;
        }

        if (isSyncStateEnabled()) {
            List<DocumentInfo> docs = mModel.getDocuments(selection);
            if (docs == null || docs.isEmpty()) {
                Log.e(TAG, "No documents available to copy.");
                mDialogs.showOperationUnsupported();
                return;
            }

            for (DocumentInfo doc : docs) {
                if (!mInjector.config.isContentAvailable(
                        doc, mState, mInjector.networkMonitor.isOnline())) {
                    Log.e(TAG, "Document does not have available content to copy.");
                    mDialogs.showOperationUnsupported();
                    return;
                }
            }
        }

        if (!isUseMaterial3FlagEnabled()) {
            mSelectionMgr.clearSelection();
        }

        mClipper.clipDocumentsForCopy(mModel::getItemUri, selection);
        recordPendingDesktopClip(selection, FileUtils.OP_COPY);

        mDialogs.showDocumentsClipped(selection.size());
    }

    /**
     * 记录最近一次“从 DocumentsUI 界面执行的拷贝/剪切”，写入与
     * {@link com.android.documentsui.IpcService#copyToClipboard(String)} 相同的 SP 缓存
     * （{@link FileUtils#FILE_DESKTOP_NAME} / {@link FileUtils#FILE_OPERATE}），保证
     * IpcService.pasteFromClipboard() 在系统剪贴板不可读（Android 10+ 后台限制）时，
     * 兜底解析出来的源文件与本次拷贝的文件一致，而不是粘贴到上次残留的旧文件。
     *
     * 仅当被操作项位于 Desktop（documentId 以 {@link #DOC_ID_DESKTOP_PREFIX} 开头）时有意义，
     * 因为 IpcService 的本地兜底解析是相对 Desktop 的。文件不在 Desktop 时清空缓存，
     * 避免把旧缓存当成本次拷贝结果。
     *
     * @param selection 被拷贝/剪切的选中项
     * @param op        {@link FileUtils#OP_COPY} 或 {@link FileUtils#OP_CUT}
     */
    private void recordPendingDesktopClip(Selection<String> selection, String op) {
        String relName = null;
        for (DocumentInfo doc : mModel.getDocuments(selection)) {
            String docId = doc.documentId;
            if (docId != null && docId.startsWith(DOC_ID_DESKTOP_PREFIX)) {
                relName = docId.substring(DOC_ID_DESKTOP_PREFIX.length());
                break;
            }
        }
        if (relName == null || relName.isEmpty()) {
            // 不在 Desktop 下：清理旧缓存，避免粘贴到错误的旧文件。
            SPUtils.putDocInfo(mActivity, FileUtils.FILE_DESKTOP_NAME, "");
            SPUtils.putDocInfo(mActivity, FileUtils.FILE_OPERATE, "");
        } else {
            SPUtils.putDocInfo(mActivity, FileUtils.FILE_DESKTOP_NAME, relName);
            SPUtils.putDocInfo(mActivity, FileUtils.FILE_OPERATE, op);
        }
    }

    /** Base method for creating a share intent. */
    private @Nullable Intent createShareIntentBase(Selection<String> selection) {
        // Model must be accessed in UI thread, since underlying cursor is not thread safe.
        List<DocumentInfo> docs =
                mModel.loadDocuments(selection, DocumentFilters.sharable(mFeatures));

        if (docs.size() < 1) {
            return null;
        }

        Intent intent;
        if (docs.size() == 1) {
            intent = new Intent(Intent.ACTION_SEND);
            DocumentInfo doc = docs.get(0);
            intent.setDataAndType(doc.getDocumentUri(), doc.mimeType);
            intent.putExtra(Intent.EXTRA_STREAM, doc.getDocumentUri());

        } else {
            intent = new Intent(Intent.ACTION_SEND_MULTIPLE);

            final ArrayList<String> mimeTypes = new ArrayList<>();
            final ArrayList<Uri> uris = new ArrayList<>();
            for (DocumentInfo doc : docs) {
                mimeTypes.add(doc.mimeType);
                uris.add(doc.getDocumentUri());
            }

            intent.setType(MimeTypes.findCommonMimeType(mimeTypes));
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (mFeatures.isVirtualFilesSharingEnabled()
                && mModel.hasDocuments(selection, DocumentFilters.VIRTUAL)) {
            intent.addCategory(Intent.CATEGORY_TYPED_OPENABLE);
        }

        return intent;
    }

    /** Creates the intent for the Share menu. */
    private @Nullable Intent createShareIntent(Selection<String> selection) {
        Intent intent = createShareIntentBase(selection);
        if (intent == null) {
            return null;
        }
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        return intent;
    }

    /** Creates the intent for the Approved Doc Handler. */
    @VisibleForTesting
    public @Nullable Intent createApprovedHandlerIntent(Selection<String> selection) {
        if (!isUseApprovedDocumentHandlerEnabled()) {
            return null;
        }
        Intent intent = createShareIntentBase(selection);
        if (intent == null) {
            return null;
        }
        intent.addCategory(DocumentsContract.CATEGORY_APPROVED_DOCUMENT_HANDLER);

        return intent;
    }

    @Override
    public @Nullable Intent createApprovedHandlerIntent(ComponentName handler) {
        if (!isUseApprovedDocumentHandlerEnabled()) {
            return null;
        }
        Selection<String> selection = getSelectedOrFocused();
        final Intent intent = createApprovedHandlerIntent(selection);

        if (intent == null) {
            if (DEBUG) {
                Log.d(TAG, "Cannot send to approved document handler, intent is null");
            }
            return null;
        }

        intent.setComponent(handler);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (isDesktopFileHandlingFlagEnabled()) {
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        }
        return intent;
    }

    @Override
    public void viewInOwner() {
        Metrics.logUserAction(MetricConsts.USER_ACTION_VIEW_IN_APPLICATION);
        Selection<String> selection = getSelectedOrFocused();

        if (selection.isEmpty() || selection.size() > 1) {
            return;
        }
        DocumentInfo doc = mModel.getDocument(selection.iterator().next());
        Intent intent = new Intent(DocumentsContract.ACTION_DOCUMENT_SETTINGS);
        intent.setPackage(mProviders.getPackageName(UserId.DEFAULT_USER, doc.authority));
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.setData(doc.derivedUri);
        try {
            doc.userId.startActivityAsUser(mActivity, intent);
        } catch (ActivityNotFoundException e) {
            Log.e(TAG, "Failed to view settings in application for " + doc.derivedUri, e);
            mDialogs.showNoApplicationFoundToast();
        }
    }

    @Override
    public void trashSelectedDocuments() {
        Selection selection = getSelectedOrFocused();
        if (selection.isEmpty()) {
            Log.e(TAG, "Cannot trash: Selection is empty");
            return;
        }

        List<DocumentInfo> docs = mModel.getDocuments(selection);
        if (docs == null || docs.isEmpty()) {
            Log.e(TAG, "Cannot trash: Document list is empty");
            return;
        }

        if (isUseMaterial3FlagEnabled()) {
            mCloseSelectionBar.run();
        } else {
            mActionModeAddons.finishActionMode();
        }

        List<Uri> uris = new ArrayList<>(docs.size());
        for (DocumentInfo doc : docs) {
            uris.add(doc.derivedUri);
        }

        if (isHomeScreenFilesFlagEnabled()
                && blockOperationForShortcuts(uris, mActivity.getSelectedUser())) {
            Log.e(TAG, "Cannot trash a protected folder");
            return;
        }

        UrisSupplier srcs;
        try {
            srcs = UrisSupplier.create(uris, mClipStore);
        } catch (Exception e) {
            Log.e(TAG, "Cannot trash: Cannot get item URIs", e);
            mDialogs.showFileOperationStatus(
                    FileOperations.Callback.STATUS_FAILED,
                    FileOperationService.OPERATION_TRASH,
                    uris.size());
            return;
        }

        FileOperation operation = new FileOperation.Builder()
                .withOpType(FileOperationService.OPERATION_TRASH)
                .withDestination(mState.stack)
                .withSrcs(srcs)
                .build();

        FileOperations.start(mActivity, operation, mDialogs::showFileOperationStatus,
                FileOperations.createJobId());

        // Remove the trashed items from the displayed list immediately so the directory is not
        // reloaded (and thumbnails are not re-loaded) after the operation.
        removeDocumentsFromCurrentDirectory(docs);
    }

    @Override
    public void restoreSelectedDocumentsFromTrash(List<DocumentInfo> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }

        if (isUseMaterial3FlagEnabled()) {
            mCloseSelectionBar.run();
        } else {
            mActionModeAddons.finishActionMode();
        }

        List<Uri> uris = new ArrayList<>(docs.size());
        for (DocumentInfo doc : docs) {
            uris.add(doc.derivedUri);
        }

        UrisSupplier srcs;
        try {
            srcs = UrisSupplier.create(
                    uris,
                    mClipStore);
        } catch (Exception e) {
            Log.e(TAG, "Failed to restore a file because we were unable to get item URIs.", e);
            mDialogs.showFileOperationStatus(
                    FileOperations.Callback.STATUS_FAILED,
                    FileOperationService.OPERATION_RESTORE,
                    uris.size());
            return;
        }

        FileOperation operation = new FileOperation.Builder()
                .withOpType(FileOperationService.OPERATION_RESTORE)
                .withSrcs(srcs)
                .build();

        FileOperations.start(mActivity, operation, mDialogs::showFileOperationStatus,
                FileOperations.createJobId());
    }

    @Override
    public void shareSelectedDocuments() {
        Metrics.logUserAction(MetricConsts.USER_ACTION_SHARE);

        Selection<String> selection = getStableSelection();
        if (selection.isEmpty()) {
            return;
        } else if (selection.size() > SHARE_FILES_COUNT_LIMIT) {
            mDialogs.showShareOverLimit(SHARE_FILES_COUNT_LIMIT);
            return;
        }

        Intent intent = createShareIntent(selection);

        if (intent == null) {
            if (DEBUG) {
                Log.d(TAG, "Cannot share files, intent is null");
            }
            return;
        }

        Intent chooserIntent =
                Intent.createChooser(intent, mActivity.getResources().getText(R.string.share_via));

        mActivity.startActivity(chooserIntent);
    }

    @Override
    public void loadDocumentsForCurrentStack() {
        super.loadDocumentsForCurrentStack();
    }

    @Override
    public void initLocation(Intent intent) {
        assert(intent != null);

        // stack is initialized if it's restored from bundle, which means we're restoring a
        // previously stored state.
        if (mState.stack.isInitialized()) {
            if (DEBUG) {
                Log.d(TAG, "Stack already resolved for uri: " + intent.getData());
            }
            restoreRootAndDirectory();
            return;
        }

        if (launchToTrash(intent)) {
            if (DEBUG) {
                Log.d(TAG, "Launched to trash.");
            }
            return;
        }

        if (launchToStackLocation(intent)) {
            if (DEBUG) {
                Log.d(TAG, "Launched to location from stack.");
            }
            return;
        }

        if (launchToRoot(intent)) {
            if (DEBUG) {
                Log.d(TAG, "Launched to root for browsing.");
            }
            return;
        }

        if (launchToDocument(intent)) {
            if (DEBUG) {
                Log.d(TAG, "Launched to a document.");
            }
            return;
        }

        if (launchToDownloads(intent)) {
            if (DEBUG) {
                Log.d(TAG, "Launched to a downloads.");
            }
            return;
        }

        if (launchToDesktopChild(intent)) {
            if (DEBUG) {
                Log.d(TAG, "Launched to a desktop child folder.");
            }
            return;
        }

        if (DEBUG) {
            Log.d(TAG, "Launching directly into Home directory.");
        }
        launchToDefaultLocation();
    }

    /**
     * Launches into a folder on the desktop when the caller (e.g. the launcher) supplies the
     * folder name as a {@code childPath} extra. The path is relative to the Desktop root, e.g.
     * {@code "NewDir"} is resolved to {@code primary:Desktop/NewDir}.
     *
     * <p>This is intentionally only handled when the stack is not initialized yet. On activity
     * recreation (for example after the app process was killed while minimized) the document
     * stack restored from savedInstanceState is authoritative; applying childPath again would
     * resolve it relative to an already opened folder and land on a wrong/empty page.
     */
    private boolean launchToDesktopChild(Intent intent) {
        if (mState.stack.isInitialized()) {
            return false;
        }

        String childPath = intent.getStringExtra("childPath");
        if (childPath == null) {
            return false;
        }
        childPath = childPath.trim();
        while (childPath.startsWith("/")) {
            childPath = childPath.substring(1);
        }
        while (childPath.endsWith("/")) {
            childPath = childPath.substring(0, childPath.length() - 1);
        }
        if (childPath.isEmpty()) {
            return false;
        }

        Uri uri = DocumentsContract.buildDocumentUri(
                Providers.AUTHORITY_STORAGE, Providers.ROOT_ID_DESKTOP + "/" + childPath);
        if (DEBUG) {
            Log.d(TAG, "Launching to desktop child " + uri);
        }
        return launchToDocument(uri);
    }

    @Override
    protected void launchToDefaultLocation() {
        loadHomeDir();
    }

    @Override
    public void showEmptyTrashConfirmationDialog() {
        if (!mState.stack.isTrashTopLevel()) {
            return;
        }

        // If there are no trash documents, don't show the dialog.
        if (mModel.getModelIds().length == 0) {
            return;
        }

        // Launch the standalone dialog-style EmptyTrashActivity. Unlike the old
        // EmptyTrashDialogFragment it doesn't depend on this activity to drain its injector,
        // it renders its own UI and performs the empty trash operation by itself.
        mActivity.startActivity(EmptyTrashActivity.createIntent(mActivity));
    }

    @Override
    public void permanentlyDeleteTrashDocuments() {
        // If this is not the trash page then ignore.
        if (!mState.stack.isTrashTopLevel()) {
            return;
        }

        // Select all documents in the trash and then perform the permanent delete operation.
        selectAllFiles();
        Selection<String> selection = getSelectedOrFocused();
        if (selection.isEmpty()) {
            return;
        }

        List<DocumentInfo> docs = mModel.getDocuments(selection);
        if (docs == null || docs.isEmpty()) {
            return;
        }

        deleteSelectedDocuments(docs, /* srcParent */ null);
        FileUtils.clearTrashFolder(FileUtils.PATH_TRASH);
        Settings.System.putInt(mActivity.getContentResolver(), "trash_storage", 0);
    }

    // If EXTRA_STACK is not null in intent, we'll skip other means of loading
    // or restoring the stack (like URI).
    //
    // When restoring from a stack, if a URI is present, it should only ever be:
    // -- a launch URI: Launch URIs support sensible activity management,
    //    but don't specify a real content target)
    // -- a fake Uri from notifications. These URIs have no authority (TODO: details).
    //
    // Any other URI is *sorta* unexpected...except when browsing an archive
    // in downloads.
    private boolean launchToStackLocation(Intent intent) {
        DocumentStack stack = intent.getParcelableExtra(Shared.EXTRA_STACK);
        if (stack == null || stack.getRoot() == null) {
            return false;
        }

        if (isHomeScreenFilesFlagEnabled()) {
            ShortcutInfo shortcut = intent.getParcelableExtra(Shared.EXTRA_SELECTED_SHORTCUT);
            if (stack.isEmpty() && shortcut == null) {
                mActivity.onRootPicked(stack.getRoot());
            } else if (stack.isEmpty()) {
                mActivity.onShortcutPicked(shortcut);
            } else {
                mState.stack.reset(stack);
                mState.shortcut = shortcut;
                mActivity.refreshCurrentRootAndDirectory(AnimationView.ANIM_NONE);
            }
        } else {
            if (stack.isEmpty()) {
                mActivity.onRootPicked(stack.getRoot());
            } else {
                mState.stack.reset(stack);
                mActivity.refreshCurrentRootAndDirectory(AnimationView.ANIM_NONE);
            }
        }

        return true;
    }

    /**
     * Opens the trash page directly when the intent carries
     * {@link Shared#EXTRA_OPEN_TRASH}, e.g. the launcher dock trash icon.
     */
    private boolean launchToTrash(Intent intent) {
        if (!intent.getBooleanExtra(Shared.EXTRA_OPEN_TRASH, false)
                || !isTrashFlowEnabled()) {
            return false;
        }
        final RootInfo trashRoot = mProviders.getTrashRoot(UserId.CURRENT_USER);
        if (trashRoot == null) {
            return false;
        }
        setPendingEmptyTrash(intent.getBooleanExtra(Shared.EXTRA_EMPTY_TRASH, false));
        mActivity.onRootPicked(trashRoot);
        return true;
    }

    private boolean launchToRoot(Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action)) {
            Uri uri = intent.getData();
            if (DocumentsContract.isRootUri(mActivity, uri)) {
                if (DEBUG) {
                    Log.d(TAG, "Launching with root URI.");
                }
                // If we've got a specific root to display, restore that root using a dedicated
                // authority. That way a misbehaving provider won't result in an ANR.
                loadRoot(uri, UserId.DEFAULT_USER);
                return true;
            } else if (DocumentsContract.isRootsUri(mActivity, uri)) {
                if (DEBUG) {
                    Log.d(TAG, "Launching first root with roots URI.");
                }
                // TODO: b/116760996 Let the user can disambiguate between roots if there are
                // multiple from DocumentsProvider instead of launching the first root in default
                loadFirstRoot(uri);
                return true;
            }
        }
        return false;
    }

    private boolean launchToDocument(Intent intent) {
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            Uri uri = intent.getData();
            if (DocumentsContract.isDocumentUri(mActivity, uri)) {
                return launchToDocument(intent.getData());
            } else if (isHomeScreenFilesFlagEnabled() && Providers.isMediaStoreUri(uri)) {
                // It is possible that the intent comes from the launcher home screen for which we
                // need to convert the URI from a MediaStore URI to a DocumentsUI URI.
                Uri documentUri = mDocs.getDocumentUri(uri);
                if (DocumentsContract.isDocumentUri(mActivity, documentUri)
                        && Providers.isSystemProvider(documentUri.getAuthority())) {
                    if (Objects.equals(intent.getType(), "application/zip")) {
                        mToSelect = documentUri;
                    }
                    return launchToDocument(documentUri);
                }
            }
        }

        return false;
    }

    @VisibleForTesting
    public Uri getToSelect() {
        return mToSelect;
    }

    @Override
    protected Uri getDefaultFallbackUri() {
        Log.e(TAG, "Default Root URI is not a valid root URI, falling back to Downloads.");
        return FlagUtils.isHomeScreenFilesFlagEnabled()
                ? DocumentsContract.buildDocumentUri(
                        Providers.AUTHORITY_STORAGE, Providers.DOWNLOAD_DOCUMENT_ID)
                : DocumentsContract.buildRootUri(
                        Providers.AUTHORITY_DOWNLOADS, Providers.ROOT_ID_DOWNLOADS);
    }

    private boolean launchToDownloads(Intent intent) {
        if (DownloadManager.ACTION_VIEW_DOWNLOADS.equals(intent.getAction())) {
            if (isHomeScreenFilesFlagEnabled()) {
                Uri uri =
                        DocumentsContract.buildDocumentUri(
                                Providers.AUTHORITY_STORAGE, Providers.DOWNLOAD_DOCUMENT_ID);
                return launchToDocument(uri);
            }
            Uri uri = DocumentsContract.buildRootUri(Providers.AUTHORITY_DOWNLOADS,
                    Providers.ROOT_ID_DOWNLOADS);
            loadRoot(uri, UserId.DEFAULT_USER);
            return true;
        }

        return false;
    }

    /**
     * Trashes the selected documents if the trash feature is enabled and all documents support it.
     * Otherwise, it initiates the delete flow for the selected documents.
     */
    public void runDeleteOrTrashHandler() {
        Selection<String> selection = getSelectedOrFocused();
        if (selection.isEmpty()) {
            return;
        }

        if (isTrashFlowEnabled()
                && !mModel.hasDocuments(selection, DocumentFilters.NOT_SUPPORT_TRASH)) {
            trashSelectedDocuments();
        } else {
            showDeleteDialog();
        }
    }

    @Override
    public void showChooserForDoc(DocumentInfo doc) {
        assert(!doc.isDirectory());

        if (manageDocument(doc)) {
            Log.w(TAG, "Open with is not yet supported for managed doc.");
            return;
        }

        if (isDesktopFileHandlingFlagEnabled()) {
            Intent intent = buildViewIntent(doc);
            if (intent.resolveActivity(mActivity.getPackageManager()) == null) {
                mDialogs.showNoApplicationFoundDialog(mActivity.getSupportFragmentManager(), doc);
                return;
            }
            intent.setComponent(
                    new ComponentName("android", "com.android.internal.app.ResolverDialogHostActivity"));
            if (isUseNewOpenWithEnabled()) {
                intent.putExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, false);
            }

            try {
                doc.userId.startActivityAsUser(mActivity, intent);
            } catch (ActivityNotFoundException e) {
                mDialogs.showNoApplicationFoundDialog(
                        mActivity.getSupportFragmentManager(), doc);
            }
        } else {
            Intent intent = Intent.createChooser(buildViewIntent(doc), null);
            intent.putExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, false);

            try {
                doc.userId.startActivityAsUser(mActivity, intent);
            } catch (ActivityNotFoundException e) {
                mDialogs.showNoApplicationFoundToast();
            }
        }

    }

    private void showFileOpenFromTrashDialog(DocumentInfo doc) {
        if (!mState.stack.isTrashRoot()) {
            return;
        }

        // Directory is allowed to open.
        if (doc.isDirectory()) {
            return;
        }

        List<DocumentInfo> documentInfos = new ArrayList<>();
        documentInfos.add(doc);
        FileOpenFromTrashDialogFragment.show(mActivity.getSupportFragmentManager(), documentInfos);
    }
}
