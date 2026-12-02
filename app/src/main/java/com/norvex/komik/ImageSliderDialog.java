package com.norvex.komik;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import java.io.File;
import java.util.List;

/**
 * Slider baca komik tepat: ViewPager2 + ZoomImageView, decode sampling anti-OOM,
 * urutan natural, tap gambar = next, mentok diam.
 */
public class ImageSliderDialog extends Dialog {

    private final String title;
    private final String drawerKey;
    private final List<File> pages;

    public ImageSliderDialog(Context ctx, String title, String drawerPath, List<File> pages) {
        super(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        this.title = title;
        this.drawerKey = "pos_" + (drawerPath == null ? title : drawerPath).hashCode();
        this.pages = pages;
        setContentView(R.layout.dialog_image_pager);
        setCanceledOnTouchOutside(false);

        TextView t = findViewById(R.id.pagerTitle);
        TextView pos = findViewById(R.id.posText);
        ViewPager2 pager = findViewById(R.id.pager);
        Button prev = findViewById(R.id.prevBtn);
        Button next = findViewById(R.id.nextBtn);
        Button close = findViewById(R.id.closeBtn);

        pager.setOrientation(androidx.viewpager2.widget.ViewPager2.ORIENTATION_VERTICAL);
        pager.setAdapter(new PageAdapter());
        pager.setOffscreenPageLimit(1);
        int start = 0;
        try {
            start = ctx.getSharedPreferences("komik_pos", Context.MODE_PRIVATE).getInt(drawerKey, 0);
            if (start < 0 || start >= pages.size()) start = 0;
        } catch (Exception ignored1) {}
        if (start > 0) pager.setCurrentItem(start, false);
        Runnable paint = () -> {
            int i = pager.getCurrentItem();
            t.setText(title + " (" + (i + 1) + "/" + pages.size() + ")");
            pos.setText((i + 1) + "/" + pages.size());
        };
        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                paint.run();
                try {
                    getContext().getSharedPreferences("komik_pos", Context.MODE_PRIVATE)
                            .edit().putInt(drawerKey, position).apply();
                } catch (Exception ignored2) {}
            }
        });
        prev.setOnClickListener(v -> {
            int i = pager.getCurrentItem();
            if (i > 0) pager.setCurrentItem(i - 1, true);
        });
        next.setOnClickListener(v -> {
            int i = pager.getCurrentItem();
            if (i + 1 < pages.size()) pager.setCurrentItem(i + 1, true);
        });
        close.setOnClickListener(v -> {
            try { dismiss(); } catch (Exception ignored3) {}
        });
        paint.run();
    }

    public ImageSliderDialog(Context ctx, String title, List<File> pages) {
        this(ctx, title, title, pages);
    }

    private class PageAdapter extends RecyclerView.Adapter<PageVH> {
        @NonNull
        @Override
        public PageVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_comic_page, parent, false);
            return new PageVH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull PageVH h, int position) {
            File f = pages.get(position);
            // sampling tepat: sisi panjang maks 2048 agar tidak OOM di HP kentang
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int maxSide = Math.max(o.outWidth, o.outHeight);
            int sample = 1;
            while (maxSide / (sample * 2) >= 2048) sample *= 2;
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = sample;
            d.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bm = null;
            try {
                bm = BitmapFactory.decodeFile(f.getAbsolutePath(), d);
            } catch (OutOfMemoryError e) {
                d.inSampleSize = sample * 2;
                try { bm = BitmapFactory.decodeFile(f.getAbsolutePath(), d); } catch (Exception ignored4) {}
            }
            h.image.setImageBitmap(bm);
            h.image.resetZoom();
            // Tepat: slider = geser vertikal. Tap bukan navigasi (jangan pindah halaman).
            h.image.setOnClickListener(v -> {
                try { v.performClick(); } catch (Exception ignored5) {}
            });
        }

        @Override
        public int getItemCount() { return pages.size(); }
    }

    private static class PageVH extends RecyclerView.ViewHolder {
        final ZoomImageView image;
        PageVH(View v) {
            super(v);
            image = v.findViewById(R.id.pageImage);
        }
    }
}
