package app.migaku.bridge.fixture;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

/** Synthetic text rendered only as pixels, for exercising the local OCR fallback. */
public final class GraphicSampleActivity extends Activity {
    static final String EXTRA_TEXT = "sample_text";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String text = getIntent().getStringExtra(EXTRA_TEXT);
        if (text == null || text.isBlank()) {
            finish();
            return;
        }
        setContentView(new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

            {
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                setContentDescription(null);
                setFocusable(false);
            }

            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                canvas.drawColor(0xFFF8F5EE);
                paint.setColor(0xFF151515);
                paint.setTextSize(getResources().getDisplayMetrics().density * 38f);
                paint.setTextAlign(Paint.Align.CENTER);
                String[] lines = text.split("\\n");
                float lineHeight = paint.getFontSpacing() * 1.3f;
                float firstBaseline = getHeight() / 2f - (lines.length - 1) * lineHeight / 2f;
                for (int index = 0; index < lines.length; index++) {
                    canvas.drawText(lines[index], getWidth() / 2f, firstBaseline + index * lineHeight, paint);
                }
            }
        });
    }
}
