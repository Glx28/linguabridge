package app.migaku.bridge.fixture;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Accessible English UI plus a Chinese sentence rendered only as pixels. */
public final class PartialGraphicSampleActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        TextView menu = new TextView(this);
        menu.setText("English menu · Open settings · Back");
        menu.setTextSize(22f);
        menu.setPadding(24, 32, 24, 32);
        column.addView(menu, new LinearLayout.LayoutParams(-1, -2));
        column.addView(new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            {
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                setFocusable(false);
            }
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawColor(0xFFF8F5EE);
                paint.setColor(0xFF151515);
                paint.setTextSize(getResources().getDisplayMetrics().density * 38f);
                paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("今天图书馆开门吗？", getWidth() / 2f, getHeight() / 2f, paint);
            }
        }, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(column);
    }
}
