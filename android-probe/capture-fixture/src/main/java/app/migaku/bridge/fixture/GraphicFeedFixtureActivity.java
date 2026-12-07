package app.migaku.bridge.fixture;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;

import java.util.Arrays;
import java.util.List;

/** Synthetic three-column, pixel-only feed for OCR grouping and scroll-recovery tests. */
public final class GraphicFeedFixtureActivity extends Activity {
    private static final List<String[]> POSTS = Arrays.asList(
            new String[]{"今天我和朋友去公园散步。", "回家以后我们一起做晚饭。"},
            new String[]{"这家小店的咖啡很好喝。", "下次有空我还想再来。"},
            new String[]{"周末天气不错适合爬山。", "山顶可以看到整个城市。"},
            new String[]{"我最近开始学习做甜点。", "今天第一次烤出了蛋糕。"},
            new String[]{"地铁站附近新开了一家书店。", "里面有很多有趣的小说。"},
            new String[]{"晚上我们在河边看到了月亮。", "回去的路上买了热奶茶。"},
            new String[]{"这个季节的草莓特别新鲜。", "我打算明天做一份果酱。"},
            new String[]{"妹妹今天学会了骑自行车。", "她现在每天都想出去玩。"},
            new String[]{"我把阳台整理得干干净净。", "现在终于可以种一些花了。"},
            new String[]{"朋友推荐了一部新的电影。", "剧情比我想象的还要精彩。"},
            new String[]{"早上经过市场买了蔬菜。", "中午准备煮一锅热汤面。"},
            new String[]{"旅行的时候遇到一只小猫。", "它一直跟着我们走到门口。"},
            new String[]{"今天的课程比昨天容易一些。", "我终于听懂老师的说明了。"},
            new String[]{"这条街的树叶开始变红了。", "秋天好像真的已经到了。"},
            new String[]{"我在抽屉里找到旧照片。", "照片上的大家都还很年轻。"},
            new String[]{"新买的鞋子走起来很舒服。", "明天可以穿着它去上班。"},
            new String[]{"雨停以后空气变得很清新。", "窗边还能听见鸟儿唱歌。"},
            new String[]{"邻居送来一篮自己种的菜。", "晚上我们做了好几道家常菜。"},
            new String[]{"我试着每天早起十分钟。", "这样出门就不用太着急。"},
            new String[]{"书桌旁边放了一盏新台灯。", "晚上看书的时候眼睛舒服多了。"},
            new String[]{"今天收到了远方朋友的明信片。", "他说下个月可能会来旅行。"},
            new String[]{"周日下午我去湖边划船。", "水面上的倒影特别安静。"},
            new String[]{"我终于把房间里的衣服整理好了。", "找到了去年买的那件外套。"},
            new String[]{"这条小路两旁开满了野花。", "走慢一点就能闻到香味。"}
    );

    private static final int[] COLORS = {
            0xfff1e7dc, 0xffe4edf3, 0xffe9efe2, 0xffeee4ef,
            0xfff1efdc, 0xffe3ece8, 0xfff0e6e1, 0xffe7e7f0,
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        FeedView feed = new FeedView();
        scroll.addView(feed, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
    }

    private final class FeedView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density = getResources().getDisplayMetrics().density;
        private final float textSize = getResources().getDisplayMetrics().scaledDensity * 17f;

        FeedView() {
            super(GraphicFeedFixtureActivity.this);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setContentDescription(null);
            setFocusable(false);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = Math.round(dp(3_900));
            setMeasuredDimension(width, height);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(0xff17191f);
            float outer = dp(14);
            float gap = dp(12);
            float columnWidth = (getWidth() - outer * 2 - gap * 2) / 3f;
            float[] yByColumn = {outer, outer, outer};
            paint.setTextSize(textSize);
            paint.setTextAlign(Paint.Align.LEFT);

            for (int index = 0; index < POSTS.size(); index++) {
                int column = index % 3;
                float left = outer + column * (columnWidth + gap);
                float top = yByColumn[column];
                float cardHeight = dp(335 + (index % 4) * 26);
                RectF card = new RectF(left, top, left + columnWidth, top + cardHeight);
                paint.setColor(COLORS[index % COLORS.length]);
                canvas.drawRoundRect(card, dp(10), dp(10), paint);

                paint.setColor(0xff22232a);
                paint.setTextSize(textSize);
                float lineHeight = paint.getFontSpacing() * 1.38f;
                float textX = left + dp(12);
                float baseline = top + dp(38) - paint.ascent();
                for (String line : POSTS.get(index)) {
                    canvas.drawText(line, textX, baseline, paint);
                    baseline += lineHeight;
                }
                // A small neutral footer emulates card metadata without adding
                // language-target text or machine-readable text to accessibility.
                paint.setColor(0xff777985);
                paint.setTextSize(textSize * .68f);
                canvas.drawText("·  ·  ·", textX, top + cardHeight - dp(18), paint);
                yByColumn[column] += cardHeight + dp(14);
            }
        }

        private float dp(float value) {
            return value * density;
        }
    }
}
