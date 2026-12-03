package com.norvex.komik;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Slider baca komik tepat: ViewPager2 + ZoomImageView, decode sampling anti-OOM,
 * urutan natural, tap gambar = next, mentok diam.
 */
public class ImageSliderDialog extends Dialog {

    private final String title;
    private final String drawerKey;
    private final List<File> pages;
    private ViewPager2 pager;
    private boolean cleaned = false; // bersih-bubaran cuma sekali (dismiss bisa dipanggil berulang)
    private Runnable onClosed; // dipanggil saat bubar (pemilik pakai untuk resume WebView)

    /** Daftarkan aksi tambahan saat dialog bubar (aman: tidak menimpa bersih-bubaran). */
    public void setOnClosedListener(Runnable r) { onClosed = r; }

    public ImageSliderDialog(Context ctx, String title, String drawerPath, List<File> pages) {
        super(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        this.title = title;
        this.drawerKey = "pos_" + (drawerPath == null ? title : drawerPath).hashCode();
        this.pages = pages;
        setContentView(R.layout.dialog_image_pager);
        setCanceledOnTouchOutside(false);

        TextView pos = findViewById(R.id.posText);
        pager = findViewById(R.id.pager);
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

    // Bersih saat bubar di dismiss() (BUKAN setOnDismissListener): pemilik menampilkan
    // dialog lewat showSheet/trackPopup yang MENIMPA listener itu, sehingga bersih-bubaran
    // versi lama tak pernah jalan -> bitmap + task menumpuk tiap buka-tutup -> lama-lama mati.
    @Override
    public void dismiss() {
        try {
            if (!cleaned) {
                cleaned = true;
                for (PageVH h : liveHolders()) {
                    try { if (h.task != null) h.task.cancel(true); } catch (Exception ignoredD1) {}
                    recycleOf(h.image);
                }
            }
        } catch (Exception ignoredD2) {}
        try { if (onClosed != null) onClosed.run(); } catch (Exception ignoredD3) {}
        try { super.dismiss(); } catch (Exception ignoredD4) {}
    }

    public ImageSliderDialog(Context ctx, String title, List<File> pages) {
        this(ctx, title, title, pages);
    }

    // Pool tetap 2 decode bareng (fling cepat = antre, bukan ledak thread);
    // task dibatalkan saat holder di-rebind/recycle/dismiss agar antre basi tidak menumpuk.
    private static final ExecutorService DECODE_POOL = Executors.newFixedThreadPool(2);

    private java.util.List<PageVH> liveHolders() {
        java.util.List<PageVH> out = new java.util.ArrayList<>();
        try {
            androidx.recyclerview.widget.RecyclerView rv = (androidx.recyclerview.widget.RecyclerView) pager.getChildAt(0);
            for (int i = 0; i < rv.getChildCount(); i++) {
                try {
                    androidx.recyclerview.widget.RecyclerView.ViewHolder vh = rv.getChildViewHolder(rv.getChildAt(i));
                    if (vh instanceof PageVH) out.add((PageVH) vh);
                } catch (Exception ignoredLH) {}
            }
        } catch (Exception ignoredLH2) {}
        return out;
    }

    /** Recycle bitmap lama yang nempel di view (setImageDrawable(null) saja = bocor native heap). */
    private static void recycleOf(ZoomImageView iv) {
        try {
            Drawable d = iv.getDrawable();
            iv.setImageDrawable(null);
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled()) b.recycle();
            }
        } catch (Exception ignoredRc) {}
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
            final String path = f.getAbsolutePath();
            try { if (h.task != null) h.task.cancel(true); } catch (Exception ignoredC0) {}
            recycleOf(h.image);
            h.image.resetZoom();
            h.image.setTag(path);
            // Tap bukan navigasi (jangan pindah halaman): SENGAJA tanpa listener.
            // DILARANG setOnClickListener yang memanggil performClick() di dalamnya
            // (rekursi onClick->performClick->onClick = StackOverflowError = mati seketika).
            // Decode di pool BG (maks 2 bareng): hasil basi dibuang + di-recycle.
            h.task = DECODE_POOL.submit(() -> {
                try { if (!path.equals(h.image.getTag())) return; } catch (Exception ignoredA) { return; }
                final Bitmap bm;
                try {
                    bm = decodePage(path);
                } catch (OutOfMemoryError oom) {
                    return;
                } catch (Exception ignoredDec) {
                    return;
                }
                if (bm == null) return;
                try {
                    h.image.post(() -> {
                        try {
                            if (!path.equals(h.image.getTag())) {
                                if (!bm.isRecycled()) bm.recycle();
                                return;
                            }
                            recycleOf(h.image);
                            h.image.setImageBitmap(bm);
                            h.image.resetZoom();
                        } catch (Exception ignored6) {}
                    });
                } catch (Exception ignored7) {}
            });
        }

        @Override
        public void onViewRecycled(@NonNull PageVH h) {
            try {
                h.image.setTag(null);
                try { if (h.task != null) h.task.cancel(true); } catch (Exception ignoredR1) {}
                recycleOf(h.image);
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
        volatile Future<?> task;
        PageVH(View v) {
            super(v);
            image = v.findViewById(R.id.pageImage);
        }
    }
}
