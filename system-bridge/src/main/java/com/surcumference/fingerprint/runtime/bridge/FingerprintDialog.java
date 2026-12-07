package com.surcumference.fingerprint.runtime.bridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.TextView;

@android.annotation.TargetApi(30)
final class FingerprintDialog implements AutoCloseable {
    private static final long FADE_IN_MS = 180;
    private static final long FADE_OUT_MS = 80;

    interface Bounds { void changed(android.graphics.Rect bounds); }
    private final WindowManager manager;
    private final FrameLayout card;
    private final TextView guidance;
    private final Bounds bounds;
    private final WindowManager.LayoutParams window;
    private boolean closing;

    FingerprintDialog(Context context, String title, Runnable cancel, Bounds bounds, android.view.Display display,
                      int sensorId, boolean underDisplay) {
        this.bounds = bounds;
        manager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        FingerprintPromptLayout placement = FingerprintPromptLayout.read(context, display, sensorId, underDisplay);
        underDisplay = placement.underDisplay;
        boolean compact = underDisplay || placement.centered;
        FingerprintPromptPalette palette = FingerprintPromptPalette.read(context);
        card = new FrameLayout(context);
        GradientDrawable background = new GradientDrawable();
        background.setColor(palette.surface);
        if (underDisplay) background.setCornerRadii(new float[]{dp(28), dp(28), dp(28), dp(28), 0, 0, 0, 0});
        else background.setCornerRadius(dp(32));
        if (!underDisplay) background.setStroke(dp(.5f), palette.outline);
        card.setBackground(background);
        card.setElevation(dp(8));
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL); content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(24), dp(underDisplay ? 32 : 20), dp(24), dp(underDisplay ? 4 : 8));
        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(underDisplay); scroll.addView(content);
        final boolean underDisplayIcon = compact;
        View icon = new View(context) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                canvas.save();
                int inset = underDisplayIcon ? dp(8) : 0; canvas.translate(inset, inset);
                canvas.scale((getWidth() - inset * 2) / 48f, (getHeight() - inset * 2) / 48f);
                paint.setColor(palette.action); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(2.2f);
                paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
                Path path = new Path();
                path.moveTo(8, 16); path.cubicTo(14, 4, 34, 4, 40, 16);
                path.moveTo(5, 26); path.cubicTo(5, 2, 43, 2, 43, 26);
                path.moveTo(10, 33); path.cubicTo(13, 29, 10, 23, 14, 18); path.cubicTo(21, 9, 36, 14, 37, 24);
                path.cubicTo(37, 33, 40, 36, 42, 38);
                path.moveTo(15, 40); path.cubicTo(22, 33, 14, 21, 24, 20); path.cubicTo(34, 20, 25, 34, 36, 43);
                path.moveTo(24, 26); path.cubicTo(23, 35, 25, 41, 29, 45);
                canvas.drawPath(path, paint); canvas.restore();
            }
        };
        icon.setContentDescription("指纹认证");
        LinearLayout.LayoutParams iconLayout = new LinearLayout.LayoutParams(dp(underDisplay ? 48 : compact ? 36 : 40),
                dp(underDisplay ? 48 : compact ? 36 : 40));
        if (compact) {
            GradientDrawable badge = new GradientDrawable(); badge.setColor(palette.badge); badge.setCornerRadius(dp(underDisplay ? 16 : 12));
            icon.setBackground(badge); icon.setPadding(dp(8), dp(8), dp(8), dp(8));
        }
        TextView brand = text(context, "指纹支付", 12, palette.secondary);
        if (underDisplay) {
            content.addView(icon, iconLayout);
            LinearLayout.LayoutParams brandLayout = new LinearLayout.LayoutParams(-1, -2);
            brandLayout.topMargin = dp(6); content.addView(brand, brandLayout);
        } else if (compact) {
            LinearLayout appInfo = new LinearLayout(context); appInfo.setGravity(Gravity.CENTER_VERTICAL);
            appInfo.addView(icon, iconLayout);
            LinearLayout.LayoutParams brandLayout = new LinearLayout.LayoutParams(-2, -2);
            brandLayout.leftMargin = dp(8); appInfo.addView(brand, brandLayout);
            content.addView(appInfo, new LinearLayout.LayoutParams(-2, -2));
        } else {
            content.addView(icon, iconLayout);
            LinearLayout.LayoutParams brandLayout = new LinearLayout.LayoutParams(-1, -2);
            brandLayout.topMargin = dp(8); content.addView(brand, brandLayout);
        }
        TextView heading = text(context, underDisplay ? "请验证指纹" : compact ? "验证您的身份" : title,
                compact ? 20 : 22, palette.foreground);
        heading.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        LinearLayout.LayoutParams headingLayout = new LinearLayout.LayoutParams(-1, -2);
        headingLayout.topMargin = dp(underDisplay ? 16 : compact ? 12 : 20); content.addView(heading, headingLayout);
        TextView subtitle = text(context, underDisplay ? "验证后自动填写支付密码" : "使用指纹完成验证以继续支付",
                underDisplay ? 13 : 14, palette.secondary);
        LinearLayout.LayoutParams subtitleLayout = new LinearLayout.LayoutParams(-1, -2);
        subtitleLayout.topMargin = dp(compact ? 4 : 8); content.addView(subtitle, subtitleLayout);
        guidance = text(context, underDisplay ? "轻触下方指纹区域" : "请验证指纹以继续", underDisplay ? 13 : 14, palette.foreground);
        guidance.setMinHeight(dp(32));
        if (!underDisplay) {
            LinearLayout.LayoutParams guidanceLayout = new LinearLayout.LayoutParams(-1, -2);
            guidanceLayout.topMargin = dp(12); content.addView(guidance, guidanceLayout);
            if (placement.screenWidth < placement.screenHeight) {
                View ring = new View(context) {
                    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    @Override protected void onDraw(Canvas canvas) {
                        super.onDraw(canvas);
                        paint.setColor(palette.action);
                        paint.setStyle(Paint.Style.STROKE);
                        paint.setStrokeWidth(dp(2.5f));
                        paint.setShadowLayer(dp(7), 0, 0, palette.ripple);
                        canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, Math.min(getWidth(), getHeight()) / 2f - dp(9), paint);
                    }
                };
                ring.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                LinearLayout.LayoutParams ringLayout = new LinearLayout.LayoutParams(dp(56), dp(56));
                ringLayout.topMargin = dp(8);
                content.addView(ring, ringLayout);
            }
        }
        Button button = new Button(context);
        button.setText("取消"); button.setTextSize(underDisplay ? 14 : 16); button.setTextColor(palette.action);
        button.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        button.setAllCaps(false); button.setMinHeight(dp(underDisplay ? 40 : 48));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setStateListAnimator(null);
        GradientDrawable buttonBackground = new GradientDrawable();
        buttonBackground.setColor(underDisplay ? android.graphics.Color.TRANSPARENT : palette.button);
        buttonBackground.setCornerRadius(dp(24));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(palette.ripple), buttonBackground, null));
        button.setOnClickListener(view -> cancel.run());
        content.measure(View.MeasureSpec.makeMeasureSpec(placement.headerWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int footer = underDisplay ? 0 : dp(placement.centered ? 64 : 80);
        int header = content.getMeasuredHeight();
        int height = placement.panelHeight(header, footer);
        android.graphics.Rect contentBounds = underDisplay ? placement.content(header, height)
                : new android.graphics.Rect(0, 0, placement.headerWidth(), Math.min(header, Math.max(1, height - footer)));
        if (underDisplay) {
            FrameLayout.LayoutParams hintLayout = new FrameLayout.LayoutParams(placement.headerWidth(), placement.gap * 2);
            hintLayout.gravity = Gravity.TOP | Gravity.LEFT; hintLayout.leftMargin = contentBounds.left;
            hintLayout.topMargin = placement.hintTop(contentBounds, height);
            card.addView(guidance, hintLayout);
        }
        FrameLayout.LayoutParams headerLayout = new FrameLayout.LayoutParams(contentBounds.width(), contentBounds.height());
        headerLayout.gravity = Gravity.TOP | Gravity.LEFT; headerLayout.leftMargin = contentBounds.left;
        headerLayout.topMargin = contentBounds.top; card.addView(scroll, headerLayout);
        FrameLayout.LayoutParams buttonLayout = new FrameLayout.LayoutParams(underDisplay ? dp(72) : placement.width - dp(48),
                dp(underDisplay ? 40 : 48));
        buttonLayout.gravity = underDisplay ? Gravity.TOP | Gravity.LEFT : Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        buttonLayout.rightMargin = underDisplay ? dp(16) : 0;
        buttonLayout.topMargin = underDisplay ? dp(12) : 0;
        if (underDisplay) buttonLayout.gravity = Gravity.TOP | Gravity.RIGHT;
        buttonLayout.bottomMargin = underDisplay ? 0 : dp(16); card.addView(button, buttonLayout);
        window = new WindowManager.LayoutParams(placement.width, height,
                WindowManager.LayoutParams.TYPE_SYSTEM_DIALOG,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | (placement.centered ? 0 : WindowManager.LayoutParams.FLAG_DIM_BEHIND),
                PixelFormat.TRANSLUCENT);
        window.gravity = placement.centered ? Gravity.CENTER : Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        window.y = placement.bottom;
        window.dimAmount = placement.centered ? 0 : .2f;
        if (underDisplay) window.setFitInsetsTypes(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.displayCutout());
        window.setTitle("FingerprintPay - 指纹认证");
        card.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            if (closing) return;
            int[] location = new int[2]; card.getLocationOnScreen(location);
            bounds.changed(new android.graphics.Rect(location[0], location[1], location[0] + card.getWidth(), location[1] + card.getHeight()));
        });
        card.setAlpha(0f);
        card.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                card.getViewTreeObserver().removeOnPreDrawListener(this);
                card.postOnAnimation(() -> {
                    if (!closing && card.isAttachedToWindow()) {
                        card.animate().alpha(1f).setDuration(FADE_IN_MS).start();
                    }
                });
                return true;
            }
        });
        manager.addView(card, window);
    }

    private int dp(float value) { return Math.round(value * card.getResources().getDisplayMetrics().density); }
    private static TextView text(Context context, String value, int size, int color) {
        TextView view = new TextView(context); view.setText(value); view.setTextSize(size);
        view.setTextColor(color); view.setGravity(Gravity.CENTER); return view;
    }
    void rejected() { guidance.setText("未识别，请重试"); }
    @Override public void close() {
        if (closing) return;
        closing = true;
        bounds.changed(null);
        card.animate().cancel();
        if (!card.isAttachedToWindow()) {
            remove();
            return;
        }
        window.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        window.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        try {
            manager.updateViewLayout(card, window);
            card.animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction(this::remove).start();
        } catch (IllegalArgumentException detached) {
            remove();
        }
    }

    private void remove() { if (card.getParent() != null) manager.removeViewImmediate(card); }
}
