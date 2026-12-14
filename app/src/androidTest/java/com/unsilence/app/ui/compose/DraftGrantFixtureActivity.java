package com.unsilence.app.ui.compose;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

/** Runs in the test APK's own process, which has only platform dependencies. */
public final class DraftGrantFixtureActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if ((getCallingPackage() + ".test").equals(getPackageName())) {
            String name = UUID.fromString(getIntent().getStringExtra("fixture")).toString();
            File file = new File(getCacheDir(), name);
            Intent result = new Intent();
            if (getIntent().getBooleanExtra("remove", false)) {
                result.putExtra("removed", file.delete());
            } else {
                String type = getIntent().getStringExtra("type");
                try {
                    writeMedia(file, type);
                } catch (IOException error) {
                    throw new IllegalStateException(error);
                }
                Uri.Builder uri = new Uri.Builder().scheme("content")
                    .authority(getPackageName() + ".draft-fixture").appendPath(name);
                if (type != null) uri.appendQueryParameter("type", type);
                result.setData(uri.build());
                result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (!getIntent().getBooleanExtra("temporary", false)) {
                    result.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                }
            }
            setResult(RESULT_OK, result);
        }
        finish();
    }

    private void writeMedia(File file, String type) throws IOException {
        boolean jpeg = "image/jpeg".equals(type);
        try (FileOutputStream output = new FileOutputStream(file)) {
            if ("video/mp4".equals(type)) {
                try (InputStream input = getAssets().open("thumbnail-4k.mp4")) {
                    byte[] buffer = new byte[8192];
                    for (int n; (n = input.read(buffer)) != -1;) output.write(buffer, 0, n);
                }
                return;
            }
            if ("invalid".equals(type)) {
                output.write(1);
                return;
            }
            // Android 8 reads a full 5,000-byte header before it recognizes a JPEG for EXIF.
            int side = jpeg ? 128 : 16;
            Bitmap bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            if (jpeg) {
                int[] pixels = new int[side * side];
                for (int i = 0; i < pixels.length; i++) pixels[i] = 0xff000000 | (i * 0x9e3779);
                bitmap.setPixels(pixels, 0, side, 0, 0, side, side);
            }
            bitmap.compress(jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG, 100, output);
            bitmap.recycle();
            if ("oversize".equals(type)) {
                output.getChannel().position(30L * 1024 * 1024);
                output.write(1);
            }
        }
        if (jpeg) {
            android.media.ExifInterface exif = new android.media.ExifInterface(file.getPath());
            exif.setAttribute("GPSLatitude", "1/1,2/1,3/1");
            exif.setAttribute("GPSLatitudeRef", "N");
            exif.setAttribute("GPSLongitude", "4/1,5/1,6/1");
            exif.setAttribute("GPSLongitudeRef", "E");
            exif.saveAttributes();
        }
    }
}
