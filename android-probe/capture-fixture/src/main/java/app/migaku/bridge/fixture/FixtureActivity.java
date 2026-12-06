package app.migaku.bridge.fixture;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.ViewGroup;
import android.content.Intent;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Synthetic visible-text source used to exercise the bridge AccessibilityService on-device. */
public final class FixtureActivity extends Activity {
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
        column.addView(graphicButton("Graphic Chinese (OCR fallback)", "今天图书馆开门吗？"), params(8));
        column.addView(graphicButton("Graphic Japanese (OCR fallback)", "今日は図書館が開いていますか？"), params(8));
        column.addView(graphicButton("Graphic French (OCR fallback)", "La bibliothèque est-elle ouverte aujourd’hui ?"), params(8));
        column.addView(buttonToPartial("Partial accessibility + OCR (Chinese)"), params(8));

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
