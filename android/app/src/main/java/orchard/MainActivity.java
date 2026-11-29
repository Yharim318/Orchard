package orchard;

import orchard.app.R;
import orchard.app.BuildConfig;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.WindowManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

/**
 * The Orchard screen. Two WebViews share it: Apple's player (always present, normally hidden underneath) and the
 * Orchard UI on top. For signing in, the UI steps aside and Apple's page shows, with a bar to come back.
 * Leaving with the back button only moves Orchard to the background, so the music goes on.
 */
public final class MainActivity extends Activity implements Engine.Display {

    private Core core;
    private UiPage ui;
    private FrameLayout stage;
    private View appleBar;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        preferFastestRefreshRate();
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(false);

        if (!Engine.supported()) {
            showProblem(getString(R.string.webview_too_old));
            return;
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG); // chrome://inspect, for debug builds only
        core = Core.init(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0C0B0D);
        appleBar = buildAppleBar();
        appleBar.setVisibility(View.GONE);
        root.addView(appleBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        stage = new FrameLayout(this);
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // Keep the content clear of the status bar, navigation bar, camera cut-out and keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets i = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        setContentView(root);

        createUi();
        core.engine().attach(this, stage, this); // underneath the UI
    }

    private void createUi() {
        ui = new UiPage(this, core, this::recreateUi);
        stage.addView(ui.view(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ui.view().setVisibility(core.engine().isVisible() ? View.INVISIBLE : View.VISIBLE);
        ui.load();
    }

    /** The UI page's renderer died (memory pressure): start a fresh page. Apple's player handles itself. */
    private void recreateUi() {
        if (isFinishing() || isDestroyed() || ui == null) return;
        UiPage old = ui;
        stage.removeView(old.view());
        old.destroy();
        createUi();
    }

    /** Engine.Display: Apple's page is shown for sign-in by hiding the UI on top of it. */
    @Override
    public void showEngine(boolean show) {
        if (ui == null) return;
        ui.view().setVisibility(show ? View.INVISIBLE : View.VISIBLE);
        appleBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) ui.view().requestFocus();
    }

    /**
     * Asks for the screen's fastest refresh rate (120 Hz on most current phones). Without this some phones,
     * OnePlus among them, run apps they don't know at 60 Hz, and every animation looks like it stutters.
     */
    @SuppressWarnings("deprecation")
    private void preferFastestRefreshRate() {
        try {
            Display d = Build.VERSION.SDK_INT >= 30 ? getDisplay() : getWindowManager().getDefaultDisplay();
            if (d == null) return;
            Display.Mode cur = d.getMode();
            Display.Mode best = cur;
            for (Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth() && m.getPhysicalHeight() == cur.getPhysicalHeight()
                        && m.getRefreshRate() > best.getRefreshRate()) {
                    best = m;
                }
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            getWindow().setAttributes(lp);
            Log.info("Display: " + Math.round(best.getRefreshRate()) + " Hz");
        } catch (RuntimeException e) {
            Log.debug("Can't choose the refresh rate: " + e.getMessage());
        }
    }

    private View buildAppleBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF1A181C);
        int pad = dp(10);
        bar.setPadding(dp(14), pad, pad, pad);
        TextView note = new TextView(this);
        note.setText(R.string.apple_page_note);
        note.setTextColor(0xFFB8B3BD);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        bar.addView(note, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button back = new Button(this);
        back.setText(R.string.back);
        back.setAllCaps(false);
        back.setTypeface(Typeface.DEFAULT_BOLD);
        back.setOnClickListener(v -> core.engine().showEngine(false));
        bar.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    private void showProblem(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFFEDEAF0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setGravity(Gravity.CENTER);
        int pad = dp(32);
        t.setPadding(pad, pad, pad, pad);
        t.setBackgroundColor(0xFF0C0B0D);
        setContentView(t);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (core == null) {
            super.onBackPressed();
            return;
        }
        if (core.engine().isVisible()) {
            core.engine().showEngine(false);
            return;
        }
        // At the first page: go to the background like the home button, so the music keeps playing.
        ui.back(() -> moveTaskToBack(true));
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == UiPage.FILE_REQUEST && ui != null) ui.onFileChosen(resultCode, data);
        else super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush(); // the Apple Music sign-in must survive the app being killed
    }

    @Override
    protected void onDestroy() {
        if (core != null) {
            core.engine().detach(this); // Apple's player (and the music) stays, without this screen
            if (ui != null) {
                stage.removeView(ui.view());
                ui.destroy();
                ui = null;
            }
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
