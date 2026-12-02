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
import java.util.concurrent.Semaphore;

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

    // Paling 2 decode jalan bareng: fling cepat tidak meledakkan thread + RAM.
    private static final Semaphore DECODE_SLOTS = new Semaphore(2);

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
            final String path = f.getAbsolutePath();
            h.image.setImageDrawable(null);
            h.image.resetZoom();
            h.image.setTag(path);
            // Tepat: slider = geser vertikal. Tap bukan navigasi (jangan pindah halaman).
            h.image.setOnClickListener(v -> {
                try { v.performClick(); } catch (Exception ignored5) {}
            });
            // Decode di thread BG (maks 2 bareng): halaman basi dibuang sebelum/sesudah decode.
            new Thread(() -> {
                try { if (!path.equals(h.image.getTag())) return; } catch (Exception ignoredA) { return; }
                boolean got = false;
                try {
                    DECODE_SLOTS.acquire();
                    got = true;
                } catch (InterruptedException ie) { return; }
                final Bitmap bm;
                try {
                    try { if (!path.equals(h.image.getTag())) return; } catch (Exception ignoredB) { return; }
                    bm = decodePage(path);
                } finally {
                    if (got) DECODE_SLOTS.release();
                }
                try {
                    h.image.post(() -> {
                        try {
                            if (!path.equals(h.image.getTag())) {
                                if (bm != null && !bm.isRecycled()) bm.recycle();
                                return;
                            }
                            h.image.setImageBitmap(bm);
                            h.image.resetZoom();
                        } catch (Exception ignored6) {}
                    });
                } catch (Exception ignored7) {}
            }).start();
        }

        @Override
        public void onViewRecycled(@NonNull PageVH h) {
            try {
                h.image.setTag(null);
                h.image.setImageDrawable(null);
            } catch (Exception ignored8) {}
            super.onViewRecycled(h);
        }

        @Override
        public int getItemCount() { return pages.size(); }

        /** Decode sampling anti-OOM: target sisi = layar, RGB_565, mundur bila OOM. */
        private Bitmap decodePage(String path) {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, o);
                int maxSide = Math.max(o.outWidth, o.outHeight);
                if (maxSide <= 0) return null;
                int sample = 1;
                // TEPAT: tajam sesuai layar (bukan hemat-1920, bukan boros-full).
                int targetSide = 1920;
                try {
                    android.util.DisplayMetrics dmRes = getContext().getResources().getDisplayMetrics();
                    int scr = Math.max(dmRes.widthPixels, dmRes.heightPixels);
                    if (scr > targetSide) targetSide = scr;
                } catch (Exception ignoredScr) {}
                while (maxSide / (sample * 2) >= targetSide) sample *= 2;
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        BitmapFactory.Options d = new BitmapFactory.Options();
                        d.inSampleSize = sample;
                        d.inPreferredConfig = Bitmap.Config.RGB_565;
                        return BitmapFactory.decodeFile(path, d);
                    } catch (OutOfMemoryError e) {
                        sample *= 2;
                    }
                }
            } catch (Exception ignored9) {}
            return null;
        }
    }

    private static class PageVH extends RecyclerView.ViewHolder {
        final ZoomImageView image;
        PageVH(View v) {
            super(v);
            image = v.findViewById(R.id.pageImage);
        }
    }
}
