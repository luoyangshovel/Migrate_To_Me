package io.github.luoyangshovel.migratetome;

import android.app.ActionBar;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.SpinnerAdapter;

/**
 * No-op ActionBar fallback for non-MagicOS themes where windowActionBar is disabled
 * (Activity.getActionBar() returns null even after setActionBar(Toolbar)). Keeps title/
 * subtitle/hide state locally so UI code paths like NewPhoneExecuteActivity.t4() run cleanly.
 */
public class SafeActionBar extends ActionBar {
    private final Context mContext;
    private CharSequence mTitle;
    private CharSequence mSubtitle;
    private View mCustomView;
    private int mDisplayOptions;
    private int mNavigationMode;
    private boolean mShowing = true;
    private float mElevation;

    public SafeActionBar(Context context) {
        mContext = context;
    }

    @Override public void addOnMenuVisibilityListener(OnMenuVisibilityListener listener) { }
    @Override public void addTab(Tab tab) { }
    @Override public void addTab(Tab tab, boolean setSelected) { }
    @Override public void addTab(Tab tab, int position) { }
    @Override public void addTab(Tab tab, int position, boolean setSelected) { }
    @Override public View getCustomView() { return mCustomView; }
    @Override public int getDisplayOptions() { return mDisplayOptions; }
    @Override public float getElevation() { return mElevation; }
    @Override public int getHeight() { return 0; }
    @Override public int getHideOffset() { return 0; }
    @Override public int getNavigationItemCount() { return 0; }
    @Override public int getNavigationMode() { return mNavigationMode; }
    @Override public int getSelectedNavigationIndex() { return -1; }
    @Override public Tab getSelectedTab() { return null; }
    @Override public CharSequence getSubtitle() { return mSubtitle; }
    @Override public Tab getTabAt(int index) { return null; }
    @Override public int getTabCount() { return 0; }
    @Override public Context getThemedContext() { return mContext; }
    @Override public CharSequence getTitle() { return mTitle; }
    @Override public void hide() { mShowing = false; }
    @Override public boolean isShowing() { return mShowing; }
    @Override public Tab newTab() { return null; }
    @Override public void removeAllTabs() { }
    @Override public void removeOnMenuVisibilityListener(OnMenuVisibilityListener listener) { }
    @Override public void removeTab(Tab tab) { }
    @Override public void removeTabAt(int position) { }
    @Override public void selectTab(Tab tab) { }
    @Override public void setBackgroundDrawable(Drawable d) { }
    @Override public void setCustomView(View view) { mCustomView = view; }
    @Override public void setCustomView(View view, LayoutParams params) { mCustomView = view; }
    @Override public void setCustomView(int layoutResId) { }
    @Override public void setDisplayHomeAsUpEnabled(boolean showHomeAsUp) { }
    @Override public void setDisplayOptions(int options) { mDisplayOptions = options; }
    @Override public void setDisplayOptions(int options, int mask) { mDisplayOptions = options; }
    @Override public void setDisplayShowCustomEnabled(boolean showCustom) { }
    @Override public void setDisplayShowHomeEnabled(boolean showHome) { }
    @Override public void setDisplayShowTitleEnabled(boolean showTitle) { }
    @Override public void setDisplayUseLogoEnabled(boolean showLogo) { }
    @Override public void setElevation(float elevation) { mElevation = elevation; }
    @Override public void setIcon(Drawable icon) { }
    @Override public void setIcon(int resId) { }
    @Override public void setListNavigationCallbacks(SpinnerAdapter adapter, OnNavigationListener callback) { }
    @Override public void setLogo(Drawable logo) { }
    @Override public void setLogo(int resId) { }
    @Override public void setNavigationMode(int mode) { mNavigationMode = mode; }
    @Override public void setSelectedNavigationItem(int position) { }
    @Override public void setSubtitle(int resId) { }
    @Override public void setSubtitle(CharSequence subtitle) { mSubtitle = subtitle; }
    @Override public void setTitle(int resId) { }
    @Override public void setTitle(CharSequence title) { mTitle = title; }
    @Override public void show() { mShowing = true; }
}
