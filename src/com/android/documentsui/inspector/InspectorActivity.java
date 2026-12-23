/*
 * Copyright (C) 2017 The Android Open Source Project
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
package com.android.documentsui.inspector;

import static androidx.core.util.Preconditions.checkArgument;

import static com.android.documentsui.util.Material3Config.getRes;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.widget.NestedScrollView;
import androidx.loader.app.LoaderManager;

import com.android.documentsui.R;
import com.android.documentsui.base.Shared;
import com.android.documentsui.base.UserId;
import com.android.documentsui.inspector.InspectorController.DataSupplier;
import com.android.documentsui.util.UnitUtils;

/**
 * PC 风格的文件属性对话框。
 *
 * <p>展示一个文件的全部详细信息（名称、类型、大小、日期、媒体信息、处理该文件的默认应用等），
 * 它被实现为（而不是全屏页面）一个悬浮、居中的“文件属性”对话框：窗口本身透明并带半透明遮罩
 * （见 {@code InspectorDialogTheme}），由自身内容绘制带圆角的对话框表面，宽度受限居中显示。
 */
public class InspectorActivity extends AppCompatActivity {

    private static final String EXTRA_USER_ID = "user_id";

    /** 对话框与屏幕边缘的每侧水平间距 (dp)。 */
    private static final int HORIZONTAL_INSET_DP = 16;

    /** 对话框内容最大高度占屏幕高度的比例，超出部分由内部滚动区承接。 */
    private static final float MAX_HEIGHT_RATIO = 0.9f;

    private InspectorController mController;
    private ViewGroup mRoot;

    /**
     * Returns an intent for inspector activity with a uri and user of the uri.
     */
    public static Intent createIntent(Context context, Uri uri, UserId userId) {
        Intent intent = new Intent(context, InspectorActivity.class);
        intent.setData(uri);
        intent.putExtra(EXTRA_USER_ID, userId.getIdentifier());
        return intent;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // NOTE: The window of this activity is transparent and translucent (InspectorDialogTheme).
        // Do NOT apply an opaque full-screen theme here, or the transparency is lost. We still merge
        // DocumentsDefaultTheme underneath so the attributes used by the inspector views resolve;
        // applyStyle with force=false only adds attributes that aren't set yet, and the dialog
        // theme's transparent window attributes always win.
        getTheme().applyStyle(getRes(R.style.DocumentsDefaultTheme), false);

        setContentView(getRes(R.layout.inspector_activity));

        mRoot = findViewById(getRes(R.id.inspector_root));

        // 让对话框居中、限宽、限高，表现为 PC 桌面风格的属性窗口。
        customizeWindowSize();
        constrainScrollHeight();

        findViewById(getRes(R.id.inspector_close_button)).setOnClickListener(v -> finish());
        findViewById(getRes(R.id.inspector_ok_button)).setOnClickListener(v -> finish());

        final DataSupplier loader = new RuntimeDataSupplier(this, LoaderManager.getInstance(this));

        mController = new InspectorController(this, loader, mRoot,
                getIntent().getStringExtra(Intent.EXTRA_TITLE),
                getIntent().getBooleanExtra(Shared.EXTRA_SHOW_DEBUG, false));
    }

    @Override
    protected void onStart() {
        super.onStart();
        Uri uri = getIntent().getData();
        checkArgument(getIntent().hasExtra(EXTRA_USER_ID));
        checkArgument(uri.getScheme().equals("content"));
        UserId userId = UserId.of(
                getIntent().getIntExtra(EXTRA_USER_ID, UserId.UNSPECIFIED_USER.getIdentifier()));
        mController.loadInfo(uri, userId);
    }

    @Override
    protected void onStop() {
        super.onStop();
        mController.reset();
    }

    /**
     * 把窗口限制为居中的对话框：重力居中，宽度不超过
     * {@code R.dimen.inspector_dialog_max_width}，同时保留标准屏幕边距，避免铺满整个屏宽。
     */
    private void customizeWindowSize() {
        WindowManager.LayoutParams params = new WindowManager.LayoutParams();
        params.copyFrom(getWindow().getAttributes());
        params.gravity = Gravity.CENTER;
        int horizontalInsetPx = UnitUtils.Companion.dpToPx(this, HORIZONTAL_INSET_DP);
        int maxWidthPx = getResources().getDimensionPixelSize(getRes(R.dimen.inspector_dialog_max_width));
        params.width = Math.max(0, Math.min(
                getResources().getDisplayMetrics().widthPixels - 2 * horizontalInsetPx,
                maxWidthPx));
        getWindow().setAttributes(params);
    }

    /**
     * 当属性内容较高时，把内部滚动区的高度限制在屏幕的 {@link #MAX_HEIGHT_RATIO} 以内，让长内容
     * （例如非常多的媒体信息）在对话框内部滚动而不是让对话框超出屏幕。
     */
    private void constrainScrollHeight() {
        NestedScrollView scroll = findViewById(getRes(R.id.inspector_scroll));
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            int maxHeightPx =
                    (int) (getResources().getDisplayMetrics().heightPixels * MAX_HEIGHT_RATIO);
            if (scroll.getHeight() > maxHeightPx) {
                ViewGroup.LayoutParams lp = scroll.getLayoutParams();
                if (lp.height != maxHeightPx) {
                    lp.height = maxHeightPx;
                    scroll.setLayoutParams(lp);
                }
            }
        });
    }
}
