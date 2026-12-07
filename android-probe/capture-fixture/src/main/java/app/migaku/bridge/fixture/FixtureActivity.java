package app.migaku.bridge.fixture;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.content.Intent;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Synthetic visible-text source used to exercise the bridge AccessibilityService on-device. */
public final class FixtureActivity extends Activity {
    public static final String EXTRA_SHOW_GROUPED_CARDS = "fixture.show_grouped_cards";
    public static final String EXTRA_SHOW_CONFIDENCE_SAMPLE = "fixture.show_confidence_sample";
    public static final String EXTRA_GRAPHIC_SAMPLE_TEXT = "fixture.graphic_sample_text";
    public static final String EXTRA_SHOW_GRAPHIC_FEED = "fixture.show_graphic_feed";
    private static final String CONFIDENCE_SAMPLE = "今天我们在屏幕上确认新版本的中文文字识别。";
    private TextView visibleSample;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(20);
        column.setPadding(padding, padding, padding, padding);

        TextView heading = new TextView(this);
        heading.setText("Synthetic accessibility capture fixture");
        heading.setTextSize(22f);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        column.addView(heading, match());

        column.addView(button("Chinese sample", "今天我想去图书馆。"), params(12));
        column.addView(button("Japanese sample", "今日は図書館へ行きます。"), params(8));
        column.addView(button("French sample", "Aujourd’hui, je voudrais aller à la bibliothèque."), params(8));
        column.addView(button("English-only sample", "The library is open today."), params(8));
        column.addView(graphicButton("Graphic Chinese (OCR fallback)", "周末我们去河边看日落，再买两杯热奶茶。"), params(8));
        column.addView(graphicButton("Graphic Japanese (OCR fallback)", "今日は図書館が開いていますか？"), params(8));
        column.addView(graphicButton("Graphic French (OCR fallback)", "La bibliothèque est-elle ouverte aujourd’hui ?"), params(8));
        column.addView(buttonToPartial("Partial accessibility + OCR (Chinese)"), params(8));
        column.addView(buttonToGroupedCards("Two-column group order (Chinese)"), params(8));

        visibleSample = new TextView(this);
        visibleSample.setText("Select a synthetic sample above.");
        visibleSample.setTextSize(24f);
        column.addView(visibleSample, params(28));

        TextView note = new TextView(this);
        note.setText("This screen contains no personal content. It is only for bridge testing.");
        note.setTextSize(14f);
        column.addView(note, params(20));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(column, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        String requestedGraphicSample = getIntent().getStringExtra(EXTRA_GRAPHIC_SAMPLE_TEXT);
        if (requestedGraphicSample != null && !requestedGraphicSample.isBlank()) {
            startActivity(new Intent(this, GraphicSampleActivity.class)
                    .putExtra(GraphicSampleActivity.EXTRA_TEXT, requestedGraphicSample));
            finish();
            return;
        }
        if (getIntent().getBooleanExtra(EXTRA_SHOW_GRAPHIC_FEED, false)) {
            startActivity(new Intent(this, GraphicFeedFixtureActivity.class));
            finish();
            return;
        }
        if (getIntent().getBooleanExtra(EXTRA_SHOW_CONFIDENCE_SAMPLE, false)) {
            startActivity(new Intent(this, GraphicSampleActivity.class)
                    .putExtra(GraphicSampleActivity.EXTRA_TEXT, CONFIDENCE_SAMPLE));
            finish();
            return;
        }
        if (getIntent().getBooleanExtra(EXTRA_SHOW_GROUPED_CARDS, false)) {
            showGroupedCards();
        }
    }

    private Button button(String label, String sample) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> visibleSample.setText(sample));
        return button;
    }

    private Button graphicButton(String label, String sample) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> startActivity(new Intent(this, GraphicSampleActivity.class)
                .putExtra(GraphicSampleActivity.EXTRA_TEXT, sample)));
        return button;
    }

    private Button buttonToPartial(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> startActivity(new Intent(this, PartialGraphicSampleActivity.class)));
        return button;
    }

    private Button buttonToGroupedCards(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> showGroupedCards());
        return button;
    }

    /** Two accessible collection items whose lines interleave under a global y/x sort. */
    private void showGroupedCards() {
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(2);
        grid.setRowCount(1);
        grid.setPadding(dp(12), dp(24), dp(12), dp(24));
        grid.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.GridView");
                info.setCollectionInfo(AccessibilityNodeInfo.CollectionInfo.obtain(
                        1, 2, false, AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_NONE));
            }
        });

        addCard(grid, 0,
                "今天我们在湖边看晚霞。",
                "明天我们回家吃晚饭。");
        addCard(grid, 1,
                "今天我们去书店看新书。",
                "明天我们去学校上课。");
        setContentView(grid);
    }

    private void addCard(GridLayout grid, int column, String firstLine, String secondLine) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(10), dp(12), dp(10), dp(12));
        card.setBackgroundColor(column == 0 ? Color.rgb(238, 244, 255) : Color.rgb(246, 239, 255));
        card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setCollectionItemInfo(AccessibilityNodeInfo.CollectionItemInfo.obtain(
                        0, 1, column, 1, false));
            }
        });

        TextView first = new TextView(this);
        first.setText(firstLine);
        first.setTextSize(22f);
        TextView second = new TextView(this);
        second.setText(secondLine);
        second.setTextSize(22f);
        LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        card.addView(first, line);
        LinearLayout.LayoutParams secondLineParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secondLineParams.topMargin = dp(18);
        card.addView(second, secondLineParams);

        GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                GridLayout.spec(0, 1, 1f), GridLayout.spec(column, 1, 1f));
        params.width = 0;
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        params.setMargins(dp(6), 0, dp(6), 0);
        grid.addView(card, params);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams match() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams params(int top) {
        LinearLayout.LayoutParams result = match();
        result.topMargin = dp(top);
        return result;
    }
}
